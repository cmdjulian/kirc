// Template: the workflow script of the fourth bug sweep pass (kirc dive + CLI), see docs/bug-sweep-playbook.md.
// Before reuse, edit HEAD, BRANCH, COMMON (what is new since the last pass, the existing id ranges), REVIEWERS, FINDERS,
// the id prefix (U -> next letter), the branch prefix (sweep4/) and the report section title in the Integrate prompt.
export const meta = {
  name: 'kirc-sweep4-cli-dive',
  description: 'Fourth pass: kirc dive + CLI focus, light core check; one round, 3-skeptic verify, fix each survivor with a test, integrate on fix/sweep4-cli-dive',
  phases: [
    { title: 'Find', detail: '4 dive/CLI reviewers + 6 area finders, one round' },
    { title: 'Dedup' },
    { title: 'Verify', detail: '3 lens-diverse skeptics per finding' },
    { title: 'Fix', detail: 'failing test + fix per finding, isolated worktrees, chunks of 4' },
    { title: 'Integrate', detail: 'cherry-pick, full build, push branch' },
  ],
}

const HEAD = 'e8921830ffea13bd774e128fb2ed5230cd73e72a'
const BRANCH = 'fix/sweep4-cli-dive'
const CLI = 'samples/native-cli/src/main/kotlin/de/cmdjulian/kirc/samples/cli'

const COMMON = `Repo: kirc (Kotlin, JDK 25, virtual threads, GraalVM native-image CLI in samples/native-cli), the current working directory, at current main (commit ${HEAD}, branch ${BRANCH}). Three earlier sweep passes over the core libraries are recorded in docs/bug-sweep-2026-12.md (F01..F67, S01..S21, T01..T14, confirmed and refuted) and docs/bug-sweep-brief.md lists the bug classes (interrupt/cancel handling, resource and temp-file leaks on any exit path, races, partial results that look complete, integrity bypass, exception mapping, memory bounds, GraalVM hazards). New since then, all in the CLI: PR #230 \`kirc dive\` (a dive-style interactive image explorer: ${CLI}/DiveAnalyzer.kt, DiveTui.kt, DiveCommand.kt, DiveTest.kt), PR #229 (transfer summary formatting) and PR #231 (auto-detect local archives/layouts, error messages; Transport.kt, Main.kt), plus build/release workflow changes (\`git diff 031e55e..${HEAD}\`). AGENTS.md rules that count as defects when broken: no reflection (also not in tests), no Unsafe/JNI/native access, explicit imports, GraalVM native-image must work without hand-written reachability metadata. Do NOT re-report earlier findings unless their fix is wrong. Only report real defects with a concrete triggering scenario you can point at in code (wrong output, crash, hang, leak, corrupted terminal, security issue on untrusted input, native-image failure); no style nits, no documented/intended behaviour, no feature requests. Do not modify files.`

const REVIEWERS = [
  { key: 'rev-dive-analyzer', prompt: `DIVE ANALYZER: read ${CLI}/DiveAnalyzer.kt in full (and how DiveCommand feeds it). Check layer filesystem semantics against the OCI image spec and Docker: whiteouts (.wh.<name>), opaque directories (.wh..wh..opq), files replaced by directories and vice versa, hardlinks (link targets in earlier/later layers), symlinks, PAX/GNU long names, "./" prefixes and trailing slashes, duplicate entries in one layer; wasted-space / efficiency / "removed" / "modified" accounting vs dive's definitions; per-layer and cumulative sizes; compressed vs uncompressed sizes; empty layers; images with a single layer; multi-platform indexes. Memory: is the whole tree of a large image (100k+ files) kept in a reasonable bound, any per-entry content buffering? Untrusted input: path traversal, absurd entry counts or name lengths, malformed tar/gzip/zstd, digest verification of layers before trusting them. Interrupt/cancel: Ctrl+C while analysing, streams/temp files closed on every path.` },
  { key: 'rev-dive-tui', prompt: `DIVE TUI: read ${CLI}/DiveTui.kt and DiveCommand.kt in full. Check: terminal state (raw mode / echo, alternate screen, hidden cursor, mouse modes) is restored on every exit path: normal quit, exception while rendering, Ctrl+C / SIGINT, SIGTERM, EOF on stdin, piped/non-TTY stdin or stdout (must not hang or spew escape codes); how raw mode is entered (stty via ProcessBuilder? Mordant? JNI/FFM -> AGENTS.md violation, native-image problems); input reader thread lifecycle (left running, blocking read never released, race with shutdown); key decoding (partial escape sequences, multi-byte UTF-8, unknown keys); resize handling; rendering with wide/combining characters, very long names, tiny terminals (width/height < needed -> negative sizes, IndexOutOfBounds, division by zero); scrolling/selection bounds on empty trees or after filtering/collapsing; CI/--ci mode thresholds and exit codes (the dive-style lowestEfficiency/highestWastedBytes/highestUserWastedPercent rules) correct and documented.` },
  { key: 'rev-cli-pr231-229', prompt: `CLI CHANGES of PRs #229 and #231: \`git show d533274 e892183\` and read the touched files in full (Transport.kt, Main.kt, CopyCommand.kt, ProgressRenderer.kt, KircCli.kt). Check: local archive/layout auto-detection misclassifying references (a registry reference that happens to exist as a relative path, docker.io names vs directories, Windows paths, "-" for stdin/stdout, symlinks), TOCTOU between detection and use, error-message mapping that hides the real cause or exits 0 on failure, byte formatting edge cases (0, negative, Long.MAX_VALUE, rounding to "1024.0 KiB"), progress renderer concurrency (several transfer threads writing), output after completion.` },
  { key: 'rev-dive-tests-build', prompt: `TESTS AND BUILD of the new code: ${'samples/native-cli/src/test/kotlin/de/cmdjulian/kirc/samples/cli'}/DiveTest.kt and CliTest.kt, samples/native-cli/smoke-test.sh, samples/native-cli/build.gradle.kts, build.gradle.kts, .github/workflows/build.yml and release.yml changes (\`git diff 031e55e..${HEAD} -- .github build.gradle.kts samples/native-cli/build.gradle.kts samples/native-cli/smoke-test.sh\`). Check: tests that would still pass if dive were broken (assert nothing meaningful, timing-dependent, depend on network/Docker Hub without need), tests using reflection, the -march single-source rule (release.yml must only pass -PnativeMarch, -march only in samples/native-cli/build.gradle.kts), native-image config that needs reachability metadata, release matrix mistakes (wrong artifact names, missing targets, smoke test not covering dive).` },
]

const FINDERS = [
  { key: 'find-cli-rest', prompt: `AREA SWEEP: the rest of the CLI ${CLI}/** (everything except the Dive* files): copy/inspect/update/login/etc. commands, signal handling, exit codes, temp files, stdout/stderr separation, closing clients/daemons on every path, Ctrl+C during transfers.` },
  { key: 'find-core-transport-client', prompt: `LIGHT CORE CHECK (three passes already, report only clear defects): kirc/src/main/kotlin/de/cmdjulian/kirc/transport/**, client/**, auth/**.` },
  { key: 'find-core-image-archive', prompt: `LIGHT CORE CHECK (three passes already, report only clear defects): kirc/src/main/kotlin/de/cmdjulian/kirc/image/** and archive/** (incl. BlobPrefetcher).` },
  { key: 'find-core-docker-facades', prompt: `LIGHT CORE CHECK (three passes already, report only clear defects): kirc/src/main/kotlin/de/cmdjulian/kirc/docker/**, kirc-coroutines/src/main/**, kirc-reactor/src/main/**, kirc-kotlin/src/main/**.` },
  { key: 'find-crosscut-cli', prompt: `AREA SWEEP, cross-cutting by content over samples/native-cli/src/main and the dive code: grep InterruptedException, catch (e: Exception/Throwable), runCatching, Thread(, newVirtualThread, join(, Thread.sleep, synchronized, @Volatile, Atomic*, createTemp*, deleteOnExit, addShutdownHook, ProcessBuilder, System.in, readAllBytes, ByteArrayOutputStream, toList() on streams of tar entries, Class.forName, ServiceLoader, reflection, exitProcess; check each hit.` },
  { key: 'find-dive-adversarial', prompt: `ADVERSARIAL INPUT for kirc dive: think like an attacker or a weird real-world image. Construct concrete inputs (a tar layer, an index, a config) that make DiveAnalyzer/DiveTui crash, hang, use unbounded memory, show wrong numbers, or print terminal escape sequences from file names (ANSI injection from untrusted names!). Trace each through the code and report only those that really break.` },
]

const FINDINGS = {
  type: 'object',
  properties: {
    findings: {
      type: 'array',
      items: {
        type: 'object',
        properties: {
          title: { type: 'string' },
          severity: { type: 'string', enum: ['critical', 'major', 'minor'] },
          module: { type: 'string' },
          file: { type: 'string' },
          line: { type: 'integer' },
          relatesTo: { type: 'string', description: '"#230" dive, "#231", "#229", "build", an earlier F/S/T id whose fix is wrong, or "new"' },
          defect: { type: 'string' },
          scenario: { type: 'string' },
          suggestedFix: { type: 'string' },
        },
        required: ['title', 'severity', 'module', 'file', 'line', 'relatesTo', 'defect', 'scenario', 'suggestedFix'],
      },
    },
  },
  required: ['findings'],
}
const DEDUP = { type: 'object', properties: { keep: { type: 'array', items: { type: 'integer' } } }, required: ['keep'] }
const VERDICT = {
  type: 'object',
  properties: { refuted: { type: 'boolean' }, reason: { type: 'string' }, severity: { type: 'string', enum: ['critical', 'major', 'minor'] } },
  required: ['refuted', 'reason', 'severity'],
}
const FIX = {
  type: 'object',
  properties: {
    status: { type: 'string', enum: ['fixed', 'not-reproducible', 'failed'] },
    branch: { type: 'string' },
    commits: { type: 'array', items: { type: 'string' } },
    testClass: { type: 'string' },
    testFailedBeforeFix: { type: 'boolean' },
    summary: { type: 'string' },
  },
  required: ['status', 'branch', 'commits', 'summary', 'testFailedBeforeFix'],
}

phase('Find')
const all = [...REVIEWERS, ...FINDERS].map(a => ({ ...a, text: `${COMMON}\n\n${a.prompt}\n\nRead every file in scope in full, follow call chains, report what is really broken (empty list is valid).` }))
const found = (await parallel(all.map(a => () => agent(a.text, { label: a.key, phase: 'Find', schema: FINDINGS }))))
  .filter(Boolean).flatMap(r => r.findings)
log(`${found.length} candidates from ${all.length} agents`)

phase('Dedup')
let fresh = []
if (found.length) {
  const list = found.map((c, i) => `${i}: [${c.relatesTo}] ${c.file}:${c.line} — ${c.title}\n   ${c.defect.slice(0, 400)}`).join('\n')
  const d = await agent(`Deduplicate these bug candidates. Same root cause at the same code = duplicate; keep the most precise one. Also drop any that merely restate an earlier finding in docs/bug-sweep-2026-12.md WITHOUT claiming its fix is wrong. Return kept indices.\n\n${list}`, { label: 'dedup', phase: 'Dedup', schema: DEDUP })
  const keep = d ? [...new Set(d.keep)].filter(i => i >= 0 && i < found.length) : found.map((_, i) => i)
  fresh = keep.map((i, n) => ({ ...found[i], id: `U${String(n + 1).padStart(2, '0')}` }))
}
log(`${fresh.length} distinct candidates`)

phase('Verify')
const lenses = [
  'CORRECTNESS lens: trace the exact code path on HEAD; does the claimed sequence actually happen? Check guards, finally blocks, callers. For dive semantics, compare with the OCI image spec layer rules and what wagoodman/dive reports.',
  'CONTRACT lens: is this documented/intended (KDoc, README incl. samples/native-cli/README.md, docs/, CHANGELOG, existing tests)? Already known or out of scope? Real impact for a CLI user?',
  'REPRODUCIBILITY lens: can a user trigger it with real images, terminals and timing? Do existing tests already cover the scenario and pass?',
]
const judged = await parallel(fresh.map(f => () => parallel(lenses.map((lens, i) => () => agent(
  `${COMMON}\n\nYou are an adversarial skeptic. Try hard to REFUTE this bug report against the actual code on HEAD. ${lens} Set refuted=false only if the defect is real and triggerable; when genuinely uncertain lean refuted=true.\n\n${f.id}: ${f.title}\nLocation: ${f.file}:${f.line}\nRelates to: ${f.relatesTo}\nDefect: ${f.defect}\nScenario: ${f.scenario}`,
  { label: `verify:${f.id}:${i + 1}`, phase: 'Verify', schema: VERDICT })))
  .then(vs => {
    const v = vs.filter(Boolean), up = v.filter(x => !x.refuted)
    const order = { critical: 3, major: 2, minor: 1 }
    const sev = up.map(x => x.severity).sort((a, b) => order[b] - order[a])
    return { ...f, votes: v, upheld: up.length, severity: up.length >= 2 ? sev[Math.floor((sev.length - 1) / 2)] : f.severity }
  })))
const confirmed = judged.filter(Boolean).filter(f => f.upheld >= 2)
const refuted = judged.filter(Boolean).filter(f => f.upheld < 2)
log(`${confirmed.length} confirmed, ${refuted.length} refuted`)

phase('Fix')
const order = { critical: 0, major: 1, minor: 2 }
confirmed.sort((a, b) => order[a.severity] - order[b.severity])
for (let i = 0; i < confirmed.length; i += 4) {
  await parallel(confirmed.slice(i, i + 4).map(f => () => agent(
    `You are fixing one verified bug in kirc, in an ISOLATED git worktree. Steps:\n1. git fetch origin; git switch -c sweep4/${f.id}; git reset --hard ${HEAD} (current main; always build on it).\n2. Write a minimal deterministic failing test reproducing it (kotest matchers, the module's conventions, e.g. samples/native-cli/src/test for CLI/dive code; latches not sleeps; no Docker or network unless unavoidable; NO reflection at all: expose a small internal accessor if needed). Run only it (./gradlew :<module>:test --tests '<fqcn>', for the CLI the module is :samples:native-cli) and confirm it FAILS for the right reason.\n3. Fix the root cause (explicit imports, no Unsafe/JNI/FFM, no reflection, GraalVM native-image friendly without reachability metadata, KDoc/README updated if behaviour changes). Do not weaken or delete existing tests; if one asserted the buggy behaviour, adjust it minimally and say so.\n4. Run the new test, the module's tests for that area, and ./gradlew ktlintFormat ktlintCheck kdocCheck. All must pass.\n5. Commit (conventional commit, e.g. "fix(cli): ... (${f.id})", ending with "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>") on sweep4/${f.id}. Do NOT push.\nIf you cannot reproduce it after honest effort, return not-reproducible with evidence and no commit. ~4 build attempts per step at most.\n\n${f.id} (${f.severity}): ${f.title}\nLocation: ${f.file}:${f.line} (${f.module})\nRelates to: ${f.relatesTo}\nDefect: ${f.defect}\nScenario: ${f.scenario}\nSuggested fix: ${f.suggestedFix}`,
    { label: `fix:${f.id}`, phase: 'Fix', schema: FIX, isolation: 'worktree' }).then(r => { f.fix = r })))
}

phase('Integrate')
const fixed = confirmed.filter(f => f.fix && f.fix.status === 'fixed' && f.fix.branch)
const integration = await agent(`You integrate verified bug fixes for kirc. The current working directory is a worktree with branch ${BRANCH} checked out at ${HEAD} (current main, not yet pushed).\n1. git status must be clean.\n2. Cherry-pick each fix branch's commits in this order, resolving conflicts carefully (keep both fixes' intent; re-run affected tests after any conflict):\n${fixed.map(f => `   - ${f.fix.branch}: ${f.fix.commits.join(' ')}  (${f.id}: ${f.title})`).join('\n') || '   (no fixes)'}\n3. Run ./gradlew ktlintFormat ktlintCheck kdocCheck test (full, Docker is available), ./gradlew :kirc:reflectionGuard and ./gradlew :samples:native-cli:smokeTest. Fix any failure caused by the combination (separate commit). If something fails that you cannot fix, do NOT push; report it.\n4. Add a section "## Fourth pass (2026-12): CLI and kirc dive" right after the "## Third pass (2026-12)" section of docs/bug-sweep-2026-12.md: candidate counts, a table of each confirmed finding (id, severity, file:line, one-line issue, fix commit), the refuted ones briefly with reasons, and confirmed-but-unfixed ones if any. Add one CHANGELOG.md line per user-visible fix under the current unreleased/RC "Fixed" section (test-only items need none; fixes to dive itself, which is new in this release, may go as one combined line). Commit as "docs: record fourth sweep pass" with the Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com> line.\n5. git push -u origin ${BRANCH} (never force). Do NOT open a PR and do NOT merge. Then delete the local sweep4/* branches (detach any worktree holding one first; do not delete worktrees).\nReturn: commit list pushed, test results, problems.\n\nConfirmed findings:\n${confirmed.map(f => `- ${f.id} (${f.severity}) ${f.file}:${f.line} — ${f.title}`).join('\n') || '(none)'}\n\nRefuted:\n${refuted.map(f => `- ${f.id} ${f.file}:${f.line} — ${f.title} (refuted: ${(f.votes.find(v => v.refuted) || {}).reason || ''})`.slice(0, 600)).join('\n') || '(none)'}\n\nConfirmed but not fixed:\n${confirmed.filter(f => !fixed.includes(f)).map(f => `- ${f.id} ${f.title}: ${f.fix ? f.fix.status + ' — ' + f.fix.summary.slice(0, 400) : 'fix agent failed'}`).join('\n') || '(none)'}\n\nCandidates total: ${found.length}, distinct: ${fresh.length}.`,
  { label: 'integrate', phase: 'Integrate' })

return {
  candidates: found.length,
  distinct: fresh.length,
  confirmed: confirmed.map(f => ({ id: f.id, severity: f.severity, title: f.title, loc: `${f.file}:${f.line}`, relatesTo: f.relatesTo, upheld: f.upheld, fix: f.fix && { status: f.fix.status, testFailedBeforeFix: f.fix.testFailedBeforeFix, summary: f.fix.summary.slice(0, 800) } })),
  refuted: refuted.map(f => `${f.id} ${f.file}:${f.line} — ${f.title}`),
  integration,
}
