# AGENTS.md

## Local Development & Testing

- **Default to JVM tests** during feature development for fast feedback:
  ```bash
  ./gradlew test
  ./gradlew :samples:native-cli:smokeTest
  ```
- **Run native builds/tests less often** (only to verify GraalVM compatibility or before wrapping up). Always use `-PquickBuild=true` (enables `-Ob`) locally to speed up native compilation:
  ```bash
  ./gradlew :samples:native-cli:nativeSmokeTest -PquickBuild=true
  ```
- **Code style & docs** before committing:
  ```bash
  ./gradlew ktlintFormat ktlintCheck kdocCheck
  ```

## Environment

- **JDK 25** is the project baseline (set `JAVA_HOME` to GraalVM 25 when running `nativeCompile` / `nativeSmokeTest`).
- **Docker** is required for integration tests (`integration/registries.sh`) and CLI smoke tests (`smokeTest` / `nativeSmokeTest`, including `docker:27-dind`).

## Git

- Commit locally; do not push unless explicitly asked.
