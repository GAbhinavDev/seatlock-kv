package lab;

import java.nio.file.Path;
import java.util.List;

final class FencingChecks {
    static void run(Path leaseLog, Path destinationLog) throws Exception {
        var clock = new Checks.TestClock();
        try (var server = new Server(leaseLog, clock, 0);
             var client = Checks.connect(server);
             var destination = new FencedDestination(destinationLog, clock)) {
            Checks.eq(Checks.send(client, "FENCEACQUIRE", "seat:42", "A", "10"), ":1");
            Checks.eq(Checks.send(client, "FENCEACQUIRE", "seat:42", "B", "10"), "$-1");
            clock.time += 10;
            Checks.eq(Checks.send(client, "FENCEACQUIRE", "seat:42", "B", "10"), ":2");
            Checks.eq(Checks.send(client, "RELEASE", "seat:42", "A"), ":0");
            Checks.eq(Checks.send(client, "GET", "seat:42"), "=B");
            Checks.eq(destination.write("seat:42", 2, "B"), true);
            Checks.eq(destination.write("seat:42", 1, "A"), false);
            Checks.eq(destination.read("seat:42"), "B");
        }
        try (var destination = new FencedDestination(destinationLog, clock)) {
            Checks.eq(destination.write("seat:42", 1, "late A"), false);
            Checks.eq(destination.read("seat:42"), "B");
            Checks.eq(destination.write("seat:42", 2, "B retry"), true);
        }
        clock.time += 10;
        try (var server = new Server(leaseLog, clock, 0); var client = Checks.connect(server)) {
            Checks.eq(Checks.send(client, "FENCEACQUIRE", "seat:42", "C", "10"), ":3");
        }
        try (var unsafe = new Store(destinationLog.resolveSibling("unsafe-destination.log"), clock)) {
            Checks.eq(unsafe.execute(List.of("SET", "seat:42", "B")), "+OK");
            Checks.eq(unsafe.execute(List.of("SET", "seat:42", "late A")), "+OK");
            Checks.eq(unsafe.execute(List.of("GET", "seat:42")), "=late A");
        }
        System.out.println("PASS unsafe destination accepts late A after B");
        System.out.println("PASS atomic fencing, late writer and restart");
    }
}
