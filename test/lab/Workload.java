package lab;

import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.*;

/** Local, bounded INCR workload. These measurements are not a production capacity claim. */
public final class Workload {
    static final int CLIENTS = 8, WARMUP = 20, OPS = 200;
    record Stage(long[] samples, long elapsed) {}
    static String key(boolean hot, int id) { return hot ? "hot" : "key-" + id; }

    static Stage stage(Server server, boolean hot, int operations) throws Exception {
        var pool = Executors.newFixedThreadPool(CLIENTS);
        var ready = new CountDownLatch(CLIENTS);
        var go = new CountDownLatch(1);
        List<Future<long[]>> results = new ArrayList<>();
        try {
            for (int i = 0; i < CLIENTS; i++) {
                final int id = i;
                results.add(pool.submit(() -> {
                    try (Socket socket = Checks.connect(server)) {
                        socket.setTcpNoDelay(true);
                        socket.setSoTimeout(5000);
                        long[] times = new long[operations];
                        ready.countDown();
                        go.await();
                        for (int j = 0; j < operations; j++) {
                            long start = System.nanoTime();
                            String reply = Checks.send(socket, "INCR", key(hot, id));
                            times[j] = System.nanoTime() - start;
                            if (!reply.startsWith(":") || Long.parseLong(reply.substring(1)) <= 0)
                                throw new AssertionError("INCR reply " + reply);
                        }
                        return times;
                    }
                }));
            }
            if (!ready.await(10, TimeUnit.SECONDS)) throw new AssertionError("clients not ready");
            long start = System.nanoTime();
            go.countDown();
            long[] samples = new long[CLIENTS * operations];
            for (int i = 0; i < CLIENTS; i++) {
                long[] times = results.get(i).get(60, TimeUnit.SECONDS);
                System.arraycopy(times, 0, samples, i * operations, operations);
            }
            return new Stage(samples, System.nanoTime() - start);
        } finally {
            go.countDown();
            pool.shutdownNow();
            if (!pool.awaitTermination(10, TimeUnit.SECONDS)) throw new AssertionError("workers did not stop");
        }
    }

    static void reset(Server server, boolean hot) throws Exception {
        try (Socket socket = Checks.connect(server)) {
            int n = hot ? 1 : CLIENTS;
            for (int i = 0; i < n; i++) Checks.eq(Checks.send(socket, "DEL", key(hot, i)), ":1");
        }
    }
    static void verify(Server server, boolean hot) throws Exception {
        try (Socket socket = Checks.connect(server)) {
            int n = hot ? 1 : CLIENTS;
            int expected = hot ? CLIENTS * OPS : OPS;
            for (int i = 0; i < n; i++)
                Checks.eq(Checks.send(socket, "GET", key(hot, i)), "=" + expected);
        }
    }
    static double percentile(long[] sorted, double p) {
        return sorted[(int) Math.ceil(p * sorted.length) - 1] / 1000.0;
    }
    static void trial(Path file, boolean volatileMode, boolean hot, int repeat) throws Exception {
        Clock clock = Clock.systemUTC();
        try (Server server = volatileMode ? Server.volatileForBenchmark(clock, 0) : new Server(file, clock, 0)) {
            stage(server, hot, WARMUP);
            reset(server, hot);
            Stage measured = stage(server, hot, OPS);
            verify(server, hot);
            long[] samples = measured.samples();
            Arrays.sort(samples);
            String raw = System.getenv("SEATLOCK_RAW");
            if (raw != null && !raw.isBlank()) {
                try (var out = Files.newBufferedWriter(Path.of(raw), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)) {
                    for (long sample : samples) {
                        out.write(repeat + "," + (volatileMode ? "volatile" : "durable") + "," + (hot ? "hot" : "distinct") + "," + sample);
                        out.newLine();
                    }
                }
            }
            double seconds = measured.elapsed() / 1_000_000_000.0;
            System.out.printf(Locale.ROOT,
                    "trial=%d mode=%s keys=%s n=%d wall_ms=%.2f ops_s=%.1f p50_us=%.1f p95_us=%.1f p99_us=%.1f max_us=%.1f%n",
                    repeat, volatileMode ? "volatile" : "durable", hot ? "hot" : "distinct", samples.length,
                    seconds * 1000, samples.length / seconds, percentile(samples, .50), percentile(samples, .95),
                    percentile(samples, .99), samples[samples.length - 1] / 1000.0);
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.printf("os=%s %s java=%s cpus=%d clients=%d warmup_per_client=%d measured_per_client=%d%n",
                System.getProperty("os.name"), System.getProperty("os.version"), System.getProperty("java.version"),
                Runtime.getRuntime().availableProcessors(), CLIENTS, WARMUP, OPS);
        System.out.println("Loopback INCR; one connection per client; volatile has no journal or restart safety.");
        Path dir = Files.createTempDirectory("seatlock-workload-");
        try {
            int repeat = Integer.parseInt(args[0]);
            {
                for (boolean hot : new boolean[]{true, false}) {
                    boolean[] order = repeat % 2 == 1 ? new boolean[]{false, true} : new boolean[]{true, false};
                    for (boolean volatileMode : order)
                        trial(dir.resolve("trial-" + repeat + "-" + hot + "-" + volatileMode + ".log"),
                                volatileMode, hot, repeat);
                }
            }
        } finally {
            try (var files = Files.list(dir)) {
                for (Path file : files.toList()) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(dir);
        }
    }
}
