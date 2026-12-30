# SeatLock

What happens when 100 clients try to reserve one seat? SeatLock is a single-node Java 21 experiment in atomic leases, ownership checks and crash recovery. It speaks a small subset of RESP2 over loopback TCP.

**[Open the recorded race](docs/index.html)** by opening the local HTML file after downloading this directory. The client replies and timings are saved in `docs/runs.js`. The five checkpoints explain assertions in `test/lab/Checks.java`. No server, account or internet connection is required to view this recording.

![Late cancellation: token-checked release leaves B; unconditional DEL removes B](docs/late-cancellation.png)

Local replay screenshot, generated from asserted test replies. See `sh run traces` to regenerate the data.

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

- All mutations share a monitor and force the file before replying. This favours simple ordering over write throughput. The journal is compacted synchronously as described below.
- A test token is a unique label within a run. Real clients must issue fresh unique tokens per acquisition. DEL is unconditional. Use RELEASE for token-checked cleanup.
- Maximum 256 concurrent connections, 12 arguments per request and 16 KiB per argument. This educational subset accepts UTF-8 text. It has no authentication, replication or clock rollback protection. Keep it on loopback.
- The test workflow is included for future GitHub pushes. Check its actual status after publishing. The stored replay is a local recording. A manual browser pass is still part of release review.

## Fenced leases (extension)

`FENCEACQUIRE key unique-token ttl-ms` returns a positive RESP integer on acquisition, or nil if the key is occupied. The client must supply a fresh, unique token for every acquisition and use `RELEASE key unique-token` for cancellation. The server does not generate or authenticate tokens; using DEL or reusing a token breaks this convention. The fence is per key and increases on each successful fenced acquisition, including after expiry, deletion, and restart. Lease value, deadline, and fence are appended as one checksummed record and forced before reply. Overflow fails closed.

`FencedDestination` is an in-process simulation, not a network service. It persists each value and its high-water fence together, rejects a lower fence, and accepts an equal fence for retries. A real downstream must perform that comparison and update atomically and durably itself. Merely checking the token on release cannot stop a paused client from writing elsewhere. Nor does fencing stop an old write until the destination has observed a newer fence; same-fence writes are not deduplicated.

`sh run test` exercises A expiring, B acquiring, A's rejected release and stale write, a separate unsafe destination accepting A after B, destination reopen, and fence issuance after reopen. The late-cancellation comparison observes RELEASE returning 0 with B still present versus unconditional DEL returning 1 and leaving nil. It also truncates a candidate final fenced record at each byte and reopens it. Those cuts model an incomplete unacknowledged append; they are not a process-kill or power-loss test.

The failure model is a single trusted loopback process and one exclusively locked journal on storage that honors force. There is no replication, rollback protection, authentication, or protection from clients issuing unconditional SET or DEL. Absolute expiry uses the supplied wall clock; backward jumps can extend a lease and forward jumps can expire one early. No guarantee spans a restored older journal, disk loss, or a downstream that fails to enforce fencing. New fenced records extend the journal format: this version reads older records, but the starter binary rejects the extended records. Back up data before upgrading; do not downgrade against an extended journal.

Remaining work includes in-flight append crash injection, broader expiry and fault model coverage, and comparison with a local Redis reference when available. The bounded loopback workload below is not a capacity claim.

`sh run traces` reruns the suite and generates `docs/runs.js`, `docs/late.js`, and `docs/fence.js` from asserted observations. The cancellation comparison uses independent keys and a controlled test clock, not production timing. The fencing table records socket replies and simulated destination results, including an isolated unsafe destination. `sh run experiment` does this and then serves `docs` on 127.0.0.1:8090; open that URL and stop the server with Ctrl-C. The page is a local artifact, not evidence of publication.

## Journal compaction

After a durable mutation, if the journal record count reaches the larger of 4,096 or twice the sum of in-memory keys and retained fence keys, the store synchronously snapshots unexpired values and every fence high-water mark. It writes checksummed records to a same-directory temporary file, forces it, atomically replaces the journal and forces the parent directory before resuming. A stable sidecar lock, journal inode lock and same-JVM path registry protect replacement; do not delete the `.lock` file while running, use aliases to the same journal, modify files underneath the process, or open the same files through another channel in the same JVM. A stale `.compact` file is discarded on the next open.

This bounds historical record count relative to retained state, not total bytes or the number of distinct fence keys. Fence marks are retained indefinitely. Compaction pauses all operations and needs space for both old journal and snapshot. The filesystem must support atomic same-directory replacement, locking, file and directory force; failures stop further operations. A mutation that triggered a failed compaction was already appended and may be durable despite an error response, so the client must treat it as ambiguous and reopen for recovery. This is not protection from rollback, disk loss or silent truncation of a snapshot.

`sh run test` halts child processes after temporary-file creation, after the first snapshot record, after all writes, after force, and immediately after rename. Reopening checks values, TTL and a deleted lease's next fence. It also rejects a same-JVM duplicate Store during replacement, then checks from another process that both sidecar and replacement journal are locked; it checks repeated close and post-replacement writes, and a 4,096-write hot-key history shrinking from over 2 MB to under 10 KB. These process-interruption tests ran on a local macOS filesystem; they do not simulate power loss, storage corruption or every possible crash point.

### Locking note

During development, a test opened a second channel on the renamed journal in the same JVM. Its lock attempt was rejected, but closing that extra channel allowed a child process to acquire the journal lock on this macOS run. The path registry now rejects a duplicate Store before opening any channel, and the cross-process probe after that rejection checks both locks. It cannot prevent unrelated code in the JVM from opening the inode, or recognize hard-link/path aliases; those uses are unsupported.

## Bounded concurrency model check

`sh run test` also checks 40 seeded, three-client histories (seed 0x5EAD10CC) over one or two keys. Each client issues three SET NX, FENCEACQUIRE, GET, RELEASE or DEL operations; a sequential probe observes each key and its next fence. A backtracking checker searches for an ordering consistent with observed replies and real-time invocation/response order. Its self-check rejects impossible and stale examples and accepts an overlap. Plans are seeded, but thread schedules are not reproducible. The clock is frozen, so expiry, crashes and untested commands are outside this model. These bounded histories are evidence, not a proof of linearizability.

## Process termination check

`sh run test` launches separate loopback server processes against a temporary journal. In three rounds it waits for SET and FENCEACQUIRE replies, forcibly terminates the process, reopens the journal, and checks the acknowledged value and lease. It then releases and acquires a higher fence, kills and reopens again, and checks that lease and the next fence. On this macOS run `Process.destroyForcibly` terminated the children; this is a process-crash test after replies, not a deterministic kill inside an append or a power-loss test. The byte-cut tests separately model incomplete final records. Neither establishes behaviour on every filesystem or device.

## Local workload

Run `sh run bench` for a bounded loopback INCR comparison: eight clients each warm up with 20 requests, then measure 200 requests against a shared hot key or one key per client. Five independent JVM trials alternate durable and volatile order; final values are checked. Output includes wall throughput and per-request p50, p95, p99 and max in microseconds. Durable forces the journal; volatile is a benchmark-only in-memory configuration with no restart safety and resets fences. The normal server remains durable. These short, closed-loop, single-machine samples include socket and scheduling costs; they are not a capacity claim or an apples-to-apples durability comparison. Results vary with hardware, filesystem, JVM and load.

To capture individual latencies, create a new CSV with the header `trial,mode,keys,latency_ns`, then run `SEATLOCK_RAW=path/to/file.csv sh run bench`. Samples are appended after each measured case, sorted within that case; client identity and arrival order are not retained. Capture writes are outside the timed interval but can affect later cases. Choose a fresh file to avoid mixing runs.
