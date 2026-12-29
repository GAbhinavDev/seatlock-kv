package lab;

import java.net.Socket;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/** Bounded linearizability search over small seeded histories on a frozen clock. */
final class LinearizabilityChecks {
    enum Kind { SET, FENCE, GET, RELEASE, DEL }
    record Command(Kind kind, String key, String token) {}
    record Event(Command command, String reply, long start, long end) {}

    static final class Model {
        final Map<String,String> values;
        final Map<String,Long> fences;
        Model() { values = new HashMap<>(); fences = new HashMap<>(); }
        Model(Model other) {
            values = new HashMap<>(other.values);
            fences = new HashMap<>(other.fences);
        }
        String apply(Command c) {
            String old = values.get(c.key());
            switch (c.kind()) {
                case GET: return old == null ? "$-1" : "=" + old;
                case SET:
                    if (old != null) return "$-1";
                    values.put(c.key(), c.token());
                    return "+OK";
                case FENCE:
                    if (old != null) return "$-1";
                    long next = fences.getOrDefault(c.key(), 0L) + 1;
                    fences.put(c.key(), next);
                    values.put(c.key(), c.token());
                    return ":" + next;
                case RELEASE:
                    if (old == null || !old.equals(c.token())) return ":0";
                    values.remove(c.key());
                    return ":1";
                case DEL:
                    if (old == null) return ":0";
                    values.remove(c.key());
                    return ":1";
                default: throw new AssertionError(c);
            }
        }
    }

    static Event execute(Socket socket, Command c, AtomicLong ticks) throws Exception {
        long start = ticks.incrementAndGet();
        String reply;
        switch (c.kind()) {
            case SET: reply = Checks.send(socket, "SET", c.key(), c.token(), "NX", "PX", "1000"); break;
            case FENCE: reply = Checks.send(socket, "FENCEACQUIRE", c.key(), c.token(), "1000"); break;
            case GET: reply = Checks.send(socket, "GET", c.key()); break;
            case RELEASE: reply = Checks.send(socket, "RELEASE", c.key(), c.token()); break;
            case DEL: reply = Checks.send(socket, "DEL", c.key()); break;
            default: throw new AssertionError(c);
        }
        long end = ticks.incrementAndGet();
        return new Event(c, reply, start, end);
    }

    static boolean linearizable(Event[] events) {
        int[] before = new int[events.length];
        for (int i = 0; i < events.length; i++)
            for (int j = 0; j < events.length; j++)
                if (events[j].end() < events[i].start()) before[i] |= 1 << j;
        return search(events, before, 0, new Model());
    }

    static boolean search(Event[] events, int[] before, int done, Model state) {
        if (done == (1 << events.length) - 1) return true;
        for (int i = 0; i < events.length; i++) {
            int bit = 1 << i;
            if ((done & bit) != 0 || (before[i] & ~done) != 0) continue;
            Model next = new Model(state);
            if (next.apply(events[i].command()).equals(events[i].reply())
                    && search(events, before, done | bit, next)) return true;
        }
        return false;
    }

    static void selfCheck() {
        Command a = new Command(Kind.SET, "k", "a");
        Command b = new Command(Kind.SET, "k", "b");
        Command get = new Command(Kind.GET, "k", "");
        Event[] impossible = { new Event(a, "+OK", 1, 2), new Event(b, "+OK", 3, 4) };
        Event[] overlap = { new Event(a, "+OK", 1, 4), new Event(get, "=a", 2, 3) };
        Event[] stale = { new Event(get, "=a", 1, 2), new Event(a, "+OK", 3, 4) };
        if (linearizable(impossible) || !linearizable(overlap) || linearizable(stale))
            throw new AssertionError("linearizability checker self-test");
    }

    static void run(Path file) throws Exception {
        selfCheck();
        final long seed = 0x5EAD10CCL;
        Random random = new Random(seed);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try (var server = new Server(file, new Checks.TestClock(), 0)) {
            for (int round = 0; round < 40; round++) {
                Command[][] plans = new Command[3][3];
                for (int worker = 0; worker < 3; worker++) {
                    for (int step = 0; step < 3; step++) {
                        Kind kind = Kind.values()[random.nextInt(Kind.values().length)];
                        int keyIndex = round % 2 == 0 ? 0 : random.nextInt(2);
                        String key = "r" + round + "k" + keyIndex;
                        String token = "t" + round + "-" + worker + "-" + step;
                        if (kind == Kind.RELEASE) {
                            int target = random.nextInt(9);
                            token = "t" + round + "-" + (target / 3) + "-" + (target % 3);
                        }
                        plans[worker][step] = new Command(kind, key, token);
                    }
                }
                Event[] history = new Event[15];
                AtomicLong ticks = new AtomicLong();
                CountDownLatch ready = new CountDownLatch(3), go = new CountDownLatch(1);
                List<Future<?>> tasks = new ArrayList<>();
                for (int worker = 0; worker < 3; worker++) {
                    final int id = worker;
                    tasks.add(pool.submit(() -> {
                        try (Socket socket = Checks.connect(server)) {
                            ready.countDown();
                            go.await();
                            for (int step = 0; step < 3; step++)
                                history[id * 3 + step] = execute(socket, plans[id][step], ticks);
                        }
                        return null;
                    }));
                }
                if (!ready.await(10, TimeUnit.SECONDS)) {
                    go.countDown();
                    throw new AssertionError("clients did not become ready");
                }
                go.countDown();
                for (Future<?> task : tasks) task.get(30, TimeUnit.SECONDS);
                try (Socket probe = Checks.connect(server)) {
                    for (int k = 0; k < 2; k++) {
                        String key = "r" + round + "k" + k;
                        history[9 + k * 3] = execute(probe, new Command(Kind.DEL, key, ""), ticks);
                        history[10 + k * 3] = execute(probe, new Command(Kind.FENCE, key, "probe" + round + "-" + k), ticks);
                        history[11 + k * 3] = execute(probe, new Command(Kind.GET, key, ""), ticks);
                    }
                }
                if (!linearizable(history))
                    throw new AssertionError("seed=" + seed + " round=" + round + " history=" + Arrays.toString(history));
            }
        } finally {
            pool.shutdownNow();
        }
        System.out.println("PASS 40 seeded 3-client histories against frozen-clock model, seed=" + seed);
    }
}
