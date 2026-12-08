# kirc bug sweep playbook (pass 5 and later)

How to run another verified bug sweep of kirc end to end: find, verify, fix with a test, integrate, PR, merge. It is
what settled in over four passes in 2026-12 (PRs #223, #228, #232; record in `docs/bug-sweep-2026-12.md`). Its companions in this folder: `bug-sweep-brief.md`
(the bug classes) and `bug-sweep-workflow-template.js` (the pass-4 workflow script).

## 0. Before you start

- **Is a sweep worth it?** Pass 3 over unchanged core code found 8 minor items; pass 4 over a new 2,100-line feature
  (`kirc dive`) found 33, 8 major. New, unreviewed code is where the bugs are. If `main` changed little since the
  last sweep, do a single focused review of the new diff instead (one reviewer + verify + fix), not a full sweep.
- **Read first:**
  - `docs/bug-sweep-brief.md`: the bug classes (interrupts, cancellation, leaks, races, partial
    results, exception mapping, retries, memory bounds, GraalVM). Its "Output"/"do not fix" parts are outdated: sweeps
    now fix what they confirm.
  - `docs/bug-sweep-2026-12.md`, sections 0 and "Second/Third/Fourth pass": every earlier finding with its id
    (F01–F67, S01–S21, T01–T14, U01–U38), confirmed and refuted. Nothing there may be re-reported unless its fix is
    wrong or incomplete.
  - `AGENTS.md`: the rules every fix must keep (below).
- **Scope = what changed since the last sweep**, plus a light pass over the rest:
  - Last swept state: `main` at `759e126` (after #232 and #233). `git log --oneline 759e126..origin/main` and
    `git diff --stat 759e126 origin/main` give the new work.
  - New features and big diffs get dedicated reviewers; untouched areas get "light check, report only clear defects"
    finders.
- **Ids:** use the next letter, `V01…` for pass 5, then `W`, and so on.
- **Cost and time (for planning):** pass 3: 63 agents, 3.3M tokens, 47 min. Pass 4: 159 agents, 6.7M tokens, 2 h 20 min
  (33 fixes). Then about 20–30 min for the PR's CI (macOS release builds are slower still, ~22 min).

## 1. Setup

1. `git fetch origin`; create a worktree or branch from `origin/main`, for example `fix/sweep5-<focus>`. Note its head SHA:
   every fix agent must build on exactly it.
2. Copy the workflow template `docs/bug-sweep-workflow-template.js` (the pass-4 script) and edit:
   - `HEAD`, `BRANCH`, the `COMMON` text (what is new since the last sweep, which id ranges exist),
   - `REVIEWERS` (one per new feature or risky diff) and `FINDERS` (areas),
   - id prefix (`V`), branch prefix (`sweep5/`), and the report section title ("Fifth pass").
3. Running it needs the Workflow tool, which only runs when the user opted in (ultracode or "use a workflow"). Without
   it, run the same stages with sequential subagents; the shape stays the same.

## 2. The workflow shape (one round, no loop-until-dry)

**One round only.** Pass 1 looped until dry, hit its 4-round cap, and produced 52 "findings" that were about 20 root
causes. One round with good scoping plus strict verification gives most of the value at a fraction of the cost.

1. **Find** (parallel, ~10–14 agents, structured output: title, severity, module, file, line, relatesTo, defect,
   scenario, suggestedFix):
   - **Diff reviewers**, one per new feature or risky change: tell each exactly which commits/files and which failure
     modes to check. Pass 4 used: analyzer semantics, TUI and terminal state, the CLI changes, tests and build.
   - **A test-lying reviewer**: would each new test still pass if its fix or feature were reverted? Sleeps, timing,
     leaked threads, servers or temp files? (It found T05: cancel tests that passed with no cancellation at all.)
   - **A hotspot reviewer** for code where earlier passes merged several fixes by hand (so far:
     `HttpExecutor` close/retry, `RegistryClient.verifyingBlob`, `DockerDaemon.streamLoad`, `BlobPrefetcher`).
   - **Area finders** for the rest: transport/client/auth, image ops/archive, docker/facades, CLI.
   - **A cross-cutting grep finder**: `InterruptedException`, `catch (e: Exception/Throwable)`, `runCatching`, thread
     and executor creation, `join(`, `Thread.sleep`, locks, `@Volatile`, atomics, `createTemp*`, shutdown hooks,
     `ProcessBuilder`, `readAllBytes`, `ByteArrayOutputStream`, reflection.
   - **An adversarial-input finder** for anything parsing untrusted data (tar, manifests, names): crafted inputs that
     crash, hang, blow memory, give wrong numbers, or inject terminal escape codes.
   - Every finder prompt: report only real defects with a concrete triggering scenario; no style nits, no documented
     behaviour; do not modify files; an empty list is a valid answer.
2. **Dedup** (one agent): same root cause at the same code = one; drop anything that restates an earlier id without
   claiming its fix is wrong. Assign ids.
3. **Verify** (3 skeptics per candidate, in parallel, each told to try to REFUTE and lean refuted when uncertain):
   - correctness lens: trace the exact path on HEAD, guards, finally blocks, callers;
   - contract lens: documented or intended (KDoc, README, docs, CHANGELOG, tests)? real user impact?
   - reproducibility lens: can a user trigger it with real timing and inputs? do existing tests already cover it?
   - Keep a finding if at least 2 of 3 uphold it; severity = median of the upholders.
4. **Fix** (one agent per confirmed finding, `isolation: 'worktree'`, 4 at a time, most severe first). Each agent:
   1. `git switch -c sweep5/<id>; git reset --hard <HEAD>`. Workflow worktrees start at the repo root's checkout, NOT at
      the sweep base; without this reset agents build on the wrong code.
   2. Write a minimal deterministic failing test first, run only it, and confirm it fails for the right reason.
   3. Fix the root cause; update KDoc/README if behaviour changes; never weaken or delete existing tests (if a test
      asserted the bug, adjust it minimally and say so).
   4. Run the new test, the area's tests and `./gradlew ktlintFormat ktlintCheck kdocCheck`.
   5. Commit on its branch with a conventional message ending in the Co-Authored-By line; do not push.
   6. Return status (`fixed` / `not-reproducible` / `failed`), commits, test class, and whether the test failed before
      the fix.
5. **Integrate** (one agent, in the sweep worktree on the sweep branch):
   1. Cherry-pick every fix branch, most severe first. Expect conflicts when several fixes touch one file (pass 4:
      `DiveAnalyzer`, `DiveTui`, `ProgressRenderer`). Resolve them keeping both intents, then re-run the affected tests.
   2. Watch for combination bugs and fix them in separate commits: duplicate helpers (two `sanitizeForTerminal`), two
      limits that disagree, one fix changing what another's test expects.
   3. Full checks: `./gradlew ktlintFormat ktlintCheck kdocCheck test` (Docker available), `./gradlew :kirc:reflectionGuard`,
      `./gradlew :samples:native-cli:smokeTest`. Push nothing that fails.
   4. Docs: add "## Fifth pass (…)" after the last pass section in `docs/bug-sweep-2026-12.md` (candidate counts, a
      table id/severity/file:line/issue/fix commit, refuted ones with reasons, confirmed-but-unfixed ones). Add
      CHANGELOG lines (see section 4).
   5. `git push -u origin <branch>` (never force); delete the local `sweep5/*` branches.

## 3. Rules every fix must keep (AGENTS.md and lessons)

- **No reflection anywhere, tests included.** For internal state, add a small `internal` accessor. To list API methods,
  parse class files with `java.lang.classfile` (see `ApiMethods` in `kirc/src/test/.../FacadeTestSupport.kt`). The
  `:kirc:reflectionGuard` task catches even field reflection from tests.
- Explicit imports; no `Unsafe`, JNI or FFM; GraalVM native-image must work without hand-written reachability metadata.
- Tests: kotest matchers, latches not sleeps, no network or Docker unless unavoidable, no fixed ports.
- **Timing tests must force their window.** The coroutine daemon test flaked on native because the blocking call could
  finish before the caller had suspended (`withContext` then returns without a dispatch). Gate the fake server on a
  task run on the caller's single-thread executor, or similar. A test that only passes because it is slow enough is a bug.
- Sonar new-code coverage must stay at 80% or more.
- Shell is zsh: `$var:x` is a modifier (use `${var}`), unmatched globs are hard errors, no word splitting of unquoted
  variables. Gradle keeps only the last `--tests` filter when the same task is repeated: put all filters under one task.

## 4. PR, CI, merge, release

1. **CHANGELOG:** if the top section is already a released tag (check `gh release list`), open a new section for the
   next RC instead of adding to a released one. Test-only fixes need no line; fixes to a feature that is new in this
   release can be one combined line.
2. **Open the PR** against `main` with: scope, counts (candidates / distinct / confirmed / refuted), the major findings
   one line each, behaviour changes users will notice, test plan. End the body with the Claude Code line.
3. **CI** (JVM, Native, SonarCloud), usually 12–25 min, sometimes more:
   - A red Native job on a test the PR did not touch is probably a flake: grep earlier failed runs for the same test
     (`gh run view <id> --log-failed`), re-run with `gh run rerun <id> --failed`, and fix the flake in a separate PR.
   - Sonar failure: read the gate (`api/qualitygates/project_status?projectKey=cmdjulian_kirc&pullRequest=N`); usually
     new-code coverage under 80%, so add tests for the files with the most uncovered new lines.
   - The PR conflicts with `main` (another PR merged): merge `origin/main` into the branch; CI does not run on a
     conflicting PR.
4. **Merge and release only when the user says so.** Merge: `gh pr merge N --squash --match-head-commit <sha>` (or
   `--auto --squash` if asked). Release: `gh release create vX --prerelease --generate-notes --target <merge sha>`,
   which runs `Release CLI`. All 4 native binaries plus the JVM jar must be attached; re-run a job whose runner died.

## 5. Cleanup

- Remove the fix worktrees (`git worktree list | grep .claude/worktrees/wf_` → `git worktree remove --force`, then
  `git worktree prune`) after checking that each is clean and its commit is merged.
- Remove large scratch files (perf tars) and merged local branches.

## 6. Report back to the user

- Total fixes, split by severity; the major ones in plain words; the behaviour changes users will notice.
- PR link and CI state; anything confirmed but not fixed, and why.
- Whether another pass is worth it. Rule of thumb: if this pass found only minor edge cases and no major issue in
  code that was already swept, stop and prefer other methods (chaos tests with a randomly misbehaving fake registry,
  property/fuzz tests for tar and archive parsing, real-world RC usage).
