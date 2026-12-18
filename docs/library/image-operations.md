# Image operations

`ImageOperations` (`de.cmdjulian.kirc.image.ImageOperations`), accessed via `client.images()`, provides high-level operations over OCI & Docker images, multi-platform indexes, OCI layouts, and archives.

In Java and core `kirc`, options (`PullOption`, `PushOption`, `CopyOption`, `ExportOption`, `TransferOption`) are sealed types passed as varargs — each option kind can appear at most once per call. In `kirc-kotlin` and `kirc-coroutines`, named arguments are provided instead.

Parallelism options are capped by the client's `maxParallelTransfers` (default `5`, see [Client & transport](client.md)): a higher `parallelism` is silently lowered to that cap.

## Resolving & inspecting metadata

Assuming a `client` from [Client & transport](client.md):

```kotlin
val images = client.images()
val ref = ImageReference.parse("nginx:1.27")

val resolved: ResolvedImage = images.resolve(ref, Platform.LINUX_ARM64)
println("${resolved.digest} ${resolved.platform} ${resolved.config.parsed.config?.cmd}")

val allPlatforms: List<ResolvedImage> = images.resolveAll(ref)
val exists: Boolean = images.exists(ref)
val digest: Digest = images.manifestDigest(ref)
val config: ConfigResponse = images.config(ref, Platform.LINUX_AMD64)
images.deleteManifest(ref) // deletes the manifest from the registry
```

`resolve(...)` follows nested manifest indexes, skips BuildKit attestation manifests, and defaults to `PlatformFilter.current()`. `ResolvedImage` exposes `index`, `manifest`, `config`, `platform`, `indexDigest`, `manifestDigest`, `digest`, `imageManifest`, and `descriptor`.

## How pulling works (`pull`)

`images.pull(reference, targetOrSink, ...options)` downloads an image (or selected platforms of an index) from the registry to an OCI image layout directory (`Path`) or a custom `ImageSink`:

1. **Resolve root & platforms:** Fetches the root manifest/index and selects manifests matching `PlatformFilter` (default: `PlatformFilter.current()`).
2. **Skip existing blobs:** Checks `sink.contains(descriptor)` (for OCI layouts, already-present blobs on disk are skipped).
3. **Cache & parallel download:** Streams missing configs and layers concurrently up to `TransferOption.parallelism` (default `3` for `pull`). If a [BlobCache](blob-cache.md) is configured, hits are read from the cache and still digest-verified.
4. **On-the-fly verification:** Every blob streams through a 64 KiB buffer and is verified against its expected `Digest` (`DigestMismatchException` on mismatch). Partial downloads are cleaned up, and a failure or thread interruption aborts all parallel transfers.
5. **Write manifests & finalize:** Writes manifests to the sink and calls `sink.finish(reference, root)` (updating `index.json` for OCI layouts).

=== "Kotlin DSL (`kirc-kotlin`)"

    ```kotlin
    val result = client.images().pull(
        reference = ImageReference.parse("alpine:3.21"),
        target = Path.of("alpine-layout"),
        platforms = PlatformFilter.all(),
        parallelism = 4,
    ) { event ->
        println("${event.kind} ${event.descriptor.digest} (${event.bytes}/${event.total})")
    }
    ```

=== "Java / Core (`kirc`)"

    ```java
    TransferResult result = client.images().pull(
        ImageReference.parse("alpine:3.21"),
        Path.of("alpine-layout"),
        PlatformFilter.all(),
        TransferOption.parallelism(4),
        TransferOption.progress(System.out::println)
    );
    ```

## How pushing works (`push`)

`images.push(reference, source, ...options)` uploads an OCI layout directory (`Path`), an archive (`Path`), or a custom `ImageSource` to a registry:

- Calling `images.push(path, ...options)` without an explicit `ImageReference` infers the target reference from an archive's `repoTag` or an OCI layout's `io.containerd.image.name` annotation.
- Blobs are pushed in parallel (default: `client.maxParallelTransfers`) via `pushBlob`: existing blobs on the registry are skipped (`EXISTED`), blobs available in `PushOption.mountFrom(repository)` are mounted cross-repo (`MOUNTED`), and remaining blobs are uploaded (`UPLOADED`).
- Uncompressed layers (e.g. from legacy tar archives) are compressed on the fly using `Compression` (`GZIP` by default, or `ZSTD` / `NONE`) with deterministic digests.
- Manifests and indexes are uploaded after all their referenced blobs succeed. If a push fails, open upload sessions are cancelled; if interrupted, sessions are left to expire on the registry.

```kotlin
// Push from an OCI layout directory with cross-repo blob mounting
val result = client.images().push(
    ImageReference.parse("registry.example.com/team/app:1.0"),
    Path.of("app-layout"),
    PlatformFilter.all(),
    PushOption.mountFrom(RepositoryRef.parse("registry.example.com/base/app")),
    Compression.ZSTD,
    TransferOption.parallelism(4),
)
```

## How copying works (`copy`)

`images.copy(source, destination, ...options)` transfers an image from one registry to another (or between repositories on the same registry) without writing an intermediate layout to disk:

- **Defaults:** `PlatformFilter.all()`, parallelism `3`, cross-repo blob mounting enabled.
- **Same-client or cross-client:** Pass `CopyOption.destinationClient(otherClient)` when source and destination registries use different credentials, hosts, or TLS settings.
- **Blob mounting:** When source and destination share a registry, kirc attempts cross-repo blob mounting first unless `CopyOption.NO_MOUNT` is passed.
- **OCI 1.1 referrers:** Pass `CopyOption.INCLUDE_REFERRERS` to also copy attached referrers (SBOMs, signatures, attestations) alongside the image.

Here `sourceClient` was built with `.maxParallelTransfers(8)`, so `parallelism(8)` is not lowered to the default cap of `5`:

```java
TransferResult copied = sourceClient.images().copy(
    ImageReference.parse("docker.io/library/alpine:3.21"),
    ImageReference.parse("registry.example.com/mirror/alpine:3.21"),
    CopyOption.destinationClient(destClient),
    CopyOption.INCLUDE_REFERRERS,
    TransferOption.parallelism(8)
);
```

## Exporting to archives (`export`)

`images.export(...)` writes one or more deduplicated images directly to a `Path` or `OutputStream`:

```kotlin
client.images().export(
    listOf(ImageReference.parse("app:1.0"), ImageReference.parse("sidecar:1.0")),
    Path.of("bundle.tar.zst"),
    ArchiveFormat.DOCKER_25,
    Compression.ZSTD,
    PlatformFilter.all(),
    ExportOption.progress { println(it) },
)
```

Supported `ExportOption` values:
- `ArchiveFormat`: `DOCKER_25` (default, compatible with `docker load`), `OCI`, `LEGACY`
- `Compression`: `NONE` (default), `GZIP`, `ZSTD`
- `PlatformFilter` (default: `PlatformFilter.current()`)
- `TransferOption.parallelism(n)` / `ExportOption.parallelism(n)`
- `TransferOption.progress(listener)` / `ExportOption.progress(listener)`
- `ExportOption.savedAs(ImageReference)` or `ExportOption.savedAs(RelativeReference)` (for single-image export)

## Custom `ImageSource`, `ImageSink` & offline transfers

`ImageSource` and `ImageSink` (`de.cmdjulian.kirc.image`) decouple transfers from registries and disk layouts:

- Built-in OCI layout helpers: `ImageSource.ociLayout(dir[, name])` and `ImageSink.ociLayout(dir)`.
- `ImageArchive.source()` and `ArchiveImage.source()` expose an archive as an `ImageSource`.
- `ImageOperations.copy(source, targetOrSink, reference, ...)` and `ImageOperations.export(source, reference, targetOrOutput, ...)` run entirely offline without a `RegistryClient`.

### `TransferResult`

Every `pull`, `push`, `copy`, and single-image `export` returns a `TransferResult` (a multi-image `export` returns one per image as a `List<TransferResult>`):
- `reference: ImageReference`
- `root: Descriptor`
- `manifests: List<Descriptor>`
- `blobs: List<Descriptor>`
- `transferredBytes: Long`
- `digest: Digest`

Next steps: follow transfers with [progress & cancellation](progress.md), or work with [image archives](archives.md).
