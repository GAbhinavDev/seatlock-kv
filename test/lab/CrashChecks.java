package lab;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.file.Path;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Force-kill a separate server after acknowledged mutations, then reopen its journal. */
final class CrashChecks {
    static final class Child implements AutoCloseable {
        final Process process;
        final int port;
        Child(Process process, int port) { this.process = process; this.port = port; }
        Socket connect() throws Exception {
            Socket socket = new Socket("127.0.0.1", port);
            socket.setSoTimeout(5000);
            return socket;
        }
        void kill() throws Exception {
            if (!process.isAlive()) throw new AssertionError("child exited before kill");
            process.destroyForcibly();
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw new AssertionError("child did not die");
        }
        public void close() throws Exception {
            if (process.isAlive()) {
                process.destroyForcibly();
                if (!process.waitFor(10, TimeUnit.SECONDS)) throw new AssertionError("child did not die");
            }
            process.getInputStream().close();
            process.getOutputStream().close();
            process.getErrorStream().close();
        }
    }

    static Child start(Path file) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                "lab.Server", "0", file.toAbsolutePath().toString()).redirectErrorStream(true).start();
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
            FutureTask<String> firstLine = new FutureTask<>(reader::readLine);
            Thread waiter = new Thread(firstLine, "child-ready");
            waiter.setDaemon(true);
            waiter.start();
            String line = firstLine.get(10, TimeUnit.SECONDS);
            String prefix = "SeatLock running at 127.0.0.1:";
            if (line == null || !line.startsWith(prefix)) throw new AssertionError("child startup: " + line);
            int end = line.indexOf(' ', prefix.length());
            int port = Integer.parseInt(line.substring(prefix.length(), end));
            return new Child(process, port);
        } catch (Exception | AssertionError e) {
            process.destroyForcibly();
            process.waitFor(10, TimeUnit.SECONDS);
            throw e;
        }
    }

    static void run(Path file) throws Exception {
        for (int round = 0; round < 3; round++) {
            String valueKey = "durable-" + round;
            String leaseKey = "lease-" + round;
            try (Child child = start(file); Socket socket = child.connect()) {
                Checks.eq(Checks.send(socket, "SET", valueKey, "value"), "+OK");
                Checks.eq(Checks.send(socket, "FENCEACQUIRE", leaseKey, "A", "600000"), ":1");
                child.kill();
            }
            try (Child child = start(file); Socket socket = child.connect()) {
                Checks.eq(Checks.send(socket, "GET", valueKey), "=value");
                Checks.eq(Checks.send(socket, "GET", leaseKey), "=A");
                Checks.eq(Checks.send(socket, "RELEASE", leaseKey, "A"), ":1");
                Checks.eq(Checks.send(socket, "FENCEACQUIRE", leaseKey, "B", "600000"), ":2");
                child.kill();
            }
            try (Child child = start(file); Socket socket = child.connect()) {
                Checks.eq(Checks.send(socket, "GET", valueKey), "=value");
                Checks.eq(Checks.send(socket, "GET", leaseKey), "=B");
                Checks.eq(Checks.send(socket, "RELEASE", leaseKey, "B"), ":1");
                Checks.eq(Checks.send(socket, "FENCEACQUIRE", leaseKey, "C", "600000"), ":3");
                child.kill();
            }
        }
        System.out.println("PASS separate-process forced termination and acknowledged replay, 3 rounds");
    }
}
