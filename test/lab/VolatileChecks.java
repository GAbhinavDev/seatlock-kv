package lab;

final class VolatileChecks {
    static void run() throws Exception {
        var clock = new Checks.TestClock();
        try (var server = Server.volatileForBenchmark(clock, 0); var c = Checks.connect(server)) {
            Checks.eq(Checks.send(c, "SET", "k", "v"), "+OK");
            Checks.eq(Checks.send(c, "GET", "k"), "=v");
            Checks.eq(Checks.send(c, "FENCEACQUIRE", "lease", "A", "1000"), ":1");
            Checks.eq(Checks.send(c, "RELEASE", "lease", "A"), ":1");
            Checks.eq(Checks.send(c, "FENCEACQUIRE", "lease", "B", "1000"), ":2");
        }
        try (var server = Server.volatileForBenchmark(clock, 0); var c = Checks.connect(server)) {
            Checks.eq(Checks.send(c, "GET", "k"), "$-1");
            Checks.eq(Checks.send(c, "GET", "lease"), "$-1");
            Checks.eq(Checks.send(c, "FENCEACQUIRE", "lease", "C", "1000"), ":1");
        }
        System.out.println("PASS benchmark-only volatile state and fence reset on new instance");
    }
}
