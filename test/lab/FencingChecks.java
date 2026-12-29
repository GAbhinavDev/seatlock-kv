package lab;

import java.net.Socket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class FencingChecks {
    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static void event(List<String> events, long ms, String action, Object actual, Object expected) {
        Checks.eq(actual, expected);
        events.add("[" + ms + "," + quote(action) + "," + quote(String.valueOf(actual)) + "]");
    }

    private static void command(Socket client, List<String> events, long ms, String expected, String... args) throws Exception {
        event(events, ms, String.join(" ", args), Checks.send(client, args), expected);
    }

    static String run(Path leaseLog, Path destinationLog) throws Exception {
        var clock = new Checks.TestClock();
        long base = clock.time;
        var events = new ArrayList<String>();
        try (var server = new Server(leaseLog, clock, 0);
             var client = Checks.connect(server);
             var destination = new FencedDestination(destinationLog, clock)) {
            command(client, events, clock.time - base, ":1", "FENCEACQUIRE", "seat:42", "A", "10");
            command(client, events, clock.time - base, "$-1", "FENCEACQUIRE", "seat:42", "B", "10");
            clock.time += 10;
            command(client, events, clock.time - base, ":2", "FENCEACQUIRE", "seat:42", "B", "10");
            command(client, events, clock.time - base, ":0", "RELEASE", "seat:42", "A");
            command(client, events, clock.time - base, "=B", "GET", "seat:42");
            event(events, clock.time - base, "Fenced destination: write B, fence 2", destination.write("seat:42", 2, "B"), true);
            event(events, clock.time - base, "Fenced destination: late A, fence 1", destination.write("seat:42", 1, "A"), false);
            event(events, clock.time - base, "Fenced destination: read", destination.read("seat:42"), "B");
        }
        try (var destination = new FencedDestination(destinationLog, clock)) {
            event(events, clock.time - base, "After destination reopen: late A, fence 1", destination.write("seat:42", 1, "late A"), false);
            event(events, clock.time - base, "After destination reopen: read", destination.read("seat:42"), "B");
            event(events, clock.time - base, "After destination reopen: retry B, fence 2", destination.write("seat:42", 2, "B retry"), true);
        }
        clock.time += 10;
        try (var server = new Server(leaseLog, clock, 0); var client = Checks.connect(server)) {
            command(client, events, clock.time - base, ":3", "FENCEACQUIRE", "seat:42", "C", "10");
        }
        try (var unsafe = new Store(destinationLog.resolveSibling("unsafe-destination.log"), clock)) {
            event(events, clock.time - base, "Isolated unsafe destination: write B", unsafe.execute(List.of("SET", "seat:42", "B")), "+OK");
            event(events, clock.time - base, "Isolated unsafe destination: late A", unsafe.execute(List.of("SET", "seat:42", "late A")), "+OK");
            event(events, clock.time - base, "Isolated unsafe destination: read", unsafe.execute(List.of("GET", "seat:42")), "=late A");
        }
        System.out.println("PASS unsafe destination accepts late A after B");
        System.out.println("PASS atomic fencing, late writer and restart");
        return "[" + String.join(",", events) + "]";
    }
}
