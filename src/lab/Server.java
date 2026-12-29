package lab;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.*;

/** RESP2 arrays of UTF-8 bulk strings. Local exercise server, limited to 256 clients. */
public final class Server implements AutoCloseable {
    private final Store store;
    private final ServerSocket socket;
    private final Thread acceptor;
    private final ScheduledExecutorService cleaner = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();

    Server(Path file, Clock clock, int port) throws IOException {
        this(file, clock, port, false);
    }

    static Server volatileForBenchmark(Clock clock, int port) throws IOException {
        return new Server(null, clock, port, true);
    }

    private Server(Path file, Clock clock, int port, boolean volatileMode) throws IOException {
        socket = new ServerSocket(port, 256, InetAddress.getByName("127.0.0.1"));
        try { store = volatileMode ? new Store(clock) : new Store(file, clock); }
        catch (IOException | RuntimeException e) { socket.close(); throw e; }
        cleaner.scheduleWithFixedDelay(store::expire, 1, 1, TimeUnit.SECONDS);
        acceptor = Thread.ofPlatform().name("accept").start(this::accept);
    }

    private void accept() {
        while (!socket.isClosed()) {
            try {
                Socket c = socket.accept();
                if (clients.size() >= 256) { c.close(); continue; }
                clients.add(c);
                workers.execute(() -> serve(c));
            } catch (IOException e) {
                if (!socket.isClosed()) System.err.println(e.getMessage());
            }
        }
    }

    private static class Invalid extends IOException {}
    private static int length(InputStream in, int max) throws IOException {
        int n = 0, count = 0;
        for (;;) {
            int ch = in.read();
            if (ch == 13 && count > 0 && in.read() == 10) return n;
            if (ch < 48 || ch > 57 || ++count > 6) throw new Invalid();
            n = 10 * n + ch - 48;
            if (n > max) throw new Invalid();
        }
    }

    private static List<String> request(InputStream in) throws IOException {
        int start = in.read();
        if (start == -1) return null;
        if (start != '*') throw new Invalid();
        int n = length(in, 12);
        var args = new ArrayList<String>(n);
        for (int i = 0; i < n; i++) {
            if (in.read() != '$') throw new Invalid();
            int count = length(in, 16384);
            byte[] data = in.readNBytes(count);
            if (data.length != count || in.read() != 13 || in.read() != 10) throw new Invalid();
            try { args.add(UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString()); }
            catch (CharacterCodingException e) { throw new Invalid(); }
        }
        return args;
    }

    private void serve(Socket client) {
        try (client) {
            client.setSoTimeout(15000);
            var in = new BufferedInputStream(client.getInputStream());
            var out = client.getOutputStream();
            for (;;) {
                List<String> a;
                try { a = request(in); }
                catch (Invalid bad) {
                    out.write("-ERR invalid frame\r\n".getBytes(US_ASCII));
                    return;
                }
                if (a == null) return;
                String r;
                try { r = store.execute(a); }
                catch (IOException ex) {
                    out.write("-ERR persistence failure\r\n".getBytes(US_ASCII));
                    return;
                }
                if (r.startsWith("=")) {
                    String payload = r.substring(1);
                    r = "$" + payload.getBytes(UTF_8).length + "\r\n" + payload;
                }
                out.write((r + "\r\n").getBytes(UTF_8));
            }
        } catch (IOException ignored) {
            // Client closed, timed out, or disconnected mid-frame.
        } finally { clients.remove(client); }
    }

    int port() { return socket.getLocalPort(); }
    int events() { return store.events(); }
    @Override public void close() throws IOException {
        socket.close();
        try { acceptor.join(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        cleaner.shutdownNow();
        for (Socket c : clients) try { c.close(); } catch (IOException ignored) {}
        workers.close();
        store.close();
    }

    public static void main(String[] args) throws Exception {
        Path path = Path.of(args.length > 1 ? args[1] : "data/seatlock.log");
        Files.createDirectories(path.toAbsolutePath().getParent());
        Server server = new Server(path, Clock.systemUTC(), args.length > 0 ? Integer.parseInt(args[0]) : 6388);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { server.close(); } catch (IOException e) { System.err.println(e.getMessage()); }
        }));
        System.out.println("SeatLock running at 127.0.0.1:" + server.port() + " • " + server.events() + " records replayed");
        server.acceptor.join();
    }
}
