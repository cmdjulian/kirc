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
- **JUnit `@Test` return type**: JUnit 6 silently skips `@Test` methods that return a non-`Unit` value. Never write `@Test fun foo() = runBlocking { ... }` without `: Unit`; always declare `: Unit = runBlocking { ... }` or use a block body `{ runBlocking { ... } }`. Enforced by Detekt (`kirc > TestFunctionReturnUnit`).
