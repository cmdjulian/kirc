# Kotlin DSL, coroutines & Reactor

All three facade modules wrap `kirc` without duplicating transfer or protocol logic. Pick the one that matches your application's concurrency model.

## `kirc-kotlin` — idiomatic Kotlin DSL

`kirc-kotlin` (`de.cmdjulian.kirc.kotlin`) adds the `RegistryClient { ... }` builder DSL and named-argument extensions for `ImageOperations` (`pull`, `push`, `copy`, `export`) and `ImageArchive.open(...)`:

```kotlin
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.kotlin.pull
import de.cmdjulian.kirc.model.ImageReference
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

RegistryClient {
    credentials {
        registry("ghcr.io") { basic("bot", token) }
        dockerConfig()
    }
    hosts { insecure("localhost:5000") }
    transfers { maxParallel = 8 }
    timeouts { connect = 10.seconds }
}.use { client ->
    client.images().pull(
        ImageReference.parse("alpine:3.21"),
        Path.of("alpine"),
        platforms = PlatformFilter.all(),
    ) { event ->
        println(event)
    }
}
```

## `kirc-coroutines` — Kotlin coroutines

`SuspendingRegistryClient` (`de.cmdjulian.kirc.coroutines.SuspendingRegistryClient`) runs every blocking call on facade-owned virtual threads (`Executors.newThreadPerTaskExecutor`) — **never** blocking `Dispatchers.Default` or `Dispatchers.IO`.

- Cancelling the calling coroutine interrupts the virtual thread and aborts all in-flight HTTP exchanges.
- `catalogPages(registry, pageSize)` and `tagPages(repository, pageSize)` return cold `Flow<Page>` streams.
- Transfer progress lambdas (`suspend (ProgressEvent) -> Unit`) run **sequentially in the caller's coroutine context**.
- Also includes `SuspendingImageArchive` and `SuspendingDockerDaemon`, plus `blocking` accessors if you need raw `InputStream` methods (`blob(repo, digest)`, `blobRange`).

```kotlin
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.model.ImageReference
import java.nio.file.Path

SuspendingRegistryClient { credentials { dockerConfig() } }.use { client ->
    val ref = ImageReference.parse("ghcr.io/cmdjulian/kirc:latest")
    val image = client.images().resolve(ref)

    client.tagPages(image.reference.repositoryRef, pageSize = 100).collect { page ->
        println(page.items)
    }

    client.images().pull(image.reference, Path.of("kirc"), parallelism = 4) { event ->
        updateUi(event)
    }
}
```

Or wrap an existing `RegistryClient` with `client.suspending()`.

## `kirc-reactor` — Project Reactor

`ReactiveRegistryClient` (`de.cmdjulian.kirc.reactor`) provides lazy `Mono` and `Flux` wrappers backed by a virtual-thread `Scheduler`.

- Nullable blocking methods (`headManifest`, `headBlob`, `uploadMonolithic`) return `Mono.empty()` when absent.
- `Unit` methods return `Mono<Void>`.
- `catalogPages(registry, pageSize)` and `tagPages(repository, pageSize)` return demand-driven `Flux<Page>` streams.
- Disposing a subscription interrupts the virtual thread and aborts the transfer.
- `ReactiveImageArchive` wraps `ImageArchive` with `Mono` methods (`ReactiveImageArchive.open(...)`).

=== "Kotlin"

    ```kotlin
    import de.cmdjulian.kirc.client.RegistryClient
    import de.cmdjulian.kirc.model.ImageReference
    import de.cmdjulian.kirc.reactor.reactive

    val client = RegistryClient.builder().dockerCredentials().build().reactive()
    client.images().resolve(ImageReference.parse("nginx:1.27"))
        .map { it.digest }
        .subscribe(::println)
    ```

=== "Java"

    ```java
    import de.cmdjulian.kirc.client.RegistryClient;
    import de.cmdjulian.kirc.model.ImageReference;
    import de.cmdjulian.kirc.reactor.KircReactor;
    import de.cmdjulian.kirc.reactor.ReactiveRegistryClient;

    ReactiveRegistryClient client = KircReactor.reactive(RegistryClient.create());
    client.images().resolve(ImageReference.parse("nginx:1.27"))
        .map(resolved -> resolved.getDigest())
        .subscribe(System.out::println);
    ```

Next steps: see [progress & cancellation](progress.md) for how each facade reports progress and stops transfers.
