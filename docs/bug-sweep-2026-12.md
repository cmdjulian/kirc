# kirc bug sweep: interrupts, cancellation and thread/resource lifecycle

**Date:** 2026-12  
**Code base:** `main` at `5a9c309` (most scratch branches were cut from `0796b9a`, a dependency bump on top of it; the cited code is identical)


## 0. Triage (read this first)

52 findings survived verification, but many share a root cause. Grouped, they are **about 20 distinct problems worth
fixing**, plus a tail of exception-subtype and design-choice items.

**Reproduction re-checked independently.** All 51 repro tests (from the `scratch/bug-sweep-Fxx` branches) were collected
onto `origin/main` at `0796b9a` and run together (`:kirc:test`, `:kirc-coroutines:test`, `:kirc-reactor:test`, filtered
to those classes). **All 51 fail on current main, each on an assertion that matches its claim.** F11 is refuted at
reproduction: on JDK 25, `Files.newOutputStream` returns an uninterruptible channel stream, so the claimed
`ClosedByInterruptException` never happens. F27 reproduces only on the socket path; its file-channel half does not. F14's test only asserts the error message, so the memory
blow-up it claims is plausible but not demonstrated.

**Coverage caveat.** The find loop hit its 4-round cap without one round coming back empty, so this is not provably
exhaustive.

### Fix for RC5

| # | Problem | Findings | Severity |
|---|---|---|---|
| 1 | Exceptions from a request body (opening the source, reading it, a `ProgressListener` throwing) are wrapped by the JDK `HttpClient` as `IOException`, then retried and reported as `NetworkException`. The `SourceFailures`/`SourceStreams.Recording` workarounds miss the open path and keep stale failures. F65: a throwing listener can end in a *successful* push. One fix in `JdkHttpTransport`: capture the first non-I/O body exception, don't retry, rethrow it. | F40, F30, F53, F65, F03 | major |
| 2 | Cancel does not stop work promptly: blocking DELETE after interrupt (minutes), `close()` blocked by a stalled body read, aborting drains and hashes the rest of a layer. | F08, F01, F13, F16 | major |
| 3 | Watchdog thread dies on one throwing check, silently disabling every idle and response timeout of the client. | F54 | major (was minor) |
| 4 | Credential helper that never reads stdin blocks the caller forever (stdin write is outside the timeout and interrupt handling). | F35 | major (was minor) |
| 5 | No digest verification when copying or exporting from an archive, OCI layout or daemon source, so a corrupt blob lands under its digest. | F09 | major |
| 6 | Platform-subset export and push always fail (the synthesized index is looked up in the source). | F47, F48 | major |
| 7 | Zero-length blob push fails with a raw `IllegalArgumentException`. | F44 | major |
| 8 | Docker load/save error handling: an export failure looks like a clean end of the upload, a caller timeout is reported as an interrupt (which the coroutines facade then swallows as a cancel), the daemon's early error response is lost. | F19, F20, F62 | major |
| 9 | Reactive archive `open()` + `next()`/`take(1)`/`blockFirst()` closes the archive it just handed out. | F25 | major (was minor) |
| 10 | A cancel at the wrong moment leaks the archive or daemon source and its temp spool file (reactor and coroutines). | F24, F26 | minor |
| 11 | Disposing the reactive pages `Flux` does not abort the running fetch. Progress lambdas keep firing after a coroutine cancel. | F29, F38 | minor |
| 12 | Late or racing stream leaks: a copy source opened after cancel is never closed, `BlobInputStream` closed cross-thread opens a new Range request. | F10, F56 | minor |
| 13 | Integrity checks skipped: gzip CRC and zstd checksum often unchecked, `verify()` skips the diff id for shared layers, downloads are not capped at the descriptor size. | F58, F33, F46 | minor |
| 14 | `SuspendingDockerDaemon.load(layerCompression=…)` gzips the whole tar instead of the layers. | F52 | minor |
| 15 | Legacy archive with a foreign layer (including ones kirc writes) cannot be opened. | F50 | minor |
| 16 | Upload-completing PUT and DELETE are retried after the registry may have committed, so success is reported as `NotFoundException`. | F04 | minor |
| 17 | Archive resource leaks: native gzip `Deflater` not ended on close, file stream leaked when the decompressor constructor fails, close during read gives a false `CorruptArchiveException`/NPE. | F17, F18, F63 | minor |
| 18 | `maxEntries` guard is ineffective for uncompressed archives (DoS hardening). | F14 | minor |
| 19 | `reload()` is undone by an in-flight lookup, so stale credentials are cached for a full TTL. | F23 | minor |
| 20 | `blobRange(length = 0)` sends an invalid Range header. | F05 | minor |

### Low value: one cleanup pass or a decision, not RC5 blockers

- **Wrong exception subtype only** (interrupt surfaces as `ClosedByInterruptException`, timeout as `InterruptedException`,
  I/O errors as `CorruptArchiveException`, raw `MalformedInputException`/`NumberFormatException`, lazy parse escaping
  `wrapInvalid`): F15, F22, F27, F28, F32, F37, F42. One pass over the exception mapping.
- **Design choices, decide and document:** F12 (copy from a compressed archive does one decompression pass per blob,
  performance only), F31 and F57 (`OciLayoutSink` static lock map growing and keyed by path spelling), F41 (`close()` with
  a caller-supplied transport doesn't abort calls), F60 (explicit parallelism above `maxParallelTransfers`), F61 (response
  timeout counting during a slow in-memory upload), F67 (temp-file writes end up 0600 instead of following the umask).
- **Refuted at reproduction:** F11 (false positive, see above).

**Reproducers.** Every finding except F11 has a failing test in this branch (class names are listed per finding
below; F05 adds a case to `RegistryClientTest`). They fail on purpose until the matching fix lands: fixing a group
means making its tests pass, not deleting or weakening them. Each test should be kept as a regression test.

The sections below are the full per-finding detail from the sweep (severities there are per finding, before grouping).

## Second pass (2026-12)

A second find round over the fixed branch (head `14bc75e`) produced 21 candidates. 17 were confirmed and fixed in this
PR (one, S08, is a test that did not exercise its fix); 4 were refuted. Locations refer to `14bc75e`.

| id | severity | file:line | issue | fix |
|---|---|---|---|---|
| S02 | minor | `client/RegistryClient.kt:348` | The descriptor-size bound for layer and copy downloads was ignored whenever the registry sent `Content-Length` (non-strict mode preferred the server's length) | `3db3eb5` |
| S03 | minor | `transport/HttpExecutor.kt:170` | `retryPostSend = false` (DELETE) also disabled retries on 429, so deletes on a rate-limited registry failed at once | `6fb1c48` |
| S04 | minor | `archive/TarContent.kt:183` | The uncompressed index took data offsets from `TarArchiveInputStream.bytesRead`, which counts expanded bytes after a sparse entry, so every later entry got a wrong offset (sparse entries are now refused) | `40923d1` |
| S06 | minor | `archive/TarContent.kt:95` | `open()` returned cached metadata by entry name, so with a tar name written twice an open of the later non-JSON entry returned the earlier JSON entry's bytes | `a6899fc` |
| S07 | minor | `docker/DockerConfigCredentialProvider.kt:85` | `configs()` could still cache stale configs across `reload()` when the cache was empty (check-then-CAS race against `null`) | `070e35a` |
| S08 | test | `reactor/ReactiveImageArchiveDroppedTest.kt` | The G9/F26 regression test never reached its window and passed with the fix reverted; it was racy when emission won | `68637b2`, retargeted at S18 in `f39d23f` |
| S10 | major | `transport/HttpExecutor.kt:332` | Closing the client aborted a running call by interrupting the caller's thread: the call threw `InterruptedException`, which the coroutine facade turns into a silent cancellation, and a racing close could leave a stray interrupt on a thread that had left kirc | `01ac3ad` |
| S11 | major | `transport/HttpExecutor.kt:332` | The F41 fix was incomplete: `close()` did not abort response body reads or retry pauses and stopped the watchdog, so with a caller-supplied transport a blob download on a stalled connection hung forever | `34cfc30` |
| S12 | minor | `client/RegistryClient.kt:349` | A negative blob size (descriptor size `-1` without `Content-Length`) leaked the opened blob GET and threw a raw `IllegalArgumentException` | `c7f2e8d` |
| S13 | minor | `client/BlobSource.kt:48` | Interrupting a chunked `pushBlob(BlobSource.of(path))` during the digest pre-pass threw `ClosedByInterruptException` instead of `InterruptedException` | `68954b0` |
| S15 | minor | `archive/ImageArchive.kt:245` | `verify()` and the diff-id check before a push reported a concurrent archive close as `CorruptArchiveException` ("layer cannot be decompressed") instead of the F63 `IllegalStateException` | `ab50323` |
| S16 | minor | `docker/DockerDaemon.kt:160` | `streamLoad`: an interrupt while waiting for export data became a `NetworkException` and the interrupt flag was lost | `34bcba1` |
| S17 | minor | `docker/DockerEngineClient.kt:336` | A negative chunk size from the daemon escaped as a raw `IndexOutOfBoundsException` | `219a52a` |
| S18 | minor | `reactor/ReactiveImageArchive.kt:126` | `ReactiveImageArchive.open`: a cancel landing between the callable's cancelled check and `map` leaked the opened archive (TOCTOU in the F26 fix) | `5c71eb2` |
| S19 | minor | `docker/DockerDaemon.kt:167` | `streamLoad` threw the exporter's follow-on error ("Pipe closed") instead of the real cause (caller interrupt or the daemon's early error) | `4a59ad0` |
| S20 | major | `docker/DockerDaemon.kt:135` | `streamLoad` could still send a clean end of upload when the export failed: `use` closed the pipe before `exportError` was set | `d58d6d7` |
| S21 | minor | `transport/HttpExecutor.kt:165` | An `IOException` from the request-body source (open or read) was retried and reported as `NetworkException` instead of the documented `IOException` | `dfb9bdd` |

Combining the fixes needed merges in `HttpExecutor` (S10's per-call exchange threads with S11's body/pause aborts and
S21's source recording), `RegistryClient.verifyingBlob` (S02 with S12) and `DockerDaemon.streamLoad` (S16, S19, S20).

**Refuted:**

- S01 (`transport/JdkHttpTransport.kt:247`, `InterruptibleBody` defers `input.close()` until the in-flight read
  returns): the behaviour is as described, but verification judged it the F01 design (close never waits for a stalled
  read), not a defect.
- S05 (`archive/ImageArchive.kt:169`, `verify()` deduplicates by whole descriptor): accurate mechanism, not a defect;
  deduplication is by layer and diff id, as F33 requires.
- S09 (`NonIdempotentRetryTest`, PUT case accepts any failure): accurate but not a defect; the test only rules out the
  retry it guards against.
- S14 (`image/ImageOperations.kt:370`, copy clamps parallelism by the source client only): accurate, but verification
  judged it not a defect.

## Third pass (2026-12)

A third find round over the branch after the parallel export prefetch (#225, head `6c4be17`) produced 23 candidates,
14 after deduplication. 8 were confirmed and fixed in this PR (two of them, T05 and T06, in tests only); 6 were refuted.
Locations refer to `6c4be17`.

| id | severity | file:line | issue | fix |
|---|---|---|---|---|
| T02 | minor | `archive/BlobPrefetcher.kt:122` | After a prefetch failure the writer could still stream a whole direct blob (possibly larger than 512 MiB) before noticing: check-then-act gap before `writerDownloading` was set | `886c026` |
| T03 | minor | `archive/BlobPrefetcher.kt:101` | `BlobPrefetcher` cleared a pending or arriving caller interrupt on its failure and success exits (`joinUninterruptibly` swallowed it, `streamDirect` cleared it) | `1e8a05d` |
| T05 | test | `coroutines/SuspendingRegistryClientTest.kt:424` | The parallel-export cancel/dispose facade tests passed with no cancellation at all: the 64 KiB dribble finished by itself in about 3.2 s | `13ed117` |
| T06 | test | `archive/ExportPrefetchTest.kt:423` | The `Files.walk` spool-size probe raced with the writer deleting appended spool files (flaky `NoSuchFileException`) | `9b1484d` |
| T10 | minor | `transport/HttpExecutor.kt:454` | A valid registry name whose host `java.net.URI` cannot parse made endpoint resolution throw a raw `NullPointerException` | `55580b4` |
| T11 | minor | `client/BlobInputStream.kt:59` | Resuming a blob from a registry that ignores `Range` skipped the already-read prefix in one `skip()` call, which the idle timeout aborted while data was still arriving | `f07eb8e` |
| T13 | minor | `image/ImageOperations.kt:312` | Registry export with an explicit parallelism was not capped by `maxParallelTransfers` (F60's clamp was missing on the new export path) | `acf12f5` |
| T14 | minor | `docker/DockerConfigCredentialProvider.kt:72` | A very large `cacheTtl` (such as `ChronoUnit.FOREVER.duration`) made every credential lookup throw a raw `ArithmeticException` / `DateTimeException` | `712c0c6` |

Combining T02 with T03 changed one T03 regression test: the writer now rethrows a prefetch failure recorded before it
starts downloading, so the test expects that `IOException` and still checks the caller's interrupt stays set
(`a795c1d`).

**Refuted:**

- T01 (`archive/BlobPrefetcher.kt:203`, an unwritable or full `java.io.tmpdir` fails the export instead of falling back
  to direct streaming): the code path is real, but verification judged failing loudly the intended behaviour, not a
  defect.
- T04 (`archive/BlobPrefetcher.kt:289`, spool directory left in `java.io.tmpdir` when the JVM exits mid-export):
  cleanup sits in the `finally` blocks; a JVM exit that skips them is not a `BlobPrefetcher` defect.
- T07 (`ExportPrefetchTest.kt:99`, "downloads overlap up to parallelism" never checks the upper bound): a test coverage
  gap; the product enforces `maxPrefetch = parallelism - 1` plus the one direct blob.
- T08 (`ExportPrefetchTest.kt:405`, "progress events never after return" cannot fail): weak in principle, but the
  scenario cannot happen, since `progress.finished` runs under the lock before the spool is published.
- T09 (`docker/DockerDaemon.kt:190`, `streamLoad` `use` closes the pipe before `early` is captured): the mechanism is
  real in principle, but the race cannot be won in practice.
- T12 (`image/ImageOperations.kt:513`, registry-less export ignores `ExportOption.parallelism`): accurate (that path
  builds `ArchiveWriter` with parallelism 1), but verification judged it not a correctness defect.

## Fourth pass (2026-12): CLI and kirc dive

A fourth find round over the CLI (`samples/native-cli`), with a focus on the new `kirc dive` (#230) and the transport
auto-detection (#231), on main at `e892183` produced 58 candidates, 38 after deduplication. 33 were confirmed and fixed
on `fix/sweep4-cli-dive`; 5 were refuted; none were confirmed and left unfixed. Locations refer to `e892183`; `cli/` is
`samples/native-cli/src/main/kotlin/de/cmdjulian/kirc/samples/cli/`, `auth/` is `kirc/src/main/kotlin/de/cmdjulian/kirc/auth/`.

| id | severity | file:line | issue | fix |
|---|---|---|---|---|
| U01 | major | `cli/DiveCommand.kt:99` | Registry dive downloaded every platform of a multi-arch index, then analysed one, which could differ from the resolved one | `9cc892c` |
| U02 | major | `cli/DiveCommand.kt:89` | `kirc dive` on a registry image leaked the full temp download in `/tmp` when interrupted (Ctrl+C, SIGTERM) | `6430118` |
| U13 | major | `cli/DiveTui.kt:1040` | Untrusted file names, link targets, history commands and config os/arch reached the terminal unescaped (ANSI/OSC injection in the TUI and in `--ci` output) | `ab253a2` |
| U17 | major | `cli/Transport.kt:103` | Unprefixed image references were hijacked by same-named local files or directories; as a destination, an existing directory or file was overwritten | `82c712b` |
| U24 | major | `cli/CopyCommand.kt:408` | Archive export to stdout (`oci-archive:-`, `docker-archive:-`) ignored write errors: a truncated archive was reported as success with exit 0 | `5d25bca` |
| U27 | major | `cli/MutateCommand.kt:147` | `kirc mutate` on a multi-platform tag replaced the index with a single-platform manifest, dropping all other platforms | `79278f8` |
| U29 | major | `cli/LogoutCommand.kt:28` | `kirc logout --all` reported success but left every credential stored in `credsStore` / `credHelpers` | `5b0f880` |
| U34 | major | `cli/DiveCommand.kt:136` | `kirc dive docker-daemon:...` never closed the `DaemonImageSource`, leaving a spooled tar of the whole image in `/tmp` on every run | `ead6199` |
| U03 | minor | `cli/DiveAnalyzer.kt:559` | A file or symlink replacing a directory kept the old directory's contents | `3105ef6` |
| U04 | minor | `cli/DiveAnalyzer.kt:596` | Per-layer cumulative snapshot trees made memory grow with layers x files; a manifest repeating one empty layer caused an OOM | `b8efbf8` |
| U05 | minor | `cli/DiveAnalyzer.kt:510` | Whiteout and opaque-dir handling scanned all current files for every whiteout: O(whiteouts x files) hang | `ce66997` |
| U06 | minor | `cli/DiveAnalyzer.kt:546` | Unchanged directories re-listed in a later layer were counted as MODIFIED | `89721fe` |
| U07 | minor | `cli/DiveAnalyzer.kt:266` | `oci:` dive silently picked the first image of a multi-image layout | `806f258` |
| U08 | minor | `cli/DiveAnalyzer.kt:418` | An explicit `--platform` the local layout or archive did not contain silently analysed a different platform | `57db1f2` |
| U09 | minor | `cli/DiveAnalyzer.kt:284` | Local OCI and dir layouts were analysed without digest or size verification, so truncated layers gave complete-looking results | `d55fefd` |
| U10 | minor | `cli/DiveAnalyzer.kt:227` | Backslashes in tar names were turned into path separators | `6e46e24` |
| U11 | minor | `cli/DiveAnalyzer.kt:197` | Unbounded per-entry retention let a small crafted layer exhaust memory | `5df496a` |
| U12 | minor | `cli/DiveTui.kt:674` | TUI crashed on wide terminals with 17 or fewer rows: `coerceIn(5, bodyHeight - 12)` got an empty range | `30db824` |
| U15 | minor | `cli/DiveTui.kt:514` | Interactive mode did not check that stdout is a terminal: redirected output got escape codes while the tty sat in raw mode | `3d80a45` |
| U16 | minor | `cli/DiveTui.kt:467` | The key decoder treated each byte as a char: non-ASCII input became mojibake and raw control bytes went into the filter and were echoed | `9b7e42c` |
| U18 | minor | `cli/SyncCommand.kt:59` | `kirc sync` reused one `ProgressRenderer` for every tag: the previous tag's summary was overwritten and shared layers showed stale status | `7470bf7` |
| U19 | minor | `cli/Transport.kt:72` | An unprefixed `.tar.bz2` destination was written as an uncompressed tar with a `.bz2` name | `b8fb7c5` |
| U20 | minor | `cli/Transport.kt:109` | Local path auto-detection failed for Windows paths (a release target): `C:\out\a.tar` was parsed as a registry reference | `8ca546a` |
| U21 | minor | `cli/ProgressRenderer.kt:107` | `formatBytes` rounded just-below-unit values to `1024.0 KiB` / `1024.0 MiB` | `35bf696` |
| U25 | minor | `cli/Main.kt:25` | Ctrl+C or SIGTERM during copy/inspect left multi-GB temp files behind: the CLI had no cancel-on-signal path, so library `finally` blocks never ran | `6656eb2` |
| U26 | minor | `cli/UpdateCommand.kt:236` | `kirc update` always failed for the new `kirc-jvm` executable (and would have replaced it with a bare JAR) | `35ce637` |
| U28 | minor | `cli/ProgressRenderer.kt:84` | Console progress broke once a copy had more blobs than terminal rows: each redraw scrolled and duplicated the whole block | `baf8221` |
| U30 | minor | `cli/CliTables.kt:239` | `kirc inspect --plain` wrote untrusted image metadata to the terminal unsanitized (escape-sequence injection) | `b5ed1d7` |
| U31 | minor | `cli/MutateCommand.kt:124` | `kirc mutate --append` loaded the whole layer, and its gzip copy, into heap arrays: large layers failed with `OutOfMemoryError` | `a4bb912` |
| U32 | minor | `auth/Authorizer.kt:273` | A bearer token with a character no HTTP header allows escaped as a raw `IllegalArgumentException` (whose message held the token), and the bad token stayed cached | `4c4642b` |
| U36 | minor | `cli/DiveAnalyzer.kt:264` | Dive's `IllegalStateException` errors (unknown tag, empty index, no platform, missing config) ended as an uncaught stack trace | `f9be894` |
| U37 | minor | `cli/DiveAnalyzer.kt:579` | Very deep tar paths caused quadratic path-string memory in `ensureParentDirs` and a `StackOverflowError` in the recursive tree walks | `7acf213` |
| U38 | minor | `cli/DiveTui.kt:1023` | The UID:GID column was truncated with `take()`, which silently showed wrong ids | `71e210f` |

Each fix was developed alone against `e892183`; combining them needed these adjustments:

- U03, U05 and U06 changed the per-layer loop that U04 moved into `applyLayer`; they were ported there (U05's sorted
  `TreeMap` now also backs `LayerSnapshots`).
- U08 throws `PlatformNotFoundException` for an explicit `--platform` without match, so U01's regression test now expects
  that instead of `IllegalStateException`.
- U13 (dive) and U30 (inspect) each added an `internal sanitizeForTerminal` in the same package, which did not compile;
  `3e810b1` keeps one function with `keepTabs`, `keepNewlines` and `whitespaceAsSpace` (inspect keeps tabs as before).
- U04 added a fixed 5,000,000 entry cap that threw `IllegalStateException`, U11 the configurable `--max-entries`, and U36
  turned dive's `IllegalStateException`s into kirc messages. `7fddb54` makes both entry checks follow `--max-entries`,
  throw `DiveLimitExceededException` and print it as a one-line kirc error.
- U36 vs U07: the OCI-layout root selection keeps U07's `IllegalArgumentException` (printed as `kirc: ...`, exit 2) with
  its list of available images, plus an explicit "Empty index.json" message; a missing index entry is a `CliExecutionError`.
- U37 vs U11: a path longer than `--max-path-length` fails the analysis (U11, configurable) instead of being skipped;
  U37's depth cap (more than 256 components skipped with a warning) and its iterative tree walks are kept.
- U20 was merged into U17's stricter unprefixed-path detection (Windows drive and `.\` / `..\` paths count as explicit
  path syntax); U18 and U28 share one `onBlobEvent` entry point and `finish()` clears U28's live-area map.

**Refuted:**

- U14 (`cli/DiveTui.kt:551`, the TUI forks an `stty size` process every 100 ms while idle): the mechanism is real (about
  10 `stty` processes per second while idle), but it is not a correctness defect and the claimed harms were not shown.
- U22 (`samples/native-cli/smoke-test.sh:137`, dive tests and smoke test would pass with dive broken): a test-coverage
  complaint that names no defect in the shipped code; part of the claim about which paths the smoke test runs was wrong.
- U23 (`.github/workflows/release.yml:77`, JVM artifacts built without `-Pversion` may embed a version other than the
  release tag): with two tags on one commit `git describe --tags --match 'v*'` returns the release tag, so the mismatch
  does not happen in a realistic case.
- U33 (`kirc/.../archive/BlobPrefetcher.kt:159`, a caller interrupt while a spooled blob is appended surfaces as
  `ClosedByInterruptException`): `Files.newInputStream` on the default file system is not closed by an interrupt
  (checked on JDK 21 and 25), so the reported exception does not occur.
- U35 (`cli/DiveAnalyzer.kt:355`, `DiveImageSink` swallows digest or size mismatches): the mismatch is raised when
  `readTarEntries` closes the stream chain, before `drainQuietly` runs, so corrupted layers do fail.

## 1. Scope and method

**Scope.** `kirc` (core), `kirc-coroutines`, `kirc-reactor`; the threading parts of `kirc-kotlin`; the parts of `kirc-testing` that could make tests lie. The focus was interrupt handling, cancellation, thread and resource lifecycle, plus exception mapping, retry correctness, digest verification and memory bounds where they touch those paths.

**Method.**

1. Eight area finders searched the modules in parallel, for 4 find rounds (the round cap; no round came back empty, so the tail may not be exhausted).
2. Findings were deduplicated across areas.
3. Each finding went to 3 adversarial skeptics with different lenses. A finding was killed when the majority (2 of 3) refuted it.
4. A completeness critic looked for gaps; targeted follow-up finders covered them.
5. Each surviving finding was reproduced in an isolated git worktree with a new test, committed alone on a `scratch/bug-sweep-<id>` branch. No production code was changed and nothing was fixed.

**Known or out-of-scope items, not re-reported:**

- `PendingExchange.finish()` clearing the interrupt flag (interrupt-clearing race in the response-timeout watchdog).
- `ImageArchive.image()` throwing `IllegalArgumentException`.
- Proxy support.

Line numbers refer to `5a9c309`. Where a skeptic corrected a cited location, the corrected line is used and noted.

## 2. Summary

| id | severity | module | file:line | title | repro status |
|---|---|---|---|---|---|
| [F01](#f01) | major | kirc | `transport/JdkHttpTransport.kt:200` | Cancelling or timing out an exchange hangs while a request-body read is stalled: InterruptibleBody.close() waits for the read's lock | fixed (`d255063`) |
| [F08](#f08) | major | kirc | `client/BlobPusher.kt:59` | Interrupted upload worker sends a blocking DELETE because the interrupt flag is already cleared, so cancelling a push or copy can hang for minutes and `abandoned` is never filled | fixed (`d255063`) |
| [F09](#f09) | major | kirc | `image/ImageOperations.kt:448` | Registry-less copy and export from an ImageSource never verify blob digests, so corrupt blobs land in the OCI layout or archive under their digest name | fixed (`f8a4e16`) |
| [F13](#f13) | major | kirc | `archive/ArchiveImageSource.kt:57` | Aborting an on-the-fly compressed layer upload drains and hashes the whole rest of the layer, delaying cancellation and failure by O(layer size) | fixed (`d255063`) |
| [F14](#f14) | major | kirc | `archive/TarContent.kt:166` | maxEntries guard is ineffective for uncompressed archives: TarFile parses every header into memory before the limit is checked | fixed (`3c0f903`) |
| [F19](#f19) | major | kirc | `docker/DockerDaemon.kt:110` | streamLoad turns an export failure into a clean end of the upload; the export error ends up only as a suppressed exception | fixed (`bad18bf`) |
| [F20](#f20) | major | kirc | `docker/DockerEngineClient.kt:85` | A SocketTimeoutException or okio timeout from a caller-supplied load stream is reported as InterruptedException, which the coroutine facade turns into a silent cancellation | fixed (`bad18bf`) |
| [F40](#f40) | major | kirc | `transport/JdkHttpTransport.kt:160` | Exceptions thrown while opening a request body (copy source 404/429, corrupt archive, interrupt) reach the caller as a retried NetworkException | fixed (`b2ba575`) |
| [F44](#f44) | major | kirc | `transport/JdkHttpTransport.kt:161` | Pushing or copying a zero-length blob fails with a raw IllegalArgumentException ("non-positive contentLength: 0") | fixed (`edef9b0`) |
| [F47](#f47) | major | kirc | `archive/ArchiveWriter.kt:142` | Exporting a platform subset (PlatformFilter.matching) always fails: ArchiveWriter looks up the synthesized index by digest in a source that does not have it | fixed (`2d9feeb`) |
| [F48](#f48) | major | kirc | `archive/ImageArchive.kt:194` | Pushing a platform subset of a multi-platform archive (or Docker daemon image) fails with CorruptArchiveException: the archive looks up the synthesized index | fixed (`2d9feeb`) |
| [F03](#f03) | minor | kirc | `client/BlobPusher.kt:46` | Size mismatch of a pushed source is reported as NetworkException (after 3 retries for small blobs) on the monolithic and chunked paths instead of DigestMismatchException | fixed (`b2ba575`) |
| [F04](#f04) | minor | kirc | `client/RegistryClient.kt:577` | completeUpload's PUT (and deletes) are retried after the registry may already have committed, so a successful upload is reported as NotFoundException | fixed (`3c45652`) |
| [F05](#f05) | minor | kirc | `client/RegistryClient.kt:430` | blobRange(..., length = 0) sends an invalid `Range: bytes=N-(N-1)` header and fails instead of returning an empty stream | fixed (`daa6758`) |
| [F10](#f10) | minor | kirc | `image/SourceStreams.kt:33` | Copy: a source stream opened by the destination HttpClient's executor after the worker was cancelled is never closed (connection and slot leak, work outlives the call) | fixed (`b7c60b6`) |
| [F11](#f11) | minor | kirc | `image/OciLayout.kt:37` | Interrupting a blocking export to a Path throws ClosedByInterruptException (IOException) instead of InterruptedException | NOT reproduced (likely false positive) |
| [F12](#f12) | minor | kirc | `image/ImageOperations.kt:436` | Registry-less copy from a compressed image archive reads blobs in parallel and out of archive order, starting a full decompression pass per blob | fixed (`e96146a`) |
| [F15](#f15) | minor | kirc | `archive/TarContent.kt:256` | Corrupt zstd data escapes as io.airlift MalformedInputException (RuntimeException) instead of CorruptArchiveException | fixed (`a9e8e7e`) |
| [F16](#f16) | minor | kirc | `archive/ImageArchive.kt:145` | ImageArchive.blob drains and hashes the rest of the blob when the reader fails or is cancelled | fixed (`d255063`) |
| [F17](#f17) | minor | kirc | `archive/CompressingInputStream.kt:39` | CompressingInputStream.close() never ends the compressor, so gzip's native Deflater is held until GC on every aborted or retried conversion | fixed (`7c119b9`) |
| [F18](#f18) | minor | kirc | `archive/TarContent.kt:263` | Pass leaks its file stream when the decompressor constructor fails (e.g. a truncated gzip header) | fixed (`7c119b9`) |
| [F22](#f22) | minor | kirc | `docker/DockerDaemon.kt:82` | Response body reads in DockerDaemon skip IOException mapping: an interrupt surfaces as a plain IOException and a daemon that drops mid-stream as CorruptArchiveException | fixed (`a9e8e7e`) |
| [F23](#f23) | minor | kirc | `docker/DockerConfigCredentialProvider.kt:63` | DockerConfigCredentialProvider.reload() is undone by a lookup already in progress, caching stale credentials for a full TTL | fixed (`61bd43e`) |
| [F24](#f24) | minor | kirc-coroutines | `coroutines/SuspendingDockerDaemon.kt:26` | SuspendingDockerDaemon.source() leaks the DaemonImageSource and its full-image spool file when the coroutine is cancelled after the blocking call produced it | fixed (`501c9a1`) |
| [F25](#f25) | minor | kirc-reactor | `reactor/ReactiveImageArchive.kt:117` | ReactiveImageArchive.open() closes the archive's own scheduler if downstream cancels after receiving the value (next(), take(1), blockFirst()) | fixed (`ed5b822`) |
| [F26](#f26) | minor | kirc-reactor | `reactor/ReactiveImageArchive.kt:120` | An archive opened just as the subscription is cancelled can be dropped rather than discarded, leaking the archive and its spool file | partly fixed (`ed5b822`): cancel before emission closes the archive; a drop after emission is a documented Reactor limitation, see below |
| [F27](#f27) | minor | kirc | `docker/DockerDaemon.kt:82` | Interrupts hitting NIO channels surface as ClosedByInterruptException instead of InterruptedException (confirmed only for the Docker socket read) | fixed (`a9e8e7e`) |
| [F28](#f28) | minor | kirc | `archive/ImageArchive.kt:581` | ImageArchive.open(InputStream) reports every I/O failure of the input or the spool file as CorruptArchiveException | fixed (`a9e8e7e`) |
| [F29](#f29) | minor | kirc-reactor | `reactor/ReactiveRegistryClient.kt:214` | ReactiveRegistryClient.pages can lose the handle of a running fetch, so disposing the Flux does not interrupt that request | fixed (`b01ee0a`) |
| [F30](#f30) | minor | kirc | `image/Pusher.kt:106` | Copy reports a source-registry error raised while opening the source blob (404, 401/403, 429) as a destination NetworkException, after retrying the PUT | fixed (`b2ba575`) |
| [F31](#f31) | minor | kirc | `image/OciLayout.kt:69` | OciLayoutSink keeps a lock for every layout directory ever used in a static map that is never cleaned | fixed (`e96146a`) |
| [F32](#f32) | minor | kirc | `archive/ImageArchive.kt:515` | Reader.wrapInvalid does nothing because manifests and configs are parsed lazily, so a malformed manifest or config throws InvalidManifestException instead of CorruptArchiveException | fixed (`a9e8e7e`) |
| [F33](#f33) | minor | kirc | `archive/ImageArchive.kt:158` | ImageArchive.verify() deduplicates layers by blob digest, so a second config listing a wrong diff id for a shared layer is never checked | fixed (`d3720a0`) |
| [F35](#f35) | minor | kirc | `docker/CredentialHelper.kt:194` | Writing the helper's stdin is outside the timeout and interrupt guarantees, so a helper that does not read stdin can block the caller forever | fixed (`582bee9`) |
| [F37](#f37) | minor | kirc | `docker/DockerEngineClient.kt:221` | Malformed daemon responses escape DockerEngineClient as IllegalArgumentException/NumberFormatException instead of NetworkException | fixed (`a9e8e7e`) |
| [F38](#f38) | minor | kirc-coroutines | `coroutines/ProgressBridge.kt:93` | ProgressBridge.deliver keeps calling the progress lambda after the caller was cancelled or the transfer failed, delaying the failure until the queue is drained | fixed (`b01ee0a`) |
| [F41](#f41) | minor | kirc | `client/RegistryClient.kt:731` | RegistryClient.close() with a caller-supplied transport neither aborts running calls nor rejects later ones, and silently disables idle/response timeouts for them | fixed (`e96146a`) |
| [F42](#f42) | minor | kirc | `archive/ImageArchive.kt:579` | ImageArchive.open(InputStream) treats a plain InterruptedIOException timeout as an interrupt: it sets the interrupt flag and throws InterruptedException | fixed (`a9e8e7e`) |
| [F46](#f46) | minor | kirc | `client/RegistryClient.kt:338` | Blob downloads are not bounded by the known descriptor size, so a wrong or endless body is downloaded (and drained on close) in full before it fails, or never ends | fixed (`d3720a0`) |
| [F50](#f50) | minor | kirc | `archive/ImageArchive.kt:374` | ImageArchive cannot open a LEGACY archive whose manifest.json lists a foreign layer that is not in the tar, including kirc's own LEGACY exports | fixed (`2511e66`) |
| [F52](#f52) | minor | kirc-coroutines | `coroutines/SuspendingDockerDaemon.kt:44` | SuspendingDockerDaemon.load(layerCompression = ...) compresses the whole docker-load tar stream instead of its layers | fixed (`b193ac8`) |
| [F53](#f53) | minor | kirc | `image/Pusher.kt:121` | Copy blames the destination failure on a stale source read error from an earlier, already-retried attempt | fixed (`b2ba575`) |
| [F54](#f54) | minor | kirc | `transport/Watchdog.kt:47` | A RuntimeException from a watched item's check kills the Watchdog thread for good, silently disabling every idle and response timeout of the client | fixed (`81a72db`) |
| [F56](#f56) | minor | kirc | `client/BlobInputStream.kt:92` | Closing a blob stream from another thread to abort a blocked read makes BlobInputStream open a new Range request that is never closed | fixed (`b7c60b6`) |
| [F57](#f57) | minor | kirc | `image/OciLayout.kt:69` | OciLayoutSink keys its index.json lock by the path's spelling, so concurrent pulls into the same layout through a symlinked or differently cased path lose index.json entries | fixed (`e96146a`) |
| [F58](#f58) | minor | kirc | `archive/TarContent.kt:223` | The end-of-stream check of a compressed archive's first pass reads nothing, so the gzip CRC/trailer (and zstd checksum) is often never checked when opening from a Path | fixed (`d3720a0`) |
| [F60](#f60) | minor | kirc | `image/ImageOperations.kt:242` | maxParallelTransfers is documented as a cap but an explicit TransferOption.parallelism (or concurrent operations) exceeds it | fixed (`e96146a`) |
| [F61](#f61) | minor | kirc | `transport/HttpExecutor.kt:203` | Response timeout ignores the upload progress of RequestBody.Bytes, so a large in-memory chunk on a slow link fails with RequestTimeoutException while still being sent | fixed (`e96146a`) |
| [F62](#f62) | minor | kirc | `docker/DockerEngineClient.kt:88` | Docker daemon's early error answer to POST /images/load is lost: kirc keeps writing, gets 'Broken pipe' and throws NetworkException | fixed (`bad18bf`) |
| [F63](#f63) | minor | kirc | `archive/TarContent.kt:142` | Closing a gzip/zstd ImageArchive while a blob/verify/push read is running makes that read fail with a raw NullPointerException or a false CorruptArchiveException | fixed (`7c119b9`) |
| [F65](#f65) | minor | kirc | `image/BlobProgress.kt:27` | A ProgressListener exception during an upload is turned into a retryable IOException; the retry can succeed, so the push reports success and the listener's exception is lost | fixed (`b2ba575`) |
| [F67](#f67) | minor | kirc | `image/OciLayout.kt:35` | Every file kirc writes through a temp file ends up 0600 owner-only, and a replaced target loses its existing permissions | fixed (`e96146a`) |

## 3. Counts

| severity | count |
|---|---|
| critical | 0 |
| major | 11 |
| minor | 41 |
| refuted | 15 |

52 findings survived the skeptics. 51 of them have a failing test on a scratch branch. F11 was upheld by the skeptics but could not be reproduced and is probably a false positive (see its section). F27 reproduced only for the Docker socket path; its file-channel claims did not reproduce.

## 4. Confirmed findings

### Critical

None.

### Major

<a id="f01"></a>
#### F01: Cancelling or timing out an exchange hangs while a request-body read is stalled: InterruptibleBody.close() waits for the read's lock

- **Severity:** major
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/transport/JdkHttpTransport.kt:200`

**Defect.** `InterruptibleBody.guarded()` holds `lock` for the whole delegated `input.read(...)`. `close()` takes the same lock with `lock.withLock`, and `ReentrantLock.lock()` ignores interrupts. `execute()` always closes the bodies in its `finally` (line 84), also after `send()` threw `InterruptedException`. The JDK HttpClient reads an `ofInputStream` body on its own executor threads, and cancelling the send does not interrupt that reader. So a caller whose body source is stuck in `read()` blocks in `close()` until the read returns. The responseTimeout watchdog ends in the same `close()`, so it cannot fire for a stalled body source either. This breaks the `HttpTransport` contract that interrupting the caller aborts the exchange.

**Failure scenario.** `client.pushBlob(repo, BlobSource.of { socket.getInputStream() })` where the source stalls mid-stream. A coroutine cancel, Reactor dispose, `Future.cancel(true)` or the 5 min watchdog interrupts the caller; `send()` throws, `close()` blocks forever. In a registry-to-registry copy the hang lasts until the source idleTimeout (60 s).

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F01` (commit `5458bbb`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/transport/JdkHttpTransportStalledBodyTest.kt`.

```kotlin
package de.cmdjulian.kirc.transport

import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class JdkHttpTransportStalledBodyTest {
    @Test
    fun `interrupt while the request body source is stalled in read returns promptly`() {
        val server = TestServer.http()
        val transport = JdkHttpTransport.create()
        val serverRelease = CountDownLatch(1)
        server.handler = { exchange ->
            serverRelease.await(30, TimeUnit.SECONDS)
            exchange.respond(200, "late")
        }
        val reading = CountDownLatch(1)
        val unstall = CountDownLatch(1)
        // A source that stalls mid-stream, like a socket or pipe with no data: read() blocks on the HttpClient's
        // executor thread, which nobody interrupts.
        val stalled = RequestBody.stream(1024L, {
            object : InputStream() {
                override fun read(): Int = read(ByteArray(1), 0, 1)

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    reading.countDown()
                    unstall.await(30, TimeUnit.SECONDS)
                    return -1
                }
            }
        })
        val failure = AtomicReference<Throwable>()
        val caller = Thread.ofVirtual().start {
            try {
                transport.execute(HttpRequest("PUT", server.uri("/upload"), body = stalled)).close()
            } catch (e: Throwable) {
                failure.set(e)
            }
        }
        try {
            withClue("the body read started") { reading.await(20, TimeUnit.SECONDS).shouldBeTrue() }

            caller.interrupt()

            val returned = caller.join(Duration.ofSeconds(2))
            withClue({ "execute returned after the interrupt; caller still at:\n" + caller.stackTrace.joinToString("\n") }) {
                returned.shouldBeTrue()
            }
            failure.get().shouldBeInstanceOf<InterruptedException>()
        } finally {
            unstall.countDown()
            serverRelease.countDown()
            caller.join(Duration.ofSeconds(10))
            transport.close()
            server.close()
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.transport.JdkHttpTransportStalledBodyTest'
AssertionFailedError: execute returned after the interrupt; caller still at:
java.util.concurrent.locks.ReentrantLock.lock(ReentrantLock.java:323)
de.cmdjulian.kirc.transport.JdkHttpTransport$InterruptibleBody.close(JdkHttpTransport.kt:200)
de.cmdjulian.kirc.transport.JdkHttpTransport.execute(JdkHttpTransport.kt:84)
```

**Suggested fix.** Do not hold the lock across the delegate read. Track an in-progress read plus a `closed` flag: `close()` sets the flag and closes `input` at once if no read is running, otherwise the reader closes it when `read()` returns. Alternatively close `input` without the lock (which also unblocks socket and pipe reads) and map the resulting IOException to "request body closed".

**Verification verdict.** 3/3 upheld (major). All three traced the lock held across `read()`, the uninterruptible `withLock` in `close()` and the JDK reading the body off the caller thread; no test covers a stalled request-body source.

<a id="f08"></a>
#### F08: Interrupted upload worker sends a blocking DELETE because the interrupt flag is already cleared, so cancelling a push or copy can hang for minutes and `abandoned` is never filled

- **Severity:** major
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/client/BlobPusher.kt:59`

**Defect.** `BlobPusher.release` decides between handing the session to `abandoned` and sending `DELETE` with `Thread.currentThread().isInterrupted`. Every interrupt path clears the flag before the `InterruptedException` reaches `push()`'s `finally`: `HttpClientImpl.send` (`cf.get()`), `JdkHttpTransport.execute` (`Thread.interrupted()`), `ResponseBody.io` and `Thread.sleep` in the retry loop; `HttpExecutor.send` rethrows without restoring it. So `release` always sees `false` and calls `cancelUpload` synchronously, a full exchange with retries and the 5 min responseTimeout. `Transfers.cancel()` interrupts each worker only once and `Transfers.joinUninterruptibly` waits for all of them. The `abandoned` design in `Pusher.push` is dead code.

**Failure scenario.** Push or copy with parallelism 5 to a registry that accepts TCP but stopped answering. The caller (or a coroutine/Reactor cancel) interrupts the push. Each worker sends `DELETE <location>`, which hangs until responseTimeout, and the cancelled caller returns only after about 5 minutes.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F08` (commit `dab6368`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/image/InterruptedUploadReleaseTest.kt`.

```kotlin
package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * An interrupted upload worker must not send a blocking `DELETE` for its session: the interrupt flag is cleared by
 * the `InterruptedException` that reaches `BlobPusher.release`, so it cancels the session synchronously instead of
 * handing it to `abandoned`, and the interrupted push waits for every `DELETE` to time out.
 */
@Timeout(value = 90, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class InterruptedUploadReleaseTest {
    private val registry = FakeRegistry()
    private val releaseDeletes = CountDownLatch(1)

    @AfterEach
    fun close() {
        releaseDeletes.countDown()
        registry.close()
    }

    @Test
    fun `interrupting a push does not wait for DELETEs to a registry that stopped answering`(@TempDir dir: Path) {
        val layers = (1..3).map { Random.nextBytes(8 * 1024 * 1024).let { r -> TestLayer(r, Digest.of(r), MediaTypes.OCI_LAYER_TAR) } }
        val layout = ImageBuilder.image(Platform("linux", "amd64"), layers = layers).writeLayout(dir)
        val digests = layers.map { Digest.of(it.bytes) }
        val deletes = CopyOnWriteArrayList<String>()
        registry.upload = { id, exchange ->
            when (exchange.requestMethod) {
                "PATCH" -> {
                    // a registry that stopped answering: read slowly, never respond
                    try {
                        val buffer = ByteArray(16 * 1024)
                        while (exchange.requestBody.read(buffer) >= 0) Thread.sleep(5)
                    } catch (_: IOException) {
                        // the client aborted the upload
                    } finally {
                        exchange.close()
                    }
                    true
                }

                "DELETE" -> {
                    deletes += id
                    releaseDeletes.await(60, TimeUnit.SECONDS)
                    exchange.close()
                    true
                }

                else -> false
            }
        }
        val events = CopyOnWriteArrayList<ProgressEvent>()
        val failure = AtomicReference<Throwable>()
        registry.client { responseTimeout(Duration.ofSeconds(30)) }.use { own ->
            val caller = Thread.ofVirtual().start {
                try {
                    own.images().push(
                        registry.reference("app:v1"),
                        layout,
                        TransferOption.parallelism(5),
                        TransferOption.progress { events += it },
                    )
                } catch (e: Throwable) {
                    failure.set(e)
                }
            }
            TransferTest.waitUntil {
                events.filter { it.kind == ProgressEvent.Kind.STARTED }.map { it.descriptor.digest }.containsAll(digests)
            }

            caller.interrupt()

            val stopped = caller.join(Duration.ofSeconds(5))
            withClue("caller stopped within 5s: $stopped; DELETEs sent synchronously by interrupted workers: $deletes") {
                deletes.shouldBeEmpty()
            }
            withClue("the interrupted push returned promptly") { stopped shouldBe true }
            releaseDeletes.countDown()
            caller.join()
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.image.InterruptedUploadReleaseTest'
AssertionFailedError: caller stopped within 5s: false; DELETEs sent synchronously by interrupted workers: [3b39a32e-..., b20c1da2-..., 988bfa81-...]
List should be empty but has 3 elements
```

**Suggested fix.** Do not read the interrupt flag after the exchange threw. Catch the failure in `BlobPusher.push` and pass it to `release`; for an `InterruptedException` hand the session to `abandoned` and restore the flag. Alternatively have the transport re-assert `Thread.currentThread().interrupt()` before throwing.

**Verification verdict.** 3/3 upheld (major). All three confirmed every interrupt path clears the flag, so `release` takes the DELETE branch; the existing push-interrupt test passes only because FakeRegistry answers DELETE at once.

<a id="f09"></a>
#### F09: Registry-less copy and export from an ImageSource never verify blob digests, so corrupt blobs land in the OCI layout or archive under their digest name

- **Severity:** major
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/image/ImageOperations.kt:448`

**Defect.** The companion `ImageOperations.copy(source: ImageSource, sink, ...)` fetches blobs with `source.blob(descriptor).open(0L, null).use(consumer)` (line 448); the companion `export` does the same at line 483. Nothing wraps the stream in a `DigestingInputStream`, and no `ImageSource` returns a verifying stream (`OciLayoutSource` gives a plain `FileChannel` stream, `ArchiveImageSource` the raw tar entry, `DaemonImageSource` delegates). This breaks the `ImageSink.writeBlob` contract ("[content] verifies the blob") and the class doc's "verify every digest". `OciLayoutSink` then stores unverified bytes under `blobs/sha256/<digest>`, and `contains` checks only the size, so later pulls trust the file.

**Failure scenario.** An OCI layout or `docker save` archive has a layer with a flipped byte (same size). `ImageOperations.copy(ImageSource.ociLayout(src), dst, ref)` succeeds and reports COMPLETED; `dst/blobs/sha256/<d>` holds content that does not hash to `<d>`. `export` writes the corrupt layer into the archive without error.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F09` (commit `483294d`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/image/SourceCopyVerificationTest.kt`.

```kotlin
package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/** Registry-less copy and export must verify the digests of blobs read from an [ImageSource]. */
class SourceCopyVerificationTest {
    private val reference = ImageReference.parse("example.com/corrupt:v1")

    /** Writes a layout of a one-layer image and flips a byte of that layer (same size, different digest). */
    private fun corruptLayout(dir: Path): Pair<Path, Digest> {
        val layer = ImageBuilder.layer("corrupt")
        val layout = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(layer)).writeLayout(dir.resolve("src"))
        val digest = layer.descriptor.digest
        val file = layout.resolve("blobs/sha256/${digest.hex}")
        val bytes = Files.readAllBytes(file)
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0xFF).toByte()
        Files.write(file, bytes)
        return layout to digest
    }

    @Test
    fun `copy from an OCI layout with a corrupt layer fails and stores no blob under its digest`(@TempDir dir: Path) {
        val (layout, digest) = corruptLayout(dir)
        val target = dir.resolve("dst")

        try {
            shouldThrow<DigestMismatchException> { ImageOperations.copy(ImageSource.ociLayout(layout), target, reference) }
        } finally {
            Files.exists(target.resolve("blobs/sha256/${digest.hex}")).shouldBeFalse()
        }
    }

    @Test
    fun `export from an OCI layout with a corrupt layer fails`(@TempDir dir: Path) {
        val (layout, _) = corruptLayout(dir)

        shouldThrow<DigestMismatchException> {
            ImageOperations.export(ImageSource.ociLayout(layout), reference, ByteArrayOutputStream())
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.image.SourceCopyVerificationTest'
export from an OCI layout with a corrupt layer fails: Expected exception DigestMismatchException but no exception was thrown.
copy from an OCI layout with a corrupt layer fails and stores no blob under its digest: true should equal false (target blobs/sha256/<d> exists)
0 passing, 2 failing
```

**Suggested fix.** Wrap the opened stream in `DigestingInputStream(input, descriptor.digest, descriptor.size)` in both companion fetchers, and drain/verify (close) after the consumer returns so an early-stopping consumer cannot skip verification.

**Verification verdict.** 3/3 upheld (major). All confirmed no verifying wrapper on the companion copy/export paths and that the sink and `contains` trust whatever bytes arrive.

<a id="f13"></a>
#### F13: Aborting an on-the-fly compressed layer upload drains and hashes the whole rest of the layer, delaying cancellation and failure by O(layer size)

- **Severity:** major
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/ArchiveImageSource.kt:57`

**Defect.** The conversion stream is `CompressingInputStream(DigestingInputStream(track(archive.open(digest)), digest, size), compression)` (lines 55-59). `CompressingInputStream.close()` calls `input.close()`, and `DigestingInputStream.close()` with an expected digest reads and verifies the rest of the content; `abort()` is never called. The transport closes the body in `execute`'s `finally` on every exchange that did not consume it (interrupt, network error, early error response, retry), on a thread whose interrupt flag is already cleared. So the remaining uncompressed layer is read from disk (and decompressed again for a gzip/zstd archive) and SHA-256 hashed before the exception propagates; `Transfers` waits for it. For a corrupt layer the `DigestMismatchException` thrown from `close()` replaces the `InterruptedException`.

**Failure scenario.** `push(ref, archive.source())` of a `docker save` archive with an uncompressed 4 GiB layer and default gzip conversion; the push is cancelled after 1 s. Cancellation takes tens of seconds of full disk I/O and hashing; every failed or retried PATCH attempt also pays a full extra read of the layer.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F13` (commit `ab450fa`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/ConversionAbortDrainTest.kt`.
Note: The test reproduces the root cause at unit level (close always drains); the full interrupt/cancel path was not run end to end.

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.Resolver
import de.cmdjulian.kirc.image.SourceReader
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * F13: closing an on-the-fly compressed layer stream before its end (what the transport does when an upload is
 * cancelled, fails or is retried) must not read and hash the rest of the layer from the archive.
 */
@Timeout(60)
class ConversionAbortDrainTest {
    @Test
    fun `closing a converted layer early does not drain the rest of the archive layer`(@TempDir dir: Path) {
        val random = Random(13)
        val content = buildString(LAYER_SIZE) { repeat(LAYER_SIZE) { append('a' + random.nextInt(26)) } }
        val layer = ImageBuilder.layer(mapOf("big.txt" to content), MediaTypes.OCI_LAYER_TAR, Compression.NONE)
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(layer))
        val file = Files.write(dir.resolve("archive.tar"), ArchiveBuilder.tar(ArchiveBuilder.docker25(Saved(image, "app:v1"))))

        ImageArchive.open(file).use { archive ->
            val source = archive.source() as ArchiveImageSource
            val resolver = Resolver(SourceReader(source))
            val root = source.root()
            val graph = resolver.graph(root, resolver.manifest(root), PlatformFilter.all())
            val plan = source.plan(graph, resolver, Compression.GZIP)
            val layerDescriptor = graph.blobs.single { it.digest == layer.diffId }
            val conversion = plan.blobs.conversion(layerDescriptor).shouldNotBeNull()

            val pulled = AtomicLong()
            val track: (InputStream) -> InputStream = { raw ->
                object : FilterInputStream(raw) {
                    override fun read(): Int = super.read().also { if (it >= 0) pulled.incrementAndGet() }

                    override fun read(b: ByteArray, off: Int, len: Int): Int =
                        super.read(b, off, len).also { if (it > 0) pulled.addAndGet(it.toLong()) }
                }
            }

            val stream = conversion.open(track)
            // the upload starts: one small read of compressed output
            stream.read(ByteArray(16))
            val beforeClose = pulled.get()
            // the transport gives up on the exchange (cancel, error response, retry) and closes the body
            stream.close()

            // only what was already read (one chunk) may have been pulled from the archive, not the whole layer
            (pulled.get() - beforeClose) shouldBeLessThan (layerDescriptor.size / 4)
        }
    }

    private companion object {
        const val LAYER_SIZE = 8 * 1024 * 1024
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.ConversionAbortDrainTest'
org.opentest4j.AssertionFailedError: 8390144 should be < 2097536
	at ...ConversionAbortDrainTest.closing a converted layer early does not drain the rest of the archive layer(ConversionAbortDrainTest.kt:64)
```

**Suggested fix.** In `CompressingInputStream.close()`, when not `finished`, call `(input as? DigestingInputStream)?.abort() ?: input.close()` (or have the conversion abort explicitly). The normal path still verifies when `expectedSize` bytes are read.

**Verification verdict.** 3/3 upheld (2 major, 1 minor). All traced the close chain to the draining `DigestingInputStream.close()` and noted the library's own `abort()` is meant for exactly this case.

<a id="f14"></a>
#### F14: maxEntries guard is ineffective for uncompressed archives: TarFile parses every header into memory before the limit is checked

- **Severity:** major
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/TarContent.kt:166`

**Defect.** TarContent's KDoc promises that at most `maxEntries` entries are indexed "so an archive of countless tiny entries cannot fill the heap". `indexRandomAccess()` calls `TarFile(file)`, whose constructor in commons-compress 1.28.0 reads all headers into an `ArrayList` before kirc's `entries.size >= maxEntries` check runs. Directory entries are not counted but are retained. This path handles every uncompressed archive, including every `ImageArchive.open(InputStream)`, which spools decompressed and reopens with `Compression.NONE`.

**Failure scenario.** An attacker-supplied `archive.tar.gz` of a few MB with 5 million empty entries spools to about 2.5 GB; `ImageArchive.open(stream)` allocates about 1.9 GB of `TarArchiveEntry` objects and throws `OutOfMemoryError` instead of `CorruptArchiveException("has more than 100000 entries")`.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F14` (commit `409726a`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/TarContentMaxEntriesTest.kt`.
Note: The test probes eager parsing with a garbage header past the limit rather than measuring heap use.

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.image.Compression
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path

/**
 * The [ArchiveOption.maxEntries] limit must stop indexing as soon as it is exceeded, so headers after the limit are
 * never parsed (and never held in memory). The uncompressed path builds a `TarFile`, which parses every header
 * eagerly before the limit is checked: a header after the limit is still read, which here surfaces as a parse error
 * instead of the "more than N entries" refusal (and on a huge archive as an OutOfMemoryError).
 */
class TarContentMaxEntriesTest {
    @ParameterizedTest
    @EnumSource(Compression::class)
    fun `headers after the maxEntries limit are never parsed`(compression: Compression, @TempDir dir: Path) {
        // three empty files (one header block each), then a garbage header past the limit of 2
        val files = ArchiveBuilder.tar(linkedMapOf("a" to ByteArray(0), "b" to ByteArray(0), "c" to ByteArray(0)))
        val garbage = ByteArray(512) { 'A'.code.toByte() }
        val tar = files.copyOfRange(0, 3 * 512) + garbage + ByteArray(1024)
        val path = ArchiveBuilder.write(dir, "image.tar", ArchiveBuilder.compress(tar, compression))

        shouldThrow<CorruptArchiveException> {
            ImageArchive.open(path, ArchiveOption.maxEntries(2)).close()
        }.message shouldContain "more than 2 entries"
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.TarContentMaxEntriesTest'
[1] compression = NONE: "cannot read archive .../image.tar: Corrupted TAR archive." should include substring "more than 2 entries"
[2] compression = GZIP: passed
[3] compression = ZSTD: passed
```

**Suggested fix.** Index uncompressed tars as a stream and count while iterating (e.g. `TarArchiveInputStream` over a counting channel stream, recording each entry's data offset and skipping data by positioning), or parse the 512-byte headers directly and enforce the limit, counting directories, before retaining anything.

**Verification verdict.** 3/3 upheld (2 major, 1 minor). All confirmed the eager `TarFile` constructor in the pinned commons-compress and that the sequential path does enforce the limit early.

<a id="f19"></a>
#### F19: streamLoad turns an export failure into a clean end of the upload; the export error ends up only as a suppressed exception

- **Severity:** major
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/docker/DockerDaemon.kt:110`

**Defect.** In `DockerDaemon.streamLoad` (lines 103-137) the exporter thread closes `pipeOut` normally when `export(out)` fails (`use` plus an explicit `close()`). `PipedOutputStream.close()` signals a normal EOF, so `stream.copyTo(out)` in `load(InputStream)` returns and `DockerEngineClient.request` calls `chunked.finish()` (DockerEngineClient.kt:70), sending the terminating `0\r\n\r\n` chunk. The daemon receives a properly terminated but truncated tar (configs and manifests, no layers). When it rejects that, the catch at lines 124-132 throws the daemon's `UnexpectedStatusException` and only attaches the real export error with `addSuppressed`.

**Failure scenario.** `daemon.load(client, ref)` where the registry answers 404/401 for a layer blob mid-export. The caller gets `UnexpectedStatusException("... unexpected EOF")`; the `NotFoundException` is only in `getSuppressed()`, so `catch (e: NotFoundException)` never matches.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F19` (commit `dfad1cd`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/docker/DockerDaemonStreamLoadTest.kt`.
Note: The test stops at the first assertion (terminating chunk sent); the exception-type assertion was not executed in this run.

```kotlin
package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * F19: when the export feeding [DockerDaemon.load] fails, the upload to the daemon must be aborted (no terminating
 * `0\r\n\r\n` chunk) and the export error must reach the caller as the primary exception, not as a suppressed one.
 */
class DockerDaemonStreamLoadTest {
    @Test
    fun `failed export aborts the upload and surfaces the export error`(@TempDir dir: Path) {
        val socketPath = dir.resolve("docker-f19.sock")
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(socketPath))
        }
        val sawTerminatingChunk = AtomicBoolean(false)
        val served = CountDownLatch(1)
        val thread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { ch ->
                    val input = Channels.newInputStream(ch).bufferedReader(Charsets.ISO_8859_1)
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    while (true) {
                        val sizeLine = input.readLine() ?: break
                        val size = sizeLine.trim().toInt(16)
                        if (size == 0) {
                            sawTerminatingChunk.set(true)
                            break
                        }
                        repeat(size) { input.read() }
                        input.readLine()
                    }
                    if (sawTerminatingChunk.get()) {
                        // what a real daemon answers for a cleanly terminated but truncated tar
                        val body = "{\"errorDetail\":{\"message\":\"unexpected EOF\"},\"error\":\"unexpected EOF\"}\n"
                        val out = Channels.newOutputStream(ch)
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body".encodeToByteArray())
                        out.flush()
                    }
                }
            } catch (_: Throwable) {
                // server closed
            } finally {
                served.countDown()
            }
        }
        val image = ImageBuilder.image(Platform("linux", "amd64")).source()
        val failing = object : ImageSource {
            override fun root(): Descriptor = image.root()

            override fun manifest(descriptor: Descriptor): ByteArray = image.manifest(descriptor)

            override fun blob(descriptor: Descriptor): BlobSource = throw NotFoundException("blob ${descriptor.digest} unknown")
        }
        try {
            val thrown = DockerDaemon.connect(socketPath).use { daemon ->
                runCatching { daemon.load(failing, ImageReference.parse("alpine:3.21")) }.exceptionOrNull()
            }
            served.await(10, TimeUnit.SECONDS)
            // the daemon must not receive a properly terminated (truncated) tar upload
            sawTerminatingChunk.get().shouldBeFalse()
            // and the caller must see the real export error, not the daemon's complaint about the truncated stream
            shouldThrow<NotFoundException> { throw thrown ?: AssertionError("load unexpectedly succeeded") }
        } finally {
            server.close()
            thread.interrupt()
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.docker.DockerDaemonStreamLoadTest'
failed export aborts the upload and surfaces the export error(Path): true should equal false
    at DockerDaemonStreamLoadTest.kt:82   (the fake daemon saw the terminating 0-size chunk)
```

**Suggested fix.** On export failure make the reading side fail (a custom pipe or flag that throws an IOException carrying the export error), so `request()` never sends the terminating chunk and drops the connection. Rethrow the export error as the primary exception whenever it is set.

**Verification verdict.** 3/3 upheld (2 major, 1 minor). All confirmed the normal pipe close leads to `chunked.finish()` and the export error is only suppressed; one noted the "partial image ingested" claim is speculative.

<a id="f20"></a>
#### F20: A SocketTimeoutException or okio timeout from a caller-supplied load stream is reported as InterruptedException, which the coroutine facade turns into a silent cancellation

- **Severity:** major
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/docker/DockerEngineClient.kt:85`

**Defect.** `DockerEngineClient.request` rethrows every `InterruptedIOException` as `InterruptedException` (lines 85-87) without checking the interrupt flag. `SocketTimeoutException` and okio's `InterruptedIOException("timeout")` are subclasses but involve no interrupt. The `load(stream)` body callback copies the caller's stream inside that try block, so a read timeout surfaces as `InterruptedException`. `ImageArchive.open` already excludes `SocketTimeoutException`; `request()` does not. `SuspendingDockerDaemon.load(stream)` runs in `runInterruptible`, which converts it to `CancellationException`.

**Failure scenario.** `daemon.load(URL(u).openConnection().apply { readTimeout = 30_000 }.getInputStream())` and the remote stalls. A blocking caller sees `InterruptedException` although nobody interrupted it; `scope.launch { suspendingDaemon.load(stream) }` ends as a silent cancellation that never reaches the exception handler.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F20` (commit `393b5e8`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/docker/DockerLoadStreamTimeoutTest.kt`.

```kotlin
package de.cmdjulian.kirc.docker

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.types.shouldNotBeInstanceOf
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException

class DockerLoadStreamTimeoutTest {
    @Test
    fun `read timeout in caller-supplied load stream is not reported as InterruptedException`() {
        // the connection is accepted by the kernel backlog; the failure happens while writing the request body
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            val stalledSource = object : InputStream() {
                override fun read(): Int = throw SocketTimeoutException("Read timed out")

                override fun read(b: ByteArray, off: Int, len: Int): Int = throw SocketTimeoutException("Read timed out")
            }

            val thrown = DockerDaemon.connect("tcp://127.0.0.1:${server.localPort}").use { daemon ->
                runCatching { daemon.load(stalledSource) }.exceptionOrNull()
            }

            // nobody interrupted this thread: a source read timeout must not surface as cancellation
            Thread.currentThread().isInterrupted.shouldBeFalse()
            thrown.shouldNotBeNull()
            thrown.shouldNotBeInstanceOf<InterruptedException>()
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.docker.DockerLoadStreamTimeoutTest'
AssertionFailedError: java.lang.InterruptedException should not be of type java.lang.InterruptedException
	at ...DockerLoadStreamTimeoutTest.read timeout in caller-supplied load stream is not reported as InterruptedException(DockerLoadStreamTimeoutTest.kt:39)
```

**Suggested fix.** Map to `InterruptedException` only for `ClosedByInterruptException` or when `Thread.interrupted()` is true; let other `InterruptedIOException`s take the normal IOException path.

**Verification verdict.** 3/3 upheld (2 major, 1 minor). All confirmed the unconditional mapping and the `runInterruptible` conversion; the minor vote cites the narrow trigger (caller-supplied streams only).

<a id="f40"></a>
#### F40: Exceptions thrown while opening a request body (copy source 404/429, corrupt archive, interrupt) reach the caller as a retried NetworkException

- **Severity:** major
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/transport/JdkHttpTransport.kt:160`

**Defect.** `JdkHttpTransport.publisher()` calls `body.opener.open()` inside the JDK `BodyPublishers.ofInputStream` supplier (line 160). The JDK passes a supplier exception to `onError` and `HttpClient.send` rethrows non-IO causes as `IOException(msg, cause)`. `execute` rethrows that IOException; `HttpExecutor.executeWithRetries` retries idempotent methods (the monolithic `completeUpload` PUT for blobs up to 1 MiB), re-running the opener each time, then wraps it in `NetworkException`. For a copy the opener is `SourceStreams.open`, which sends the source GET immediately; its `KircException` is thrown before the `Recording` and `SourceFailures` wrappers exist, so neither can restore it.

**Failure scenario.** `images.copy(src, dst)` where the source answers 404 for a garbage-collected layer: the destination PUT is sent 3 times (each repeating the source GET) and copy throws `NetworkException("PUT ... failed: GET ... 404")` instead of the documented `NotFoundException`. A source 429 is retried up to 9 times and loses `retryAfter`.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F40` (commit `8e789c3`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/transport/BodyOpenerFailureTest.kt`.
Note: See also F30, which describes the same copy symptom from the Pusher side.

```kotlin
package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.NotFoundException
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * F40: an exception thrown by a request body's opener (e.g. a copy source's 404) must reach the caller as is, not be
 * retried as a network error and wrapped in a NetworkException.
 */
@Timeout(60)
class BodyOpenerFailureTest {
    private val server = TestServer.http()
    private val transport = JdkHttpTransport.builder().connectTimeout(Duration.ofSeconds(5)).build()
    private val http = HttpExecutor(transport, HttpExecutorTest.FAST)

    @AfterEach
    fun closeAll() {
        http.close()
        transport.close()
        server.close()
    }

    @Test
    fun `a source failure thrown while opening the request body is neither retried nor turned into a network error`() {
        server.handler = { it.respond(201) }
        val opens = AtomicInteger()
        val sourceMissing = NotFoundException("GET source blob: 404", 404)
        val body = RequestBody.stream(5) {
            opens.incrementAndGet()
            throw sourceMissing
        }
        val request = HttpRequest("PUT", server.uri("/v2/dst/blobs/uploads/1?digest=x"), Headers.EMPTY, body)

        val thrown = shouldThrowAny { http.execute(request).close() }

        thrown.shouldBeInstanceOf<NotFoundException>()
        opens.get() shouldBe 1
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.transport.BodyOpenerFailureTest'
AssertionFailedError: de.cmdjulian.kirc.NetworkException: PUT http://127.0.0.1:46447/v2/dst/blobs/uploads/1 failed: GET source blob: 404 is of type de.cmdjulian.kirc.NetworkException but expected de.cmdjulian.kirc.NotFoundException
```

**Suggested fix.** Open the source stream before handing it to the transport, or record opener failures (SourceStreams: `failures.putIfAbsent` around the open; Pusher: `sourceFailure` around `source.open`). In `execute`, unwrap a `KircException` or `InterruptedException` cause that came from the body supplier, and do not retry IOExceptions whose cause is not a transport failure.

**Verification verdict.** 3/3 upheld (major). All verified the JDK wrapping (one ran it on JDK 25.0.4) and that no layer unwraps the cause; the interrupt sub-scenario is timing-dependent.

<a id="f44"></a>
#### F44: Pushing or copying a zero-length blob fails with a raw IllegalArgumentException ("non-positive contentLength: 0")

- **Severity:** major
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/transport/JdkHttpTransport.kt:161`

**Defect.** `publisher()` maps every `RequestBody.Stream` with a known length to `BodyPublishers.fromPublisher(stream, body.length)`, and the JDK requires length > 0. `RequestBody.Stream` allows 0, and kirc builds such bodies itself: `BlobSource.body(0, 0)` for ranged/opener sources, `HttpExecutor.tracked()` turning a 0-byte `RequestBody.File` into `Stream(0)` (default responseTimeout), and `BlobPusher.uploadStreamed`. The exception is thrown while building the request; no layer maps it, so a raw `IllegalArgumentException` escapes push/copy and the facades, deterministically.

**Failure scenario.** Copy an ORAS artifact with an empty-file layer (`sha256:e3b0c442...`, size 0) to a registry that lacks it, or push an OCI layout containing a 0-byte blob, or `client.pushBlob(repo, BlobSource.of(emptyFile))`. Every attempt fails with `IllegalArgumentException`.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F44` (commit `e0dd299`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/transport/JdkHttpTransportEmptyStreamTest.kt`.

```kotlin
package de.cmdjulian.kirc.transport

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

class JdkHttpTransportEmptyStreamTest {
    @Test
    fun `a zero-length stream body is sent like any other body`() {
        TestServer.http().use { server ->
            server.handler = { exchange ->
                exchange.requestBody.readAllBytes()
                exchange.respond(201)
            }
            JdkHttpTransport.create().use { transport ->
                val body = RequestBody.Stream(0, { ByteArrayInputStream(ByteArray(0)) })
                transport.execute(HttpRequest("PUT", server.uri("/v2/repo/blobs/uploads/1"), Headers.EMPTY, body)).use {
                    it.status shouldBe 201
                }
            }
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.transport.JdkHttpTransportEmptyStreamTest'
java.lang.IllegalArgumentException: non-positive contentLength: 0
	at java.net.http/java.net.http.HttpRequest$BodyPublishers.fromPublisher(HttpRequest.java:640)
	at de.cmdjulian.kirc.transport.JdkHttpTransport.publisher(JdkHttpTransport.kt:161)
```

**Suggested fix.** Treat a known length of 0 specially in `publisher()` (`BodyPublishers.noBody()` or `ofByteArray(ByteArray(0))`), using `fromPublisher` only for length > 0; optionally keep zero-length bodies untracked in `tracked()`. Add a contract test for a zero-length stream body and an end-to-end 0-byte push/copy.

**Verification verdict.** 3/3 upheld (2 major, 1 minor). All reproduced the JDK check and confirmed kirc creates `Stream(0)` bodies itself; the minor vote cites the rarity of empty blobs.

<a id="f47"></a>
#### F47: Exporting a platform subset (PlatformFilter.matching) always fails: ArchiveWriter looks up the synthesized index by digest in a source that does not have it

- **Severity:** major
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/ArchiveWriter.kt:142`

**Defect.** For a MATCHING filter selecting a strict subset, `Resolver.graph` (Resolver.kt:154-163) builds a new index and adds it only as a `ManifestNode`; it never caches it in the Resolver's `manifests` map. `ArchiveWriter.write` calls `platformImages` before writing, which runs `image.resolver.manifest(node.descriptor)` for every manifest node (lines 142, 148), including the synthesized root. That misses the cache and goes to the reader: a registry answers 404 (`NotFoundException`), an OCI layout or archive throws `CorruptArchiveException`. Pull and copy use `node.bytes` and are unaffected.

**Failure scenario.** `images.export(ref, Path("out.tar"), PlatformFilter.matching(amd64, arm64))` on a 3-platform index throws `NotFoundException` for the synthesized index digest and writes nothing.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F47` (commit `386a02b`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/ExportPlatformSubsetTest.kt`.

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * F47: exporting a platform subset (PlatformFilter.matching selecting some platforms of an index) must work; the
 * synthesized index must not be looked up by digest in the source/registry.
 */
class ExportPlatformSubsetTest {
    private val registry = FakeRegistry()
    private val client: RegistryClient = registry.client()
    private val images = client.images()

    @AfterEach
    fun close() {
        client.close()
        registry.close()
    }

    private val amd64 = Platform("linux", "amd64")
    private val arm64 = Platform("linux", "arm64")
    private val subset = PlatformFilter.matching(amd64, arm64)

    @Test
    fun `registry export of a platform subset writes an archive with the selected platforms`(@TempDir dir: Path) {
        registry.put("multi", ImageBuilder.multiPlatform(), "v1")
        val target = dir.resolve("out.tar")

        images.export(registry.reference("multi:v1"), target, ArchiveFormat.DOCKER_25, subset)

        ImageArchive.open(target).use { archive ->
            val platforms = listOf(archive.metadata(amd64).platform, archive.metadata(arm64).platform)
            platforms shouldContainExactlyInAnyOrder listOf(amd64, arm64)
            archive.verify()
        }
    }

    @Test
    fun `oci layout export of a platform subset writes an archive with the selected platforms`(@TempDir dir: Path) {
        val layout = ImageBuilder.multiPlatform().writeLayout(dir.resolve("layout"))
        val target = dir.resolve("out.tar")

        ImageOperations.export(
            ImageSource.ociLayout(layout),
            ImageReference.parse("example.com/multi:v1"),
            target,
            ArchiveFormat.DOCKER_25,
            subset,
        )

        ImageArchive.open(target).use { archive ->
            val platforms = listOf(archive.metadata(amd64).platform, archive.metadata(arm64).platform)
            platforms shouldContainExactlyInAnyOrder listOf(amd64, arm64)
            archive.verify()
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.ExportPlatformSubsetTest'
registry export: NotFoundException: GET .../v2/multi/manifests/sha256:f75cd1e8...: 404: MANIFEST_UNKNOWN
	at ArchiveWriter.platformImages(ArchiveWriter.kt:143)
oci layout export: CorruptArchiveException: manifest sha256:f75cd1e8... missing in .../layout
2 tests completed, 2 failed
```

**Suggested fix.** Remember the synthesized index in `Resolver.graph` (e.g. `manifests[descriptor.digest] = ManifestResponse(bytes, ...)`), or have `ArchiveWriter.platformImages` parse `node.bytes`. Add export tests with a matching subset for registry and ImageSource.

**Verification verdict.** 3/3 upheld (major). All traced the uncached synthesized index into `platformImages`; root cause at Resolver.kt:160-162.

<a id="f48"></a>
#### F48: Pushing a platform subset of a multi-platform archive (or Docker daemon image) fails with CorruptArchiveException: the archive looks up the synthesized index

- **Severity:** major
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/ImageArchive.kt:194`

**Defect.** `ImageOperations.push` builds the graph with its own Resolver; with a strict-subset `PlatformFilter.matching` the root is a new index not in the archive. `ArchiveImageSource.plan` (line 32) calls `archive.diffIds(graph.manifests...)`, and `ImageArchive.diffIds` (line 194) resolves each manifest through the archive's own `Resolver(Reader())`, which never saw the synthesized index. `Reader.manifest` falls back to `blobEntry`, which throws `CorruptArchiveException("blob ... missing")` before any upload. `DaemonImageSource` goes through the same path.

**Failure scenario.** `images.push(ImageReference.parse("reg/app:arm"), Path("app.tar"), PlatformFilter.matching(arm64, armV7))` on an amd64/arm64/armv7 archive throws `CorruptArchiveException: blob sha256:<synthesized> missing in app.tar`; the same subset from an OCI layout works.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F48` (commit `ecffc36`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/ArchivePlatformSubsetPushTest.kt`.
Note: The daemon path was not tested separately (needs Docker); it uses the same `archiveSource.plan`.

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.collections.shouldContainExactly
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

/** Pushing a platform subset of a multi-platform archive synthesizes an index that is not in the archive. */
@Timeout(60)
class ArchivePlatformSubsetPushTest {
    private val registry = FakeRegistry()
    private val client: RegistryClient = registry.client()
    private val images = client.images()

    @AfterEach
    fun close() {
        client.close()
        registry.close()
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["oci", "docker25"])
    fun `a platform subset of a multi-platform archive is pushed as a new index`(format: String, @TempDir dir: Path) {
        val image = ImageBuilder.multiPlatform(attestations = false)
        val entries = when (format) {
            "oci" -> ArchiveBuilder.oci(Saved(image, "multi:v1"))
            else -> ArchiveBuilder.docker25(Saved(image, "multi:v1"))
        }
        val archive = Files.write(dir.resolve("app.tar"), ArchiveBuilder.tar(entries))
        val arm64 = Platform("linux", "arm64")
        val armV7 = Platform("linux", "arm", "v7")

        // currently throws CorruptArchiveException: blob <synthesized index> missing in app.tar
        images.push(registry.reference("$format:arm"), archive, PlatformFilter.matching(arm64, armV7))

        val index = ImageIndex.parse(registry.manifest(format, "arm")!!.bytes)
        index.manifests.map { it.platform } shouldContainExactly listOf(arm64, armV7)
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.ArchivePlatformSubsetPushTest'
"oci": CorruptArchiveException: blob sha256:c894647163e27a90... missing in /tmp/junit-.../app.tar
"docker25": CorruptArchiveException: blob sha256:c894647163e27a90... missing in /tmp/junit-.../app.tar
0 passing, 2 failing
```

**Suggested fix.** Resolve manifests in `plan`/`diffIds` through the push's Resolver (fed the synthesized index, see F47) or parse `ManifestNode.bytes` directly; skip index nodes that are not in the archive. Add a push test with a matching subset of a multi-platform archive.

**Verification verdict.** 3/3 upheld (major). All traced `diffIds` through the archive's own resolver to `blobEntry`; cited location corrected from ArchiveImageSource.kt:32 to the lookup at ImageArchive.kt:194.

### Minor

<a id="f03"></a>
#### F03: Size mismatch of a pushed source is reported as NetworkException (after 3 retries for small blobs) on the monolithic and chunked paths instead of DigestMismatchException

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/client/BlobPusher.kt:46`

**Defect.** `RegistryClient.pushBlob` documents `DigestMismatchException` when the content does not match the source's size. Only `uploadStreamed` maps the transport's length error. The monolithic path (line 46) and the chunked path (line 76) send fixed-length `RequestBody.Stream` bodies; a short source makes the JDK fail with `IOException("Too few bytes returned by the publisher")`, which `HttpExecutor` maps to `NetworkException`. The monolithic PUT is idempotent and retried `maxAttempts` times, re-reading the source each time.

**Failure scenario.** `client.pushBlob(repo, BlobSource.of(opener, 100, digest))` where the opener yields 90 bytes: the PUT is sent 3 times and `NetworkException("... Too few bytes ...")` is thrown. Callers that treat NetworkException as transient retry forever.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F03` (commit `51dd515`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/client/BlobPusherSizeMismatchTest.kt`.
Note: The opener-count assertion did not run (the type assertion failed first); the 3.2 s runtime is consistent with retries.

```kotlin
package de.cmdjulian.kirc.client

import com.sun.net.httpserver.HttpExchange
import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * [RegistryClient.pushBlob] documents a [DigestMismatchException] when the source does not match its declared size.
 * The monolithic (known digest and size up to 1 MiB) and chunked paths send the source with a fixed length, so a
 * source shorter than declared fails in the transport instead.
 */
@Timeout(60)
class BlobPusherSizeMismatchTest {
    private val server = TestServer.http()
    private val registry = Registry(server.authority)
    private val repository = RepositoryRef(registry, Repository("foo/bar"))
    private val clients = mutableListOf<RegistryClient>()

    init {
        server.handler = { exchange: HttpExchange ->
            exchange.requestBody.readAllBytes()
            when ("${exchange.requestMethod} ${exchange.requestURI.rawPath}") {
                "GET /v2/" -> exchange.respond(200)
                "POST /v2/foo/bar/blobs/uploads/" -> exchange.respond(202, "", "Location" to "/upload/1", "Range" to "0-0")
                "PATCH /upload/1" -> exchange.respond(202, "", "Location" to "/upload/1", "Range" to "0-0")
                "PUT /upload/1" -> exchange.respond(201)
                else -> exchange.respond(404)
            }
        }
    }

    @AfterEach
    fun close() {
        clients.forEach { it.close() }
        server.close()
    }

    private fun client(configure: RegistryClient.Builder.() -> Unit = {}): RegistryClient = RegistryClient.builder()
        .registryHosts(RegistryHosts.builder().endpoint(registry, server.base).build())
        .apply(configure)
        .build()
        .also { clients += it }

    @Test
    fun `a monolithic upload of a source shorter than declared is a size mismatch, read once`() {
        val content = Random.nextBytes(90)
        val opened = AtomicInteger()
        val source = BlobSource.of({ opened.incrementAndGet(); ByteArrayInputStream(content) }, 100, Digest.of(content))

        shouldThrow<DigestMismatchException> { client().pushBlob(repository, source) }.message shouldContain "size mismatch"
        opened.get() shouldBe 1
    }

    @Test
    fun `a chunked upload of a source shorter than declared is a size mismatch`() {
        val content = Random.nextBytes(90)
        val source = BlobSource.of({ ByteArrayInputStream(content) }, 100, null)

        shouldThrow<DigestMismatchException> {
            client { chunkSize(1000) }.pushBlob(repository, source)
        }.message shouldContain "size mismatch"
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.client.BlobPusherSizeMismatchTest'
monolithic (3.2s): Expected exception DigestMismatchException but a NetworkException was thrown instead.
  Caused by: NetworkException: PUT .../upload/1 failed: ... Too few bytes returned by the publisher (90/100)
chunked (0.085s): Expected exception DigestMismatchException but a NetworkException was thrown instead.
```

**Suggested fix.** Wrap the body opener in `upload()`/`uploadChunked()` in a counting/`DigestingInputStream` as `uploadStreamed` does, map a length mismatch to `sizeMismatch(...)`, and skip HTTP retries for short/long bodies.

**Verification verdict.** 3/3 upheld (minor). All confirmed only `uploadStreamed` maps the error and the existing test uses `digest = null`; impact limited to wrong exception type and wasted retries.

<a id="f04"></a>
#### F04: completeUpload's PUT (and deletes) are retried after the registry may already have committed, so a successful upload is reported as NotFoundException

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/client/RegistryClient.kt:577`

**Defect.** `completeUpload` sends `PUT <location>?digest=`; `HttpExecutor` treats PUT and DELETE as idempotent and retries after a post-send IOException or a 502/503/504. Completing an upload session is not idempotent: once committed the session is gone and the retry gets 404 `BLOB_UPLOAD_UNKNOWN`, which `completeUpload` maps to `NotFoundException`. `deleteBlob`/`deleteManifest` behave the same: a retried successful DELETE gets 404 and throws.

**Failure scenario.** nginx in front of the registry answers 504 after its 60 s `proxy_read_timeout` while the registry commits a 2 GB layer in 70 s. kirc retries, gets `BLOB_UPLOAD_UNKNOWN`, and `ImageOperations.push` fails claiming a blob does not exist although it is stored.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F04` (commit `07a6830`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/client/NonIdempotentRetryTest.kt`.

```kotlin
package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.json
import de.cmdjulian.kirc.transport.respond
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * F04: completing an upload session (and deleting) is not idempotent, yet a 504 from a proxy after the registry
 * committed makes kirc re-send the PUT/DELETE. The retry gets 404 and a successful push/delete is reported as
 * [NotFoundException].
 */
@Timeout(60)
class NonIdempotentRetryTest {
    private val server = TestServer.http()
    private val registry = Registry(server.authority)
    private val repository = RepositoryRef(registry, Repository("foo/bar"))
    private val content = Random.nextBytes(1000)
    private val digest = Digest.of(content)
    private val blobPath = "/v2/foo/bar/blobs/$digest"
    private val blobs = ConcurrentHashMap<Digest, ByteArray>()
    private val sessions = ConcurrentHashMap.newKeySet<String>()

    @AfterEach
    fun close() = server.close()

    private fun client() = RegistryClient.builder()
        .registryHosts(RegistryHosts.builder().endpoint(registry, server.base).build())
        .maxAttempts(3)
        .build()

    @Test
    fun `a PUT committed by the registry but answered 504 by a proxy is not reported as NotFoundException`() {
        server.handler = { exchange ->
            val path = exchange.requestURI.rawPath
            when {
                exchange.requestMethod == "GET" && path == "/v2/" -> exchange.respond(200)

                exchange.requestMethod == "HEAD" && path == blobPath -> if (blobs.containsKey(digest)) {
                    exchange.respond(200, "", "Content-Length" to content.size.toString(), "Docker-Content-Digest" to "$digest")
                } else {
                    exchange.respond(404)
                }

                exchange.requestMethod == "POST" && path == "/v2/foo/bar/blobs/uploads/" -> {
                    exchange.requestBody.readAllBytes()
                    sessions += "s1"
                    exchange.respond(202, "", "Location" to "/upload/s1", "Range" to "0-0")
                }

                exchange.requestMethod == "PUT" && path == "/upload/s1" -> {
                    val body = exchange.requestBody.readAllBytes()
                    if (sessions.remove("s1")) {
                        // the registry commits the blob, but the proxy in front of it times out and answers 504
                        blobs[digest] = body
                        exchange.respond(504, "gateway timeout", "Retry-After" to "0")
                    } else {
                        exchange.json(404, """{"errors":[{"code":"BLOB_UPLOAD_UNKNOWN","message":"blob upload unknown"}]}""")
                    }
                }

                else -> exchange.respond(404)
            }
        }

        val result = runCatching { client().use { it.pushBlob(repository, BlobSource.of(content)) } }

        blobs[digest] shouldBe content // the blob is stored in the registry
        result.exceptionOrNull().let { if (it is NotFoundException) throw AssertionError("reported as NotFoundException: ${it.message}", it) }
    }

    @Test
    fun `a DELETE answered 504 after it succeeded is not reported as NotFoundException`() {
        blobs[digest] = content
        server.handler = { exchange ->
            val path = exchange.requestURI.rawPath
            when {
                exchange.requestMethod == "GET" && path == "/v2/" -> exchange.respond(200)

                exchange.requestMethod == "DELETE" && path == blobPath -> if (blobs.remove(digest) != null) {
                    exchange.respond(504, "gateway timeout", "Retry-After" to "0")
                } else {
                    exchange.json(404, """{"errors":[{"code":"BLOB_UNKNOWN","message":"blob unknown"}]}""")
                }

                else -> exchange.respond(404)
            }
        }

        val result = runCatching { client().use { it.deleteBlob(repository, digest) } }

        blobs.containsKey(digest) shouldBe false // the blob is deleted
        result.exceptionOrNull().let { if (it is NotFoundException) throw AssertionError("reported as NotFoundException: ${it.message}", it) }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.client.NonIdempotentRetryTest'
a PUT committed by the registry but answered 504 ... => AssertionError: reported as NotFoundException: PUT .../upload/s1: 404: BLOB_UPLOAD_UNKNOWN: blob upload unknown
a DELETE answered 504 after it succeeded ... => AssertionError: reported as NotFoundException: DELETE .../blobs/sha256:b7580d...: 404: BLOB_UNKNOWN
```

**Suggested fix.** Do not retry the upload-completing PUT on post-send failures or 5xx, or on a retried 404 `BLOB_UPLOAD_UNKNOWN` HEAD the blob and treat its presence as success. Treat a 404 on a retried DELETE as success.

**Verification verdict.** 2/3 upheld (minor). Upholders confirmed the retry and mapping with no recovery HEAD; the dissenter argued the call fails either way (504 or reset) and only the exception type changes, which README documents as idempotent retry.

<a id="f05"></a>
#### F05: blobRange(..., length = 0) sends an invalid `Range: bytes=N-(N-1)` header and fails instead of returning an empty stream

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/client/RegistryClient.kt:430`

**Defect.** `blobRange` accepts `length >= 0` and computes `end = offset`; `openBlob` then sends `Range: bytes=$offset-${end - 1}` (line 430), e.g. `bytes=5-4` or `bytes=0--1`. `connect()` sends it immediately, before `BlobInputStream.read` could return -1 for `remaining <= 0`. registry:2 (Go `http.ServeContent`) answers 416, so the call throws `UnexpectedStatusException`.

**Failure scenario.** `client.blobRange(repo, digest, 5, 0)` against registry:2 or S3-backed storage throws `UnexpectedStatusException(416)` instead of returning an empty stream.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F05` (commit `9f2a3df`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/client/RegistryClientTest.kt (test added to the existing class)`.

```kotlin
    @Test
    fun `an empty blob range is empty without a request`() {
        // like registry:2 / S3 storage: a malformed or unsatisfiable range is answered with 416
        route("GET", blobPath(blobDigest)) { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            val match = range?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) }
            val valid = match != null && match.groupValues[2].let { it.isEmpty() || it.toLong() >= match.groupValues[1].toLong() }
            if (!valid) {
                exchange.respond(416, "", "Content-Range" to "bytes */${blobContent.size}")
            } else {
                val start = match.groupValues[1].toInt()
                val last = match.groupValues[2].toIntOrNull() ?: (blobContent.size - 1)
                exchange.responseHeaders.add("Content-Range", "bytes $start-$last/${blobContent.size}")
                exchange.respond(206, blobContent.copyOfRange(start, last + 1))
            }
        }

        client.blobRange(repository, blobDigest, 5, 0).use { it.readAllBytes() } shouldBe ByteArray(0)
        requests("GET", blobPath(blobDigest)).shouldBeEmpty()
    }
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.client.RegistryClientTest'
55 tests completed, 1 failed
an empty blob range is empty without a request(): UnexpectedStatusException: GET .../v2/foo/bar/blobs/sha256:4ddb6f06...: 416
```

**Suggested fix.** Return `InputStream.nullInputStream()` for `length == 0` (optionally after a HEAD for 404 semantics), or reject 0 with `require(length == null || length > 0)`.

**Verification verdict.** 3/3 upheld (minor). All confirmed the malformed header is sent eagerly and Go's `parseRange` rejects it; internal callers never pass 0.

<a id="f10"></a>
#### F10: Copy: a source stream opened by the destination HttpClient's executor after the worker was cancelled is never closed (connection and slot leak, work outlives the call)

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/image/SourceStreams.kt:33`

**Defect.** In a registry-to-registry copy the destination request body's opener chain ends in `SourceStreams.open`, which performs a blocking source GET (line 33) and registers the stream afterwards. The JDK calls the body supplier from `Http1Exchange.sendBodyAsync`, on the client executor, when the exchange opened a new connection. If the worker is interrupted meanwhile, `execute`'s `finally` closes `bodies` (still empty) and Pusher's `release` finds no queue. When the source GET returns later, its stream is added to already-iterated collections and never closed: the connection stays open and the source transport's `slot.inFlight` is never decremented. ImageOperations promises "no thread outlives a call".

**Failure scenario.** Copy with parallelism 3 from a source that is slow to send blob headers; a sibling blob fails or the caller cancels. `copy` throws, and the late source GETs complete afterwards, holding connections and skewing `JdkHttpTransport.load()` for the client's lifetime.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F10` (commit `419cf3c`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/image/CopySourceStreamLeakTest.kt`.
Note: Precondition found during reproduction: the leak needs the destination exchange to open a new connection (the test forces `Connection: close`); on a pooled keep-alive connection the supplier runs on the worker and nothing leaks.

```kotlin
package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.transport.JdkHttpTransport
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * In a registry-to-registry copy the source blob `GET` is issued by the destination request body's opener, which the
 * JDK `HttpClient` runs on its executor. If the copy is cancelled while that `GET` waits for headers, the stream it
 * opens later must still be closed (connection aborted, pool slot released).
 */
@Timeout(60)
class CopySourceStreamLeakTest {
    @Test
    fun `a source stream opened after the copy was interrupted is closed`() {
        FakeRegistry().use { source ->
            FakeRegistry().use { destination ->
                val bytes = Random.nextBytes(1024 * 1024)
                val layer = TestLayer(bytes, Digest.of(bytes), MediaTypes.OCI_LAYER_TAR)
                source.put("src", ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(layer)), "v1")
                val digest = Digest.of(bytes)

                val requested = CountDownLatch(1)
                val release = CountDownLatch(1)
                val aborted = CountDownLatch(1)
                source.blobGet = { _, d, exchange ->
                    if (d == digest) {
                        requested.countDown()
                        // slow headers, e.g. a redirect to slow object storage
                        release.await()
                        TransferTest.dribble(exchange, bytes.size.toLong(), aborted)
                    }
                    d == digest
                }

                // every destination request needs a new connection, so the JDK sends the upload body (and calls its
                // opener, which issues the source GET) on its executor after connecting, not on the transfer worker
                val registryHandler = destination.server.handler
                destination.server.handler = { exchange ->
                    exchange.responseHeaders.add("Connection", "close")
                    registryHandler(exchange)
                }

                val transport = JdkHttpTransport.create()
                val client = source.client(destination) { transport(transport) }
                val failure = AtomicReference<Throwable>()
                try {
                    val caller = Thread.ofVirtual().start {
                        try {
                            client.images().copy(source.reference("src:v1"), destination.reference("dst:v1"))
                        } catch (e: Throwable) {
                            failure.set(e)
                        }
                    }
                    withClue("the source blob GET started") { requested.await(20, TimeUnit.SECONDS).shouldBeTrue() }

                    caller.interrupt()

                    withClue("the copy stopped") { caller.join(Duration.ofSeconds(10)).shouldBeTrue() }
                    failure.get().shouldBeInstanceOf<InterruptedException>()

                    // the source now answers the GET the cancelled copy started
                    release.countDown()

                    assertSoftly {
                        withClue("the source saw the late download aborted") { aborted.await(10, TimeUnit.SECONDS).shouldBeTrue() }
                        withClue("transport slots still in flight") { transport.load().shouldContainOnly(0) }
                    }
                } finally {
                    release.countDown()
                    client.close()
                    transport.close()
                }
            }
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.image.CopySourceStreamLeakTest'
MultiAssertionError: The following 2 assertions failed:
1) the source saw the late download aborted: false should equal true
2) transport slots still in flight: Collection should contain only: [0] but was: [0, 0, 0, 1]
```

**Suggested fix.** Open the source stream on the worker thread before `pushBlob` sends the request (lazy re-opens for retries are fine), or have `SourceStreams` close streams opened after `release(descriptor)`; also have `JdkHttpTransport` close an `InterruptibleBody` created after `execute` finished.

**Verification verdict.** 3/3 upheld (2 minor, 1 major). All traced the supplier onto the JDK executor via the JDK 25 sources and confirmed no cleanup path for the late stream.

<a id="f11"></a>
#### F11: Interrupting a blocking export to a Path throws ClosedByInterruptException (IOException) instead of InterruptedException

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/image/OciLayout.kt:37`

**Defect.** Claimed: `OciLayout.writeAtomically` writes through `Files.newOutputStream(temp)`, assumed to be an interruptible FileChannel, so an interrupt during an export or `OciLayoutSink` write would surface as `ClosedByInterruptException`, unmapped, breaking the "throws InterruptedException" contract.

**Failure scenario.** A Java caller interrupts `images.export(ref, Path.of("out.tar"))` while the thread is in a file write and catches an IOException instead of InterruptedException.

**Reproduction.** Status: NOT reproduced (likely false positive).
Test `ExportToPathInterruptTest.kt (deleted, not committed)`.

```kotlin
@Timeout(60)
class ExportToPathInterruptTest {
    @Test
    fun `interrupting an export to a path during a file write throws InterruptedException`(@TempDir dir: Path) {
        val layer = ImageBuilder.layer(mapOf("big.txt" to "y".repeat(200_000)))
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(layer))
        val target = dir.resolve("app.tar")
        val progress = TransferOption.progress {
            if (it.kind == ProgressEvent.Kind.STARTED && it.descriptor.digest == layer.descriptor.digest) {
                Thread.currentThread().interrupt()
            }
        }
        val failure = AtomicReference<Throwable>()
        val caller = Thread.ofVirtual().start {
            try {
                ImageOperations.export(image.source(), ImageReference.parse("example.com/app:v1"), target, progress)
            } catch (e: Throwable) {
                failure.set(e)
            }
        }
        withClue("the export stopped") { caller.join(Duration.ofSeconds(30)).shouldBeTrue() }
        withClue("failure: ${failure.get()}") { failure.get().shouldBeInstanceOf<InterruptedException>() }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.ExportToPathInterruptTest'
failure: null / Expecting actual not to be null   (export returned normally, interrupt flag still set)
JDK probe (Files.newOutputStream -> interrupt() -> write) on JDK 21.0.11, 25.0.4, 26.0.1:
class sun.nio.ch.ChannelOutputStream / write ok, interrupted=true / vt write ok
```

**Suggested fix.** None needed on current JDKs if the probe holds. If kept defensively: map `ClosedByInterruptException` to `ArchiveErrors.interrupted(e)` in `writeAtomically`.

**Verification verdict.** 3/3 upheld by reasoning (minor), but reproduction refuted the premise: `Files.newOutputStream` returns a `ChannelOutputStream` over a FileChannel the JDK marks uninterruptible, so writes succeed with the flag set on JDK 21, 25 and 26. Treat as unconfirmed.

<a id="f12"></a>
#### F12: Registry-less copy from a compressed image archive reads blobs in parallel and out of archive order, starting a full decompression pass per blob

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/image/ImageOperations.kt:436`

**Defect.** For an `ArchiveImageSource`, `push` uses `plan()`: blobs sorted by archive ordinal and `maxParallel = 1` for a compressed archive, because `TarContent.open` can only move its single cursor forward and otherwise starts a new decompression pass from the file start. The companion `copy` (and sequentially `export`) runs `Transfers.run(settings.parallelism ?: DOWNLOADS)` in graph order. Workers find the cursor taken or behind and call `newPass()`: up to 3 concurrent decompressors (zstd windows up to 128 MiB) and O(layers x archive size) work.

**Failure scenario.** `ImageOperations.copy(ImageArchive.open(Path.of("img.tar.zst")).image().source(), layoutDir, ref)` with 20 layers in a 2 GiB zstd archive decompresses the archive about 20 times.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F12` (commit `8b01c94`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/ArchiveCopyPassesTest.kt`.

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.image.Transfers
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.ints.shouldBeZero
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** A registry-less copy out of a compressed archive should read it in archive order, in one pass, like push does. */
@Timeout(60)
class ArchiveCopyPassesTest {
    @AfterEach
    fun close() {
        withClue("transfer threads left") { Transfers.alive.get().shouldBeZero() }
    }

    @Test
    fun `copying a compressed archive into a layout reads it once more, not once per blob`(@TempDir dir: Path) {
        val layers = (1..6).map { ImageBuilder.layer("layer-$it") }
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = layers)
        val archive = Files.write(
            Files.createTempFile(dir, "archive", ".tar.zst"),
            ArchiveBuilder.tar(ArchiveBuilder.oci(Saved(image, "app:v1")), Compression.ZSTD),
        )
        ImageArchive.open(archive).use { opened ->
            val source = opened.source()
            val before = opened.passCount
            val result = ImageOperations.copy(source, dir.resolve("layout"), ImageReference.parse("app:v1"))
            result.digest shouldBe image.digest
            // push of the same source continues a single pass (see ArchiveTransferTest); copy should too
            withClue("passes started by copy (before: $before)") { (opened.passCount - before) shouldBeLessThanOrEqual 1 }
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.ArchiveCopyPassesTest'
AssertionFailedError: passes started by copy (before: 1)
5 should be <= 1
```

**Suggested fix.** Handle `ArchiveImageSource` (and `DaemonImageSource.archiveSource`) in the companion copy/export as push does: sort by archive ordinal and use parallelism 1 when the archive is not random-access.

**Verification verdict.** 2/3 upheld (minor). Upholders confirmed the missing ordering/parallelism cap and the documented single-pass design for push; the dissenter argued the ImageArchive KDoc documents per-blob re-reads for non-push use and that this is a performance gap, not a defect.

<a id="f15"></a>
#### F15: Corrupt zstd data escapes as io.airlift MalformedInputException (RuntimeException) instead of CorruptArchiveException

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/TarContent.kt:256`

**Defect.** aircompressor's `ZstdJavaInputStream` reports corrupt frames and checksums with `MalformedInputException extends RuntimeException`. `TarContent.readError` passes it through (`else -> e`, line 256); `ImageArchive.verifyLayers` catches only `ClosedByInterruptException`/`IOException` (lines 225-229); `open(InputStream)` catches only `IOException` around the decompressing copy (line 577). The documented `@throws CorruptArchiveException` on `open`/`verify` is violated; callers catching `KircException` miss it.

**Failure scenario.** `docker save app | zstd > app.tar.zst` with one byte flipped: `ImageArchive.open(Path)` or `open(InputStream)` throws `MalformedInputException: ...` out of `open`.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F15` (commit `efdec36`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/CorruptZstdArchiveTest.kt`.
Note: The verifyLayers/push diff-id path is not covered by the test.

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.file.Path

/** A zstd archive whose compressed bytes are corrupt is a malformed archive, not a raw decoder error. */
class CorruptZstdArchiveTest {
    private fun corruptZstdArchive(): ByteArray {
        val image = ImageBuilder.image(Platform("linux", "amd64"))
        val bytes = ArchiveBuilder.compress(ArchiveBuilder.tar(ArchiveBuilder.docker25(Saved(image, "app:v1"))), Compression.ZSTD)
        // flip one byte in the middle of the compressed data, like bit rot in `docker save app | zstd > app.tar.zst`
        val middle = bytes.size / 2
        bytes[middle] = (bytes[middle].toInt() xor 0xff).toByte()
        return bytes
    }

    @Test
    fun `a corrupt zstd archive file throws CorruptArchiveException`(@TempDir dir: Path) {
        val path = ArchiveBuilder.write(dir, "app.tar.zst", corruptZstdArchive())
        shouldThrow<CorruptArchiveException> { ImageArchive.open(path).use { it.verify() } }
    }

    @Test
    fun `a corrupt zstd archive stream throws CorruptArchiveException`() {
        shouldThrow<CorruptArchiveException> { ImageArchive.open(ByteArrayInputStream(corruptZstdArchive())).use { it.verify() } }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.CorruptZstdArchiveTest'
file: Expected exception CorruptArchiveException but a MalformedInputException was thrown instead. (Bit stream is not fully consumed: offset=408)
stream: Expected exception CorruptArchiveException but a MalformedInputException was thrown instead. (Bad checksum ...: offset=1069)
```

**Suggested fix.** Map `MalformedInputException` (and decoder IAE/ISE) to `CorruptArchiveException` in `readError`, `verifyLayers` and `open(InputStream)`, or have `Compression.decompress` return a wrapper that converts decoder runtime exceptions to IOException.

**Verification verdict.** 3/3 upheld (2 minor, 1 major). All verified with javap that the exception is a RuntimeException and that none of the three sites maps it.

<a id="f16"></a>
#### F16: ImageArchive.blob drains and hashes the rest of the blob when the reader fails or is cancelled

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/ImageArchive.kt:145`

**Defect.** `DigestingInputStream(content.open(entry), digest, entry.size).use { reader.read(it) }` always calls `close()`, which drains and verifies the rest even when `reader.read` threw. `DigestStreams` documents `abort()` for cancellation and `BlobInputStream`/`RegistryClient.blob(reader)` do abort on failure. A reader exception with a cleared interrupt flag (e.g. an interrupted HTTP send) makes the rest of the blob be read, decompressed (for compressed archives) and hashed before the exception propagates.

**Failure scenario.** `SuspendingImageArchive.blob(layerDigest) { input -> uploadSomewhere(input) }` on a 3 GiB layer of a `docker save | gzip` archive; cancellation waits until ~3 GiB are decompressed and hashed.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F16` (commit `b7ab890`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/ImageArchiveBlobAbortTest.kt`.

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * F16: when the reader of [ImageArchive.blob] fails or is cancelled, the rest of the blob must be abandoned, not drained
 * and hashed by `close()`. The tail of the blob is corrupted, so a drain shows up as a suppressed
 * DigestMismatchException on the reader's exception.
 */
class ImageArchiveBlobAbortTest {
    @Test
    fun `a reader that is interrupted does not make blob drain and verify the rest`(@TempDir dir: Path) {
        val image = ImageBuilder.image(Platform("linux", "amd64"))
        val entries = ArchiveBuilder.oci(Saved(image, "app:v1"))
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single()
        val bytes = entries.getValue(ArchiveBuilder.blob(layer.digest)).copyOf()
        bytes[bytes.size - 9] = (bytes[bytes.size - 9] + 1).toByte()
        entries[ArchiveBuilder.blob(layer.digest)] = bytes
        val file = ArchiveBuilder.write(dir, "image.tar", ArchiveBuilder.tar(entries))

        ImageArchive.open(file).use { archive ->
            val thrown = shouldThrow<InterruptedException> {
                archive.blob(layer.digest) { input ->
                    input.read()
                    // e.g. a blocking HTTP send of the upload was interrupted by cancellation (flag cleared)
                    throw InterruptedException("cancelled")
                }
            }
            // On current code use {} calls close(), which reads the rest of the blob, hashes it and fails the
            // digest check: proof the remaining content was drained after the reader gave up.
            thrown.suppressed.toList().shouldBeEmpty()
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.ImageArchiveBlobAbortTest'
AssertionFailedError: List should be empty but has 1 elements, first being: DigestMismatchException: digest mismatch: expected sha256:4221586f..., got sha256:5853273e...
```

**Suggested fix.** Use try/catch/finally: on a reader exception call `abort()` and rethrow; on success call `close()` to keep drain-and-verify for readers that stop early.

**Verification verdict.** 3/3 upheld (minor). All noted the sister API `RegistryClient.blob(reader)` documents abort-on-throw and this call site is the outlier.

<a id="f17"></a>
#### F17: CompressingInputStream.close() never ends the compressor, so gzip's native Deflater is held until GC on every aborted or retried conversion

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/CompressingInputStream.kt:39`

**Defect.** The compressor (a `DeterministicGzipOutputStream` owning a zlib `Deflater`) is closed only when `read()` reaches EOF. `close()` (line 39) only closes `input`, so a stream abandoned before EOF (upload failure, cancel, every retried PATCH, mount-denied fallback) keeps native memory until its Cleaner runs. `ArchiveWriter` explicitly calls `Compression.abort` for this; the pull-based counterpart does not.

**Failure scenario.** Pushing an archive with uncompressed layers through a flaky proxy that fails PATCHes: each attempt abandons a conversion stream holding about 256 KiB of native zlib state until the next full GC.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F17` (commit `1df361c`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/CompressingInputStreamCloseTest.kt`.

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.image.Compression
import io.kotest.assertions.throwables.shouldThrowAny
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.OutputStream
import kotlin.random.Random

class CompressingInputStreamCloseTest {
    @Test
    fun `close before EOF frees the gzip deflater`() {
        val data = Random(17).nextBytes(4 * Compression.BUFFER_SIZE)
        val stream = CompressingInputStream(ByteArrayInputStream(data), Compression.GZIP)
        // read a little, then abandon the stream before EOF (as an aborted or retried upload does)
        stream.read(ByteArray(16))
        stream.close()

        val field = CompressingInputStream::class.java.getDeclaredField("compressor").apply { isAccessible = true }
        val compressor = field.get(stream) as OutputStream
        // a closed or ended deflater rejects further input; one still holding its native zlib state accepts it
        shouldThrowAny { compressor.write(data, 0, 1024) }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.CompressingInputStreamCloseTest'
CompressingInputStreamCloseTest > close before EOF frees the gzip deflater FAILED
AssertionFailedError: Expected a throwable, but nothing was thrown.
```

**Suggested fix.** In `close()`, if not `finished`, call `compression.abort(compressor)` (keep the Compression in a field), then close `input` in `finally`.

**Verification verdict.** 3/3 upheld (minor). All agreed the omission is real; all noted the JDK Cleaner reclaims the memory at GC, so it is delayed release, not an unbounded leak.

<a id="f18"></a>
#### F18: Pass leaks its file stream when the decompressor constructor fails (e.g. a truncated gzip header)

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/TarContent.kt:263`

**Defect.** `Pass.tar` is initialised as `TarArchiveInputStream(compression.decompress(BufferedInputStream(Files.newInputStream(file), ...), ...))`. `GZIPInputStream`'s constructor reads the header eagerly; when it throws, the already opened file stream is never closed because the Pass is never constructed (`use {}` and `passes` never see it). In `open(entry)` the `newPass()` call is also outside the try block, so the raw IOException skips `readError`.

**Failure scenario.** `ImageArchive.open(path)` on a 5-byte partial download starting with `1f 8b`: `CorruptArchiveException` is thrown as documented, but the descriptor stays open until GC; on Windows the caller cannot delete or replace the file.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F18` (commit `b4acd3e`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/TarContentPassLeakTest.kt`.
Note: Linux-only test (reads /proc/self/fd).

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** A pass whose decompressor cannot be constructed must not leave the archive file open. */
class TarContentPassLeakTest {
    private fun openDescriptorsOf(file: Path): List<Path> {
        val target = file.toRealPath()
        return Files.list(Paths.get("/proc/self/fd")).use { fds ->
            fds.toList().mapNotNull { fd -> runCatching { Files.readSymbolicLink(fd) }.getOrNull() }.filter { it == target }
        }
    }

    @Test
    fun `opening a gzip archive with a truncated header closes the file`(@TempDir dir: Path) {
        assumeTrue(Files.isDirectory(Paths.get("/proc/self/fd")), "needs /proc/self/fd (Linux)")
        // gzip magic, method deflate, flags, then cut: GZIPInputStream's constructor fails reading the header
        val file = Files.write(dir.resolve("img.tar.gz"), byteArrayOf(0x1f, 0x8b.toByte(), 0x08, 0x00, 0x00))

        shouldThrow<CorruptArchiveException> { ImageArchive.open(file) }

        openDescriptorsOf(file).shouldBeEmpty()
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.TarContentPassLeakTest'
opening a gzip archive with a truncated header closes the file FAILED
AssertionFailedError: List should be empty but has 1 elements, first being: /tmp/junit-.../img.tar.gz
```

**Suggested fix.** Open the file stream first and construct the decompressor in a try block that closes the raw stream on any Throwable; wrap `newPass()` in `open()` with the same `readError` mapping.

**Verification verdict.** 3/3 upheld (minor). All confirmed the JDK constructor ends the Inflater but not the wrapped stream; the FileChannel cleaner limits the impact.

<a id="f22"></a>
#### F22: Response body reads in DockerDaemon skip IOException mapping: an interrupt surfaces as a plain IOException and a daemon that drops mid-stream as CorruptArchiveException

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/docker/DockerDaemon.kt:82`

**Defect.** `DockerEngineClient.request` maps IOExceptions only until the response headers are parsed. In `load(stream)`, `res.body.readAllBytes()` (line 82) blocks while the daemon imports; an interrupt there throws a raw `ClosedByInterruptException` and a disconnect a raw `EOFException`, not `InterruptedException`/`NetworkException`. In `source()`, `ImageArchive.open` turns a mid-save disconnect (`unexpected EOF inside HTTP chunk`) into `CorruptArchiveException`.

**Failure scenario.** (1) A Java caller interrupts `daemon.load(stream)` while the daemon is importing and gets `ClosedByInterruptException`. (2) dockerd restarts during `daemon.source(ref)`; the caller concludes the image is corrupt instead of retrying a NetworkException.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F22` (commit `e5c23d9`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/docker/DockerDaemonBodyErrorMappingTest.kt`.
Note: Side observation: with a Content-Length response that drops early, `BoundedInputStream` returns -1 and load() treats the truncated body as success (not tested). F27 overlaps with case (1).

```kotlin
package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Response bodies read by [DockerDaemon] after [DockerEngineClient.request] returned bypass the IOException mapping:
 * an interrupt during the body read surfaces as a raw IOException (ClosedByInterruptException) instead of
 * InterruptedException, and a daemon that drops mid-stream surfaces as a raw EOFException / CorruptArchiveException
 * instead of NetworkException.
 */
class DockerDaemonBodyErrorMappingTest {
    /** Serves exactly one connection: drains the request, lets [respond] write the response, then closes. */
    private fun serveOnce(socketPath: Path, respond: (OutputStream) -> Unit): Pair<ServerSocketChannel, Thread> {
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(socketPath))
        }
        val thread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { ch ->
                    val input = Channels.newInputStream(ch).bufferedReader(Charsets.ISO_8859_1)
                    var chunked = false
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.equals("Transfer-Encoding: chunked", ignoreCase = true)) chunked = true
                    }
                    if (chunked) {
                        while (true) {
                            val size = (input.readLine() ?: break).trim().toInt(16)
                            if (size == 0) {
                                input.readLine()
                                break
                            }
                            repeat(size) { input.read() }
                            input.readLine()
                        }
                    }
                    val out = Channels.newOutputStream(ch)
                    respond(out)
                    out.flush()
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        return server to thread
    }

    @Test
    fun `interrupt while load reads the progress stream surfaces as InterruptedException`(@TempDir dir: Path) {
        val socketPath = dir.resolve("d.sock")
        val release = CountDownLatch(1)
        val (server, serverThread) = serveOnce(socketPath) { out ->
            // headers + one progress chunk, then hold the stream open like a daemon still importing
            val progress = "{\"stream\":\"Loading layer\"}\n"
            out.write(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n${progress.length.toString(16)}\r\n$progress\r\n"
                    .encodeToByteArray(),
            )
            out.flush()
            release.await(30, TimeUnit.SECONDS)
        }
        val failure = AtomicReference<Throwable>()
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                val caller = Thread.ofVirtual().start {
                    try {
                        daemon.load(ByteArrayInputStream(byteArrayOf(1, 2, 3)))
                    } catch (t: Throwable) {
                        failure.set(t)
                    }
                }
                // wait until the caller is blocked inside the body read (past DockerEngineClient.request)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (caller.stackTrace.none { it.methodName == "readAllBytes" }) {
                    check(System.nanoTime() < deadline) { "caller never reached readAllBytes" }
                    Thread.onSpinWait()
                }
                caller.interrupt()
                caller.join(10_000)
            }
        } finally {
            release.countDown()
            server.close()
            serverThread.interrupt()
        }
        failure.get().shouldNotBeNull().shouldBeInstanceOf<InterruptedException>()
    }

    @Test
    fun `daemon dropping the connection mid load stream surfaces as NetworkException`(@TempDir dir: Path) {
        val socketPath = dir.resolve("d.sock")
        val (server, serverThread) = serveOnce(socketPath) { out ->
            // announces a 0x100-byte chunk but only sends a few bytes, then closes
            out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n100\r\n{\"stream\":".encodeToByteArray())
        }
        var failure: Throwable? = null
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                try {
                    daemon.load(ByteArrayInputStream(byteArrayOf(1, 2, 3)))
                } catch (t: Throwable) {
                    failure = t
                }
            }
        } finally {
            server.close()
            serverThread.interrupt()
        }
        failure.shouldNotBeNull().shouldBeInstanceOf<NetworkException>()
    }

    @Test
    fun `daemon dropping the connection mid save surfaces as NetworkException, not CorruptArchiveException`(@TempDir dir: Path) {
        val socketPath = dir.resolve("d.sock")
        val tarBytes = ByteArrayOutputStream().also { out ->
            ImageOperations.export(
                ImageBuilder.image(Platform("linux", "amd64")).source(),
                ImageReference.parse("alpine:3.21"),
                out,
                ArchiveFormat.DOCKER_25,
            )
        }.toByteArray()
        val (server, serverThread) = serveOnce(socketPath) { out ->
            // announce the full archive as one chunk, send only half of it, then drop the connection
            out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n${tarBytes.size.toString(16)}\r\n".encodeToByteArray())
            out.write(tarBytes, 0, tarBytes.size / 2)
        }
        var failure: Throwable? = null
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                try {
                    daemon.source(ImageReference.parse("alpine:3.21")).close()
                } catch (t: Throwable) {
                    failure = t
                }
            }
        } finally {
            server.close()
            serverThread.interrupt()
        }
        failure.shouldNotBeNull().shouldBeInstanceOf<NetworkException>()
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.docker.DockerDaemonBodyErrorMappingTest'
3 tests completed, 3 failed
- interrupt during load progress read: expected InterruptedException but was java.nio.channels.ClosedByInterruptException
- drop mid load stream: expected NetworkException but was java.io.EOFException: unexpected EOF inside HTTP chunk
- drop mid save: expected NetworkException but was CorruptArchiveException: cannot decompress the archive (NONE): unexpected EOF inside HTTP chunk
```

**Suggested fix.** Wrap body consumption in `load()`/`source()` with the same mapping `request()` uses (interrupt -> InterruptedException, other IOException -> NetworkException); for `source()` wrap `res.body` so transport failures surface as NetworkException before `ImageArchive.open` classifies them.

**Verification verdict.** 3/3 upheld (minor). All confirmed the unwrapped body stream and the documented contract (InterruptedException never wrapped, NetworkException for connection failures).

<a id="f23"></a>
#### F23: DockerConfigCredentialProvider.reload() is undone by a lookup already in progress, caching stale credentials for a full TTL

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/docker/DockerConfigCredentialProvider.kt:63`

**Defect.** With `cacheTtl` set, `credentials()` reads `configs()` (possibly the pre-reload copy), runs a lookup (up to the 30 s helper timeout) and then unconditionally stores the result (lines 60-64). `configs()` does the same with `configs.set(...)` (lines 76-77). `reload()` only clears the maps, so an in-flight lookup writes its stale value back afterwards, breaking "the next lookup reads everything again".

**Failure scenario.** cacheTtl = 10 min; thread A is in a slow credential helper when the user runs `docker login` and the app calls `reload()`. A stores the old, revoked credentials; every lookup returns them for 10 minutes, including the re-ask after a 401.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F23` (commit `72ee942`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/docker/DockerConfigCredentialProviderReloadRaceTest.kt`.

```kotlin
package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.model.Registry
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.CompletableFuture

/**
 * F23: a lookup that started before [DockerConfigCredentialProvider.reload] writes its stale result back into the
 * cache afterwards, so the reload is undone for the whole TTL.
 */
@Timeout(60)
@DisabledOnOs(OS.WINDOWS)
class DockerConfigCredentialProviderReloadRaceTest {
    @TempDir
    lateinit var dir: Path

    private fun basic(user: String) = Credentials.Basic(user, "$user-pass")

    @Test
    fun `reload is not undone by a lookup that was already in progress`() {
        val bin = Files.createDirectories(dir.resolve("bin"))
        val started = bin.resolve("started")
        val release = bin.resolve("release")
        // a credential helper that answers the old credentials, but only once the test releases it
        val script = bin.resolve("docker-credential-gate")
        Files.writeString(
            script,
            """
            |#!/bin/sh
            |dir=${'$'}(cd "${'$'}(dirname "${'$'}0")" && pwd)
            |input=${'$'}(cat)
            |touch "${'$'}dir/started"
            |while [ ! -f "${'$'}dir/release" ]; do sleep 0.02; done
            |printf '{"ServerURL":"%s","Username":"old","Secret":"old-pass"}\n' "${'$'}input"
            |
            """.trimMargin(),
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))

        val home = dir.resolve("home")
        val configFile = home.resolve(".docker/config.json")
        DockerConfig.builder().credHelper("ghcr.io", "gate").build().write(configFile)

        val provider = DockerConfigCredentialProvider.builder()
            .environment(mapOf("PATH" to bin.toString()))
            .homeDirectory(home)
            .cacheTtl(Duration.ofMinutes(10))
            .build()
        val registry = Registry("ghcr.io")

        // thread A starts a lookup with the old config; the helper is now running
        val inFlight = CompletableFuture.supplyAsync { provider.credentials(registry) }
        while (!Files.exists(started)) Thread.onSpinWait()

        // `docker login ghcr.io` with a new token, then the application reloads
        DockerConfig.of("ghcr.io", basic("new")).write(configFile)
        provider.reload()

        // the in-flight lookup finishes with the old credentials
        Files.createFile(release)
        inFlight.get() shouldBe Credentials.Basic("old", "old-pass")

        // documented: after reload the next lookup reads everything again
        provider.credentials(registry) shouldBe basic("new")
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.docker.DockerConfigCredentialProviderReloadRaceTest'
AssertionFailedError: expected:<Basic(username=new, password=****)> but was:<Basic(username=old, password=****)>
```

**Suggested fix.** Version the cache: `reload()` increments an `AtomicLong` generation; capture it before reading/looking up and store only if unchanged. Same for the `configs` reference.

**Verification verdict.** 3/3 upheld (minor). All confirmed the unconditional write-back and the KDoc thread-safety claim; impact bounded by the opt-in TTL.

<a id="f24"></a>
#### F24: SuspendingDockerDaemon.source() leaks the DaemonImageSource and its full-image spool file when the coroutine is cancelled after the blocking call produced it

- **Severity:** minor
- **Module:** kirc-coroutines
- **Location:** `kirc-coroutines/src/main/kotlin/de/cmdjulian/kirc/coroutines/SuspendingDockerDaemon.kt:26`

**Defect.** `source(image) = threads.onVirtualThread { blocking.source(image) }` uses `runInterruptible`, i.e. `withContext`, whose prompt cancellation discards a value returned after the job was cancelled. `DockerDaemon.source()` spools the whole `docker save` stream into a temp file deleted only by `DaemonImageSource.close()`. The module guards exactly this in `SuspendingImageArchive.openWith` (AtomicReference + close in catch), but not here.

**Failure scenario.** `withTimeout(30.seconds) { daemon.source(ref) }` with a multi-GB image where the timeout lands after spooling (during manifest parsing or just before resumption): `/tmp/kirc-archive-*.tar` stays on disk, repeated on every such cancel.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F24` (commit `e074ff0`), test `kirc-coroutines/src/test/kotlin/de/cmdjulian/kirc/coroutines/SuspendingDockerDaemonTest.kt`.

```kotlin
package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.archive.ArchiveBuilder
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.spoolFiles
import de.cmdjulian.kirc.tempFileDirectory
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/** Cancellation of the coroutine daemon facade must not leak the spooled `docker save` archive. */
@Timeout(60)
class SuspendingDockerDaemonTest {
    @Test
    fun `a cancellation that discards the opened source deletes its spool file`() {
        val image = ImageBuilder.image(Platform("linux", "amd64"), docker = true)
        val tar = ArchiveBuilder.tar(ArchiveBuilder.legacy(Saved(image, "app:v1")))
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).apply { soTimeout = 10_000 }
        val serverThread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { sock ->
                    sock.soTimeout = 10_000
                    val input = sock.inputStream.bufferedReader()
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    sock.outputStream.apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/x-tar\r\nContent-Length: ${tar.size}\r\n\r\n".encodeToByteArray())
                        write(tar)
                        flush()
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        val spooled = spoolFiles()
        val base = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val cancelled = AtomicBoolean()
        lateinit var job: Job
        // The caller's dispatcher: the resumption after the blocking call returned is dispatched from the facade's
        // virtual thread. The job is cancelled exactly then, i.e. after DockerDaemon.source() produced the source
        // (a withTimeout or a parent cancel landing at that moment), so withContext discards the returned value.
        val caller = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (Thread.currentThread().isVirtual && cancelled.compareAndSet(false, true)) job.cancel()
                base.dispatch(context, block)
            }
        }
        try {
            SuspendingDockerDaemon.connect("tcp://127.0.0.1:${server.localPort}").use { daemon ->
                runBlocking {
                    job = launch(caller, start = CoroutineStart.LAZY) {
                        daemon.source(ImageReference.parse("app:v1")).close()
                    }
                    job.start()
                    job.join()
                }
            }
            withClue("the cancellation landed after the source was opened") { cancelled.get().shouldBeTrue() }
            withClue("the job was cancelled") { job.isCancelled.shouldBeTrue() }
            withClue("spool files left") { (spoolFiles() - spooled).shouldBeEmpty() }
        } finally {
            (spoolFiles() - spooled).forEach { Files.deleteIfExists(tempFileDirectory.resolve(it)) }
            base.close()
            server.close()
            serverThread.interrupt()
        }
    }
}
```

```
$ ./gradlew :kirc-coroutines:test --tests 'de.cmdjulian.kirc.coroutines.SuspendingDockerDaemonTest'
AssertionFailedError: spool files left
Set should be empty but has 1 elements, first being: "kirc-archive-10654732316175221677.tar"
```

**Suggested fix.** Copy `SuspendingImageArchive.openWith`: capture the produced source in an `AtomicReference` and close it in a catch block before rethrowing.

**Verification verdict.** 3/3 upheld (2 minor, 1 major). All confirmed prompt cancellation discards the result and no other cleanup deletes the spool; the window is narrow but each hit leaks a full image.

<a id="f25"></a>
#### F25: ReactiveImageArchive.open() closes the archive's own scheduler if downstream cancels after receiving the value (next(), take(1), blockFirst())

- **Severity:** minor
- **Module:** kirc-reactor
- **Location:** `kirc-reactor/src/main/kotlin/de/cmdjulian/kirc/reactor/ReactiveImageArchive.kt:117`

**Defect.** The private `open()` uses `doFinally { ON_COMPLETE -> Unit; ON_ERROR -> threads.shutdown(); else -> threads.close() }`. `MonoNext`, `FluxTake(1)` and `BlockingFirstSubscriber` cancel upstream when the value arrives, before onComplete; `FluxDoFinally` runs once with CANCEL and closes the scheduler. The subscriber still receives the archive, whose `metadata()`/`blob()`/`verify()` then fail with `IllegalStateException("the facade is closed")`, contrary to the KDoc (the archive owns the scheduler once delivered).

**Failure scenario.** `ReactiveImageArchive.open(path).flux().blockFirst()!!.metadata().block()` throws `IllegalStateException("the facade is closed")` on a just-opened archive.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F25` (commit `3873a65`), test `kirc-reactor/src/test/kotlin/de/cmdjulian/kirc/reactor/ReactiveImageArchiveOpenCancelTest.kt`.

```kotlin
package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.TestImage
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import reactor.core.publisher.Flux
import java.nio.file.Path

/**
 * An archive handed to a subscriber that cancels upstream on receiving it (`next()`, `take(1)`, `blockFirst()`) is
 * owned by that subscriber and must stay usable: its scheduler must not be closed by the CANCEL that follows the value.
 */
@Timeout(60)
class ReactiveImageArchiveOpenCancelTest {
    private val registry = FakeRegistry()
    private val client: ReactiveRegistryClient = registry.client { }.reactive()
    private val amd64 = Platform("linux", "amd64")

    @AfterEach
    fun close() {
        client.close()
        registry.close()
    }

    private fun export(dir: Path): Pair<Path, TestImage> {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val file = dir.resolve("app.tar")
        client.images().export(registry.reference("app:v1"), file).block()
        return file to image
    }

    @Test
    fun `an archive received via blockFirst is usable`(@TempDir dir: Path) {
        val (file, image) = export(dir)
        ReactiveImageArchive.open(file).flux().blockFirst()!!.use { archive ->
            withClue("metadata of a just-opened archive") { archive.metadata().block()!!.manifest.digest shouldBe image.digest }
        }
    }

    @Test
    fun `an archive received via next() is usable`(@TempDir dir: Path) {
        val (file, image) = export(dir)
        Flux.from(ReactiveImageArchive.open(file)).next().block()!!.use { archive ->
            withClue("metadata of a just-opened archive") { archive.metadata().block()!!.manifest.digest shouldBe image.digest }
        }
    }
}
```

```
$ ./gradlew :kirc-reactor:test --tests 'de.cmdjulian.kirc.reactor.ReactiveImageArchiveOpenCancelTest'
2 tests completed, 2 failed
AssertionFailedError: metadata of a just-opened archive / the facade is closed
Caused by: java.lang.IllegalStateException: the facade is closed at VirtualThreadScheduler.mono$lambda$0(VirtualThreadScheduler.kt:42)
```

**Suggested fix.** Base scheduler ownership on emission: set an `emitted` flag in `doOnNext` and close on CANCEL only if nothing was emitted (reconcile with F26).

**Verification verdict.** 3/3 upheld (minor). All verified the operator order in the Reactor sources; plain `block()`, `usingWhen` and `awaitSingle` are unaffected.

<a id="f26"></a>
#### F26: An archive opened just as the subscription is cancelled can be dropped rather than discarded, leaking the archive and its spool file

**Resolution.** `ed5b822` closes an archive whose subscription was cancelled before it was emitted, which is what the
rewritten test covers. The original scenario, a subscriber disposing from a downstream `doOnNext` so that Reactor drops
the already-emitted value to `Hooks.onNextDropped`, cannot be fixed in the facade. From upstream it looks the same as
`next()`/`take(1)`/`blockFirst()`, where the subscriber did receive the archive and owns it (F25). Closing in that case
would bring F25 back, and the per-subscription drop hook is internal to Reactor and lives in the subscriber's context.
The class KDoc of `ReactiveImageArchive` now documents this and names the safe patterns (`Mono.usingWhen`, or closing
dropped archives in `Hooks.onNextDropped`). The original reproducer still fails, as expected.

- **Severity:** minor
- **Module:** kirc-reactor
- **Location:** `kirc-reactor/src/main/kotlin/de/cmdjulian/kirc/reactor/ReactiveImageArchive.kt:120`

**Defect.** The KDoc says an archive opened for a disposed subscription is closed "(Reactor discards it)" via `doOnDiscard(AutoCloseable)`. Reactor discards only if the cancel reached `MonoSubscriber.complete` before its state check. Otherwise the value travels downstream and a cancelled `LambdaMonoSubscriber` or `FluxTimeout` calls `Operators.onNextDropped`, which never runs the discard hook. Meanwhile doFinally(CANCEL) closed only the scheduler, so `ImageArchive.close()` (and the spool-file delete for `open(InputStream)`) never runs.

**Failure scenario.** `ReactiveImageArchive.open(hugeInputStream).timeout(30.seconds).subscribe(...)` where spooling ends as the timeout fires: the multi-GB `kirc-archive-*.tar` stays in tmpdir.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F26` (commit `2fc349f`), test `kirc-reactor/src/test/kotlin/de/cmdjulian/kirc/reactor/ReactiveImageArchiveDroppedTest.kt`.

```kotlin
package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.spoolFiles
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import reactor.core.Disposable
import reactor.core.publisher.Hooks
import java.io.FilterInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * F26: an archive whose subscription is cancelled after the value left the opening call (e.g. a `timeout` firing just
 * as spooling ends) is dropped by the downstream operator (`Operators.onNextDropped`), not discarded, so nobody closes
 * it and the spool file of `open(InputStream)` stays.
 */
@Timeout(60)
class ReactiveImageArchiveDroppedTest {
    private val registry = FakeRegistry()
    private val client = registry.client().reactive()
    private val dropped = CopyOnWriteArrayList<Any>()

    @AfterEach
    fun close() {
        Hooks.resetOnNextDropped()
        dropped.filterIsInstance<AutoCloseable>().forEach { it.close() }
        client.close()
        registry.close()
    }

    @Test
    fun `an archive opened as the subscription is disposed is closed and its spool file deleted`(@TempDir dir: Path) {
        val image = ImageBuilder.image(Platform("linux", "amd64"))
        registry.put("app", image, "v1")
        val file = dir.resolve("app.tar")
        client.images().export(registry.reference("app:v1"), file).block()
        val spooled = spoolFiles()

        val droppedLatch = CountDownLatch(1)
        Hooks.onNextDropped {
            dropped += it
            droppedLatch.countDown()
        }
        val subscribed = CountDownLatch(1)
        val input = object : FilterInputStream(Files.newInputStream(file)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                subscribed.await()
                return super.read(b, off, len)
            }
        }
        val subscription = AtomicReference<Disposable>()
        val received = CopyOnWriteArrayList<ReactiveImageArchive>()

        subscription.set(
            ReactiveImageArchive.open(input)
                // the cancel arrives once the archive is on its way downstream, as a timeout firing at that moment does
                .doOnNext { subscription.get().dispose() }
                .subscribe { received += it },
        )
        subscribed.countDown()

        withClue("the archive was opened and then dropped downstream") { droppedLatch.await(20, TimeUnit.SECONDS).shouldBeTrue() }
        received.shouldBeEmpty()
        withClue("the spool file of the dropped archive is deleted") { (spoolFiles() - spooled).shouldBeEmpty() }
    }
}
```

```
$ ./gradlew :kirc-reactor:test --tests 'de.cmdjulian.kirc.reactor.ReactiveImageArchiveDroppedTest'
AssertionFailedError: the spool file of the dropped archive is deleted
Set should be empty but has 1 elements, first being: "kirc-archive-2415556256066506946.tar"
(Hooks.onNextDropped received the opened archive)
```

**Suggested fix.** Track the produced archive (AtomicReference in `doOnNext`/`map`) and close it in doFinally on CANCEL if onComplete never reached downstream; reconcile with F25.

**Verification verdict.** 3/3 upheld (minor). All verified the drop path in reactor-core 3.9.0 and that `onNextDropped` bypasses discard; narrow timing window.

<a id="f27"></a>
#### F27: Interrupts hitting NIO channels surface as ClosedByInterruptException instead of InterruptedException (confirmed only for the Docker socket read)

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/docker/DockerDaemon.kt:82`

**Defect.** Claimed for several channel-backed call sites (`RegistryClient.blob(..., Path)` at RegistryClient.kt:359, `OciLayout.writeAtomically`, `BlobSource.of(path)`, `DockerDaemon.load`, `DockerConfig.loadOrNull`). Reproduction showed `Files.newOutputStream`/`Files.readAllBytes` ignore interrupts on JDK 25/26, so the file-write and config-read parts do not reproduce. Confirmed: `DockerDaemon.load` reads `res.body.readAllBytes()` (line 82) outside `request()`'s mapping, so an interrupt there throws a raw `ClosedByInterruptException`; in the coroutine facade a non-Cancellation exception wins as root cause.

**Failure scenario.** A blocking caller interrupts `daemon.load(stream)` while the daemon is answering; it gets `ClosedByInterruptException`. Under `withTimeoutOrNull`, the IOException is rethrown instead of returning null.

**Reproduction.** Status: failing test (socket half only).
Branch `scratch/bug-sweep-F27` (commit `27efbd6`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/docker/DockerDaemonInterruptTest.kt`.

```kotlin
package de.cmdjulian.kirc.docker

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * F27: an interrupt that lands while [DockerDaemon.load] reads the daemon's answer (`res.body.readAllBytes()` on a
 * `SocketChannel` stream) surfaces as `ClosedByInterruptException` instead of `InterruptedException`, although
 * `KircException` promises that `InterruptedException` is never wrapped and [DockerEngineClient.request] maps it for
 * the request itself. In the coroutine facade this turns a cancellation/timeout into an IOException failure.
 */
@Timeout(30)
class DockerDaemonInterruptTest {
    @Test
    fun `an interrupt while reading the load response is an InterruptedException`(@TempDir dir: Path) {
        val socketPath = dir.resolve("docker.sock")
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply { bind(UnixDomainSocketAddress.of(socketPath)) }
        val release = CountDownLatch(1)
        val daemonThread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { ch ->
                    val input = Channels.newInputStream(ch).bufferedReader()
                    input.readLine()
                    var chunked = false
                    while (true) {
                        val header = input.readLine() ?: break
                        if (header.isEmpty()) break
                        if (header.equals("Transfer-Encoding: chunked", ignoreCase = true)) chunked = true
                    }
                    if (chunked) {
                        while (true) {
                            val size = (input.readLine() ?: break).trim().toInt(16)
                            if (size == 0) {
                                input.readLine()
                                break
                            }
                            repeat(size) { input.read() }
                            input.readLine()
                        }
                    }
                    // The status and headers arrive, the body never completes until the test is done.
                    val out = Channels.newOutputStream(ch)
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n{\"stream\":".encodeToByteArray())
                    out.flush()
                    release.await()
                }
            } catch (_: Throwable) {
                // server closed
            }
        }

        val failure = AtomicReference<Throwable>()
        val finished = CountDownLatch(1)
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                val caller = Thread.ofPlatform().start {
                    try {
                        daemon.load(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)))
                    } catch (t: Throwable) {
                        failure.set(t)
                    } finally {
                        finished.countDown()
                    }
                }
                // Wait until the caller is reading the response body in DockerDaemon.load (past request()).
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                while (caller.stackTrace.none { it.methodName == "readAllBytes" } && System.nanoTime() < deadline) {
                    Thread.onSpinWait()
                }
                caller.interrupt()
                finished.await(20, TimeUnit.SECONDS)
            }
        } finally {
            release.countDown()
            server.close()
            daemonThread.interrupt()
        }

        failure.get().shouldNotBeNull().shouldBeInstanceOf<InterruptedException>()
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.docker.DockerDaemonInterruptTest'
AssertionFailedError: java.nio.channels.ClosedByInterruptException is of type java.nio.channels.ClosedByInterruptException but expected java.lang.InterruptedException
	at ...DockerDaemonInterruptTest...(DockerDaemonInterruptTest.kt:101)
```

**Suggested fix.** Map `ClosedByInterruptException` (and non-timeout `InterruptedIOException`) to `InterruptedException` at the remaining channel call sites, starting with `DockerDaemon.load`/`errorOf`; `BlobSource.of(path)` and `TarContent` (direct `FileChannel.open`) are still candidates.

**Verification verdict.** 3/3 upheld (2 minor, 1 major) on the RegistryClient file path; reproduction showed that path does not throw on current JDKs and confirmed only the Docker socket read. Overlaps with F22 case (1).

<a id="f28"></a>
#### F28: ImageArchive.open(InputStream) reports every I/O failure of the input or the spool file as CorruptArchiveException

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/ImageArchive.kt:581`

**Defect.** The catch around `compression.decompress(buffered).copyTo(spool)` maps every non-interrupt IOException to `corrupt("cannot decompress the archive ...")`, including read failures of the input (broken network or daemon stream) and write failures of the spool file (ENOSPC, quota). `DockerDaemon.source` feeds the daemon response into it and documents NetworkException for daemon failures.

**Failure scenario.** The daemon connection resets halfway through `docker save`: the caller gets `CorruptArchiveException("cannot decompress the archive (NONE)")`. With a full /tmp, `open(stream)` throws CorruptArchiveException instead of an IOException.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F28` (commit `20d2231`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/ImageArchiveInputFailureTest.kt`.
Note: The ENOSPC case goes through the same catch but has no test.

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.types.shouldNotBeInstanceOf
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/** A failure to read the input stream is no malformed archive and must not surface as [CorruptArchiveException]. */
class ImageArchiveInputFailureTest {
    /** Serves [prefix], then fails like a dropped connection. */
    private class BrokenStream(prefix: ByteArray) : InputStream() {
        private val data = ByteArrayInputStream(prefix)

        override fun read(): Int = data.read().takeIf { it >= 0 } ?: throw IOException("connection reset")

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = data.read(b, off, len)
            if (n <= 0 && len > 0) throw IOException("connection reset")
            return n
        }
    }

    @Test
    fun `a broken input stream is not reported as a corrupt archive`() {
        val image = ImageBuilder.image(Platform("linux", "amd64"))
        val bytes = ArchiveBuilder.tar(ArchiveBuilder.docker25(Saved(image, "app:v1")), Compression.NONE)
        val error = runCatching { ImageArchive.open(BrokenStream(bytes.copyOf(1024))) }.exceptionOrNull()
        checkNotNull(error) { "open must fail on a broken stream" }
        error.shouldNotBeInstanceOf<CorruptArchiveException>()
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.ImageArchiveInputFailureTest'
AssertionFailedError: de.cmdjulian.kirc.CorruptArchiveException should not be of type de.cmdjulian.kirc.CorruptArchiveException
```

**Suggested fix.** Split the copy: map only decompressor/format errors to CorruptArchiveException; let IOExceptions from the raw input and the spool output propagate (or wrap input failures in NetworkException on the daemon path).

**Verification verdict.** 3/3 upheld (minor). All agreed ENOSPC and connection resets are misclassified; one noted "incomplete" in the KDoc arguably covers a truncated stream.

<a id="f29"></a>
#### F29: ReactiveRegistryClient.pages can lose the handle of a running fetch, so disposing the Flux does not interrupt that request

- **Severity:** minor
- **Module:** kirc-reactor
- **Location:** `kirc-reactor/src/main/kotlin/de/cmdjulian/kirc/reactor/ReactiveRegistryClient.kt:214`

**Defect.** `next()` calls `current.replace(fetch(last).subscribe(...))`. `subscribe()` schedules the fetch on a virtual thread and returns its Disposable afterwards. If the fetch completes first, its onNext calls `next()`, which subscribes page 2 and stores D2; the outer `replace` then overwrites D2 with the finished D1 (`Disposables.swap().replace` does not dispose the old value). Cancelling disposes only D1, so page 2's exchange keeps running, contrary to "disposing a subscription interrupts its thread".

**Failure scenario.** `tagPages(repo, 1)` against a fast local registry, subscriber requests unbounded and cancels after page 1; if the requester thread was descheduled, page 2's request keeps running after cancel (up to its timeout).

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F29` (commit `4b4c4ec`), test `kirc-reactor/src/test/kotlin/de/cmdjulian/kirc/reactor/PagesDisposeRaceTest.kt`.
Note: The race is forced with a `Schedulers.onScheduleHook` that runs the first task inline.

```kotlin
package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.client.Page
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.json
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.reactivestreams.Subscription
import reactor.core.publisher.BaseSubscriber
import reactor.core.scheduler.Schedulers
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * F29: `pages` stores the Disposable of a fetch only after `subscribe()` returned. When the fetch finishes before that
 * (fast registry, requesting thread descheduled), the next page's Disposable is overwritten by the finished one, so
 * cancelling the Flux no longer interrupts the running request of the next page.
 */
@Timeout(60)
class PagesDisposeRaceTest {
    private val hookKey = "pages-dispose-race"

    @AfterEach
    fun reset() {
        Schedulers.resetOnScheduleHook(hookKey)
    }

    @Test
    fun `cancelling tagPages aborts the running fetch of the next page even if the first fetch finished early`() {
        val page2Started = CountDownLatch(1)
        val page2Aborted = CountDownLatch(1)
        TestServer.http().use { server ->
            server.handler = { exchange ->
                val last = exchange.requestURI.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("last=") }?.substringAfter('=')
                if (last == null) {
                    exchange.json(200, """{"tags":["a"]}""", "Link" to "<${exchange.requestURI.rawPath}?n=1&last=a>; rel=\"next\"")
                } else {
                    page2Started.countDown()
                    // a slow page 2 (8 KiB of leading JSON whitespace, one byte per 50 ms, ~7 min): it only ends early
                    // if the client aborts the exchange
                    try {
                        exchange.sendResponseHeaders(200, 8192)
                        repeat(8192) {
                            exchange.responseBody.write(' '.code)
                            exchange.responseBody.flush()
                            Thread.sleep(50)
                        }
                    } catch (e: IOException) {
                        page2Aborted.countDown()
                        throw e
                    }
                }
            }
            val hosts = RegistryHosts.builder().endpoint(server.authority, server.base).build()
            RegistryClient.builder().registryHosts(hosts).build().reactive().use { client ->
                // Simulates the requesting thread being descheduled between scheduling page 1 and storing its
                // Disposable: the first scheduled task (the fetch of page 1) runs to completion before schedule()
                // (and thus subscribe()) returns. Later tasks run normally on the virtual threads.
                val first = AtomicBoolean(true)
                Schedulers.onScheduleHook(hookKey) { task ->
                    if (first.compareAndSet(true, false)) {
                        task.run()
                        Runnable { }
                    } else {
                        task
                    }
                }
                val repository = RepositoryRef(Registry(server.authority), Repository("a/b"))
                val gotFirst = CountDownLatch(1)
                val subscriber = object : BaseSubscriber<Page>() {
                    override fun hookOnSubscribe(subscription: Subscription) = requestUnbounded()

                    override fun hookOnNext(value: Page) {
                        gotFirst.countDown()
                    }
                }
                client.tagPages(repository, 1).subscribe(subscriber)
                withClue("page 1 received") { gotFirst.await(10, TimeUnit.SECONDS).shouldBeTrue() }
                withClue("page 2 requested") { page2Started.await(10, TimeUnit.SECONDS).shouldBeTrue() }

                subscriber.cancel()

                withClue("the registry saw the page-2 exchange aborted after cancel") {
                    page2Aborted.await(10, TimeUnit.SECONDS).shouldBeTrue()
                }
            }
        }
    }
}
```

```
$ ./gradlew :kirc-reactor:test --tests 'de.cmdjulian.kirc.reactor.PagesDisposeRaceTest'
cancelling tagPages aborts the running fetch of the next page even if the first fetch finished early() (11.3s)
AssertionFailedError: the registry saw the page-2 exchange aborted after cancel: false should equal true
```

**Suggested fix.** Place a per-fetch `Disposables.single()` into `current` before subscribing and `update` it with the subscription, or only replace when the stored disposable is the one this call created.

**Verification verdict.** 3/3 upheld (minor). All confirmed the ordering race in `MonoSubscribeOn`; narrow window, one extra un-aborted request.

<a id="f30"></a>
#### F30: Copy reports a source-registry error raised while opening the source blob (404, 401/403, 429) as a destination NetworkException, after retrying the PUT

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/image/Pusher.kt:106`

**Defect.** `Pusher.pushBlob` wraps the source as `SourceFailures(blobProgress.track(source.open(offset, length), offset), sourceFailure)`. `source.open` (SourceStreams.open) sends the source GET at once and throws `NotFoundException` etc. before `SourceFailures` or `Recording` exist, so `sourceFailure` stays null and `SourceStreams.failure` has nothing recorded. The opener runs inside the destination body supplier, so (see F40) the JDK wraps it into an IOException that HttpExecutor retries and maps to NetworkException. The same applies to `conversion.open` on archive pushes.

**Failure scenario.** `images.copy(src, dst)` where the source returns 404 for a layer: copy throws `NetworkException("PUT .../uploads/... failed: GET .../blobs/sha256:... 404 ...")` instead of `NotFoundException`; a 429 loses `retryAfter`.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F30` (commit `0fc9193`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/image/CopySourceErrorTest.kt`.
Note: The source-GET-once assertion did not run (type assertion failed first).

```kotlin
package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/** A source registry error while a copy opens a source blob is reported as that error, not as a destination failure. */
@Timeout(60)
class CopySourceErrorTest {
    @Test
    fun `a source blob that is gone fails the copy with not found, without retrying the destination upload`() {
        FakeRegistry().use { source ->
            FakeRegistry().use { destination ->
                val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(ImageBuilder.layer("small")))
                source.put("src", image, "v1")
                // the source registry lost the (small, monolithic PUT) layer, e.g. to garbage collection
                val layer = ImageManifest.parse(image.manifestBytes()).layers.single().digest
                source.blobs("src").remove(layer)

                source.client(destination) { maxAttempts(3) }.use { client ->
                    shouldThrow<NotFoundException> { client.images().copy(source.reference("src:v1"), destination.reference("dst:v1")) }
                }

                destination.blob("dst", layer).shouldBeNull()
                withClue("the missing source blob is requested once, not once per retry of the destination PUT") {
                    source.server.requests.filter { it.method == "GET" && it.path.endsWith(layer.toString()) }.shouldHaveSize(1)
                }
            }
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.image.CopySourceErrorTest'
Expected exception NotFoundException but a NetworkException was thrown instead.
  Caused by: NetworkException: PUT .../v2/dst/blobs/uploads/...: failed: GET .../v2/src/blobs/sha256:347a83d1...: 404: BLOB_UNKNOWN
  Caused by: java.io.IOException ...
  Caused by: NotFoundException: GET .../v2/src/blobs/sha256:347a83d1...: 404: BLOB_UNKNOWN
```

**Suggested fix.** Record open failures too: wrap `source.open` (and `conversion.open`) in Pusher with `sourceFailure.compareAndSet(null, e)` for non-interrupt exceptions, or have SourceStreams record `client.blob`/`blobRange` failures. Optionally stop HttpExecutor retrying IOExceptions whose cause chain contains a KircException from the body.

**Verification verdict.** 3/3 upheld (minor). All traced the open-before-wrapper ordering; cited Pusher.kt:184 is `markSupported`, corrected to the open at line 106. Same user-visible symptom as F40.

<a id="f31"></a>
#### F31: OciLayoutSink keeps a lock for every layout directory ever used in a static map that is never cleaned

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/image/OciLayout.kt:69`

**Defect.** `locks.computeIfAbsent(directory.toAbsolutePath().normalize()) { ReentrantLock() }` adds an entry to the companion `ConcurrentHashMap` on every `OciLayoutSink` construction (every pull/copy to a Path), even when the pull fails before writing. No code removes entries.

**Failure scenario.** A CI agent pulls each job into a fresh temp directory and deletes it afterwards; each pull leaves a permanent entry (about 200+ bytes), growing without bound until restart.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F31` (commit `1783af0`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/image/OciLayoutSinkLockLeakTest.kt`.

```kotlin
package de.cmdjulian.kirc.image

import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

class OciLayoutSinkLockLeakTest {
    private fun lockCount(): Int {
        val field = OciLayoutSink::class.java.getDeclaredField("locks")
        field.isAccessible = true
        return (field.get(null) as ConcurrentHashMap<*, *>).size
    }

    @Test
    fun `sinks for discarded directories do not leave lock entries behind`() {
        val before = lockCount()
        repeat(100) {
            val directory = Files.createTempDirectory("job")
            // a pull that fails before writing anything (e.g. NotFoundException) still constructs the sink
            ImageSink.ociLayout(directory)
            Files.delete(directory)
        }
        // every sink is unreachable and its directory gone, so the static lock map must not grow by one entry per job
        (lockCount() - before) shouldBeLessThanOrEqual 0
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.image.OciLayoutSinkLockLeakTest'
AssertionFailedError: 100 should be <= 0
```

**Suggested fix.** Hold the entry only while `finish()` runs (reference-counted, removed in `finally`), use a striped fixed-size lock array, or a `FileChannel.lock` on a lock file in the layout (which also covers other processes; see F57).

**Verification verdict.** 3/3 upheld (minor). All confirmed no removal; growth is slow (millions of directories to matter).

<a id="f32"></a>
#### F32: Reader.wrapInvalid does nothing because manifests and configs are parsed lazily, so a malformed manifest or config throws InvalidManifestException instead of CorruptArchiveException

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/ImageArchive.kt:515`

**Defect.** `ImageArchive.Reader.manifest/config` (lines 515-531) wrap only the construction of `ManifestResponse`/`ConfigResponse` in `wrapInvalid`. Both parse lazily; constructors only check size (already bounded) and digest, so the wrapper never catches anything. Parsing happens later in `collectAvailable`, `configsOf`, `metadata`, `graph`, `diffIds`, where `InvalidManifestException` escapes raw, contrary to `@throws CorruptArchiveException` on `open`, `metadata` and `verify`.

**Failure scenario.** An OCI-layout tar whose nested index blob is `{}` under its correct digest: `ImageArchive.open` throws `InvalidManifestException`. A config `{"architecture":5}` opens, but `metadata()`/`verify()`/push throw `InvalidManifestException` without the file name.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F32` (commit `ca8e640`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/ArchiveLazyParseCorruptTest.kt`.

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.throwables.shouldThrow
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * A malformed manifest or config blob inside an archive is documented to surface as [CorruptArchiveException]
 * (`ImageArchive.open` / `ArchiveImage.metadata`), but `Reader.wrapInvalid` only wraps the lazy-parsing constructors.
 */
class ArchiveLazyParseCorruptTest {
    private fun layout(blobs: Map<Digest, ByteArray>, root: Descriptor): LinkedHashMap<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        entries["oci-layout"] = """{"imageLayoutVersion":"1.0.0"}""".encodeToByteArray()
        entries["index.json"] = ImageIndex(MediaTypes.OCI_INDEX, listOf(root)).encode()
        blobs.forEach { (digest, bytes) -> entries[ArchiveBuilder.blob(digest)] = bytes }
        return entries
    }

    private fun write(dir: Path, entries: Map<String, ByteArray>): Path =
        ArchiveBuilder.write(dir, "image.tar", ArchiveBuilder.tar(entries, Compression.NONE))

    @Test
    fun `a malformed nested image index is a corrupt archive`(@TempDir dir: Path) {
        val bad = "{}".encodeToByteArray()
        val digest = Digest.of(bad)
        val path = write(dir, layout(mapOf(digest to bad), Descriptor(MediaTypes.OCI_INDEX, digest, bad.size.toLong())))

        shouldThrow<CorruptArchiveException> { ImageArchive.open(path).close() }
    }

    @Test
    fun `a malformed config blob is a corrupt archive`(@TempDir dir: Path) {
        val config = """{"architecture":5}""".encodeToByteArray()
        val configDigest = Digest.of(config)
        val manifest =
            ImageManifest(MediaTypes.OCI_MANIFEST, Descriptor(MediaTypes.OCI_CONFIG, configDigest, config.size.toLong()), emptyList())
                .encode()
        val manifestDigest = Digest.of(manifest)
        val path = write(
            dir,
            layout(
                mapOf(configDigest to config, manifestDigest to manifest),
                Descriptor(MediaTypes.OCI_MANIFEST, manifestDigest, manifest.size.toLong()),
            ),
        )

        ImageArchive.open(path).use { archive ->
            shouldThrow<CorruptArchiveException> { archive.metadata() }
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.ArchiveLazyParseCorruptTest'
2 tests completed, 2 failed
nested index: Expected exception CorruptArchiveException but a InvalidManifestException was thrown instead. (from ImageArchive.open)
config blob: Expected exception CorruptArchiveException but a InvalidManifestException was thrown instead. (from archive.metadata())
```

**Suggested fix.** Force parsing inside the wrapper (`ManifestResponse(...).also { it.parsed }`, same for config) and wrap the Resolver calls made from ImageArchive.

**Verification verdict.** 3/3 upheld (minor). All confirmed the lazy properties and dead wrapper; still a KircException, so only the subtype and message are wrong.

<a id="f33"></a>
#### F33: ImageArchive.verify() deduplicates layers by blob digest, so a second config listing a wrong diff id for a shared layer is never checked

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/ImageArchive.kt:158`

**Defect.** `verify()` is documented to check every layer of every image against "the diff id its config lists" but collects `layers.putIfAbsent(it.layer.digest, it)` (line 158), keeping only the first (layer, diffId) pair per blob. `ArchiveImageSource.plan` checks every pair, so pushing the second image fails on an archive `verify()` accepted.

**Failure scenario.** Images A and B share gzip layer L; B's config (self-consistent digest) lists a wrong diff id for L. `archive.verify()` passes; `push(ref, archive.image("B").source())` throws `DigestMismatchException("diff id mismatch ...")`.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F33` (commit `36e1008`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/ArchiveVerifySharedLayerTest.kt`.

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.TestLayer
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * F33: verify() deduplicates layers by blob digest, so the diff id a second image's config lists for a shared layer
 * is never checked, while pushing that image (which checks every (layer, diff id) pair) rejects it.
 */
class ArchiveVerifySharedLayerTest {
    @Test
    fun `verify checks the diff id every config lists for a shared layer`(@TempDir dir: Path) {
        val good = ImageBuilder.layer("shared", Compression.GZIP)
        val other = ImageBuilder.layer("other", Compression.GZIP)
        // same layer blob, but the second image's config claims the diff id of another layer
        val lying = TestLayer(good.bytes, other.diffId, good.mediaType, good.tar)
        val one = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(good))
        val two = ImageBuilder.image(Platform("linux", "arm64"), layers = listOf(lying))
        val tar = ArchiveBuilder.tar(ArchiveBuilder.oci(Saved(one, "one:v1"), Saved(two, "two:v1")))
        ImageArchive.open(ArchiveBuilder.write(dir, "image.tar", tar)).use { archive ->
            // what a push of image two checks (ArchiveImageSource.plan -> verifyLayers(diffIds(graph))): it fails
            val twoImage = archive.image("two:v1")
            shouldThrow<DigestMismatchException> {
                archive.verifyLayers(archive.diffIds(twoImage.graph()))
            }.message shouldContain "diff id"
            // so verify(), documented to check every layer of every image against the diff id its config lists, must too
            withClue("verify() accepted an archive whose image two push rejects") {
                shouldThrow<DigestMismatchException> { archive.verify() }.message shouldContain "diff id"
            }
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.ArchiveVerifySharedLayerTest'
AssertionFailedError: verify() accepted an archive whose image two push rejects
Expected exception de.cmdjulian.kirc.DigestMismatchException but no exception was thrown.
```

**Suggested fix.** Deduplicate by the (digest, diffId) pair (`LinkedHashSet<LayerDiffId>`), or group by digest, read each blob once and compare against every distinct diff id listed for it.

**Verification verdict.** 3/3 upheld (minor). All agreed push still catches the mismatch, so the impact is a false pass of the pre-flight check.

<a id="f35"></a>
#### F35: Writing the helper's stdin is outside the timeout and interrupt guarantees, so a helper that does not read stdin can block the caller forever

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/docker/CredentialHelper.kt:194`

**Defect.** `run()` writes the input with `process.outputStream.use { it.write(input) }` on the calling thread before computing the deadline and entering the polling loop. A blocking pipe write is neither covered by the timeout nor interruptible, and the `finally` that kills the process is never reached. The KDoc promises a helper that does not finish within the timeout, or whose caller is interrupted, is killed.

**Failure scenario.** On Windows (about 4 KiB JDK pipe buffer), `CredentialHelper.store(server, Credentials.IdentityToken(largeToken))` with a helper that blocks before reading stdin: the caller hangs forever, timeout and interrupt have no effect.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F35` (commit `77ea406`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/docker/CredentialHelperStdinBlockTest.kt`.
Note: Reproduced on Linux with a 1 MiB token and a helper running `exec sleep 60`.

```kotlin
package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.CredentialsException
import de.cmdjulian.kirc.auth.Credentials
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/**
 * F35: the stdin payload is written before the timeout- and interrupt-aware polling loop. A helper that is alive but
 * does not read stdin, given a payload larger than the OS pipe buffer, blocks the caller in FileOutputStream.write
 * forever: the timeout never fires, interrupting has no effect and the helper is never killed.
 */
@Timeout(60)
@DisabledOnOs(OS.WINDOWS)
class CredentialHelperStdinBlockTest {
    @TempDir
    lateinit var dir: Path

    // Far larger than any OS pipe buffer (64 KiB on Linux, 16-64 KiB on macOS, about 4 KiB on Windows).
    private val bigToken = "t".repeat(1024 * 1024)

    private fun helper(timeout: Duration): CredentialHelper {
        val bin = Files.createDirectories(dir.resolve("bin"))
        val script = bin.resolve("docker-credential-nostdin")
        // Alive, but never reads stdin (e.g. stuck on a locked keychain during initialization).
        Files.writeString(script, "#!/bin/sh\nexec sleep 60\n")
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        return CredentialHelper.builder("nostdin").searchPath(bin.toString()).timeout(timeout).build()
    }

    @AfterEach
    fun killLeftovers() {
        // Unblocks a caller stuck in the stdin write (the pipe breaks) so the test JVM does not keep it.
        ProcessHandle.current().descendants().forEach { it.destroyForcibly() }
    }

    @Test
    fun `a helper that does not read stdin is killed after the timeout`() {
        val helper = helper(Duration.ofSeconds(1))
        val error = AtomicReference<Throwable>()
        val thread = Thread.ofPlatform().start {
            try {
                helper.store("big.example", Credentials.IdentityToken(bigToken))
            } catch (e: Throwable) {
                error.set(e)
            }
        }
        // The timeout is 1 s; give it generous slack.
        thread.join(Duration.ofSeconds(15))
        thread.isAlive.shouldBeFalse()
        error.get().shouldNotBeNull().shouldBeInstanceOf<CredentialsException>()
    }

    @Test
    fun `interrupting the caller while stdin is being written kills the helper`() {
        val helper = helper(Duration.ofMinutes(5))
        val error = AtomicReference<Throwable>()
        val thread = Thread.ofPlatform().start {
            try {
                helper.store("big.example", Credentials.IdentityToken(bigToken))
            } catch (e: Throwable) {
                error.set(e)
            }
        }
        // Wait until the helper process has been started (the caller then writes stdin and blocks).
        while (ProcessHandle.current().descendants().noneMatch { it.isAlive }) Thread.sleep(10)
        thread.interrupt()
        thread.join(Duration.ofSeconds(10))
        thread.isAlive.shouldBeFalse()
        error.get().shouldNotBeNull().shouldBeInstanceOf<InterruptedException>()
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.docker.CredentialHelperStdinBlockTest'
2 tests completed, 2 failed
timeout test: true should equal false (caller still alive after 15 s join with a 1 s timeout)
interrupt test: true should equal false (caller still alive 10 s after Thread.interrupt())
```

**Suggested fix.** Arm the deadline before writing and write stdin from a short-lived virtual thread included in the polling loop; destroy the process (which unblocks the write) on timeout or interrupt.

**Verification verdict.** 2/3 upheld (minor). Upholders confirmed the documented guarantee is violated; the dissenter argued the trigger (Windows + >4 KiB store payload + a helper that hangs before reading stdin) is theoretical, since reference helpers read stdin first.

<a id="f37"></a>
#### F37: Malformed daemon responses escape DockerEngineClient as IllegalArgumentException/NumberFormatException instead of NetworkException

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/docker/DockerEngineClient.kt:221`

**Defect.** `parseStatus` validates the status line with `require(...)` (line 221), and `request()` rethrows the `IllegalArgumentException` through `catch (t: Throwable)` unmapped, while the next line's IOException does become NetworkException. `ChunkedInputStream.read` parses the chunk size with `toInt(16)` (line 289), throwing `NumberFormatException`. README reserves IllegalArgumentException for invalid arguments.

**Failure scenario.** `DOCKER_HOST=tcp://host:22`: `DockerDaemon.exists(ref)` throws `IllegalArgumentException("invalid HTTP status line: SSH-2.0-...")`. A corrupted chunk header surfaces from `load()`/`source()` as a raw `NumberFormatException`.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F37` (commit `47f2521`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/docker/DockerEngineMalformedResponseTest.kt`.

```kotlin
package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.model.ImageReference
import io.kotest.assertions.throwables.shouldThrow
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket

class DockerEngineMalformedResponseTest {
    @Test
    fun `non-HTTP status line from daemon surfaces as NetworkException`() {
        withRawServer("SSH-2.0-OpenSSH_9.6\r\n") { port ->
            DockerDaemon.connect("tcp://127.0.0.1:$port").use { daemon ->
                shouldThrow<NetworkException> { daemon.exists(ImageReference.parse("alpine:3.21")) }
            }
        }
    }

    @Test
    fun `corrupted chunk header in daemon response surfaces as KircException`() {
        withRawServer("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n") { port ->
            DockerDaemon.connect("tcp://127.0.0.1:$port").use { daemon ->
                shouldThrow<KircException> { daemon.load(ByteArrayInputStream(byteArrayOf(1))) }
            }
        }
    }

    private fun withRawServer(raw: String, block: (Int) -> Unit) {
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).apply { soTimeout = 10_000 }
        val thread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { sock ->
                    sock.soTimeout = 10_000
                    drainHttpRequest(sock.inputStream)
                    sock.outputStream.apply {
                        write(raw.encodeToByteArray())
                        flush()
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        try {
            block(server.localPort)
        } finally {
            server.close()
            thread.interrupt()
        }
    }

    private fun drainHttpRequest(input: InputStream) {
        val headerBuf = ByteArrayOutputStream()
        while (!headerBuf.toString().endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b == -1) return
            headerBuf.write(b)
        }
        if (headerBuf.toString().contains("Transfer-Encoding: chunked", ignoreCase = true)) {
            val bodyBuf = ByteArrayOutputStream()
            while (!bodyBuf.toString().endsWith("0\r\n\r\n")) {
                val b = input.read()
                if (b == -1) return
                bodyBuf.write(b)
            }
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.docker.DockerEngineMalformedResponseTest'
non-HTTP status line: Expected exception NetworkException but a IllegalArgumentException was thrown instead.
corrupted chunk header: Expected exception KircException but a NumberFormatException was thrown instead.
2 tests completed, 2 failed
```

**Suggested fix.** Throw IOException (ProtocolException) in `parseStatus`; catch `NumberFormatException` around `toInt(16)` and rethrow as IOException so the existing mapping applies.

**Verification verdict.** 3/3 upheld (minor). All confirmed the inconsistent mapping; the connection is closed on every path, so only the type is wrong.

<a id="f38"></a>
#### F38: ProgressBridge.deliver keeps calling the progress lambda after the caller was cancelled or the transfer failed, delaying the failure until the queue is drained

- **Severity:** minor
- **Module:** kirc-coroutines
- **Location:** `kirc-coroutines/src/main/kotlin/de/cmdjulian/kirc/coroutines/ProgressBridge.kt:93`

**Defect.** The delivery loop (lines 82-95) only reaches a cancellation point at `signal.receive()`, i.e. when the queue is empty. While events are queued it calls `deliverOne` back to back; a non-suspending lambda never checks cancellation. When `withProgress`'s scope cancels the delivery child, the child keeps calling the lambda for every queued event, and `coroutineScope` waits for it, so the cancellation or failure reaches the caller late. Contradicts "cancelling the caller cancels both".

**Failure scenario.** `withTimeout(t) { images.pull(ref, dir, PlatformFilter.all()) { ui.render(it) } }` with a slow non-suspending render: after the timeout, queued STARTED/PROGRESS/COMPLETED events are still rendered and the TimeoutCancellationException arrives only afterwards.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F38` (commit `4f8e5ed`), test `kirc-coroutines/src/test/kotlin/de/cmdjulian/kirc/coroutines/ProgressBacklogCancellationTest.kt`.

```kotlin
package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.TestThreads
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * F38: cancelling the caller must stop the delivery of queued progress events to a non-suspending lambda, and the
 * cancellation must not wait for the backlog to drain.
 */
@Timeout(60)
class ProgressBacklogCancellationTest {
    private val baseline = TestThreads.platformThreads()
    private val registry = FakeRegistry()
    private val client = registry.client().suspending()
    private val images = client.images()
    private val amd64 = Platform("linux", "amd64")

    @AfterEach
    fun close() {
        client.close()
        registry.close()
        TestThreads.awaitEnded(baseline)
    }

    /** An [ImageSink] into a layout that completes [finished] when the pull calls [ImageSink.finish]. */
    private fun signalling(directory: Path, finished: CompletableDeferred<Unit>) = object : ImageSink {
        private val layout = ImageSink.ociLayout(directory)

        override fun contains(descriptor: Descriptor) = layout.contains(descriptor)

        override fun writeBlob(descriptor: Descriptor, content: InputStream) = layout.writeBlob(descriptor, content)

        override fun writeManifest(descriptor: Descriptor, bytes: ByteArray) = layout.writeManifest(descriptor, bytes)

        override fun finish(reference: ImageReference, root: Descriptor) {
            layout.finish(reference, root)
            finished.complete(Unit)
        }
    }

    @Test
    suspend fun `cancelling the caller stops delivering the queued backlog to a non-suspending lambda`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..20).map { ImageBuilder.layer("l$it") })
        registry.put("app", image, "v1")
        val finished = CompletableDeferred<Unit>()
        val inLambda = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val calls = AtomicInteger()
        val callsAfterCancel = AtomicInteger()

        coroutineScope {
            val job = launch(Dispatchers.Default) {
                images.pull(registry.reference("app:v1"), signalling(dir, finished)) {
                    // a non-suspending lambda (think UI render): it never checks for cancellation itself
                    calls.incrementAndGet()
                    if (cancelled.count == 0L) callsAfterCancel.incrementAndGet()
                    inLambda.countDown()
                    release.await(20, TimeUnit.SECONDS)
                }
            }
            // the first event is in the lambda and the transfer has finished: every other event is queued
            withContext(Dispatchers.IO) { inLambda.await(20, TimeUnit.SECONDS) }.shouldBeTrue()
            withTimeout(20.seconds) { finished.await() }

            job.cancel()
            cancelled.countDown()
            release.countDown()
            withTimeout(20.seconds) { job.join() }
            job.isCancelled.shouldBeTrue()
        }
        withClue("progress lambda calls after the caller was cancelled (total calls ${calls.get()})") {
            callsAfterCancel.get() shouldBe 0
        }
    }
}
```

```
$ ./gradlew :kirc-coroutines:test --tests 'de.cmdjulian.kirc.coroutines.ProgressBacklogCancellationTest'
AssertionFailedError: progress lambda calls after the caller was cancelled (total calls 63)
expected:<0> but was:<62>
```

**Suggested fix.** Call `currentCoroutineContext().ensureActive()` before each `deliverOne`, or cancel the delivery explicitly from the failure path before rethrowing.

**Verification verdict.** 3/3 upheld (minor). All agreed the backlog is bounded by per-blob conflation (~3 events per blob), so the delay is bounded.

<a id="f41"></a>
#### F41: RegistryClient.close() with a caller-supplied transport neither aborts running calls nor rejects later ones, and silently disables idle/response timeouts for them

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/client/RegistryClient.kt:731`

**Defect.** `close()` only stops the Watchdog and calls `ownedTransport?.close()`, which is null with `Builder.transport(...)` (the documented way to set custom TLS). Nothing interrupts running exchanges, the `closed` flag is never checked by other methods, and `Watchdog.register` never restarts its thread after close, so every exchange registered later is never checked. KDoc promises "Running calls are aborted"; the facades promise the same.

**Failure scenario.** An app with `transport(JdkHttpTransport.builder().trustedCertificates(ca).build())` closes the facade during a pull; the pull keeps running, and if the connection stalls it hangs forever because the timeouts are gone. Calls after close keep working without timeouts.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F41` (commit `66e7174`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/client/RegistryClientCloseTest.kt`.
Note: The test file has an unused `TimeUnit` import (ktlint not run).

```kotlin
package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.transport.JdkHttpTransport
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.respond
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.nulls.shouldNotBeNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * [RegistryClient.close] with a caller-supplied transport ([RegistryClient.Builder.transport], the documented way to
 * configure custom TLS): running calls must be aborted and later calls must not run without timeouts.
 */
@Timeout(60)
class RegistryClientCloseTest {
    private val server = TestServer.http()
    private val registry = Registry(server.authority)
    private val transport = JdkHttpTransport.builder().build()
    private val release = CountDownLatch(1)
    private val received = CountDownLatch(1)

    init {
        // the registry accepts the request but never answers (stalled connection) until the test ends
        server.handler = { exchange ->
            received.countDown()
            release.await()
            exchange.respond(200)
        }
    }

    @AfterEach
    fun cleanup() {
        release.countDown()
        transport.close()
        server.close()
    }

    private fun client(responseTimeout: Duration? = Duration.ofMillis(300)): RegistryClient = RegistryClient.builder()
        .transport(transport)
        .registryHosts(RegistryHosts.builder().endpoint(registry, server.base).build())
        .maxAttempts(1)
        .apply { if (responseTimeout != null) responseTimeout(responseTimeout) }
        .build()

    private fun pingInBackground(client: RegistryClient, outcome: AtomicReference<Any>): Thread = Thread.ofVirtual().start {
        outcome.set(runCatching { client.ping(registry) }.fold({ it }, { it }))
    }

    @Test
    fun `close aborts a running call of a client with a caller-supplied transport`() {
        // default 5 min response timeout, so only close() can end the call within the wait below
        val client = client(responseTimeout = null)
        val outcome = AtomicReference<Any>()
        val call = pingInBackground(client, outcome)
        received.await()

        client.close() // KDoc: "Running calls are aborted."

        call.join(Duration.ofSeconds(10))
        call.isAlive.shouldBeFalse()
        outcome.get().shouldNotBeNull()
    }

    @Test
    fun `a call after close does not run forever without timeouts`() {
        val client = client()
        client.close()

        val outcome = AtomicReference<Any>()
        val call = pingInBackground(client, outcome)

        // either rejected right away, or at least aborted by the 300 ms response timeout; the watchdog is gone though
        call.join(Duration.ofSeconds(10))
        call.isAlive.shouldBeFalse()
        outcome.get().shouldNotBeNull()
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.client.RegistryClientCloseTest'
a call after close does not run forever without timeouts() (10.5s): true should equal false
close aborts a running call of a client with a caller-supplied transport() (10s): true should equal false
2 tests completed, 2 failed
```

**Suggested fix.** Track running exchanges in HttpExecutor and abort them on close (close registered bodies, interrupt pending threads), and reject calls after close with IllegalStateException; or document that a caller-owned transport must be closed and keep the watchdog alive until running calls end.

**Verification verdict.** 3/3 upheld (minor). All confirmed `closed` is write-only and the watchdog cannot restart; shutdown-path only.

<a id="f42"></a>
#### F42: ImageArchive.open(InputStream) treats a plain InterruptedIOException timeout as an interrupt: it sets the interrupt flag and throws InterruptedException

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/ImageArchive.kt:579`

**Defect.** In the spool catch, `interruptedIo = e is InterruptedIOException && e !is SocketTimeoutException` leads to `ArchiveErrors.interrupted(e)`, which calls `Thread.currentThread().interrupt()`. OkHttp's call timeout and okio's `Timeout.throwIfReached` throw plain `InterruptedIOException("timeout")` with nobody interrupting. Separate code path from F20.

**Failure scenario.** Streaming an OkHttp body with `callTimeout(5.minutes)` into `ImageArchive.open(input)`: the blocking caller gets InterruptedException and is left interrupted (its next blocking call fails); `SuspendingImageArchive.open` ends as a silent CancellationException.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F42` (commit `dcf0aa6`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/ImageArchiveTimeoutTest.kt`.

```kotlin
package de.cmdjulian.kirc.archive

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldNotBeInstanceOf
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.io.InterruptedIOException

/** F42: a plain InterruptedIOException timeout from the caller's stream (e.g. OkHttp callTimeout) is no interrupt. */
class ImageArchiveTimeoutTest {
    @Test
    fun `a stream timeout is not reported as an interrupt`() {
        // like OkHttp's RealCall.timeoutExit: InterruptedIOException("timeout"), not a SocketTimeoutException
        val timingOut = object : InputStream() {
            private var served = 0

            override fun read(): Int = throw InterruptedIOException("timeout")

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (served >= 1024) throw InterruptedIOException("timeout")
                val n = minOf(len, 1024 - served)
                b.fill(0, off, off + n)
                served += n
                return n
            }
        }
        Thread.interrupted() // start clean
        val thrown = runCatching { ImageArchive.open(timingOut) }.exceptionOrNull()
        val interruptedAfter = Thread.interrupted() // also clears it so later tests are unaffected

        thrown.shouldNotBeNull()
        thrown.shouldNotBeInstanceOf<InterruptedException>()
        interruptedAfter shouldBe false
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.ImageArchiveTimeoutTest'
AssertionFailedError: java.lang.InterruptedException should not be of type java.lang.InterruptedException
```

**Suggested fix.** Map to InterruptedException only for `ClosedByInterruptException` or when `Thread.interrupted()` is true; otherwise report an I/O error and never set the interrupt flag for a timeout.

**Verification verdict.** 3/3 upheld (minor). All confirmed the code comment intends timeouts not to count as interrupts but only excludes `SocketTimeoutException`.

<a id="f46"></a>
#### F46: Blob downloads are not bounded by the known descriptor size, so a wrong or endless body is downloaded (and drained on close) in full before it fails, or never ends

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/client/RegistryClient.kt:338`

**Defect.** `verifyingBlob()` bounds the stream only by the registry's own Content-Length; without it (chunked) it builds `DigestingInputStream(input, digest)` with no size bound. No blob API takes the trusted `descriptor.size`. `ContentReader.config` reads at most MAX_SIZE+1 bytes, but `RegistryClient.read()` then closes the `DigestingInputStream`, which drains the whole remaining body to EOF; data keeps flowing, so the idle timeout never fires. Pull layers are written beyond `descriptor.size` until EOF.

**Failure scenario.** A broken proxy answers a 1.5 KiB config digest with an endless chunked 200: `resolve()`/`pull()` hang in `close()` forever. A wrong 5 GB body is downloaded completely before DigestMismatchException.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F46` (commit `705724b`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/image/ConfigBlobBoundTest.kt`.

```kotlin
package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.longs.shouldBeLessThan
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/** Reading a config blob is bounded by the size its (verified) descriptor states. */
@Timeout(60)
class ConfigBlobBoundTest {
    private val server = TestServer.http()
    private val registry = Registry(server.authority)
    private val repository = RepositoryRef(registry, Repository("foo/bar"))
    private val client = RegistryClient.builder()
        .registryHosts(RegistryHosts.builder().endpoint(registry, server.base).build())
        .maxAttempts(1)
        .build()

    @AfterEach
    fun close() {
        client.close()
        server.close()
    }

    @Test
    fun `a chunked config body larger than its descriptor is not downloaded in full`() {
        val config = """{"architecture":"amd64","os":"linux"}""".encodeToByteArray()
        val descriptor = Descriptor(MediaTypes.OCI_CONFIG, Digest.of(config), config.size.toLong())
        val total = 64L * 1024 * 1024
        val sent = AtomicLong()
        server.handler = { exchange ->
            if (exchange.requestURI.rawPath == "/v2/foo/bar/blobs/${descriptor.digest}") {
                // length 0: chunked transfer encoding, no Content-Length
                exchange.sendResponseHeaders(200, 0)
                val chunk = ByteArray(64 * 1024)
                try {
                    exchange.responseBody.use { out ->
                        while (sent.get() < total) {
                            out.write(chunk)
                            sent.addAndGet(chunk.size.toLong())
                        }
                    }
                } catch (_: IOException) {
                    // client aborted, as it should once the descriptor size is exceeded
                }
            } else {
                exchange.respond(200)
            }
        }

        shouldThrowAny { RegistryReader(client, repository).config(descriptor) }

        // The descriptor says ~40 bytes and ContentReader itself reads at most MAX_SIZE + 1 (4 MiB). Allow generous
        // slack for socket buffers, but the whole 64 MiB body must not be pulled before the mismatch is raised.
        sent.get() shouldBeLessThan 16L * 1024 * 1024
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.image.ConfigBlobBoundTest'
a chunked config body larger than its descriptor is not downloaded in full FAILED
AssertionFailedError: 67108864 should be < 16777216
```

**Suggested fix.** Add an internal blob overload taking the expected size (`DigestingInputStream(input, digest, expectedSize)`), fail fast when Content-Length differs, and use it from ContentReader, pull/export and SourceStreams.

**Verification verdict.** 3/3 upheld (minor). All confirmed the trusted size is ignored; requires a broken or hostile server, and digest checks still reject the content eventually.

<a id="f50"></a>
#### F50: ImageArchive cannot open a LEGACY archive whose manifest.json lists a foreign layer that is not in the tar, including kirc's own LEGACY exports

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/ImageArchive.kt:374`

**Defect.** `legacyImage()` resolves every path in `entry.layers` to a tar entry first and throws if one is missing (line 374); the non-distributable `LayerSources` shortcut runs later, only when the file is present. `ArchiveWriter` in LEGACY format skips non-distributable layer blobs (lines 104-106) but still lists them in `Layers` and `LayerSources` (line 203), so kirc writes LEGACY archives it cannot read back.

**Failure scenario.** `images().export(ref, path, ArchiveFormat.LEGACY)` of a Windows image with foreign base layers, then `ImageArchive.open(path)` throws `CorruptArchiveException("layer <hex>/layer.tar of manifest.json missing ...")`.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F50` (commit `5f9d269`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/ImageArchiveForeignLayerTest.kt`.

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** A legacy archive whose manifest.json lists a foreign layer that is not in the tar, as kirc's LEGACY export writes it. */
class ImageArchiveForeignLayerTest {
    @Test
    fun `legacy archive with a foreign layer described only by LayerSources opens`(@TempDir dir: Path) {
        val image =
            ImageBuilder.image(Platform("windows", "amd64"), layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("app")))
        val entries = ArchiveBuilder.legacy(Saved(image, "app:v1"), layerSources = true)
        val entry = ArchiveJson.manifest(entries.getValue("manifest.json"), "test").single()
        val foreignDiffId = ImageConfig.parse(image.blobs.getValue(ImageManifest.parse(image.manifestBytes()).config.digest)).rootfs.diffIds
            .first()
        val sources = entry.layerSources!!.mapValues { (k, v) ->
            if (k == foreignDiffId) v.copy(mediaType = MediaTypes.DOCKER_FOREIGN_LAYER_GZIP) else v
        }
        // like ArchiveWriter in LEGACY format: the foreign layer stays in Layers and LayerSources but its file is not written
        entries.remove(entry.layers.first())
        entries["manifest.json"] =
            ArchiveJson.encodeManifest(listOf(ManifestJsonEntry(entry.config, entry.repoTags, entry.layers, sources)))

        ImageArchive.open(ArchiveBuilder.write(dir, "foreign.tar", ArchiveBuilder.tar(entries))).use { archive ->
            val layers = archive.metadata(Platform("windows", "amd64")).imageManifest.layers
            layers.first().mediaType shouldBe MediaTypes.DOCKER_FOREIGN_LAYER_GZIP
            layers.first().digest shouldBe sources.getValue(foreignDiffId).digest
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.ImageArchiveForeignLayerTest'
CorruptArchiveException: layer 5847f13d.../layer.tar of manifest.json missing in /tmp/junit-.../foreign.tar
	at de.cmdjulian.kirc.archive.ImageArchive.legacyImage(ImageArchive.kt:379)
```

**Suggested fix.** Check `entry.layerSources?.get(diffIds[i])` for a non-distributable media type before requiring the tar entry; compute compressions and the docker flag only from present layers. Optionally omit foreign layers from LEGACY `Layers` in ArchiveWriter.

**Verification verdict.** 3/3 upheld (minor). All confirmed the ordering; one noted the guard is not dead for Docker's own `docker save` (which includes foreign files), so the defect is the kirc round trip.

<a id="f52"></a>
#### F52: SuspendingDockerDaemon.load(layerCompression = ...) compresses the whole docker-load tar stream instead of its layers

- **Severity:** minor
- **Module:** kirc-coroutines
- **Location:** `kirc-coroutines/src/main/kotlin/de/cmdjulian/kirc/coroutines/SuspendingDockerDaemon.kt:44`

**Defect.** Both `load` overloads (lines 35-48, 54-67) pass `layerCompression` as an `ExportOption`. In the core, a `Compression` export option is the whole-archive compression (`ExportSettings.compression`, `ArchiveWriter` wraps the entire output). Everywhere else `layerCompression` means per-layer compression; the archive-wide setting is called `compression`.

**Failure scenario.** `daemon.load(client, ref, layerCompression = Compression.ZSTD)` sends a zstd-compressed tar: a daemon older than 23 fails the load; newer daemons decompress it and store the same layers. No layer is ever compressed.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F52` (commit `720a0cb`), test `kirc-coroutines/src/test/kotlin/de/cmdjulian/kirc/coroutines/SuspendingDockerDaemonLayerCompressionTest.kt`.

```kotlin
package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference

/**
 * F52: `load(layerCompression = ...)` must compress the layers, not the whole `docker load` tar stream. A gzip
 * compressed load body means the whole archive was compressed (the archive-wide `compression` export option).
 */
@Timeout(60)
class SuspendingDockerDaemonLayerCompressionTest {
    private val amd64 = Platform("linux", "amd64")

    @Test
    suspend fun `load with layerCompression sends an uncompressed tar stream to the daemon`() {
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).apply { soTimeout = 10_000 }
        val body = AtomicReference<ByteArray>()
        val thread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { sock ->
                    sock.soTimeout = 10_000
                    val input = sock.inputStream.buffered()
                    val headers = generateSequence { readLine(input)?.takeIf { it.isNotEmpty() } }.toList()
                    if (headers.any { it.equals("Transfer-Encoding: chunked", ignoreCase = true) }) {
                        body.set(dechunk(input))
                    }
                    sock.outputStream.apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}".encodeToByteArray())
                        flush()
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        try {
            val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("l1", Compression.NONE)))
            SuspendingDockerDaemon.connect("tcp://127.0.0.1:${server.localPort}").use { daemon ->
                daemon.load(image.source(), ImageReference.parse("app:v1"), layerCompression = Compression.GZIP)
            }
            thread.join(10_000)
            val bytes = body.get()!!
            val gzipped = bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
            withClue("the docker load body is a plain tar, not a gzip-compressed archive") { gzipped shouldBe false }
        } finally {
            server.close()
            thread.interrupt()
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().removeSuffix("\r")
            sb.append(c.toChar())
        }
    }

    private fun dechunk(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = readLine(input)!!.substringBefore(';').trim().toInt(16)
            if (size == 0) {
                readLine(input)
                return out.toByteArray()
            }
            out.write(input.readNBytes(size))
            readLine(input)
        }
    }
}
```

```
$ ./gradlew :kirc-coroutines:test --tests 'de.cmdjulian.kirc.coroutines.SuspendingDockerDaemonLayerCompressionTest'
AssertionFailedError: the docker load body is a plain tar, not a gzip-compressed archive
expected:<false> but was:<true>
```

**Suggested fix.** Rename the parameter to `compression` and document it as the stream compression (matching `export`), or implement real per-layer compression in the core.

**Verification verdict.** 3/3 upheld (minor). All confirmed the option mapping; an API-contract defect rather than a concurrency bug.

<a id="f53"></a>
#### F53: Copy blames the destination failure on a stale source read error from an earlier, already-retried attempt

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/image/Pusher.kt:121`

**Defect.** `Pusher.pushBlob` keeps one `sourceFailure` per blob; `SourceFailures.recorded` stores the first error with `compareAndSet(null, e)` and nothing clears it when a retry reads the source successfully. The catch at lines 119-123 then replaces any later failure with that stale exception; `SourceStreams.failure()` does the same via `putIfAbsent`/`remove`. Retries happen because a failing body read reaches HttpExecutor as a retryable IOException (PUT is idempotent).

**Failure scenario.** Copy of a small blob: attempt 1's source download is corrupt or breaks; the retried PUT reads the source fine but the destination answers 503. Copy reports the attempt-1 source error with the 503 only suppressed.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F53` (commit `9002ea9`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/image/StaleSourceFailureTest.kt`.

```kotlin
package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * F53: a source read error of an attempt the transport already retried must not be reported instead of the failure of
 * the later attempt that read the source completely.
 */
@Timeout(60)
class StaleSourceFailureTest {
    @Test
    fun `a copy reports the destination failure of the retried attempt, not the stale source error of the first`() {
        FakeRegistry().use { source ->
            FakeRegistry().use { destination ->
                val bytes = Random.nextBytes(64 * 1024)
                val layer = Digest.of(bytes)
                val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(TestLayer(bytes, layer, MediaTypes.OCI_LAYER_TAR)))
                source.put("src", image, "v1")
                val gets = AtomicInteger()
                // the first download of the layer is corrupt (digest mismatch when the read ends), later ones are fine
                source.blobGet = { _, digest, exchange ->
                    if (digest == layer && gets.incrementAndGet() == 1) {
                        val corrupt = bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
                        exchange.respond(200, corrupt)
                        true
                    } else {
                        false
                    }
                }
                // the destination answers every completing PUT of the layer with 503
                val puts = AtomicInteger()
                destination.upload = { _, exchange ->
                    if (exchange.requestMethod == "PUT" && exchange.requestURI.rawQuery.orEmpty().contains(layer.hex)) {
                        puts.incrementAndGet()
                        try {
                            exchange.requestBody.readAllBytes()
                        } catch (_: IOException) {
                            // the first attempt aborts its body
                        }
                        exchange.respond(503, "unavailable")
                        true
                    } else {
                        false
                    }
                }

                val failure = source.client(destination) { maxAttempts(2) }.use {
                    shouldThrowAny { it.images().copy(source.reference("src:v1"), destination.reference("dst:v1")) }
                }

                withClue("the source was read again by the retried PUT") { gets.get() shouldBeGreaterThanOrEqual 2 }
                withClue("the retried PUT reached the destination") { puts.get() shouldBeGreaterThanOrEqual 1 }
                withClue("reported: $failure") {
                    (failure is DigestMismatchException) shouldBe false
                    failure.shouldBeInstanceOf<UnexpectedStatusException>()
                }
            }
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.image.StaleSourceFailureTest'
AssertionFailedError: reported: DigestMismatchException: digest mismatch: expected sha256:eda8c5c8..., got sha256:38e9b0e0...
	Suppressed: UnexpectedStatusException: PUT .../v2/dst/blobs/uploads/3a29e3b2-...: 503: unavailable
```

**Suggested fix.** Scope the recorded source failure to the attempt: reset `sourceFailure` and the SourceStreams entry whenever the opener opens a new stream, or keep a reference to the last opened `SourceFailures` and consult only its own field.

**Verification verdict.** 2/3 upheld (minor). Upholders confirmed the stale substitution contradicts SourceStreams' intent; the dissenter argued it needs two independent failures in one PUT, keeps all information (suppressed) and is an error-precedence choice.

<a id="f54"></a>
#### F54: A RuntimeException from a watched item's check kills the Watchdog thread for good, silently disabling every idle and response timeout of the client

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/transport/Watchdog.kt:47`

**Defect.** `Watchdog.run()` catches only the InterruptedException from `sleep`; `watched.forEach { it.check(now) }` is unguarded. `ResponseBodyStream.check()` -> `close()` -> `delegate.close()` swallows only IOException, and the public `HttpTransport` SPI does not forbid unchecked exceptions there. One such exception ends the single watchdog thread; `started` stays true, so `register()` never restarts it and nothing is logged.

**Failure scenario.** A custom HttpTransport whose body `close()` throws on a broken connection: after the first idle timeout, all later stalled exchanges of that client hang forever despite configured timeouts.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F54` (commit `60bf6d7`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/transport/WatchdogTest.kt`.

```kotlin
package de.cmdjulian.kirc.transport

import io.kotest.matchers.booleans.shouldBeTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WatchdogTest {
    @Test
    fun `a check that throws does not stop the watchdog from checking other items`() {
        Watchdog(Duration.ofMillis(5)).use { watchdog ->
            val thrown = CountDownLatch(1)
            val failing = Watched {
                thrown.countDown()
                throw IllegalStateException("body close failed on a broken connection")
            }
            watchdog.register(failing)
            thrown.await(5, TimeUnit.SECONDS).shouldBeTrue()
            watchdog.unregister(failing)

            val checked = CountDownLatch(1)
            watchdog.register { checked.countDown() }

            checked.await(5, TimeUnit.SECONDS).shouldBeTrue()
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.transport.WatchdogTest'
a check that throws does not stop the watchdog from checking other items() FAILED (checked.await(5s) returned false)
stderr: Exception in thread "kirc-watchdog" java.lang.IllegalStateException: body close failed on a broken connection
```

**Suggested fix.** Wrap each `it.check(now)` in try/catch(Throwable) and keep going (log), and/or catch RuntimeException around `delegate.close()` in ResponseBodyStream.

**Verification verdict.** 2/3 upheld (minor). Upholders confirmed the permanent, silent loss of timeouts; the dissenter argued only a contract-violating third-party transport can trigger it (the built-in transport cannot).

<a id="f56"></a>
#### F56: Closing a blob stream from another thread to abort a blocked read makes BlobInputStream open a new Range request that is never closed

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/client/BlobInputStream.kt:92`

**Defect.** `read()` checks `closed` only at entry; `canResume(e)` (line 92) checks exception type, resume count and the interrupt flag, never `closed`. When another thread calls `close()`, the blocked read fails with `NetworkException("response body is closed")`, which is treated as a broken connection: the loop calls `open(position)` and stores a new response. `close()` has already run and returns early afterwards, so that response is never closed: connection, pool `inFlight` slot and watchdog entry leak. `response` is also an unsynchronised var.

**Failure scenario.** A supervisor thread closes `client.blob(repo, digest)`'s stream to abort a read (the usual non-interrupt idiom): a new Range GET is sent, its response is never closed, and repeated aborts leave the pool permanently busy.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F56` (commit `12cabfc`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/client/BlobInputStreamCloseTest.kt`.

```kotlin
package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.transport.Headers
import de.cmdjulian.kirc.transport.HttpResponse
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BlobInputStreamCloseTest {
    /** A body whose read blocks until it is closed, then fails like ResponseBodyStream does. */
    private class BlockingBody(private val reading: CountDownLatch) : InputStream() {
        private val closedLatch = CountDownLatch(1)

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            reading.countDown()
            closedLatch.await()
            throw NetworkException("response body is closed")
        }

        override fun close() = closedLatch.countDown()
    }

    private class TrackingBody : ByteArrayInputStream(ByteArray(16) { 1 }) {
        val closed = AtomicBoolean()

        override fun close() = closed.set(true)
    }

    @Test
    fun `closing the stream from another thread does not open a new range request that is never closed`() {
        val reading = CountDownLatch(1)
        val opens = AtomicInteger()
        val reopened = CopyOnWriteArrayList<TrackingBody>()
        val stream = BlobInputStream("blob", start = 0, end = null, maxResumes = 3) { offset ->
            if (opens.getAndIncrement() == 0) {
                HttpResponse(200, Headers.EMPTY, BlockingBody(reading))
            } else {
                val body = TrackingBody()
                reopened += body
                HttpResponse(206, Headers.of("Content-Range", "bytes $offset-15/16"), body)
            }
        }.connect()

        val done = CountDownLatch(1)
        val reader = Thread.ofVirtual().start {
            try {
                stream.read(ByteArray(8), 0, 8)
            } catch (_: Exception) {
                // an abort is expected to surface as an error
            } finally {
                done.countDown()
            }
        }
        reading.await(10, TimeUnit.SECONDS) shouldBe true
        stream.close()
        done.await(10, TimeUnit.SECONDS) shouldBe true
        reader.join()

        // after close() no response opened for a resume may stay open (ideally none is opened at all)
        reopened.count { !it.closed.get() } shouldBe 0
        opens.get() shouldBe 1
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.client.BlobInputStreamCloseTest'
AssertionFailedError: expected:<0> but was:<1>
	at ...BlobInputStreamCloseTest...(BlobInputStreamCloseTest.kt:69)   (one resume response opened after close() and never closed)
```

**Suggested fix.** Make `closed` volatile and check it in `canResume` and again after `open()` in `current()`; if closed meanwhile, close the new response and throw. Or guard the response handover with a lock.

**Verification verdict.** 3/3 upheld (minor). All confirmed via the JDK `HttpResponseInputStream` that close wakes the blocked read with an IOException; the documented cancel path (interrupt) works, so this hits only close-from-another-thread users.

<a id="f57"></a>
#### F57: OciLayoutSink keys its index.json lock by the path's spelling, so concurrent pulls into the same layout through a symlinked or differently cased path lose index.json entries

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/image/OciLayout.kt:69`

**Defect.** The lock key `directory.toAbsolutePath().normalize()` neither resolves symlinks nor folds case, so two sinks for the same directory get different locks. `finish()` (lines 99-114) does an unsynchronised read-modify-write of index.json; with separate locks both read the old index and the last atomic move drops the other entry. KDoc promises a lock "shared by all sinks of the same directory in this JVM".

**Failure scenario.** On macOS, pulls into `/var/folders/.../l` and its real path `/private/var/folders/.../l` (or `/srv/layout` -> `/data/layout` on Linux) finish concurrently; both report success but index.json lists only one image.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F57` (commit `93e1d43`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/image/OciLayoutSinkLockTest.kt`.
Note: The test reads the private `lock` field by reflection.

```kotlin
package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * F57: the index.json lock of [OciLayoutSink] is keyed by the path's spelling, so a sink for the same directory reached
 * through a symlink takes a different lock and its finish() runs concurrently with another sink's read-modify-write.
 */
class OciLayoutSinkLockTest {
    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun `sinks of the same directory reached through a symlink share the index lock`(@TempDir tmp: Path) {
        val real = Files.createDirectory(tmp.resolve("layout"))
        val link = Files.createSymbolicLink(tmp.resolve("link"), real)
        Files.isSameFile(real, link) shouldBe true

        val sinkA = OciLayoutSink(real)
        val sinkB = OciLayoutSink(link)

        // Hold sink A's index.json lock, as A's finish() would while it reads and rewrites index.json.
        val lockField = OciLayoutSink::class.java.getDeclaredField("lock").apply { isAccessible = true }
        val lockA = lockField.get(sinkA) as ReentrantLock
        lockA.lock()
        val finisher = try {
            val bytes = "{}".encodeToByteArray()
            val root = Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(bytes), bytes.size.toLong())
            val thread = Thread.ofVirtual().start { sinkB.finish(ImageReference.parse("example.com/b:1"), root) }
            // Wait until B either parked on the shared lock (correct) or ran its read-modify-write to completion (bug).
            while (thread.state != Thread.State.WAITING && thread.state != Thread.State.TERMINATED) Thread.onSpinWait()
            // The contract: B must not rewrite index.json while A holds the directory's lock.
            Files.exists(real.resolve(OciLayout.INDEX_FILE)) shouldBe false
            thread
        } finally {
            lockA.unlock()
        }
        finisher.join()
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.image.OciLayoutSinkLockTest'
AssertionFailedError: expected:<false> but was:<true>
	at ...OciLayoutSinkLockTest...(OciLayoutSinkLockTest.kt:42)   (sink B rewrote index.json while sink A's lock was held)
```

**Suggested fix.** Key the lock by `toRealPath()` once the directory exists (look it up lazily in `finish()` after `createLayout()`), or serialise index.json updates with a `FileChannel.lock` on a lock file inside the layout.

**Verification verdict.** 3/3 upheld (minor). All confirmed the lexical key; narrow edge case with a missing index entry as result.

<a id="f58"></a>
#### F58: The end-of-stream check of a compressed archive's first pass reads nothing, so the gzip CRC/trailer (and zstd checksum) is often never checked when opening from a Path

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/TarContent.kt:223`

**Defect.** `indexSequential()` ends with `drain(pass.tar)` to ensure the tar end is also the compressed stream's end. But `pass.tar` is the `TarArchiveInputStream`, which returns -1 immediately after its EOF record, so the decompressor underneath is never read to its end. When the tar length is a multiple of 10240 nothing is read past the last tar byte: the gzip CRC32/ISIZE trailer (and zstd checksum) is never checked. `open(InputStream)` copies to EOF and rejects the same bytes.

**Failure scenario.** A `.tar.gz` whose tar length is a multiple of 10240 (about 1 in 20 archives) with its last 8 bytes cut or a flipped CRC byte: `ImageArchive.open(Path)` accepts it; `gzip -t` and `open(InputStream)` reject it. The archive JSON (tags, names) has no other integrity check.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F58` (commit `ee12d56`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/GzipTrailerTest.kt`.
Note: Only the first case (trailer cut) ran; the loop stops at the first failure.

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** A gzip archive whose trailer (CRC32 and size) is cut or wrong must be corrupt, opened from a path as from a stream. */
class GzipTrailerTest {
    private val record = 10240

    /** An archive tar padded with a filler entry so that its length is an exact multiple of the 10240-byte record. */
    private fun alignedTar(): ByteArray {
        val entries = ArchiveBuilder.docker25(Saved(ImageBuilder.image(Platform("linux", "amd64")), "app:v1"))
        val plain = ArchiveBuilder.tar(entries)
        var extra = (record - plain.size % record) % record
        if (extra == 512) extra += record
        if (extra > 0) entries["pad.bin"] = ByteArray(extra - 512)
        return ArchiveBuilder.tar(entries).also { it.size % record shouldBe 0 }
    }

    private fun cases(): Map<String, ByteArray> {
        val gzip = ArchiveBuilder.compress(alignedTar(), Compression.GZIP)
        val badCrc = gzip.copyOf().also { it[it.size - 8] = (it[it.size - 8].toInt() xor 0xff).toByte() }
        return mapOf(
            "trailer cut" to gzip.copyOf(gzip.size - 8),
            "size cut" to gzip.copyOf(gzip.size - 4),
            "crc flipped" to badCrc,
        )
    }

    @Test
    fun `a broken gzip trailer is corrupt when read from a stream`() {
        for ((case, bytes) in cases()) {
            withClue(case) {
                shouldThrow<CorruptArchiveException> { ImageArchive.open(bytes.inputStream()).use { it.metadata() } }
            }
        }
    }

    @Test
    fun `a broken gzip trailer is corrupt when read from a path`(@TempDir dir: Path) {
        for ((case, bytes) in cases()) {
            withClue(case) {
                val file = ArchiveBuilder.write(dir, "${case.replace(' ', '-')}.tar.gz", bytes)
                shouldThrow<CorruptArchiveException> { ImageArchive.open(file).use { it.metadata() } }
            }
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.GzipTrailerTest'
a broken gzip trailer is corrupt when read from a stream(): passed
a broken gzip trailer is corrupt when read from a path(Path): AssertionFailedError: trailer cut
  Expected exception CorruptArchiveException but no exception was thrown.
```

**Suggested fix.** Keep a reference to the decompressing stream in `Pass` and `drain(decompressed)` instead of `drain(pass.tar)` at the end of `indexSequential`. Add a test with a 10240-aligned gzip archive with a cut or corrupt trailer.

**Verification verdict.** 3/3 upheld (minor). All verified `TarArchiveInputStream.read` returns -1 at EOF in commons-compress 1.28.0; two reproduced it standalone. Layers and configs stay digest-verified.

<a id="f60"></a>
#### F60: maxParallelTransfers is documented as a cap but an explicit TransferOption.parallelism (or concurrent operations) exceeds it

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/image/ImageOperations.kt:242`

**Defect.** `maxParallelTransfers` is documented as "The maximum number of parallel blob transfers", TransfersDsl calls it "a client-wide cap", and PullOption/CopyOption say parallelism is "at most" it. The operations only use it as a default (pull line 172, push line 242, copy line 364); an explicit parallelism is passed to `Transfers.run` unclamped, and each operation has its own Semaphore.

**Failure scenario.** `RegistryClient { transfers { maxParallel = 2 } }.images().push(ref, archive, TransferOption.parallelism(16))` runs 16 uploads; two concurrent pulls run 3 + 3.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F60` (commit `2622895`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/image/MaxParallelTransfersCapTest.kt`.

```kotlin
package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** `maxParallelTransfers` is documented as a client-wide cap; an explicit operation parallelism must not exceed it. */
@Timeout(60)
class MaxParallelTransfersCapTest {
    private val registry = FakeRegistry()

    @AfterEach
    fun close() = registry.close()

    @Test
    fun `an explicit parallelism does not exceed maxParallelTransfers`(@TempDir dir: Path) {
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = (1..4).map { ImageBuilder.layer("l$it") })
        registry.put("app", image)
        val layers = ImageManifest.parse(image.manifestBytes()).layers.map { it.digest }
        // every layer download waits until all four reached the server (or 3 s pass): with the cap of 2 honoured only
        // two are ever in flight together, without it all four meet at the barrier
        val barrier = CountDownLatch(layers.size)
        registry.blobGet = { _, digest, _ ->
            if (digest in layers) {
                barrier.countDown()
                barrier.await(3, TimeUnit.SECONDS)
            }
            false
        }

        registry.client { maxParallelTransfers(2) }.use { client ->
            client.images().pull(registry.reference("app"), dir, TransferOption.parallelism(4))
        }

        withClue("blob downloads in flight at once with maxParallelTransfers = 2") {
            registry.maxBlobGetsInFlight.get() shouldBeLessThanOrEqual 2
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.image.MaxParallelTransfersCapTest'
AssertionFailedError: blob downloads in flight at once with maxParallelTransfers = 2
4 should be <= 2
```

**Suggested fix.** Clamp `minOf(settings.parallelism ?: default, client.maxParallelTransfers)`, share one Semaphore per client for a true cap, or reword the KDoc to say it is only the default and pool size.

**Verification verdict.** 2/3 upheld (minor). Upholders cite the builder/DSL docs promising a cap; the dissenter reads the core KDoc's "at most" as describing the default only and notes the CLI deliberately passes `-j 8` above the default of 5. Possibly a documentation fix.

<a id="f61"></a>
#### F61: Response timeout ignores the upload progress of RequestBody.Bytes, so a large in-memory chunk on a slow link fails with RequestTimeoutException while still being sent

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/transport/HttpExecutor.kt:203`

**Defect.** `responseTimeout` is documented as the wait for headers "after the last progress of the request body", but only `ProgressInputStream.touch()` resets the `PendingExchange`, and `tracked()` leaves `RequestBody.Bytes` unwrapped (line 203). For a Bytes body the timeout counts from the start of the upload. kirc creates such bodies: `BlobSource.of(bytes).body(0, size)`, used by `uploadChunked` when `chunkSize >= size`.

**Failure scenario.** `.chunkSize(128 MiB)` and `BlobSource.of(ByteArray(64 MiB))` over a 1 Mbit/s uplink: one 9-minute PATCH is interrupted after 5 minutes with RequestTimeoutException and not retried.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F61` (commit `3980789`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/transport/HttpExecutorBytesBodyTimeoutTest.kt`.
Note: Test uses server-side sleeps (3x margin) rather than latches.

```kotlin
package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.transport.HttpExecutorTest.Companion.FAST
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration

/**
 * [HttpSettings.responseTimeout] counts from the last progress of the request body. For a [RequestBody.Bytes] body
 * (e.g. a whole in-memory chunk from `BlobSource.of(bytes)`), the upload progress is never reported, so the timeout
 * fires while bytes are still flowing.
 */
@Timeout(60)
class HttpExecutorBytesBodyTimeoutTest {
    private val closeables = ArrayList<AutoCloseable>()

    private fun <T : AutoCloseable> T.closeLater(): T = also { closeables += it }

    private val server = TestServer.http().closeLater()
    private val transport = JdkHttpTransport.builder().connectTimeout(Duration.ofSeconds(5)).build().closeLater()

    @AfterEach
    fun closeAll() {
        closeables.asReversed().forEach { it.close() }
    }

    @Test
    fun `a slowly sent in-memory request body does not hit the response timeout`() {
        // The server drains the body slowly (a slow uplink): 1 MiB every 100 ms, so ~3 s for 32 MiB, far beyond the
        // 1 s response timeout, but each gap is only a tenth of it. Socket buffers are much smaller than the body,
        // so the client keeps sending the whole time.
        server.handler = { exchange ->
            val input = exchange.requestBody
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.readNBytes(buffer, 0, buffer.size)
                if (n <= 0) break
                Thread.sleep(100)
            }
            exchange.respond(201)
        }
        val executor = HttpExecutor(transport, FAST.copy(responseTimeout = Duration.ofSeconds(1))).closeLater()
        val body = RequestBody.Bytes(ByteArray(32 shl 20))

        executor.execute(HttpRequest("PATCH", server.uri("/v2/a/blobs/uploads/1"), Headers.EMPTY, body)).use {
            it.status shouldBe 201
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.transport.HttpExecutorBytesBodyTimeoutTest'
de.cmdjulian.kirc.RequestTimeoutException: PATCH http://127.0.0.1:45067/v2/a/blobs/uploads/1: no response within 1000 ms
	at de.cmdjulian.kirc.transport.HttpExecutor.send(HttpExecutor.kt:190)
```

**Suggested fix.** Track Bytes bodies above a small threshold by turning them into a `RequestBody.Stream` over a `ProgressInputStream(ByteArrayInputStream(bytes), pending::touch)`, or have `BlobSource.body` produce a Stream for large arrays.

**Verification verdict.** 3/3 upheld (minor). All confirmed the untracked Bytes path; narrow trigger (large in-memory blob, large chunkSize, slow link).

<a id="f62"></a>
#### F62: Docker daemon's early error answer to POST /images/load is lost: kirc keeps writing, gets 'Broken pipe' and throws NetworkException

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/docker/DockerEngineClient.kt:88`

**Defect.** `DockerEngineClient.request` writes the whole chunked body (lines 66-71) before reading any response byte. The daemon answers as soon as its tar reader fails and closes the connection; kirc's next write fails with EPIPE and the catch at lines 88-92 throws `NetworkException("... Broken pipe")` without reading the status line and error already sent. `load` documents UnexpectedStatusException for rejected archives.

**Failure scenario.** `DockerDaemon.connect().load(Files.newInputStream(Path.of("not-an-image.bin")))` with 20 MiB of non-tar data: the caller gets NetworkException('Broken pipe') instead of the daemon's "invalid tar header" error.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F62` (commit `5a0ba39`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/docker/DockerDaemonEarlyErrorTest.kt`.

```kotlin
package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.UnexpectedStatusException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path

class DockerDaemonEarlyErrorTest {
    @Test
    fun `load surfaces the daemon's early error response instead of a broken pipe`(@TempDir dir: Path) {
        val socketPath = dir.resolve("docker.sock")
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(socketPath))
        }
        // like Go net/http: reject the archive after the first tar header, answer, and close without draining the body
        val thread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { ch ->
                    val input = Channels.newInputStream(ch)
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) {
                        val b = input.read()
                        if (b == -1) break
                        head.append(b.toChar())
                    }
                    input.readNBytes(512)
                    val body = "archive/tar: invalid tar header"
                    val response = "HTTP/1.1 500 Internal Server Error\r\nContent-Type: text/plain\r\n" +
                        "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    Channels.newOutputStream(ch).apply {
                        write(response.encodeToByteArray())
                        flush()
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        // 20 MiB of non-tar data, far more than the socket buffers can absorb
        val notAnImage = object : InputStream() {
            var remaining = 20L * 1024 * 1024

            override fun read(): Int = if (remaining-- > 0) 'x'.code else -1

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val n = minOf(len.toLong(), remaining).toInt()
                b.fill('x'.code.toByte(), off, off + n)
                remaining -= n
                return n
            }
        }
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                val e = shouldThrow<UnexpectedStatusException> { daemon.load(notAnImage) }
                e.message shouldContain "HTTP 500: archive/tar: invalid tar header"
            }
        } finally {
            server.close()
            thread.interrupt()
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.docker.DockerDaemonEarlyErrorTest'
AssertionFailedError: Expected exception de.cmdjulian.kirc.UnexpectedStatusException but a NetworkException was thrown instead.
Caused by: NetworkException: docker daemon POST /images/load (unix:///tmp/junit-.../docker.sock): ... (broken pipe)
```

**Suggested fix.** On a write-side IOException, try to read the response (status line, headers, up to ERROR_BODY_LIMIT bytes) before failing; return it or throw `errorOf()` with the write failure suppressed; fall back to NetworkException only when nothing can be read.

**Verification verdict.** 3/3 upheld (minor). All confirmed the write-before-read order; two noted a real moby daemon reports tar errors as HTTP 200 with a JSON error line, which kirc would still map via `checkLoadErrors` if it read the response.

<a id="f63"></a>
#### F63: Closing a gzip/zstd ImageArchive while a blob/verify/push read is running makes that read fail with a raw NullPointerException or a false CorruptArchiveException

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/archive/TarContent.kt:142`

**Defect.** `TarContent.close()` (lines 142-150) closes every Pass without coordinating with the thread reading it; `PassStream.read` reads without the lock. For gzip, `InflaterInputStream.close` ends the Inflater, so a reader in the inflate loop gets `NullPointerException("Inflater has been closed")`, passed through raw by `readError`. Otherwise the closed stream's IOException becomes `CorruptArchiveException("cannot read archive ...: Stream closed")`. `SuspendingImageArchive.close()` does not interrupt running calls before `blocking.close()`, making this easy to hit.

**Failure scenario.** `archive.verify()` on a gzip archive in one coroutine while another calls `archive.close()`: verify fails with NPE or CorruptArchiveException instead of IllegalStateException("archive is closed").

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F63` (commit `c440d65`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/archive/ArchiveCloseDuringReadTest.kt`.
Note: The NPE variant needs end() to land inside a concurrent inflate loop and was not reproduced deterministically.

```kotlin
package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import kotlin.random.Random

/** F63: closing a compressed archive while a blob read is running must not report the archive as corrupt. */
class ArchiveCloseDuringReadTest {
    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class, names = ["GZIP", "ZSTD"])
    fun `closing the archive during a blob read aborts the read with IllegalStateException, not a corruption report`(
        compression: Compression,
        @TempDir dir: Path,
    ) {
        val random = Random(63)
        val content = buildString { repeat(1 shl 20) { append('a' + random.nextInt(26)) } }
        val layer = ImageBuilder.layer(mapOf("big.txt" to content), MediaTypes.OCI_LAYER_TAR, Compression.NONE)
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(layer))
        val path = ArchiveBuilder.write(dir, "image.tar", ArchiveBuilder.tar(ArchiveBuilder.oci(Saved(image, "app:v1")), compression))
        val archive = ImageArchive.open(path)
        // what verify()/push see: the archive is closed (e.g. SuspendingImageArchive.close()) while the read is in flight
        shouldThrow<IllegalStateException> {
            archive.blob(layer.descriptor.digest) { stream ->
                stream.readNBytes(64 * 1024)
                archive.close()
                stream.readAllBytes()
            }
        }
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.archive.ArchiveCloseDuringReadTest'
GZIP: Expected exception IllegalStateException but a CorruptArchiveException was thrown instead.
  Caused by: CorruptArchiveException: cannot read archive /tmp/junit-.../image.tar: Stream closed
ZSTD: same, CorruptArchiveException: cannot read archive ...: Stream is closed
```

**Suggested fix.** Mark the pass closed under the lock and let the reading thread close it, or hold a per-pass lock around `tar.read`/`tar.close`; map failures after `closed` to IllegalStateException. Make `VirtualThreads.close()` interrupt running calls before `blocking.close()`.

**Verification verdict.** 3/3 upheld (minor). All agreed the abort is intended but the reported type is wrong; close-during-read is close to misuse.

<a id="f65"></a>
#### F65: A ProgressListener exception during an upload is turned into a retryable IOException; the retry can succeed, so the push reports success and the listener's exception is lost

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/image/BlobProgress.kt:27`

**Defect.** `ProgressListener.onProgress` promises exceptions fail the transfer and that it runs on the transfer's thread. During push/copy, `BlobProgress.Tracking` calls the listener from inside the request body read, which the JDK HttpClient performs on its executor; a RuntimeException fails the exchange and `HttpClient.send` rethrows it as IOException, which HttpExecutor retries for the monolithic PUT. `advanced()` sets `started`/`reported` before calling the listener, so the retry skips the event that threw and succeeds. Pusher checks `sourceFailure` only in its catch block, so the listener exception is dropped.

**Failure scenario.** A listener that throws once (e.g. a closed UI model) on a blob of 1 MiB or less: the push succeeds after an extra round trip and backoff, and the exception is silently lost.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F65` (commit `0fe2b56`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/image/ProgressListenerFailureRetryTest.kt`.

```kotlin
package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * F65: a [ProgressListener] exception thrown from inside the upload body is reported by the JDK HttpClient as an
 * IOException, retried as a network error, and the retry succeeds, so the push reports success and the listener's
 * exception is lost although [ProgressListener.onProgress] promises that it fails the transfer.
 */
@Timeout(60)
class ProgressListenerFailureRetryTest {
    private val registry = FakeRegistry()

    // default retries (maxAttempts 3), as a consumer gets them
    private val client: RegistryClient = registry.client { maxAttempts(3) }

    @AfterEach
    fun close() {
        client.close()
        registry.close()
    }

    private class ListenerAbort : RuntimeException("listener aborts the transfer")

    @Test
    fun `an exception thrown by the progress listener during an upload fails the push`(@TempDir dir: Path) {
        val image = ImageBuilder.image(Platform("linux", "amd64"))
        val layout = image.writeLayout(dir)
        val thrown = AtomicInteger()
        // throws once, on the first STARTED event (sent from the first read of an upload body)
        val listener = ProgressListener { event ->
            if (event.kind == ProgressEvent.Kind.STARTED && thrown.compareAndSet(0, 1)) throw ListenerAbort()
        }

        val failure = shouldThrowAny { client.images().push(registry.reference("app:v1"), layout, TransferOption.progress(listener)) }

        thrown.get() shouldBe 1
        failure.shouldBeInstanceOf<ListenerAbort>()
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.image.ProgressListenerFailureRetryTest'
an exception thrown by the progress listener during an upload fails the push(Path) FAILED
AssertionFailedError: Expected a throwable, but nothing was thrown.
```

**Suggested fix.** Do not call the user listener from inside the request body: record progress in an AtomicLong and emit events from the transfer thread, or store a listener exception and fail the read with a non-retryable marker; check that holder in Pusher after `client.pushBlob` returns.

**Verification verdict.** 3/3 upheld (minor). All traced the JDK wrapping and the retry; cited BlobProgress.kt:219 does not exist (file has 54 lines), corrected to `advanced()` at line 27. A listener that throws on every event still fails at COMPLETED, just late.

<a id="f67"></a>
#### F67: Every file kirc writes through a temp file ends up 0600 owner-only, and a replaced target loses its existing permissions

- **Severity:** minor
- **Module:** kirc
- **Location:** `kirc/src/main/kotlin/de/cmdjulian/kirc/image/OciLayout.kt:35`

**Defect.** `OciLayout.writeAtomically` creates its temp file with `Files.createTempFile(target.parent, ...)` without a FileAttribute, which on POSIX is rw------- regardless of umask, then moves it over the target. Used for oci-layout, blobs, manifests, index.json and both Path exports; `RegistryClient.blob(..., Path)` uses the same pattern. The only permission contract in the project (DockerConfig.write) keeps existing permissions and uses 0600 only for new credential files.

**Failure scenario.** With umask 022, `ImageOperations.pull(ref, Path.of("/srv/layouts/app"))` or `export(ref, Path.of("app.tar"))` produces 0600 files; containerd/podman, a web server or a container user with another uid gets EACCES. Re-exporting over an existing 0644 file makes it 0600.

**Reproduction.** Status: failing test.
Branch `scratch/bug-sweep-F67` (commit `e910bb4`), test `kirc/src/test/kotlin/de/cmdjulian/kirc/image/OciLayoutPermissionsTest.kt`.
Note: `RegistryClient.blob(..., Path)` is not covered by the test.

```kotlin
package de.cmdjulian.kirc.image

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class OciLayoutPermissionsTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `a new file written atomically gets the umask-based mode of a plainly created file`() {
        assumeTrue("posix" in FileSystems.getDefault().supportedFileAttributeViews())
        // a file created the normal way honours the process umask (e.g. rw-r--r-- under umask 022)
        val plain = directory.resolve("plain")
        Files.newOutputStream(plain).use { it.write(1) }

        val written = directory.resolve("index.json")
        OciLayout.writeAtomically(written) { it.write(1) }

        Files.getPosixFilePermissions(written) shouldBe Files.getPosixFilePermissions(plain)
    }

    @Test
    fun `replacing an existing file keeps its permissions`() {
        assumeTrue("posix" in FileSystems.getDefault().supportedFileAttributeViews())
        val target = directory.resolve("app.tar")
        Files.newOutputStream(target).use { it.write(1) }
        val mode = PosixFilePermissions.fromString("rw-r--r--")
        Files.setPosixFilePermissions(target, mode)

        OciLayout.writeAtomically(target) { it.write(2) }

        Files.getPosixFilePermissions(target) shouldBe mode
    }
}
```

```
$ ./gradlew :kirc:test --tests 'de.cmdjulian.kirc.image.OciLayoutPermissionsTest'
new file:  expected:<[OWNER_READ, OWNER_WRITE, GROUP_READ, GROUP_WRITE, OTHERS_READ]> but was:<[OWNER_READ, OWNER_WRITE]>
replaced:  expected:<[OWNER_READ, OWNER_WRITE, GROUP_READ, OTHERS_READ]> but was:<[OWNER_READ, OWNER_WRITE]>
```

**Suggested fix.** In one shared helper, copy an existing target's permissions or apply the umask-equivalent default to the temp file (or create it with `Files.newOutputStream(temp, CREATE_NEW, WRITE)` under a random name). Use it from `writeAtomically` and `RegistryClient.blob(..., Path)`.

**Verification verdict.** 3/3 upheld (minor). All confirmed the JDK default and the move; not a concurrency bug, files are more restrictive, not less.

## 5. Refuted findings

| id | title | location | verdict | why refuted |
|---|---|---|---|---|
| F02 | 401 storm on parallel transfers re-runs the credential provider once per in-flight request | `auth/Authorizer.kt:113` | 2/3 refuted | Duplicate credential-helper runs are extra work, not incorrect behaviour; the KDoc promises coalescing only for token fetches, and "a 401 invalidates the token and credentials" is documented. |
| F06 | BlobPusher.release only swallows KircException, so an IllegalStateException from cancelUpload on a closed client replaces the upload failure | `client/BlobPusher.kt:65` | 2/3 refuted | IllegalStateException is the documented signal for use after close and names the real root cause; the replaced NetworkException is only a symptom of the same close. |
| F07 | completeUpload turns DIGEST_INVALID into DigestMismatchException without a cause | `client/RegistryClient.kt:581` | 3/3 refuted | Documented, tested mapping; the full registry message (status, codes, detail) is copied into the new exception, and `actual == null` marks it as registry-reported. |
| F21 | DOCKER_TLS_VERIFY values other than 1/true disable verification | `docker/DockerEngineClient.kt:172` | 2/3 refuted | Strict boolean parsing is deliberate and pinned by a test (`DOCKER_TLS_VERIFY=0` disables verification); only unusual values remain. |
| F34 | CredentialHelper ignores an interrupt while the helper keeps producing output | `docker/CredentialHelper.kt:210` | 3/3 refuted | Each drain empties the pipe, so a realistic helper leaves empty polls where `Thread.sleep` throws on the interrupt within microseconds; only a pathological stderr flood could trigger it. |
| F36 | DockerDaemon over TLS cannot be interrupted on platform threads and has no connect/read timeout | `docker/DockerEngineClient.kt:110` | 2/3 refuted | The documented model is virtual threads, where interrupting SSLSocket I/O does abort; the missing timeout applies to all schemes and is a design choice. |
| F39 | Prompt cancellation drops a created upload session (startUpload, mountBlob, uploadMonolithic) in the coroutine facade | `coroutines/SuspendingRegistryClient.kt:139` | 3/3 refuted | The same orphan session occurs, far more likely, when a cancel lands during the POST, in the blocking API too; registries purge abandoned sessions and no client resource leaks. |
| F43 | ImageArchive.open(InputStream) never closes the decompressing stream | `archive/ImageArchive.kt:575` | 2/3 refuted | Closing it would close the caller's input, which the contract forbids; zstd is pure Java and gzip's Inflater is reclaimed by its Cleaner under the heap churn each call creates. |
| F45 | blob(..., BlobReader) returns the reader's result as verified when the reader swallowed the DigestMismatchException | `client/RegistryClient.kt:402` | 2/3 refuted | The mismatch is thrown into the caller's reader; swallowing it is the caller's choice and violates the documented ImageSink contract. |
| F49 | verifyLayers drains and hashes the rest of a layer when decompression fails | `archive/ImageArchive.kt:221` | 2/3 refuted | Documented drain-on-close; cost bounded by the success path for a valid layer of the same size, correct exception still thrown, interrupts still honoured. |
| F51 | ChunkedInputStream's LF-only tolerance eats the first byte of the next chunk-size line | `docker/DockerEngineClient.kt:303` | 3/3 refuted | Only reachable with a peer that violates HTTP/1.1 chunk framing; Docker/Podman (Go net/http) always send CRLF. At most a misleading comment. |
| F55 | An interrupt just after the upload POST returns loses the new session before it is built | `client/RegistryClient.kt:477` | 2/3 refuted | Microsecond window within an unavoidable larger window (interrupt during the POST); `abandoned` is a best-effort internal hook and the registry expires the session. |
| F59 | Disposing a startUpload/mountBlob/uploadMonolithic Mono after the POST succeeded drops the session (reactor twin of F39) | `reactor/VirtualThreadScheduler.kt:46` | 3/3 refuted | Documented cancellation semantics; callers can recover the session with `doOnDiscard`; the same orphan occurs inherently when cancelling during the POST. |
| F64 | Closing an uncompressed ImageArchive neither aborts running reads nor rejects later blob()/push | `archive/TarContent.kt:102` | 2/3 refuted | No contract promises aborting in-flight reads; reads finish with correct verified data, every channel is closed by its consumer, and facade calls after close are rejected. |
| F66 | RegistryHttp keeps the plain-http fallback for the client lifetime after one transient https failure | `transport/RegistryHttp.kt:32` | 2/3 refuted | The KDoc documents picking the endpoint once (first `/v2/` that answers); only applies to registries explicitly marked insecure. |
