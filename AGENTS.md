# AGENTS.md

## Local Development & Testing

- **Default to JVM tests** during feature development for fast feedback:
  ```bash
  ./gradlew test
  ./gradlew :kirc-cli:smokeTest
  ```
- **Run native builds/tests less often** (only to verify GraalVM compatibility or before wrapping up). Always use `-PquickBuild=true` (enables `-Ob`) locally to speed up native compilation:
  ```bash
  ./gradlew :kirc-cli:nativeSmokeTest -PquickBuild=true
  ```
- **Code style, ABI & docs** before committing:
  ```bash
  ./gradlew ktlintFormat ktlintCheck kdocCheck checkKotlinAbi
  ```

## Environment

- **JDK 25** is the project baseline (set `JAVA_HOME` to GraalVM 25 when running `nativeCompile` / `nativeSmokeTest`).
- **Docker** is required for integration tests (`integration/registries.sh`) and CLI smoke tests (`smokeTest` / `nativeSmokeTest`, including `docker:27-dind`).

## Code & Quality Standards

- **Imports**: Always use explicit `import` statements (no inline fully-qualified class names).
- **No `Unsafe` / JNI**: Avoid `sun.misc.Unsafe` and native/JNI code in library code; the GraalVM native binary should run with zero `Unsafe` or native-access warnings.
- **No reflection**: Do not use reflection anywhere, in library code or in tests (`getDeclaredField`, `isAccessible`, `java.lang.reflect`, `kotlin.reflect`, `Class.forName`, `MethodHandles`, ...). If a test needs internal state, expose a small `internal` accessor instead; tests share the module. `:kirc:reflectionGuard` fails on reflective access to kirc classes, including field access from tests.
- **GraalVM compatibility**: Prefer dependencies that work with GraalVM `native-image` out of the box without manual reflection hints.
- **Coverage**: Keep Sonar New Code coverage >= 80% by adding unit tests for new or modified code.
- **CLI smoke tests**: Keep `kirc-cli/smoke-test.sh` covering all CLI commands and transports (including `docker-daemon` via `dind`).
- **Binary / ABI compatibility (`2.x`)**: Published library modules (`kirc`, `kirc-kotlin`, `kirc-coroutines`, `kirc-reactor`, `kirc-testing`) are guarded by Kotlin's built-in `abiValidation` (`api/*.api`). Never remove, rename, or break public signatures without a major version bump; add binary-compatible overloads instead, keep internal helpers `internal`, and run `./gradlew checkKotlinAbi` (only run `./gradlew updateKotlinAbi` for intentional additive API changes).
- **Changelog**: Every user-visible change (library API, CLI command/flag/output, behavior, distribution) gets an entry
  in `CHANGELOG.md` under `## [Unreleased]`, in the right Keep a Changelog category (`Added`, `Changed`, `Deprecated`,
  `Removed`, `Fixed`, `Security`), with breaking changes marked **Breaking**. Describe the outcome for the user in one
  or two short lines (nested bullets for detail), not the implementation. If a later change in the same unreleased
  cycle alters or reverts something, edit the existing entry instead of adding a new one, so the changelog shows only
  what was released. On release, the `[Unreleased]` entries move under `## [x.y.z] - YYYY-MM-DD`, and a link
  definition is added at the bottom of the file.
- **Documentation**: Keep the docs in sync with the code in the same change. Update `README.md`, `kirc-cli/README.md`,
  `docs/library/*.md`, `docs/migration-v1-to-v2.md` and `.agents/skills/kirc/SKILL.md` wherever a change affects what
  they describe. The documentation site **[cmdjulian.github.io/kirc](https://cmdjulian.github.io/kirc/)** is built
  from these files by `scripts/build-site.py` and Zensical (`zensical.toml`), and published by
  `.github/workflows/docs.yml` on every release (it documents the latest release, not `main`; pull requests only build
  it). Edit those sources, never `build/`. When you add or rename a `##` section of a README,
  or add a `docs/library` page, update `scripts/build-site.py` and the `nav` in `zensical.toml`. Before committing,
  check that the site still builds with `python3 scripts/build-site.py && zensical build --clean --strict` (Python 3.10+,
  `pip install zensical==0.1.7`).
- **JUnit `@Test` return type**: JUnit 6 silently skips `@Test` methods that return a non-`Unit` value. Never write `@Test fun foo() = runBlocking { ... }` without `: Unit`; always declare `: Unit = runBlocking { ... }` or use a block body `{ runBlocking { ... } }`. Enforced by Detekt (`kirc > TestFunctionReturnUnit`).
