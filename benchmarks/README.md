# Transport benchmark (v2 design)

> **Design record:** this benchmark was run while designing kirc 2 to choose between the JDK `HttpClient` on virtual
> threads and Ktor CIO. It is kept as the record of that decision; the result is summarised in
> [Outcome in kirc 2](#outcome-in-kirc-2).

It checks whether the v2 design (a blocking core on the JDK `HttpClient` running on virtual threads, and a coroutine
facade `withContext(virtualThreadDispatcher) { runInterruptible { blocking } }`) keeps up with a coroutine-native Ktor
CIO client. See the Phase 0 row in [`docs/v2-plan.md`](../docs/v2-plan.md).

The benchmark module is not published as a library and is not part of kirc.

## Variants

| | Code | What it does |
|---|---|---|
| A | `JdkTransport` | JDK `HttpClient`, HTTP/1.1, executor = virtual threads; 8 blobs on 8 virtual threads, `BodyHandlers.ofInputStream()` / `BodyPublishers.ofInputStream()` |
| B | `CoroutineFacade` | A behind `coroutineScope { map { async { withContext(vtDispatcher) { runInterruptible { … } } } } }`, called via `runBlocking(Dispatchers.Default)` |
| C | `KtorTransport` | Ktor CIO, `bodyAsChannel()` for pull, `OutgoingContent.WriteChannelContent` for push, 8 `async` on `Dispatchers.Default` |
| D | `JdkTransport(clients = 8)` | A, but with one `HttpClient` per layer (extra variant, see results) |

What each operation does:

- **Pull:** `GET /v2/<repo>/blobs/<digest>` for all layers in parallel.
- **Push:** `POST` upload + one streamed `PATCH` with known length + `PUT ?digest=`, all layers in parallel, a new
  repository per iteration.

How the data flows:

- The application-side copy loops use 64 KiB buffers. The transports' internal chunking is left at each library's
  defaults (the JDK client reads and writes in its own ~16 KiB chunks, `jdk.httpclient.bufsize`).
- Every variant hashes with SHA-256 while streaming, checks the digest and discards the bytes.
- Layer data is deterministic pseudo-random data (`SplittableRandom`, seed 42 + layer index), made on the fly one
  64 KiB block at a time, so nothing is held in memory and nothing is written to disk.

## Running

```shell
./gradlew :benchmarks:run                       # defaults: 8 x 192 MiB, -Xmx256m, 2 warm-ups + 5 iterations, 2 rounds
./gradlew :benchmarks:run --args="rounds=3"     # what produced the table below
./gradlew :benchmarks:run --args="layerMiB=8 warmups=1 iterations=2 rounds=1"   # quick smoke run
```

Settings (`key=value`): `layers`, `layerMiB`, `seed`, `warmups`, `iterations`, `rounds`, `heap`,
`operations=pull,push`, `variants=a,b,c,d`, `jvmArgs=-Dfoo=1,-Dbar=2` (extra child JVM flags) and
`registry=http://host:port` (use an already running registry instead of starting one), `maxIdleBusyCores` (default
1.5, see below), `childCpus=4-15` (run the child JVMs under `taskset -c`) and `registryCpus=0-3` (`docker
--cpuset-cpus` for the registry).

The orchestrator needs Docker on Linux.

- It starts `registry:2` with its storage in tmpfs, so disk speed does not matter, and turns off the registry's access
  log.
- The registry is reached on its bridge network IP, not on a published port, so no userland `docker-proxy` copies the
  traffic.
- It pushes the test image `bench/image:latest`, then starts one fresh JVM (`-Xmx256m`) for each operation, variant
  and round. The variant order rotates every round.
- Before each child JVM it waits (up to a minute) until the idle machine uses at most `maxIdleBusyCores` cores,
  measured from `/proc/stat` over two seconds, and prints a warning if it never gets there.
- The container is removed at the end, also on failure.

Measured per iteration in the child JVM:

- wall time, reported as MiB/s
- process CPU time (`OperatingSystemMXBean.getProcessCpuTime`), reported per GiB
- other busy cores: CPU time of the whole machine (`/proc/stat`) minus this JVM, divided by wall time. This is mostly
  the registry, plus any unrelated load; a sample with a high value was disturbed
- peak heap: the sum of the heap pool peaks after `System.gc()` and `resetPeakUsage()`. The pools peak at different
  times and the value is dominated by G1 young-generation sizing, so it only shows that nothing scales with blob size
- peak old gen: the `G1 Old Gen` peak, i.e. data that survived young collections; this is where buffered blobs would
  show up
- peak platform threads (`ThreadMXBean.getPeakThreadCount`; virtual threads are not counted)
- platform threads started during the iteration
- allocated bytes (`getTotalThreadAllocatedBytes`)

After the main table the report prints the median throughput per round (one fresh JVM each), so drift between rounds is
visible.

## Results

Linux 6.8, 16 cores, JDK 21.0.11 (Corretto), Docker 29, registry on its bridge IP (no `docker-proxy`). Desktop machine:
the quiet check passed before every child JVM (no warning), but the desktop session kept running. The earlier run on
a heavily loaded machine (load average about 30) varied by more than 2x between runs and has been discarded.

8 layers x 192 MiB (1.5 GiB), -Xmx256m, 3 fresh JVMs x 5 measured iterations per row (after 2 warm-ups); median (min-max):

| Op | Variant | MiB/s | CPU s per GiB | Other busy cores | Peak heap MiB | Peak old gen MiB | Peak platform threads | Started threads | Allocated MiB |
|---|---|---|---|---|---|---|---|---|---|
| PULL | A blocking JDK HttpClient on virtual threads | 1141 (996-1218) | 2.27 (2.15-3.08) | 1.74 (1.59-3.40) | 89.4 (89.3-89.6) | 5.53 (5.44-5.60) | 23 (23-23) | 0 (0-0) | 1589 (1589-1589) |
| PULL | B coroutine facade over A (VT dispatcher) | 1065 (879-1185) | 2.47 (2.21-2.96) | 2.20 (1.57-4.60) | 89.5 (87.4-89.6) | 5.67 (5.57-5.68) | 32 (32-32) | 0 (0-0) | 1588 (1588-1590) |
| PULL | C Ktor CIO | 1744 (1386-1945) | 5.11 (4.77-6.03) | 5.46 (4.76-7.18) | 92 (72-114) | 23.1 (17.9-41.8) | 52 (48-52) | 0 (0-7) | 113 (99-138) |
| PULL | D = A with one HttpClient per layer | 1647 (1392-1817) | 5.45 (5.05-6.33) | 4.78 (3.94-6.81) | 86.6 (86.4-88.9) | 5.59 (5.51-5.60) | 30 (30-30) | 0 (0-0) | 1598 (1595-1602) |
| PUSH | A blocking JDK HttpClient on virtual threads | 1070 (887-1096) | 3.00 (2.85-3.17) | 8.8 (8.3-10.6) | 88.6 (88.5-88.7) | 5.64 (5.55-5.67) | 23 (23-23) | 0 (0-0) | 1557 (1557-1557) |
| PUSH | B coroutine facade over A (VT dispatcher) | 1001 (921-1087) | 3.09 (2.95-3.30) | 9.1 (8.5-10.8) | 88.8 (88.7-88.9) | 5.78 (5.70-5.80) | 32 (32-32) | 0 (0-0) | 1557 (1557-1557) |
| PUSH | C Ktor CIO | 954 (745-996) | 4.59 (4.21-5.37) | 8.9 (8.4-10.7) | 91 (71-105) | 35.7 (23.1-54.7) | 50 (47-51) | 0 (0-5) | 79.7 (59.7-97.2) |
| PUSH | D = A with one HttpClient per layer | 961 (774-1117) | 3.15 (2.89-7.37) | 9.2 (8.3-10.3) | 88.7 (86.6-88.7) | 5.70 (5.61-5.71) | 30 (30-30) | 0 (0-0) | 1557 (1556-1557) |

Median MiB/s per round (fresh JVM); the rounds agree within about 15 %, so the differences below are not noise:

| Op | Variant | Round 1 | Round 2 | Round 3 |
|---|---|---|---|---|
| PULL | A blocking JDK HttpClient on virtual threads | 1141 | 1185 | 1098 |
| PULL | B coroutine facade over A (VT dispatcher) | 1065 | 1047 | 1178 |
| PULL | C Ktor CIO | 1744 | 1697 | 1923 |
| PULL | D = A with one HttpClient per layer | 1512 | 1715 | 1651 |
| PUSH | A blocking JDK HttpClient on virtual threads | 1066 | 1051 | 1074 |
| PUSH | B coroutine facade over A (VT dispatcher) | 1001 | 1065 | 1001 |
| PUSH | C Ktor CIO | 954 | 960 | 938 |
| PUSH | D = A with one HttpClient per layer | 811 | 1068 | 1067 |

Same image with `-Xmx64m`, 1 fresh JVM x 2 iterations (after 1 warm-up), to show that streaming holds under memory
pressure (no `OutOfMemoryError`; numbers are less stable than the table above):

| Op | Variant | MiB/s | CPU s per GiB | Other busy cores | Peak heap MiB | Peak old gen MiB | Peak platform threads | Started threads | Allocated MiB |
|---|---|---|---|---|---|---|---|---|---|
| PULL | A blocking JDK HttpClient on virtual threads | 864 (862-866) | 3.73 (3.27-4.19) | 2.71 (2.31-3.10) | 22.4 (22.4-22.4) | 5.53 (5.51-5.56) | 23 (23-23) | 0 (0-0) | 1589 (1588-1590) |
| PULL | B coroutine facade over A (VT dispatcher) | 820 (704-937) | 4.18 (2.99-5.37) | 3.54 (2.54-4.54) | 23.0 (22.5-23.5) | 5.69 (5.68-5.69) | 32 (32-32) | 0 (0-0) | 1591 (1591-1592) |
| PULL | C Ktor CIO | 1431 (1426-1437) | 6.51 (6.27-6.75) | 5.57 (5.22-5.92) | 46.6 (44.0-49.3) | 35.1 (32.0-38.3) | 46 (44-47) | 2 (0-3) | 114 (108-119) |
| PULL | D = A with one HttpClient per layer | 1138 (1009-1267) | 8.28 (7.01-9.55) | 5.00 (4.85-5.16) | 31.1 (29.6-32.7) | 5.59 (5.56-5.62) | 30 (30-30) | 0 (0-0) | 1604 (1602-1607) |
| PUSH | A blocking JDK HttpClient on virtual threads | 839 (834-843) | 4.94 (3.61-6.27) | 9.5 (8.3-10.7) | 30.1 (28.6-31.7) | 5.63 (5.60-5.66) | 23 (23-23) | 0 (0-0) | 1557 (1557-1557) |
| PUSH | B coroutine facade over A (VT dispatcher) | 805 (779-831) | 6.53 (6.04-7.03) | 9.31 (9.16-9.45) | 26.7 (24.7-28.8) | 5.75 (5.70-5.80) | 32 (32-32) | 0 (0-0) | 1556 (1556-1556) |
| PUSH | C Ktor CIO | 817 (805-830) | 5.92 (5.56-6.27) | 9.47 (9.31-9.64) | 53.4 (53.1-53.7) | 43.9 (43.1-44.7) | 45 (45-45) | 0 (0-0) | 84.4 (83.1-85.8) |
| PUSH | D = A with one HttpClient per layer | 807 (773-841) | 4.39 (3.53-5.24) | 10.4 (10.2-10.6) | 31.1 (29.6-32.7) | 5.68 (5.65-5.71) | 30 (30-30) | 0 (0-0) | 1557 (1556-1557) |

### Interpretation

- **Facade cost (B vs A):** within noise for pull and push (per-round medians overlap). The coroutine facade adds the
  `Dispatchers.Default` threads (23 to 32 platform threads) and no measurable throughput or CPU cost.
- **Push:** all variants land at about 950-1070 MiB/s. The JDK variants use about a third less CPU per GiB than Ktor
  (3.0-3.15 vs 4.6 s). Push is bounded by the registry: it keeps about 9 other cores busy (hashing and storing),
  so it does not separate the clients by throughput.
- **Pull:** Ktor CIO is faster. A single JDK `HttpClient` (A) reaches about 1.1 GiB/s; Ktor reaches about 1.7 GiB/s.
  - The JDK limit is structural: each `HttpClient` does all HTTP/1.1 socket reads on **one `SelectorManager` platform
    thread**, and `top -H` shows that thread at 100 % during a pull.
  - A's lower CPU per GiB is a side effect of that cap (fewer, larger wakeups at lower throughput), not a more
    efficient stack.
  - With the cap removed (D, one client per layer), the JDK reaches about 1.65 GiB/s at 5.45 CPU s per GiB, while Ktor
    does 1.74 GiB/s at 5.11.
  - So on pull Ktor matches or beats the JDK client on both throughput and CPU, and the JDK client allocates about 14x
    more.
- **Heap:** the peak heap (sum of pool peaks) is about 90 MiB for every variant under `-Xmx256m`; that is G1 young-gen
  sizing, not buffering. The old gen peak, which is where retained data would show up, stays at about 5.5 MiB for every
  JDK variant and 20-45 MiB for Ktor, independent of the 1.5 GiB transferred. Under `-Xmx64m` every variant still
  completes; the JDK variants keep the same 5.5-5.8 MiB old gen peak, Ktor 32-45 MiB.
- **Allocation:** the JDK client allocates about 1 byte per byte transferred (fresh `ByteBuffer`s per socket read
  inside `HttpClient`). Ktor allocates about 14-20x less thanks to pooled buffers. This is short-lived young-gen garbage;
  it does not raise the old gen or break `-Xmx64m`, but it is part of the JDK client's CPU cost.
- **Platform threads:** constant and independent of the layer count: A 23, B 32, D 30, C 46-52. No thread per transfer
  in any variant.

**Verdict: keep the design.**

- Against it: Ktor CIO is the faster and, at equal throughput, no less CPU-efficient pull client, and the JDK client
  allocates far more.
- For it: a single JDK `HttpClient` still does about 1.1 GiB/s (about 9 Gbit/s) per client on pull and about 1 GiB/s
  on push, far above typical registry links, with bounded heap and no thread per transfer.
- Push is on par with Ktor at lower CPU.
- The JDK client's zero dependencies and native-image friendliness outweigh the pull gap.
- If very high per-client pull throughput ever matters, `JdkHttpTransport` can spread parallel blob transfers over a
  small pool of `HttpClient`s (variant D) without changing the design.

## Outcome in kirc 2

The pool was adopted (decision in [`docs/v2-plan.md`](../docs/v2-plan.md)): kirc's `JdkHttpTransport` spreads
exchanges over a small pool of `HttpClient`s, giving each new exchange the least busy client.

- Clients are created on demand up to `JdkHttpTransport.Builder.clients(n)` (default `min(8, available processors)`).
- Sequential use therefore needs a single client and selector thread, while parallel blob transfers (3 down / 5 up by
  default) get their own clients like variant D.

The variants above are the phase-0 prototypes in this module (`JdkTransport`, `KtorTransport`), not kirc's transport.
The benchmark is kept as the record of that decision and still builds with the library (`./gradlew build`).
