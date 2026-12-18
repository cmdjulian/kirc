# Blob cache

kirc itself is stateless, but a `RegistryClient` can read and populate a content-addressable cache for every blob (layers and configs — manifests are never cached) via `BlobCache` (`de.cmdjulian.kirc.client.BlobCache`).

```kotlin
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke

val client = RegistryClient.builder()
    .blobCache(myCache)
    .build()

// Or in kirc-kotlin:
val dslClient = RegistryClient {
    blobCache = myCache
}
```

## The `BlobCache` interface

Implementations **must be thread-safe**, as parallel transfers read and write concurrently:

```kotlin
interface BlobCache {
    fun open(repository: RepositoryRef, descriptor: Descriptor): InputStream?
    fun writer(repository: RepositoryRef, descriptor: Descriptor): Writer?
    fun invalidate(repository: RepositoryRef, descriptor: Descriptor)

    interface Writer {
        fun write(bytes: ByteArray, offset: Int, length: Int)
        fun commit()
        fun abort() // must not throw
    }
}
```

## How kirc uses the cache

Every blob read on the client goes through `BlobCache`: `blob(...)`, configs read while resolving a platform, and the blobs of `pull`, `export`, `copy` (including referrers), and Docker daemon loads (`blobRange(...)` also checks it).

1. **Cache hit (`open`):** If `open(repository, descriptor)` returns a non-null `InputStream`, kirc reads from it instead of downloading from the registry (`ProgressEvent.isCached` is `true`).
   - kirc **still verifies the digest** on cached reads.
   - If the cached content fails digest verification, kirc calls `invalidate(repository, descriptor)`. For streamed reads, it throws `DigestMismatchException`; for configs read during platform resolution, it transparently falls back to downloading from the registry.
2. **Cache miss (`writer`):** If `open(...)` returns `null`, kirc downloads from the registry and calls `writer(repository, descriptor)`.
   - Return `null` from `writer(...)` to skip storing that blob (e.g. for a read-only cache or size limit).
   - As bytes stream in, kirc writes them to `Writer.write(...)`.
   - `Writer.commit()` is called **only after the entire blob matched its digest**.
   - `Writer.abort()` is called on digest mismatch, early stream close, I/O error, or cancellation — always on the reading thread, never from a foreign closing thread.
3. **Fault isolation:** Exceptions thrown by `BlobCache` never fail a registry read. Closed clients and interrupted threads stop cached reads the same way they stop network downloads.

!!! warning "Multi-tenant / shared caches"
    A cache hit skips the registry — including checks that the blob exists in `repository` or that the caller's credentials are authorized to read it. A cache shared across multiple users or tenants **should key entries by `repository`** (or at least by `repository.registry`) rather than by `descriptor.digest` alone.

For a complete implementation, see the kirc CLI's on-disk cache, [`DiskBlobCache`](https://github.com/cmdjulian/kirc/blob/main/kirc-cli/src/main/kotlin/de/cmdjulian/kirc/cli/service/BlobCache.kt) (size-bounded, least recently used entries evicted first, keyed by digest because it serves a single user).
