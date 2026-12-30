package lab;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.*;

public final class Checks {
    static final class TestClock extends Clock {
        volatile long time = 1_800_000_000_000L;
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId z) { return Clock.fixed(instant(), z); }
        public Instant instant() { return Instant.ofEpochMilli(time); }
    }

    static String frame(String... words) {
        StringBuilder out = new StringBuilder("*" + words.length + "\r\n");
        for (String w : words) out.append('$').append(w.getBytes(UTF_8).length)
            .append("\r\n").append(w).append("\r\n");
        return out.toString();
    }
    static Socket connect(Server s) throws IOException {
        var c = new Socket("127.0.0.1", s.port());
        c.setSoTimeout(8000);
        return c;
    }
    static String line(Socket c) throws IOException {
        var in = c.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int ch; (ch = in.read()) >= 0;) {
            if (ch == 13) {
                if (in.read() != 10) throw new IOException("missing LF");
                return out.toString(UTF_8);
            }
            out.write(ch);
        }
        throw new EOFException();
    }
    static String send(Socket c, String... words) throws IOException {
        c.getOutputStream().write(frame(words).getBytes(UTF_8));
        String header = line(c);
        if (!header.startsWith("$") || header.equals("$-1")) return header;
        int n = Integer.parseInt(header.substring(1));
        byte[] value = c.getInputStream().readNBytes(n);
        if (value.length != n || !line(c).isEmpty()) throw new IOException("bad bulk reply");
        return "=" + new String(value, UTF_8);
    }
    static void eq(Object actual, Object expected) {
        if (!Objects.equals(actual, expected)) throw new AssertionError("expected " + expected + " got " + actual);
    }

    static void protocol(Path file) throws Exception {
        var clock = new TestClock();
        try (var server = new Server(file,clock,0); var c = connect(server)) {
            byte[] ping = frame("PING").getBytes(UTF_8);
            c.getOutputStream().write(ping,0,3);
            c.getOutputStream().write(ping,3,ping.length-3);
            eq(new String(c.getInputStream().readNBytes(7), US_ASCII), "+PONG\r\n");
            c.getOutputStream().write((frame("SET","k","-1")+frame("GET","k")).getBytes(UTF_8));
            eq(line(c), "+OK"); eq(line(c), "$2"); eq(line(c), "-1");
            eq(send(c,"PTTL","k"),":-1");
            eq(send(c,"INCR","k"),":0");
            eq(send(c,"DEL","k"),":1");
            eq(send(c,"GET","k"),"$-1");
            eq(send(c,"SET","x","విద్య\r\n🎓"),"+OK");
            eq(send(c,"GET","x"),"=విద్య\r\n🎓");
            eq(send(c,"SET","x","bad","PX","-3"),"-ERR invalid expire time");
            eq(send(c,"SET","max",Long.toString(Long.MAX_VALUE)),"+OK");
            eq(send(c,"INCR","max"),"-ERR invalid integer or overflow");
            eq(send(c,"SET","count","4","PX","12"),"+OK");
            eq(send(c,"INCR","count"),":5");
            eq(send(c,"PTTL","count"),":12");
            clock.time += 12;
            eq(send(c,"GET","count"),"$-1");
            try (var bad = connect(server)) {
                bad.getOutputStream().write("*1\r\n$20000\r\n".getBytes(US_ASCII));
                eq(line(bad), "-ERR invalid frame");
            }
            eq(send(c,"PING"),"+PONG");
        }
        System.out.println("PASS  fragmented PING, pipelines, Unicode, invalid input, arithmetic and TTL");
    }

    static void recovery(Path file) throws Exception {
        var clock = new TestClock();
        long prefix;
        try (var s = new Server(file,clock,0); var c = connect(s)) {
            eq(send(c,"SET","seat","old","PX","20"),"+OK");
            eq(send(c,"SET","note","keep"),"+OK");
            prefix = Files.size(file);
            eq(send(c,"SET","note","next"),"+OK");
        }
        clock.time += 30;
        byte[] bytes = Files.readAllBytes(file);
        for (int end = (int)prefix; end <= bytes.length; end++) {
            Files.write(file, Arrays.copyOf(bytes,end));
            try (var s = new Server(file,clock,0); var c = connect(s)) {
                eq(send(c,"GET","seat"),"$-1");
                eq(send(c,"GET","note"), end == bytes.length ? "=next" : "=keep");
                eq(Files.size(file), end == bytes.length ? (long)bytes.length : prefix);
            }
        }
        bytes[bytes.length-1] ^= 1;
        Files.write(file,bytes);
        try (var ignored = new Store(file,clock)) { throw new AssertionError("accepted corrupt payload"); }
        catch (IOException expected) {
            if (!expected.getMessage().contains("checksum")) throw expected;
        }
        System.out.println("PASS  restart, expired lease, " + (bytes.length-prefix) + " final-record cut points and bad checksum");
    }

    record Attempt(int client, String response, long micros) {}
    static String race(Path file, int n) throws Exception {
        var clock = new TestClock();
        var done = new ArrayList<Attempt>();
        String winner;
        try (var s = new Server(file,clock,0); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var ready = new CountDownLatch(n);
            var go = new CountDownLatch(1);
            var futures = new ArrayList<Future<Attempt>>();
            for (int i = 1; i <= n; i++) {
                int id = i;
                futures.add(pool.submit(() -> {
                    try (var c = connect(s)) {
                        ready.countDown();
                        if (!go.await(8,TimeUnit.SECONDS)) throw new IOException("start timed out");
                        long t = System.nanoTime();
                        String r = send(c,"SET","seat:42","c"+id,"NX","PX","30000");
                        return new Attempt(id,r,(System.nanoTime()-t)/1000);
                    }
                }));
            }
            boolean connected = ready.await(8,TimeUnit.SECONDS);
            go.countDown();
            eq(connected,true);
            for (var f : futures) done.add(f.get(10,TimeUnit.SECONDS));
            var wins = done.stream().filter(a -> a.response.equals("+OK")).toList();
            eq(wins.size(),1);
            eq(done.stream().filter(a -> a.response.equals("$-1")).count(), n-1L);
            winner = "c" + wins.getFirst().client;
            try (var c = connect(s)) {
                eq(send(c,"GET","seat:42"), "="+winner);
                eq(s.events(),1);
                clock.time += 29999;
                eq(send(c,"PTTL","seat:42"),":1");
                eq(send(c,"SET","seat:42","new","NX","PX","30000"),"$-1");
            }
        }
        clock.time++;
        try (var s = new Server(file,clock,0); var c = connect(s)) {
            eq(send(c,"PTTL","seat:42"),":-2");
            eq(send(c,"SET","seat:42","new","NX","PX","30000"),"+OK");
            eq(send(c,"RELEASE","seat:42",winner),":0");
            eq(send(c,"GET","seat:42"),"=new");
            eq(send(c,"RELEASE","seat:42","new"),":1");
            eq(send(c,"GET","seat:42"),"$-1");
        }
        System.out.printf("PASS  %3d clients, winner %s, %d declined, expiry, restart, stale release rejected%n",n,winner,n-1);
        var rows = new StringJoiner(",","[","]");
        for (Attempt a : done) rows.add("["+a.client+",\""+a.response+"\","+a.micros+"]");
        return "{\"count\":"+n+",\"winner\":\""+winner+"\",\"attempts\":"+rows+"}";
    }
    static void exclusiveJournal(Path file) throws Exception {
        var clock = new TestClock();
        try (var first = new Server(file, clock, 0); var c = connect(first)) {
            eq(send(c, "SET", "lease", "owner", "NX", "PX", "30000"), "+OK");
            boolean rejected = false;
            try (var second = new Server(file, clock, 0)) {
            } catch (IOException expected) {
                rejected = true;
            }
            if (!rejected) throw new AssertionError("second server opened live journal");
            eq(send(c, "GET", "lease"), "=owner");
        }
        try (var reopened = new Server(file, clock, 0); var c = connect(reopened)) {
            eq(send(c, "GET", "lease"), "=owner");
        }
        System.out.println("PASS exclusive journal and reopen");
    }
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("seatlock-");
        try {
            exclusiveJournal(dir.resolve("exclusive.log"));
            String fence = FencingChecks.run(dir.resolve("fence.log"), dir.resolve("destination.log"));
            String late = FencingRecoveryChecks.run(dir);
            LinearizabilityChecks.run(dir.resolve("linearizable.log"));
            CrashChecks.run(dir.resolve("crash.log"));
            CompactionChecks.run(dir);
            VolatileChecks.run();
            protocol(dir.resolve("protocol.log"));
            recovery(dir.resolve("recovery.log"));
            var reports = new StringJoiner(",\n","[\n","\n]");
            for (int n : List.of(2,12,100)) reports.add(race(dir.resolve(n+".log"),n));
            if (args.length>0 && args[0].equals("traces")) {
                Files.writeString(Path.of("docs/runs.js"),"window.races = "+reports+";\n");
                Files.writeString(Path.of("docs/late.js"),"window.lateCancellation = "+late+";\n");
                Files.writeString(Path.of("docs/fence.js"), "window.fenceTrace = " + fence + ";\n");
            }
        } finally {
            try (var files = Files.list(dir)) {
                for (var f : files.toList()) Files.deleteIfExists(f);
            }
            Files.deleteIfExists(dir);
        }
    }
}
