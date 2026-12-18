# GraalVM, resources & errors

How kirc reports errors, how much memory and how many threads it uses, and what it needs to run as a GraalVM native image.

## Error handling (`KircException`)

All kirc exceptions extend the sealed `KircException` (`RuntimeException`), **except**:
- `InterruptedException` (never wrapped, propagated on thread interruption)
- `IllegalArgumentException` / `IllegalStateException` (invalid arguments or closed client)
- `IOException` on local file, archive, and request-body I/O (`@Throws(IOException::class)` on `pull`, `push`, `export`, `copy` for Java callers)

### Exception hierarchy

| Category | Types | Notes |
|---|---|---|
| **Registry (`RegistryException`)** | `NotFoundException` (404), `UnauthorizedException` (401), `DeniedException` (403), `RateLimitedException` (429, `retryAfter`), `UnexpectedStatusException` | Exposes `statusCode`, `errors: List<ErrorDetail>`, `errorCodes: List<ErrorCode>` |
| **Transport** | `NetworkException`, `RequestTimeoutException` | Network errors, `502`, `503`, `504`, and `429` (honoring `Retry-After`) are retried on idempotent requests up to `maxAttempts`; other `5xx` are not retried |
| **Integrity & parsing** | `DigestMismatchException` (`expected`, `actual`), `CorruptArchiveException`, `ArchiveException`, `InvalidManifestException`, `PlatformNotFoundException` (`platform`, `available`), `InvalidReferenceException` (`reference`), `CredentialsException` | Thrown on verification or parse failures |

## Resource usage & streaming

- **Bounded memory:** Blobs stream through a **64 KiB** buffer per transfer (`HTTP` → digest check → destination) and are never buffered in memory.
- **Manifest & config cap:** Manifests and configs are capped at **4 MiB** (`ManifestResponse.MAX_SIZE`).
- **Zstd bounds:** Default decoder window limit is **128 MiB** (`ArchiveOption.maxZstdWindow`; frames announcing a window above 8 MiB such as `zstd --long` are rejected), and at most 2 concurrent zstd encoders run during `push`.
- **Virtual threads:** Transfers run on virtual threads; `JdkHttpTransport` manages a small on-demand `HttpClient` pool.
- **Verified in CI:** `resourceTest` and `nativeResourceTest` stream a **2.75 GiB** image inside a **48 MiB** heap with zero leaked files, descriptors, or threads.

## GraalVM native image

The kirc library modules require **zero reachability metadata** — serialization uses explicit `kotlinx-serialization` serializers with no reflection or dynamic proxies. A single `native-image.properties` ships `--initialize-at-build-time=kotlin.DeprecationLevel`. This is enforced in CI via `nativeTest`, `reflectionGuard` (`native-image-agent`), and `:kirc-cli:nativeSmokeTest`.

Only the CLI ships metadata, for the `Companion` serializer lookups of the MCP Kotlin SDK behind `kirc mcp`. The build generates it from the SDK jars (`mcpSerializerMetadata`), so an SDK update cannot miss a class.

## Logging

kirc uses [kotlin-logging](https://github.com/oshai/kotlin-logging) over SLF4J 2:
- `de.cmdjulian.kirc.http` at `DEBUG` logs HTTP exchanges.
- `de.cmdjulian.kirc.docker` at `WARN` logs credential helper issues.

Set `-Dkotlin-logging-to-jul=true` to route logs directly to `java.util.logging` without adding an SLF4J provider.
