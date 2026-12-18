# Migrating from kirc 1.x to 2.0

kirc 2 is a rewrite: new modules, one client class for every API style, no Jackson, no Ktor, no kotlinx-io. This guide
maps the 1.x API to 2.0, lists the behavioural changes, and closes with recipes for the most common 1.x patterns.

## Dependencies

1.x came from JitPack (`com.github.cmdjulian.kirc`). 2.x is on Maven Central as `de.cmdjulian.kirc:<module>:2.3.0` and
needs no extra repository; JitPack still has it as `com.github.cmdjulian.kirc:<module>:v2.3.0`. See
[Adding the dependency](library/modules.md#adding-the-dependency).

| 1.x (`com.github.cmdjulian.kirc:…`, JitPack) | 2.x (`de.cmdjulian.kirc:…:2.3.0`, Maven Central) |
|---|---|
| `blocking` (`kirc-blocking`) | `kirc` |
| `suspending` (`kirc-suspending`) | `kirc-coroutines` (brings `kirc` and `kirc-kotlin`) |
| `reactive` (`kirc-reactive`) | `kirc-reactor` (brings `kirc`) |
| `kirc-core`, `kirc-image` | part of `kirc` |
| – | `kirc-kotlin` (optional for blocking Kotlin: `RegistryClient { … }` DSL, named arguments; brings `kirc`) |
| – | `kirc-testing` (Testcontainers registry + image fixtures, test scope) |

Java 25 is required. Packages: `de.cmdjulian.kirc.model` (references, digests, manifests, platforms),
`.client` (`RegistryClient`), `.image` (high-level operations), `.archive`, `.auth`, `.docker`, `.transport`, and the
exceptions in `de.cmdjulian.kirc`. Transitive dependencies dropped: Jackson, Ktor, kotlinx-io, Fuel, goodforgod graalvm
hints. kirc still logs with kotlin-logging (`io.github.oshai:kotlin-logging-jvm` 8, like 1.x) over SLF4J and brings
`slf4j-api` itself; the loggers are `de.cmdjulian.kirc.http` (DEBUG, HTTP exchanges) and `de.cmdjulian.kirc.docker`
(WARN), see [Logging](library/runtime.md#logging).

## Types and methods

### Clients

| 1.x | 2.0 |
|---|---|
| `BlockingContainerImageClientFactory.create(url, credentials, proxy, skipTlsVerify, keystore, timeout, tmpPath)` | `RegistryClient.builder()…build()`, in Kotlin also `RegistryClient { … }` (`kirc-kotlin`), see [Client construction](#client-construction); no base URL, the registry is part of every reference |
| `SuspendingContainerImageClientFactory.create(…)` | `SuspendingRegistryClient { … }` or `RegistryClient.builder()…build().suspending()` (`kirc-coroutines`) |
| `ReactiveContainerImageClientFactory.create(…)` | `RegistryClient.builder()…build().reactive()`, Java: `KircReactor.reactive(client)` (`kirc-reactor`) |
| `BlockingContainerImageRegistryClient` | `RegistryClient` (+ `client.images()`: `ImageOperations`) |
| `SuspendingContainerImageRegistryClient` | `SuspendingRegistryClient` (+ `images()`: `SuspendingImageOperations`) |
| `ReactiveContainerImageRegistryClient` | `ReactiveRegistryClient` (+ `images()`: `ReactiveImageOperations`) |
| `*ContainerImageClient` / `toImageClient(repository, reference)` | none: `client.images().resolve(reference)` returns a `ResolvedImage` (manifest, config, platform, index) |
| `DOCKER_HUB_REGISTRY_URL` | none needed; Docker Hub is `Registry.DOCKER_HUB` (`docker.io`), reached at `registry-1.docker.io` |
| `RegistryCredentials(username, password)` | `Credentials.basic(username, password)` (also `IdentityToken`, `RegistryToken`, `Anonymous`) |
| `UploadMode.Stream` / `Chunked` | automatic; `RegistryClient.Builder.chunkSize(bytes)` forces chunked uploads |

All methods of the 1.x interfaces take `(repository, reference)`; 2.0 takes one `ImageReference` for images and a
`RepositoryRef` for repositories (`reference.repositoryRef`). There are no `String` overloads: parse once at the edge
with `ImageReference.parse`, `RepositoryRef.parse`, `Tag(…)`, `Digest.parse` or `Platform.parse`.

| 1.x `*ContainerImageRegistryClient` | 2.0 |
|---|---|
| `testConnection()` | `client.ping(registry)`: reachability and auth schemes, no credentials check; to check credentials make a repository scoped call, e.g. `client.tags(repository)` or `client.images().exists(reference)` (`UnauthorizedException` if rejected, `NotFoundException` means the credentials were accepted). Not the catalog: Docker Hub, GHCR, ECR and others deny it even for valid credentials |
| `initializeAuth(repository, type)` | none: tokens are fetched on demand per scope and cached |
| `existsBlob(repository, digest)` | `client.headBlob(repositoryRef, digest) != null` |
| `repositories(limit, last)` | `client.catalog(registry)` / `client.catalogPage(registry, pageSize, last)` |
| `tags(repository, limit, last)` | `client.tags(repositoryRef)` (all pages, `List<String>`) / `client.tagPage(repositoryRef, pageSize, last)`; facades: `tagPages` as `Flow`/`Flux` |
| `tags(repository, digest)` | none (it listed all tags and resolved each one); filter `tags` by `images().manifestDigest(ref.withTag(tag))` |
| `exists(repository, reference)` | `client.images().exists(reference)` |
| `manifest(repository, reference): Manifest` | `client.manifest(reference): ManifestResponse` (original `bytes()`, `digest`, `mediaType`, `parsed`: `ImageManifest` or `ImageIndex`) |
| `manifestStream(repository, reference)` | `client.manifest(reference).bytes()` (manifests are at most 4 MiB) |
| `manifestDigest(repository, reference)` | `client.images().manifestDigest(reference)` |
| `manifestDelete(repository, reference): Digest` | `client.images().deleteManifest(reference)` (resolves a tag to its digest, returns nothing; `manifestDigest` first if you need it) |
| `config(repository, manifest)` / `config(repository, reference)` | `client.images().config(reference[, platform])`: `ConfigResponse` (`parsed: ImageConfig`, `bytes()`, `digest`) |
| `blob(repository, digest): ByteArray` | `client.blob(repositoryRef, digest, BlobReader { it.readAllBytes() })`; better stream: `blob(…, target: Path)`, `blob(…, output: OutputStream)` |
| `blobStream(repository, digest) { source -> }` | `client.blob(repositoryRef, digest) { input -> … }` (verifying `InputStream`) |
| `initiateBlobUpload`, `uploadBlobChunks`, `uploadBlobStream`, `finishBlobUpload`, `uploadStatus`, `cancelBlobUpload` | `startUpload`, `uploadChunk`, `uploadStream`, `completeUpload`, `uploadStatus`, `cancelUpload`; or simply `pushBlob(repositoryRef, BlobSource.of(path))` |
| `uploadManifest(repository, reference, manifest)` | `client.putManifest(reference, bytes, mediaType)` / `putManifest(reference, manifestResponse)` |
| `upload(repository, reference, tar: Source, uploadMode): Digest` | `client.images().push(reference, archivePath).digest`, or from a stream: `ImageArchive.open(inputStream).use { client.images().push(reference, it.image().source()) }` |
| `download(repository, reference): Source` / `download(…, destination: Sink)` | `client.images().export(reference, outputStream, ExportOption...)` or `export(reference, path, ExportOption...)` (`docker save` format, Docker 25+) |

| 1.x `*ContainerImageClient` | 2.0 |
|---|---|
| `tags()` | `client.tags(reference.repositoryRef)` |
| `manifest()` | `client.images().resolve(reference).manifest` / `.imageManifest` |
| `config()` | `client.images().resolve(reference).config.parsed` |
| `blobs()` | `resolve(reference).imageManifest.layers` |
| `size()` | `resolve(reference).imageManifest.layers.sumOf { it.size }` |
| `toImage()` | `resolve(reference)` (`ResolvedImage`) |

### Archives

| 1.x | 2.0 |
|---|---|
| `ImageExtractor(path, isGzipped)` | `ImageArchive.open(path)` (compression sniffed: none, gzip, zstd; `AutoCloseable`) or `ImageArchive.open(inputStream)` |
| `ImageExtractor.metadata(platform): ImageArchiveMetadata` | `archive.metadata(platform)`: `ArchiveMetadata` (`index`, `manifest`, `config`, `platform`, `repoTags`, `imageManifest`) |
| `ImageArchiveMetadata.manifestJson[0].repoTags` | `metadata.repoTags` / `archive.repoTags()` |
| `ImageExtractor.index()`, `index(digest)`, `manifest(index, platform)`, `manifest(digest)`, `config(manifest)` | `archive.metadata(platform)` (follows nested indexes, skips attestations), `archive.images()`, `archive.blob(digest) { input -> }` |
| `ImageExtractor.blob(digest): ByteArray` | `archive.blob(digest) { it.readAllBytes() }` |
| `repositoriesJson()`, `manifestJson()` | `archive.repoTags()`, `archive.image(name)` |

### Model

| 1.x | 2.0 |
|---|---|
| `ContainerImageName.parse(s)` / `ContainerImageName(...)` | `ImageReference.parse(s)` / `ImageReference(s)` / `ImageReference(registry, repository, tag, digest)` |
| `ContainerImageName.parseComponents(s)` (`registry` null if not given) | `ImageReference.parse(s)` (registry always set, `docker.io` by default); `parseOrNull`, `isValid` |
| `image.registry`, `.repository`, `.tag`, `.digest` | same names (`Registry`, `Repository`, `Tag?`, `Digest?`) |
| `image.reference` | `image.manifestReference` (`String`: digest if present, tag otherwise) |
| `image.copy(tag = …)` | `withTag(…)`, `withDigest(…)`, `withRegistry(…)` |
| `Registry.DOCKER`, `Registry.of(s)` | `Registry.DOCKER_HUB`, `Registry(s)` (`value`, `isDockerHub`, `apiHost`) |
| `Repository`, `Tag`, `Digest`, `Reference` | `Repository`, `Tag`, `Digest` (`Digest.parse`, `algorithm`, `hex`, `Digest.of(bytes)`); `Reference` is gone |
| `spec.Platform(OS, Architecture)`, enums `OS`, `Architecture` | `model.Platform(os: String, architecture: String, variant: String?)`, `Platform.parse("linux/arm64")`, `Platform.current()`, `PlatformMatcher` |
| `ManifestSingle` (`DockerManifestV2`, `OciManifestV1`) | `ImageManifest` (one class for both, `mediaType` tells them apart) |
| `ManifestList` (`DockerManifestListV1`, `OciManifestListV1`), `ManifestListEntry` | `ImageIndex`, `Descriptor` (with `platform`) |
| `ImageConfig` (`DockerImageConfigV1`, `OciImageConfigV1`), `ImageConfig.Config`, `RootFs`, `History` | `ImageConfig`, `ContainerConfig`, `RootFs`, `History`; `ConfigResponse` keeps the original bytes |
| `LayerReference`, `LayerBlob` | `Descriptor` |
| `DockerBlobMediaType`, `OciBlobMediaType*` | `MediaTypes` (string constants: `OCI_LAYER_TAR_GZIP`, `DOCKER_LAYER_GZIP`, …) |

### Exceptions

Everything is a `KircException` (sealed, unchecked); registry errors are `RegistryException`s with `statusCode` and
OCI `errors`. `InterruptedException` is never wrapped.

| 1.x | 2.0 |
|---|---|
| `RegistryException.ClientException.NotFoundException` (also `RegistryClientException.ClientException.NotFoundException`) | `NotFoundException` |
| `…AuthenticationException` | `UnauthorizedException` (401) |
| `…AuthorizationException` | `DeniedException` (403) |
| `…TooManyRequests` | `RateLimitedException` (`retryAfter`) |
| `…BadRequestException`, `…MethodNotAllowed`, `…RangeNotSatisfiable`, `…UnexpectedErrorException` | `UnexpectedStatusException` (`statusCode`, `errorCodes`, e.g. `UNSUPPORTED` when deletes are disabled) |
| `RegistryException.NetworkErrorException` | `NetworkException`, `RequestTimeoutException` |
| `HeaderMissingException`, `JsonParsingException` | `UnexpectedStatusException`, `InvalidManifestException` |
| `KircException.CorruptArchiveError` | `CorruptArchiveException` |
| `KircException.PlatformNotMatching` | `PlatformNotFoundException` (`platform`, `available`) |
| `KircException.InvalidState`, `KircException.UnexpectedError` | gone (bugs surface as `IllegalStateException`; I/O as `NetworkException` or `IOException` where declared) |
| `Result`/`ResultSource` | gone; methods return values and throw |

## Client construction

```kotlin
// 1.x
val client = BlockingContainerImageClientFactory.create(
    url = URI("https://registry.example.com"),
    credentials = RegistryCredentials("user", "secret"),
    proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("proxy", 3128)),
    skipTlsVerify = true,
    timeout = Duration.ofSeconds(15),
)
client.exists(Repository("team/app"), Tag("1.0"))

// 2.0
val transport = JdkHttpTransport.builder()
    .proxy(ProxySelector.of(InetSocketAddress("proxy", 3128)))
    .insecureSkipTlsVerify(true)                // keystore: .trustStore(keyStore)
    .connectTimeout(Duration.ofSeconds(15))
    .build()
val client = RegistryClient.builder()
    .transport(transport)
    .credentials("registry.example.com", Credentials.basic("user", "secret"))
    .responseTimeout(Duration.ofSeconds(15))
    .build()
client.images().exists(ImageReference.parse("registry.example.com/team/app:1.0"))

// 2.0, Kotlin DSL (kirc-kotlin; the same block works for SuspendingRegistryClient { … } in kirc-coroutines)
val client = RegistryClient {
    transport(transport)
    credentials { registry("registry.example.com") { basic("user", "secret") } }
    timeouts { response = 15.seconds }
}
```

Options of the operations (1.x had parameters such as `uploadMode`) are trailing typed arguments in Java and blocking
Kotlin, `pull(ref, dir, PlatformFilter.all(), TransferOption.parallelism(4))`, and named arguments with
`kirc-kotlin` and `kirc-coroutines`, `pull(ref, dir, platforms = PlatformFilter.all(), parallelism = 4) { event -> }`.

The registry comes from the reference. To reach a registry at a different address or over plain HTTP (the 1.x `url`
with `http://`), configure `RegistryHosts`: `RegistryHosts.builder().endpoint("registry.example.com",
URI("http://10.0.0.5:5000"))` or `.insecure("registry.example.com")` (https without verification, then http, like the
Docker daemon; `localhost` and `127.0.0.1` are insecure by default).

`tmpPath` is gone: pulls write into the target, and temporary files go to `java.io.tmpdir`. Exports with parallelism
above 1 (the default, 3) prefetch up to 512 MiB of blobs into owner-only spool files there; `TransferOption.parallelism(1)` streams every blob without temporary files.
`ImageArchive.open(InputStream)` and images streamed from the Docker daemon spool the archive there too. To use another
volume, set `java.io.tmpdir`.

## Behavioural changes

- **Digest verification is always on.** Blobs, manifests and configs are checked against their digest while they
  stream; a mismatch throws `DigestMismatchException`. Tests that serve content under made-up digests must use real
  digests, e.g. images from `kirc-testing`'s `ImageFixture`.
- **Docker Hub normalization like the Docker CLI.** `alpine` is `docker.io/library/alpine:latest` (1.x:
  `docker.io/alpine:latest`), `index.docker.io` becomes `docker.io`. `toString()` is the full normalized form; strings
  persisted by 1.x still parse to the same image, but compare references, not strings. `familiarString` gives the
  short form (`alpine:latest`).
- **Platforms** are open strings with containerd's normalization and matching (`aarch64` = `arm64`, `arm64` matches
  `arm64/v8`, `arm` defaults to `v7`, …), not enums. `Platform.current()` is the platform of the JVM like containerd
  sees it: `darwin/arm64` on a Mac, so pass `PlatformFilter.host(Platform("linux", Platform.current().architecture))`
  where Linux images are wanted on a Mac. Resolution follows nested indexes, skips attestation manifests and falls back to the
  config's platform; a single-manifest image is accepted whatever its platform unless a platform is requested.
- **Push of `docker save` archives** compresses uncompressed `layer.tar` files with gzip on the fly (like `docker
  push`) instead of pushing them uncompressed, so digests now match `docker push`. A `Compression.NONE` push option
  restores the old behaviour, `ZSTD` gives zstd layers. Compressed layers (Docker 25+, containerd store) are pushed as
  they are.
- **Export** (`download` in 1.x) writes the Docker 25 format (OCI layout + `manifest.json` + `repositories`) for the
  current platform by default; a `PlatformFilter.all()` export option keeps every platform,
  `ArchiveFormat.LEGACY` the pre-25 layout, `Compression.GZIP` or `ZSTD` compresses the archive.
- **Jackson is gone.** Model types have no Jackson annotations; JSON is kotlinx-serialization inside kirc. Bind
  `ImageReference` yourself (below). Spring's conversion service binds it from a `String` without help (public
  `ImageReference(String)` constructor), so `@ConfigurationProperties` and `@Value` keep working.
- **Threads.** No coroutine dispatchers or Reactor schedulers are used: the core runs on virtual threads; facades own
  their virtual-thread executors. Callbacks run on those threads, without the caller's `ThreadLocal`s (MDC).
- **Auth** follows Docker: anonymous tokens, refresh tokens (`identitytoken`), `config.json` with credential helpers
  (`CredentialProvider.dockerConfig()`); no explicit `initializeAuth`.
- **GraalVM:** no reachability metadata is needed or shipped; remove kirc entries (`de.cmdjulian.kirc.*`) from your
  own `reachability-metadata.json` / `reflect-config.json` and drop `@RegisterReflectionForBinding` for kirc types.

### Jackson binding for `ImageReference`

Jackson 2 (`com.fasterxml.jackson`):

```kotlin
import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.deser.std.StdScalarDeserializer
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.databind.ser.std.StdScalarSerializer
import de.cmdjulian.kirc.model.ImageReference

/** Writes an [ImageReference] as its string form and reads it back with [ImageReference.parse]. */
class KircJacksonModule : SimpleModule("kirc") {
    init {
        addSerializer(ImageReference::class.java, object : StdScalarSerializer<ImageReference>(ImageReference::class.java) {
            override fun serialize(value: ImageReference, generator: JsonGenerator, provider: SerializerProvider) =
                generator.writeString(value.toString())
        })
        addDeserializer(ImageReference::class.java, object : StdScalarDeserializer<ImageReference>(ImageReference::class.java) {
            override fun deserialize(parser: JsonParser, context: DeserializationContext): ImageReference {
                if (parser.currentToken() != JsonToken.VALUE_STRING) {
                    return context.handleUnexpectedToken(ImageReference::class.java, parser) as ImageReference
                }
                val text = parser.valueAsString
                return ImageReference.parseOrNull(text)
                    ?: throw context.weirdStringException(text, ImageReference::class.java, "not a valid image reference")
            }
        })
    }
}

val mapper = jacksonObjectMapper().registerModule(KircJacksonModule())   // Spring Boot 3: declare it as a @Bean
```

Jackson 3 (`tools.jackson`, e.g. Spring Boot 4): the same with the new packages and
`SerializationContext`:

```kotlin
import de.cmdjulian.kirc.model.ImageReference
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.deser.std.StdScalarDeserializer
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.std.StdScalarSerializer

class KircJacksonModule : SimpleModule("kirc") {
    init {
        addSerializer(ImageReference::class.java, object : StdScalarSerializer<ImageReference>(ImageReference::class.java) {
            override fun serialize(value: ImageReference, generator: JsonGenerator, context: SerializationContext) {
                generator.writeString(value.toString())
            }
        })
        addDeserializer(ImageReference::class.java, object : StdScalarDeserializer<ImageReference>(ImageReference::class.java) {
            override fun deserialize(parser: JsonParser, context: DeserializationContext): ImageReference {
                if (parser.currentToken() != JsonToken.VALUE_STRING) {
                    return context.handleUnexpectedToken(ImageReference::class.java, parser) as ImageReference
                }
                val text = parser.valueAsString
                return ImageReference.parseOrNull(text)
                    ?: throw context.weirdStringException(text, ImageReference::class.java, "not a valid image reference")
            }
        })
    }
}
// Spring Boot 4 registers JacksonModule beans: @Bean fun kircJacksonModule() = KircJacksonModule()
```

The same pattern works for `Registry` (`Registry(text)` / `value`), `Digest` (`Digest.parse` / `toString`) and
`Platform` (`Platform.parse` / `formatAll()`; `format()` drops the OS version and features, and a platform without an
os or architecture does not round-trip, see `Platform.formatAll`).

## Common migration recipes

| 1.x pattern | 2.0 |
|---|---|
| A factory-built client per registry, with `url`, `skipTlsVerify` and `timeout` | one `RegistryClient` for all registries: one `credentials(CredentialProvider.of(mapOf(Registry(host) to Credentials.basic(…), …)))` (each `credentials(…)` call replaces the one before; `CredentialProvider.chain` adds `dockerConfig()` etc.), `JdkHttpTransport.builder().insecureSkipTlsVerify(…).connectTimeout(…)`, `RegistryHosts` for non-default endpoints; make it a long-lived (singleton) object and `close()` it on shutdown |
| Gzip an uploaded archive yourself, then `client.upload(repo, ref, tar)` | `client.images().push(reference, archivePath)`: the `Path` is read in place, gzip and zstd are detected, uncompressed layers are gzip-compressed on push |
| Return `client.download(repo, ref)` as a download (e.g. an HTTP response body) | stream into the response: `client.images().export(reference, outputStream)` (e.g. Spring's `StreamingResponseBody`), or export to a temporary `Path` |
| Read labels or the tag of an uploaded archive with `ImageExtractor(path, isGzipped).metadata(platform)` | `ImageArchive.open(path).use { it.metadata(platform) }`: `repoTags`, `config.parsed.config?.labels`; catch `PlatformNotFoundException`, `CorruptArchiveException` |
| Walk `ManifestList` / `ManifestSingle` by hand to find a platform's config | `client.images().config(reference, platform).parsed` or `client.images().resolve(reference, platform)` (nested indexes, attestations and platform matching built in) |
| Hand-written `docker save` writer (`config` + `blob` per layer) | `client.images().export(references, path, PlatformFilter.single(platform), Compression.GZIP)`: multi-image, layer dedup, progress events, streamed |
| Own `config.json` / credential helper lookup | `CredentialProvider.dockerConfig()` (`DOCKER_AUTH_CONFIG`, `credHelpers`, `credsStore`, identity tokens) |
| Own Docker config writer (e.g. for Kaniko or Kubernetes pull secrets) | `DockerConfig.builder().auth(registry, user, password).build().toJson()` (Docker Hub under `https://index.docker.io/v1/`) |
| `testConnection()` as a credentials check | `client.ping(registry)` plus a repository scoped call such as `client.tags(repository)`; `UnauthorizedException` means bad credentials |
| `manifestDelete` + `catch ClientException.NotFoundException` | `client.images().deleteManifest(reference)` + `catch NotFoundException` (call `manifestDigest` first if you log the digest) |
| Own `Platform.current()` mapping (OS/arch enums) | `Platform.current()`, or `Platform("linux", Platform.current().architecture)` where Linux images are wanted on a Mac |
| Spring `Converter<String, ContainerImageName>` / JDBC converters | `ImageReference.parse` / `toString()`, or no converter at all (Spring binds through the public `String` constructor); stored 1.x values such as `docker.io/foo:1` parse to `docker.io/library/foo:1` |
| Catching `RegistryClientException` / `NetworkErrorException` | `KircException` (sealed) or the specific `RegistryException`, `NetworkException`, `UnauthorizedException`, … |
| Self-made registry Testcontainers and test image builders | `kirc-testing`: `RegistryContainer().withBasicAuth().withUser(…)`, `registry.client()`, `ImageFixture.builder().platform(…).label(…).build()` |
| `@RegisterReflectionForBinding` or `reachability-metadata.json` entries for kirc, Jackson-for-kirc or Ktor | remove them; kirc 2 needs no metadata in native images |
