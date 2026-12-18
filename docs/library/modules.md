# Modules & dependencies

kirc is split into a small core library (`kirc`) and focused facades for idiomatic Kotlin, Coroutines, Project Reactor, and Testcontainers. All modules require **Java 25+**.

## Choosing a module

Pick **one** client module. Each facade (`kirc-kotlin`, `kirc-coroutines`, `kirc-reactor`) pulls in `kirc` transitively, so you never need to declare both.

| Module | Artifact (`de.cmdjulian.kirc:…`) | Entry point & style | Notable dependencies |
|---|---|---|---|
| **`kirc`** | `kirc` | `RegistryClient`, `ImageOperations`, `ImageArchive`, `DockerConfig` — blocking Kotlin & Java 25+ (virtual threads) | `kotlinx-serialization-json`, `commons-compress`, `aircompressor`, `ayza` / `ayza-for-pem` (TLS & PEM), `kotlin-logging`, `slf4j-api` |
| **`kirc-kotlin`** | `kirc-kotlin` | `RegistryClient { … }` — idiomatic Kotlin DSL & named-argument extensions on top of `kirc` | `kirc` |
| **`kirc-coroutines`** | `kirc-coroutines` | `SuspendingRegistryClient` — `suspend` API, `Flow` pagination, sequential suspending progress | `kirc-kotlin`, `kotlinx-coroutines-core` |
| **`kirc-reactor`** | `kirc-reactor` | `ReactiveRegistryClient` / `KircReactor` — lazy Project Reactor `Mono` / `Flux` wrappers | `kirc`, `reactor-core` |
| **`kirc-testing`** | `kirc-testing` | `RegistryContainer` (no auth / Basic / Bearer) & `ImageFixture` builders for integration tests | `kirc`, `testcontainers` |

## Adding the dependency

Releases are published to **Maven Central** as `de.cmdjulian.kirc:<module>:<version>`, so no extra repository is needed. The latest version is `2.3.0`.

=== "Gradle (Kotlin)"

    ```kotlin
    repositories {
        mavenCentral()
    }

    dependencies {
        // Pick one: kirc, kirc-kotlin, kirc-coroutines, or kirc-reactor
        implementation("de.cmdjulian.kirc:kirc-kotlin:2.3.0")

        // Optional Testcontainers helpers for JVM tests:
        testImplementation("de.cmdjulian.kirc:kirc-testing:2.3.0")
    }
    ```

=== "Version catalog"

    ```toml
    # gradle/libs.versions.toml
    [versions]
    kirc = "2.3.0"

    [libraries]
    kirc = { module = "de.cmdjulian.kirc:kirc", version.ref = "kirc" }
    kirc-kotlin = { module = "de.cmdjulian.kirc:kirc-kotlin", version.ref = "kirc" }
    kirc-coroutines = { module = "de.cmdjulian.kirc:kirc-coroutines", version.ref = "kirc" }
    kirc-reactor = { module = "de.cmdjulian.kirc:kirc-reactor", version.ref = "kirc" }
    kirc-testing = { module = "de.cmdjulian.kirc:kirc-testing", version.ref = "kirc" }
    ```

    Then use it as `implementation(libs.kirc.kotlin)`.

=== "Maven"

    ```xml
    <dependencies>
        <dependency>
            <groupId>de.cmdjulian.kirc</groupId>
            <artifactId>kirc-coroutines</artifactId> <!-- or kirc, kirc-kotlin, kirc-reactor -->
            <version>2.3.0</version>
        </dependency>
    </dependencies>
    ```

=== "JitPack"

    Every release tag is also available from [JitPack](https://jitpack.io/#cmdjulian/kirc) under the group `com.github.cmdjulian.kirc` and the tag as version (note the `v` prefix):

    ```kotlin
    repositories {
        mavenCentral()
        maven("https://jitpack.io")
    }

    dependencies {
        implementation("com.github.cmdjulian.kirc:kirc-kotlin:v2.3.0")
    }
    ```

## Where to start

- **New to kirc?** Follow the [Quick start](../../README.md#quick-start), then read [Client & transport](client.md) and [Image operations](image-operations.md).
- **Using the Kotlin DSL, coroutines or Reactor?** See [Kotlin DSL, coroutines & Reactor](facades.md).
- **Coming from kirc 1.x?** See the [Migration v1 to v2](../migration-v1-to-v2.md) guide.
