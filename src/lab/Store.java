package lab;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.file.Path;
import java.time.Clock;
import java.util.*;
import java.util.zip.CRC32;
import static java.nio.file.StandardOpenOption.*;

/** Single writer. A complete, forced journal record precedes every successful mutation. */
final class Store implements AutoCloseable {
    record Value(String text, long deadline) {}
    private final Map<String, Value> keys = new HashMap<>();
    // High-water marks survive lease expiry and deletion.
    private final Map<String, Long> fences = new HashMap<>();
    private final Clock clock;
    private final FileChannel log;
    private final FileLock lock;
    private boolean unhealthy;
    private int events;

    // Benchmark-only: no journal, state and fences are lost when this instance closes.
    Store(Clock clock) { this.clock = clock; log = null; lock = null; }

    Store(Path path, Clock clock) throws IOException {
        this.clock = clock;
        log = FileChannel.open(path, CREATE, READ, WRITE);
        try {
            lock = log.tryLock();
            if (lock == null) throw new IOException("journal already in use");
            replay();
            expire();
        } catch (IOException | RuntimeException e) {
            log.close();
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
        try {
            while (buf.hasRemaining()) log.write(buf);
            log.force(true);
        } catch (IOException e) {
            unhealthy = true;
            throw e;
        }
        apply(key, v);
        if (fence != null) fences.put(key, fence);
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
        if (log != null) log.close();
    }
}
