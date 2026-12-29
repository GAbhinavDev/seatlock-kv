# SeatLock

What happens when 100 clients try to reserve one seat? SeatLock is a single-node Java 21 experiment in atomic leases, ownership checks and crash recovery. It speaks a small subset of RESP2 over loopback TCP.

**[Open the recorded race](docs/index.html)** by opening the local HTML file after downloading this directory. The client replies and timings are saved in `docs/runs.js`. The five checkpoints explain assertions in `test/lab/Checks.java`. No server, account or internet connection is required to view this recording.

Maintained by [Gajavelli Abhinav](https://github.com/GAbhinavDev).

## Run it

Use a JDK 21 installation. The server and socket tests use only the Java standard library. Run these commands inside the project directory.

| Command | Effect |
| --- | --- |
| `sh run test` | Compile and exercise the server on temporary loopback ports. Existing journal files are untouched. |
| `sh run traces` | Repeat the tests and replace the saved run data after all assertions pass. Winners and timings can vary. |
| `sh run serve` | Start a persistent server on 127.0.0.1 port 6388. Stop with Ctrl+C. |
| `sh run serve 6390 data/demo.log` | Use a separate port and journal. |
| `sh run demo` | Optionally serve the recording at http://127.0.0.1:8090 with Python 3. |
| `node test/replay.cjs` | Check navigation, counts and holder changes with a small DOM test double. Use a modern Node.js runtime. |

With the server running, try these commands in another terminal if you have redis-cli. Use fresh tokens for every lease in your own experiments.

```sh
redis-cli -p 6388 SET seat:42 a1 NX PX 30000
redis-cli -p 6388 SET seat:42 b1 NX PX 30000
redis-cli -p 6388 PTTL seat:42
redis-cli -p 6388 RELEASE seat:42 b1
redis-cli -p 6388 GET seat:42
redis-cli -p 6388 RELEASE seat:42 a1
```

## What actually runs

| Component | Responsibility |
| --- | --- |
| `src/lab/Server.java` | Virtual thread per connection, bounded UTF-8 bulk strings and pipelined arrays |
| `src/lab/Store.java` | Synchronized check and mutation, absolute expiry, checksum and forced journal writes |
| `test/lab/Checks.java` | Loopback client races, controlled clock, restart checks, recovery and trace generation |
| `docs/` | Browser replay of the recorded socket test, including each client's reply |

The server accepts PING, GET, SET with optional NX and PX, DEL on one key, PTTL and INCR. RELEASE is a SeatLock extension. It atomically deletes a key only if the supplied lease token matches. Redis is not a dependency. See the [RESP specification](https://redis.io/docs/latest/develop/reference/protocol-spec/) for the wire format.

## The interesting failure

A acquires the seat, pauses and outlives its lease. B acquires it. If A now sends DEL, B loses the seat. The RELEASE command compares A's token with the stored token inside the same critical section as the deletion. It returns zero and B remains the owner. A stale writer could still update a different service. That problem requires checks at the destination, for example a monotonically increasing fencing number.

The race tests connect 2, 12 and 100 clients before opening a shared start gate. Every client sends SET with NX and a 30-second TTL. The test requires a single success, checks the stored holder, rejects a new request at 29,999 ms, then restarts at 30,000 ms. The test clock controls expiry only. Real socket elapsed times in the table are illustrative and include scheduler overhead.

For journal recovery, the test cuts the final record at each byte boundary, reopens the file and checks the previous value. A complete payload with an invalid checksum must raise an error. This models an interrupted append. It cannot prove durability on every disk or filesystem.

## Limits and next steps

- All mutations share a monitor and force the file before replying. This favours simple ordering over write throughput. The journal grows until a future compaction feature is implemented.
- A test token is a unique label within a run. Real clients must issue fresh unique tokens per acquisition. DEL is unconditional. Use RELEASE for token-checked cleanup.
- Maximum 256 concurrent connections, 12 arguments per request and 16 KiB per argument. This educational subset accepts UTF-8 text. It has no authentication, replication or clock rollback protection. Keep it on loopback.
- The test workflow is included for future GitHub pushes. Check its actual status after publishing. The stored replay is a local recording. A manual browser pass is still part of release review.
