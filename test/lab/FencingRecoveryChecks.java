package lab;

import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;

final class FencingRecoveryChecks {

    static String run(Path dir) throws Exception {
        String trace = cancellation(dir.resolve("cancel.log"));
        cuts(dir);
        return trace;
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static void observe(Socket client, List<String> events, String branch, long ms,
                                String expected, String... command) throws Exception {
        String reply = Checks.send(client, command);
        Checks.eq(reply, expected);
        events.add("[" + quote(branch) + "," + ms + "," + quote(String.join(" ", command)) + "," + quote(reply) + "]");
    }

    private static String cancellation(Path log) throws Exception {
        var clock = new Checks.TestClock();
        var events = new ArrayList<String>();
        try (var server = new Server(log, clock, 0); var client = Checks.connect(server)) {
            long base = clock.time;
            observe(client, events, "checked", clock.time - base, "+OK", "SET", "safe", "A", "NX", "PX", "10");
            clock.time += 10;
            observe(client, events, "checked", clock.time - base, "+OK", "SET", "safe", "B", "NX", "PX", "10");
            observe(client, events, "checked", clock.time - base, ":0", "RELEASE", "safe", "A");
            observe(client, events, "checked", clock.time - base, "=B", "GET", "safe");
            base = clock.time;
            observe(client, events, "unconditional", clock.time - base, "+OK", "SET", "unsafe", "A", "NX", "PX", "10");
            clock.time += 10;
            observe(client, events, "unconditional", clock.time - base, "+OK", "SET", "unsafe", "B", "NX", "PX", "10");
            observe(client, events, "unconditional", clock.time - base, ":1", "DEL", "unsafe");
            observe(client, events, "unconditional", clock.time - base, "$-1", "GET", "unsafe");
        }
        System.out.println("PASS late cancellation: RELEASE :0 leaves B; unsafe DEL :1 leaves nil");
        return "[" + String.join(",", events) + "]";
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
