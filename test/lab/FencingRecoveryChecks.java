package lab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

final class FencingRecoveryChecks {
    static void run(Path dir) throws Exception {
        cancellation(dir.resolve("cancel.log"));
        cuts(dir);
    }

    private static void cancellation(Path log) throws Exception {
        var clock = new Checks.TestClock();
        try (var server = new Server(log, clock, 0); var client = Checks.connect(server)) {
            Checks.eq(Checks.send(client, "SET", "safe", "A", "NX", "PX", "10"), "+OK");
            clock.time += 10;
            Checks.eq(Checks.send(client, "SET", "safe", "B", "NX", "PX", "10"), "+OK");
            Checks.eq(Checks.send(client, "RELEASE", "safe", "A"), ":0");
            Checks.eq(Checks.send(client, "GET", "safe"), "=B");
            Checks.eq(Checks.send(client, "SET", "unsafe", "A", "NX", "PX", "10"), "+OK");
            clock.time += 10;
            Checks.eq(Checks.send(client, "SET", "unsafe", "B", "NX", "PX", "10"), "+OK");
            Checks.eq(Checks.send(client, "DEL", "unsafe"), ":1");
            Checks.eq(Checks.send(client, "GET", "unsafe"), "$-1");
        }
        System.out.println("PASS late cancellation: RELEASE :0 leaves B; unsafe DEL :1 leaves nil");
    }

    private static void cuts(Path dir) throws Exception {
        var clock = new Checks.TestClock();
        Path log = dir.resolve("fence-cuts-source.log");
        try (var server = new Server(log, clock, 0); var client = Checks.connect(server)) {
            Checks.eq(Checks.send(client, "FENCEACQUIRE", "seat", "A", "10"), ":1");
        }
        byte[] first = Files.readAllBytes(log);
        clock.time += 10;
        try (var server = new Server(log, clock, 0); var client = Checks.connect(server)) {
            Checks.eq(Checks.send(client, "FENCEACQUIRE", "seat", "B", "10"), ":2");
        }
        byte[] full = Files.readAllBytes(log);
        for (int end = first.length + 1; end < full.length; end++) {
            Path cut = dir.resolve("fence-cut-" + end + ".log");
            Files.write(cut, Arrays.copyOf(full, end));
            try (var server = new Server(cut, clock, 0); var client = Checks.connect(server)) {
                Checks.eq(Checks.send(client, "GET", "seat"), "$-1");
                Checks.eq(Checks.send(client, "FENCEACQUIRE", "seat", "C", "10"), ":2");
            }
        }
        System.out.println("PASS " + (full.length - first.length - 1) + " incomplete fence-record cuts");
    }
}
