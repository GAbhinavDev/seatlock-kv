package lab;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.zip.CRC32;
import static java.nio.file.StandardOpenOption.*;

/** Single writer. A complete, forced journal record precedes every successful mutation. */
final class Store implements AutoCloseable {
    record Value(String text, long deadline) {}
    // Avoid opening a second channel in this VM: closing it can drop process locks on some systems.
    private static final Set<Path> ACTIVE = new HashSet<>();
    private final Map<String, Value> keys = new HashMap<>();
    // High-water marks survive lease expiry and deletion.
    private final Map<String, Long> fences = new HashMap<>();
    private final Clock clock;
    private final Path path, temp;
    private FileChannel log, guard;
    private FileLock lock, logLock;
    private boolean unhealthy, registered;
    private int events;
    private long records;

    // Benchmark-only: no journal, state and fences are lost when this instance closes.
    Store(Clock clock) { this.clock = clock; path = temp = null; }

    Store(Path path, Clock clock) throws IOException {
        this.clock = clock;
        this.path = path.toAbsolutePath().normalize();
        temp = this.path.resolveSibling(this.path.getFileName() + ".compact");
        Path lockPath = this.path.resolveSibling(this.path.getFileName() + ".lock");
        synchronized (ACTIVE) {
            if (!ACTIVE.add(this.path)) throw new IOException("journal already in use");
            registered = true;
        }
        try {
            guard = FileChannel.open(lockPath, CREATE, WRITE);
            lock = guard.tryLock();
            if (lock == null) throw new IOException("journal already in use");
            log = FileChannel.open(this.path, CREATE, READ, WRITE);
            logLock = log.tryLock();
            if (logLock == null) throw new IOException("journal already in use");
            Files.deleteIfExists(temp); // A previous interrupted snapshot is never authoritative.
            replay();
            expire();
        } catch (IOException | RuntimeException e) {
            boolean closed = true;
            if (log != null) try { log.close(); } catch (IOException suppressed) { e.addSuppressed(suppressed); closed = false; }
            if (guard != null) try { guard.close(); } catch (IOException suppressed) { e.addSuppressed(suppressed); closed = false; }
            if (closed && registered) synchronized (ACTIVE) { ACTIVE.remove(this.path); registered = false; }
            throw e;
        }
    }

    private Value current(String key) {
        var v = keys.get(key);
        if (v != null && v.deadline() != 0 && v.deadline() <= clock.millis()) {
            keys.remove(key);
            return null;
        }
        return v;
    }

    synchronized void expire() {
        long now = clock.millis();
        keys.values().removeIf(v -> v.deadline() != 0 && v.deadline() <= now);
    }

    synchronized String execute(List<String> args) throws IOException {
        if (unhealthy) throw new IOException("journal requires recovery");
        if (args.isEmpty()) return "-ERR empty command";
        String op = args.getFirst().toUpperCase(Locale.ROOT);
        int n = args.size();
        if (op.equals("PING") && n == 1) return "+PONG";
        if (n < 2) return "-ERR wrong arity";
        String key = args.get(1);
        Value v = current(key);
        if (op.equals("FENCEACQUIRE") && n == 4) {
            if (v != null) return "$-1";
            try {
                long ttl = Long.parseLong(args.get(3));
                if (ttl <= 0) return "-ERR invalid expire time";
                long deadline = Math.addExact(clock.millis(), ttl);
                long fence = Math.incrementExact(fences.getOrDefault(key, 0L));
                change(key, new Value(args.get(2), deadline), fence);
                return ":" + fence;
            } catch (NumberFormatException | ArithmeticException e) {
                return "-ERR invalid expire time or fence overflow";
            }
        }
        if (op.equals("GET") && n == 2) return v == null ? "$-1" : "=" + v.text();
        if (op.equals("PTTL") && n == 2) {
            if (v == null) return ":-2";
            return v.deadline() == 0 ? ":-1" : ":" + Math.max(0L, v.deadline() - clock.millis());
        }
        if (op.equals("SET") && n >= 3) {
            long deadline = 0;
            boolean nx = false;
            for (int i = 3; i < n; i++) {
                String word = args.get(i).toUpperCase(Locale.ROOT);
                if (word.equals("NX") && !nx) nx = true;
                else if (word.equals("PX") && deadline == 0 && i+1 < n) {
                    try {
                        long ttl = Long.parseLong(args.get(++i));
                        if (ttl <= 0) return "-ERR invalid expire time";
                        deadline = Math.addExact(clock.millis(), ttl);
                    } catch (NumberFormatException | ArithmeticException e) {
                        return "-ERR invalid expire time";
                    }
                } else return "-ERR syntax";
            }
            if (nx && v != null) return "$-1";
            change(key, new Value(args.get(2), deadline));
            return "+OK";
        }
        if (op.equals("INCR") && n == 2) {
            try {
                long count = v == null ? 1 : Math.incrementExact(Long.parseLong(v.text()));
                change(key, new Value(Long.toString(count), v == null ? 0 : v.deadline()));
                return ":" + count;
            } catch (NumberFormatException | ArithmeticException e) {
                return "-ERR invalid integer or overflow";
            }
        }
        boolean release = op.equals("RELEASE") && n == 3;
        if ((op.equals("DEL") && n == 2) || release) {
            // Each lease must have its own token. A late holder cannot release a newer lease.
            if (v == null || (release && !v.text().equals(args.get(2)))) return ":0";
            change(key, null);
            return ":1";
        }
        return "-ERR unsupported command or arity";
    }

    private void apply(String key, Value v) {
        if (v == null) keys.remove(key);
        else keys.put(key, v);
        events++;
        records++;
    }

    private static int checksum(byte[] payload) {
        CRC32 crc = new CRC32();
        crc.update(payload);
        return (int) crc.getValue();
    }

    private void change(String key, Value v) throws IOException {
        change(key, v, null);
    }

    private void change(String key, Value v, Long fence) throws IOException {
        if (log == null) {
            apply(key, v);
            if (fence != null) fences.put(key, fence);
            return;
        }
        ByteBuffer buf = record(key, v, fence);
        try {
            while (buf.hasRemaining()) log.write(buf);
            log.force(true);
        } catch (IOException e) {
            unhealthy = true;
            throw e;
        }
        apply(key, v);
        if (fence != null) fences.put(key, fence);
        if (records >= Math.max(4096L, 2L * ((long) keys.size() + fences.size()))) compact(stage -> {});
    }

    private static ByteBuffer record(String key, Value v, Long fence) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var d = new DataOutputStream(out)) {
            d.writeUTF(key);
            d.writeBoolean(v != null);
            if (v != null) {
                d.writeUTF(v.text());
                d.writeLong(v.deadline());
            }
            if (fence != null) d.writeLong(fence);
        }
        byte[] payload = out.toByteArray();
        ByteBuffer buf = ByteBuffer.allocate(8 + payload.length)
            .putInt(payload.length).putInt(checksum(payload)).put(payload).flip();
        return buf;
    }

    // All mutations are blocked during snapshot creation and replacement.
    // The hook is package-private for deterministic process-interruption tests.
    synchronized void compact(java.util.function.Consumer<String> hook) throws IOException {
        if (log == null || unhealthy) throw new IOException("durable journal unavailable");
        expire();
        var names = new TreeSet<String>(keys.keySet());
        names.addAll(fences.keySet());
        FileChannel out = null;
        try {
            out = FileChannel.open(temp, CREATE, TRUNCATE_EXISTING, READ, WRITE);
            FileLock snapshotLock = out.tryLock();
            if (snapshotLock == null) throw new IOException("snapshot already in use");
            hook.accept("created");
            boolean first = true;
            for (String key : names) {
                ByteBuffer buf = record(key, keys.get(key), fences.get(key));
                while (buf.hasRemaining()) out.write(buf);
                if (first) { first = false; hook.accept("partial"); }
            }
            hook.accept("written");
            out.force(true);
            hook.accept("forced");
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            hook.accept("renamed");
            try (FileChannel dir = FileChannel.open(path.getParent(), READ)) { dir.force(true); }
            out.position(out.size());
            FileChannel old = log;
            log = out;
            logLock = snapshotLock;
            out = null;
            old.close();
            records = names.size();
        } catch (IOException | RuntimeException e) {
            unhealthy = true;
            throw e;
        } finally {
            if (out != null) out.close();
        }
    }

    private boolean fill(ByteBuffer b) throws IOException {
        while (b.hasRemaining()) if (log.read(b) < 0) return false;
        b.flip();
        return true;
    }

    private void replay() throws IOException {
        long good = 0;
        while (good < log.size()) {
            ByteBuffer header = ByteBuffer.allocate(8);
            if (!fill(header)) break;
            int size = header.getInt(), expected = header.getInt();
            if (size < 3 || size > 131100) throw new IOException("bad record at " + good);
            ByteBuffer b = ByteBuffer.allocate(size);
            if (!fill(b)) break;
            if (checksum(b.array()) != expected) throw new IOException("checksum mismatch at " + good);
            try (var d = new DataInputStream(new ByteArrayInputStream(b.array()))) {
                String key = d.readUTF();
                Value v = d.readBoolean() ? new Value(d.readUTF(), d.readLong()) : null;
                Long fence = null;
                if (d.available() == 8) fence = d.readLong();
                if (d.available() != 0) throw new IOException("trailing bytes at " + good);
                if (fence != null && (fence <= 0 || fence < fences.getOrDefault(key, 0L)))
                    throw new IOException("invalid fence at " + good);
                apply(key, v);
                if (fence != null) fences.put(key, fence);
            }
            good = log.position();
        }
        // Only an incomplete tail is trimmed. Fail loudly on a corrupt complete record.
        if (good < log.size()) {
            log.truncate(good);
            log.force(true);
        }
        log.position(good);
    }

    synchronized boolean writeFenced(String key, long fence, String value) throws IOException {
        if (unhealthy) throw new IOException("journal requires recovery");
        if (fence <= 0 || fence < fences.getOrDefault(key, 0L)) return false;
        change(key, new Value(value, 0), fence);
        return true;
    }

    synchronized String readFenced(String key) {
        Value value = current(key);
        return value == null ? null : value.text();
    }

    synchronized int events() { return events; }
    @Override public synchronized void close() throws IOException {
        unhealthy = true;
        boolean closed = false;
        try {
            try { if (log != null) log.close(); } finally { if (guard != null) guard.close(); }
            closed = true;
        } finally {
            if (closed && registered) synchronized (ACTIVE) { ACTIVE.remove(path); registered = false; }
        }
    }
}
