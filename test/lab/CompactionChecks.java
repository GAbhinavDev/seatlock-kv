package lab;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

final class CompactionChecks {
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(1000), ZoneOffset.UTC);
    private static void eq(String expected, String actual) {
        if (!expected.equals(actual)) throw new AssertionError("expected " + expected + ", got " + actual);
    }
    private static String call(Store s, String... args) throws IOException { return s.execute(List.of(args)); }
    private static void seed(Path path) throws Exception {
        try (Store s = new Store(path, CLOCK)) {
            eq("+OK", call(s, "SET", "alpha", "kept"));
            eq("+OK", call(s, "SET", "ttl", "live", "PX", "5000"));
            eq(":1", call(s, "FENCEACQUIRE", "seat", "A", "5000"));
            eq(":1", call(s, "RELEASE", "seat", "A"));
            eq("+OK", call(s, "SET", "gone", "old"));
            eq(":1", call(s, "DEL", "gone"));
        }
    }
    private static void verify(Path path) throws Exception {
        try (Store s = new Store(path, CLOCK)) {
            eq("=kept", call(s, "GET", "alpha"));
            eq("=live", call(s, "GET", "ttl"));
            eq(":5000", call(s, "PTTL", "ttl"));
            eq("$-1", call(s, "GET", "gone"));
            eq("$-1", call(s, "GET", "seat"));
            eq(":2", call(s, "FENCEACQUIRE", "seat", "B", "5000"));
        }
    }
    public static void main(String[] args) throws Exception {
        if (args[1].equals("probe-lock")) {
            Path journal = Path.of(args[0]);
            Path guard = journal.resolveSibling(journal.getFileName() + ".lock");
            for (Path path : List.of(journal, guard)) {
                try (FileChannel c = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                    FileLock lock = c.tryLock();
                    if (lock != null) { lock.release(); throw new AssertionError("child acquired lock: " + path); }
                }
            }
            return;
        }
        try (Store s = new Store(Path.of(args[0]), CLOCK)) {
            s.compact(stage -> { if (stage.equals(args[1])) Runtime.getRuntime().halt(77); });
        }
        throw new AssertionError("stage was not reached");
    }
    static void run(Path dir) throws Exception {
        for (String stage : List.of("created", "partial", "written", "forced", "renamed")) {
            Path path = dir.resolve("compact-" + stage + ".log");
            seed(path);
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), "lab.CompactionChecks", path.toString(), stage)
                    .inheritIO().start();
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new AssertionError("compaction child timed out: " + stage);
            }
            if (process.exitValue() != 77) throw new AssertionError("child failed at " + stage + ": " + process.exitValue());
            verify(path);
        }
        Path success = dir.resolve("compact-success.log");
        seed(success);
        try (Store s = new Store(success, CLOCK)) {
            s.compact(stage -> {
                if (!stage.equals("renamed")) return;
                Store other = null;
                try { other = new Store(success, CLOCK); } catch (IOException expected) { }
                if (other != null) {
                    try { other.close(); } catch (IOException e) { throw new UncheckedIOException(e); }
                    throw new AssertionError("second store opened during replacement");
                }
                try {
                    var probe = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                            "-cp", System.getProperty("java.class.path"), "lab.CompactionChecks",
                            success.toString(), "probe-lock").inheritIO().start();
                    if (!probe.waitFor(15, TimeUnit.SECONDS)) {
                        probe.destroyForcibly();
                        throw new AssertionError("lock probe timed out");
                    }
                    if (probe.exitValue() != 0) throw new AssertionError("child acquired replacement lock");
                } catch (IOException e) { throw new UncheckedIOException(e); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
            });
            eq("+OK", call(s, "SET", "after", "replacement"));
        }
        verify(success);
        try (Store s = new Store(success, CLOCK)) { eq("=replacement", call(s, "GET", "after")); }
        Store closed = new Store(success, CLOCK);
        closed.close();
        try (Store current = new Store(success, CLOCK)) {
            closed.close(); // A repeated close must not unregister the new owner.
            Store third = null;
            try { third = new Store(success, CLOCK); } catch (IOException expected) { }
            if (third != null) { third.close(); throw new AssertionError("repeated close unregistered new owner"); }
        }
        Path bounded = dir.resolve("compact-bounded.log");
        String value = "x".repeat(512);
        try (Store s = new Store(bounded, CLOCK)) {
            for (int i = 0; i < 4095; i++) eq("+OK", call(s, "SET", "hot", value));
            if (Files.size(bounded) < 2_000_000) throw new AssertionError("test did not grow journal");
            eq("+OK", call(s, "SET", "hot", value));
            if (Files.size(bounded) > 10_000) throw new AssertionError("automatic compaction did not bound history");
        }
        try (Store s = new Store(bounded, CLOCK)) { eq("=" + value, call(s, "GET", "hot")); }
        System.out.println("PASS compaction interruption stages, replacement locks, replay and bounded hot history");
    }
}
