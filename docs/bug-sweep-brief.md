# kirc: exhaustive bug sweep (core, coroutines, reactor, thread handling)

> The brief of the first pass (2026-12). Its bug classes still apply; for how to run a sweep now (scope, one round,
> fixing what is confirmed), follow `docs/bug-sweep-playbook.md`.

## Goal
Find every real bug left in kirc v2, with the focus on concurrency: interrupt handling, cancellation, thread and
resource lifecycle. Output is a verified findings report. **Do not fix anything in this run** — the findings will be
handed to the agent preparing RC5 (another worktree is already working on a separate list, see "Known / out of scope").

## Scope
In scope (from origin/main, this worktree, branch `audit/core-concurrency-sweep`):
- `kirc` (core): transport (`JdkHttpTransport`, `PendingExchange`, watchdog, retries / Retry-After sleeps, auth/token
  refresh), `RegistryClient`, `ImageOperations` (resolve/pull/push/copy/export, parallel transfers and their pools),
  `ImageArchive` (import/export, temp files, compression encoders), blob streams, digest-verifying streams, docker config
  and credential helpers (process spawning, timeouts).
- `kirc-coroutines`: the suspending facade. Does cancelling a coroutine abort the HTTP exchange and the virtual thread it
  owns? Context propagation, dispatcher use, Flow pagination cancellation, progress callbacks in the caller's context,
  exception transparency (CancellationException swallowed or wrapped?).
- `kirc-reactor`: Mono/Flux facade. Dispose/cancel propagation to the running virtual thread and HTTP exchange, signals after
  cancel, backpressure on Flux pagination, error vs cancel races, blocking calls on non-blocking schedulers.
- `kirc-kotlin` only where it touches threading. `kirc-testing` only if it can make tests lie (flaky waits, leaked containers).
Out of scope: `samples/native-cli`, benchmarks, docs.

## Bug classes to hunt
- Interrupt flag lost or swallowed (`Thread.interrupted()`, catch InterruptedException without restoring, wrapping it in a
  KircException so callers can't tell cancel from failure).
- Cancellation not propagated (coroutine/Reactor cancel leaves a virtual thread or HTTP exchange running; partial work
  continues after the caller gave up).
- Resource leaks on any exit path: InputStreams/HttpResponse bodies, temp files/dirs, executors/virtual threads, encoder
  buffers, credential-helper processes, file handles in archives — especially on cancel and exceptions.
- Races: shared mutable state, token cache refresh, pool shutdown vs submit, watchdog vs completion, double completion.
- Partial results left behind: half-written blobs/OCI layout/archives that look complete; digest verification bypassed
  on some path.
- Exception mapping: wrong KircException subtype, lost causes, CancellationException/InterruptedException turned into
  generic errors, errors after cancel delivered to callers.
- Retry correctness: retrying non-idempotent requests, retrying after cancel, unbounded sleeps, not honouring interrupts.
- Memory bound violations (claimed fixed 64 KiB buffering) and GraalVM native-image hazards (reflection, class init).

## How (ultracode)
Run it as a workflow: one finder per area (core transport, operations + transfer pools, archive + streams, docker config /
credential helpers, coroutines facade, reactor facade), each with the bug-class list above. Then adversarially verify every
finding with 2–3 independent skeptics that try to refute it against the code (kill it on majority refute), and loop
until a round finds nothing new. A completeness critic at the end. Where possible each surviving finding gets a concrete
reproduction: a failing test sketch (or a real failing test written in a scratch branch, not committed to main).

## Known / out of scope (already handled in the RC5 PR, don't re-report)
- `transport/PendingExchange.kt` `finish()` clearing a real cancel interrupt that races the watchdog timeout.
- `ImageArchive.image()` throwing IllegalArgumentException instead of a KircException.
- System proxy not supported (intentional).

## Output
Write the report to `docs/bug-sweep-2026-12.md` in this worktree (do not commit to main; committing on this branch is fine)
with, per finding: id, severity (critical/major/minor), module, file:line, the defect, a concrete failure scenario,
reproduction (test sketch), suggested fix, and verification verdict. Also list refuted findings briefly. Reply with the
report path and the count per severity.
