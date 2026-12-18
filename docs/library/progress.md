# Progress & cancellation

kirc reports per-blob transfer progress via `ProgressListener` and `ProgressEvent` (`de.cmdjulian.kirc.image`), and integrates with JVM thread interruption, Kotlin coroutine cancellation, and Project Reactor subscription disposal.

## `ProgressListener` & `ProgressEvent`

`ProgressListener` is a functional interface (`fun interface ProgressListener`) with a single method `onProgress(event: ProgressEvent)` (and `ProgressListener.NONE` as a no-op default).

Every `ProgressEvent` has these properties:

| Property | Type | Meaning |
|---|---|---|
| `kind` | `ProgressEvent.Kind` | Lifecycle stage of this blob (`QUEUED`, `STARTED`, `PROGRESS`, `COMPLETED`, `EXISTED`, `MOUNTED`) |
| `descriptor` | `Descriptor` | Descriptor (`digest`, `size`, `mediaType`) of the blob |
| `bytes` | `Long` | Highest byte position reached (`total` for `COMPLETED`; `0` for `EXISTED`/`MOUNTED`) |
| `total` | `Long` | Total expected size (`descriptor.size`) |
| `totalBlobs` | `Int?` | Total number of blobs in the operation, when known upfront |
| `isCached` | `Boolean` | `true` on `STARTED`, `PROGRESS`, `COMPLETED` when the blob is served from `BlobCache` |

### `ProgressEvent.Kind` lifecycle

Each blob moves through these kinds:

| Kind | When emitted |
|---|---|
| `QUEUED` | Blob transfer is scheduled |
| `STARTED` | Download, upload, or cached read begins |
| `PROGRESS` | Periodic byte progress (throttled to `ProgressEvent.PROGRESS_STEP` = **512 KiB**) |
| `COMPLETED` | Blob finished transferring and passed digest verification (`bytes == total`) |
| `EXISTED` | The destination already had the blob, so nothing was transferred: the target registry on `push` / `copy`, or the sink (e.g. an OCI layout) on `pull` |
| `MOUNTED` | On `push` / `copy`: blob was mounted cross-repository without uploading bytes |

## Attaching a listener

Assuming a `client` from [Client & transport](client.md) (or a `suspendingClient` from [the Coroutines facade](facades.md)):

=== "Kotlin DSL (`kirc-kotlin`)"

    ```kotlin
    client.images().pull(
        reference = ImageReference.parse("alpine:3.21"),
        target = Path.of("alpine"),
    ) { event ->
        val cached = if (event.isCached) " [cached]" else ""
        println("${event.kind} ${event.descriptor.digest}: ${event.bytes}/${event.total}$cached")
    }
    ```

=== "Java / Core (`kirc`)"

    ```java
    client.images().pull(
        ImageReference.parse("alpine:3.21"),
        Path.of("alpine"),
        TransferOption.progress(event ->
            System.out.println(event.getKind() + " " + event.getBytes() + "/" + event.getTotal())
        )
    );
    ```

=== "Coroutines (`kirc-coroutines`)"

    ```kotlin
    suspendingClient.images().pull(
        reference = ImageReference.parse("alpine:3.21"),
        target = Path.of("alpine"),
    ) { event ->
        // Suspend calls are safe here; events arrive sequentially in your coroutine context
        updateUi(event)
    }
    ```

You can also pass a `ProgressListener` directly to `RegistryClient.blob(repository, descriptor, listener)` for low-level single-blob downloads.

## Threading guarantees

- **Blocking (`kirc`, `kirc-kotlin`, `kirc-reactor`):** `ProgressListener.onProgress` is invoked **concurrently on transfer virtual threads** (several blobs may report at the same time). Keep listeners thread-safe and fast.
- **Coroutines (`kirc-coroutines`):** `SuspendingImageOperations` queues events so your `suspend (ProgressEvent) -> Unit` lambda runs **sequentially in the caller's coroutine context**. Queued `PROGRESS` events for the same blob are conflated so a slow UI never stalls the transfer, while terminal events (`COMPLETED`, `EXISTED`, `MOUNTED`) are always delivered.

## Cancellation & interruption

Every API style stops a running transfer cleanly:

- **Virtual threads / Java (`kirc`):** Interrupting the calling thread aborts its HTTP exchange and all parallel child transfer threads, throwing `InterruptedException` (never wrapped in `KircException`).
- **Coroutines (`kirc-coroutines`):** Cancelling the coroutine interrupts the facade virtual thread and aborts all in-flight HTTP exchanges.
- **Reactor (`kirc-reactor`):** Disposing a `Mono` or `Flux` subscription interrupts the underlying virtual thread and aborts the transfer.
- **Cleanup:** Failed downloads delete partial temp files; failed pushes cancel open upload sessions. Interrupted/cancelled pushes leave upload sessions to expire on the registry.

Next steps: speed up repeated transfers with a [blob cache](blob-cache.md).
