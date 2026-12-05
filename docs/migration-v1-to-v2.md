# Migrating from kirc 1.x to 2.0

kirc 2 is a rewrite: new modules, one client class for every API style, no Jackson, no Ktor, no kotlinx-io. This guide
maps the 1.x API to 2.0, lists the behavioural changes, and names the call sites of the three known consumers
(backend, scripts-engine, etadeploy).

## Dependencies

| 1.x (`com.github.cmdjulian.kirc:…`) | 2.0 (`com.github.cmdjulian.kirc:…:2.0.0-RC1`) |
|---|---|
| `blocking` (`kirc-blocking`) | `kirc` |
| `suspending` (`kirc-suspending`) | `kirc-coroutines` (brings `kirc` and `kirc-kotlin`) |
| `reactive` (`kirc-reactive`) | `kirc-reactor` (brings `kirc`) |
| `kirc-core`, `kirc-image` | part of `kirc` |
| – | `kirc-kotlin` (optional for blocking Kotlin: `RegistryClient { … }` DSL, named arguments; brings `kirc`) |
| – | `kirc-testing` (Testcontainers registry + image fixtures, test scope) |

Java 21 is required. Packages: `de.cmdjulian.kirc.model` (references, digests, manifests, platforms),
`.client` (`RegistryClient`), `.image` (high-level operations), `.archive`, `.auth`, `.docker`, `.transport`, and the
exceptions in `de.cmdjulian.kirc`. Transitive dependencies dropped: Jackson, Ktor, kotlinx-io, Fuel, goodforgod graalvm
hints. kirc still logs with kotlin-logging (`io.github.oshai:kotlin-logging-jvm` 8, like 1.x) over SLF4J and brings
`slf4j-api` itself; the loggers are `de.cmdjulian.kirc.http` (DEBUG, HTTP exchanges) and `de.cmdjulian.kirc.docker`
(WARN), see [Logging](../README.md#logging).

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
| `download(repository, reference): Source` / `download(…, destination: Sink)` | `client.images().export(reference, outputStream \| path, ExportOption...)` (`docker save` format, Docker 25+) |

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
Docker daemon; `localhost` and `127.0.0.1` are insecure by default). `tmpPath` is gone: pulls write into the target,
exports stream, and only `ImageArchive.open(InputStream)` spools to `java.io.tmpdir`.

## Behavioural changes

- **Digest verification is always on.** Blobs, manifests and configs are checked against their digest while they
  stream; a mismatch throws `DigestMismatchException`. Tests that served content under wrong digests (backend's
  `DockerImageManagerTest`) must use real digests, e.g. images from `kirc-testing`'s `ImageFixture`.
- **Docker Hub normalization like the Docker CLI.** `alpine` is `docker.io/library/alpine:latest` (1.x:
  `docker.io/alpine:latest`), `index.docker.io` becomes `docker.io`. `toString()` is the full normalized form; strings
  persisted by 1.x still parse to the same image, but compare references, not strings. `familiarString` gives the
  short form (`alpine:latest`).
- **Platforms** are open strings with containerd's normalization and matching (`aarch64` = `arm64`, `arm64` matches
  `arm64/v8`, `arm` defaults to `v7`, …), not enums. `Platform.current()` is the platform of the JVM like containerd
  sees it: `darwin/arm64` on a Mac, so pass `Platform("linux", Platform.current().architecture)` where Linux images
  are wanted on a Mac (scripts-engine's own `current()` mapped macOS to Linux). Resolution follows nested indexes, skips attestation manifests and falls back to the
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

Jackson 2 (`com.fasterxml.jackson`, e.g. etadeploy):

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

Jackson 3 (`tools.jackson`, e.g. scripts-engine with Spring Boot 4): the same with the new packages and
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
`Platform` (`Platform.parse` / `format()`).

## Consumers

### backend (`monorepo/backend`)

| Call site | 2.0 |
|---|---|
| `DockerRegistryClientFactory.dockerRegistryClient`: `BlockingContainerImageClientFactory.create(url, credentials, skipTlsVerify, timeout)` | `RegistryClient.builder().credentials(host, Credentials.basic(…)).transport(JdkHttpTransport.builder().insecureSkipTlsVerify(skip).connectTimeout(timeout).build()).registryHosts(…)` if `registry.uri` is not the default `https://<host>`; keep the bean `RegistryClient` and close it (`destroyMethod`) |
| `DockerRegistryClientFactory.scriptPlatform`: `spec.Platform.current()` | `model.Platform.current()` (Linux on the node) |
| `DockerImageManager.upload`: `ParallelGZIPInputStream` + `client.upload(repo, ref, tar)` | `client.images().push(ImageReference.parse(imageName), archive)`: the `Path` is read in place, gzip and zstd are detected (`ImageArchiveType` no longer needed). Uncompressed layers are now gzip-compressed on push |
| `DockerImageManager.upload` catches (`CorruptArchiveError`, `InvalidState`, `UnexpectedError`, `PlatformNotMatching`, `RegistryException`) | `CorruptArchiveException`, `DigestMismatchException` (tampered layer), `PlatformNotFoundException`, `RegistryException`, `NetworkException` |
| `DockerImageManager.exists`: `client.exists(repo, ref)` | `client.images().exists(imageName)` (catch `RegistryException`, `NetworkException`) |
| `DockerImageManager.download`: `InputStreamSource { client.download(repo, ref) }` | stream into the response: `StreamingResponseBody { out -> client.images().export(imageName, out) }`, or export to a temporary `Path` |
| `DockerImageManager.readMetadata`: `ImageExtractor(archive, isGzipped).metadata(scriptPlatform)` | `ImageArchive.open(archive).use { it.metadata(scriptPlatform) }`; catch `PlatformNotFoundException`, `CorruptArchiveException` |
| `DockerImageManager.extractMetadata`: `metadata.manifestJson?.firstOrNull()?.repoTags?.firstOrNull()` → `ContainerImageName.parse(…).reference` | `metadata.repoTags.firstOrNull()?.let { ImageReference.parse(it).tag?.value }`; labels: `metadata.config.parsed.config?.labels` |
| `ContainerImageNameUtils.tag`: `ContainerImageName.parseComponents(image).tag` | `ImageReference.parseOrNull(image)?.tag?.value` |
| tests: `DockerRegistryContainer`, `RegistryTestClientFactory`, `DockerRegistryCliHelper`, `DockerImageFactory` | `kirc-testing`: `RegistryContainer().withBasicAuth().withUser("changeIt", "changeIt")`, `registry.client()`, `ImageFixture.builder().platform(…).label(…).build()`; `DockerImageManagerTest` must use real digests (verification is always on) |

### scripts-engine (`monorepo/scripts-engine`)

| Call site | 2.0 |
|---|---|
| `ImageClientFactory.client(registry)`: `BlockingContainerImageClientFactory.create(uri, credentials, skipTlsVerify, timeout = 3 s)` | `RegistryClient.builder().credentials(registry.value, Credentials.basic(…)).transport(JdkHttpTransport.builder().insecureSkipTlsVerify(…).connectTimeout(Duration.ofSeconds(3)).build()).responseTimeout(Duration.ofSeconds(3))` |
| `EnvironmentImageRegistryClient : BlockingContainerImageRegistryClient by …` + `@RegisterReflectionForBinding(ManifestListEntry.Platform::class)` | delegate to (or wrap) `RegistryClient`; drop the reflection binding |
| `ScriptJobStartableEvaluator`: `client.exists(repo, ref)`, `client.manifest` + `ManifestSingle`/`ManifestList` + `client.config` + recursive config walk | `client.images().exists(image)`; `client.images().config(image, platform).parsed` (index walk, attestations and platform matching built in) |
| `ScriptImageDigestResolver`: `client.manifestDigest(repo, ref)` | `client.images().manifestDigest(image)` |
| `DeleteEnvironmentEventHandler`: `client.manifestDelete(repo, ref)` + `catch ClientException.NotFoundException` | `client.images().deleteManifest(image)` + `catch NotFoundException` (needs `manifestDigest` first if the digest is logged) |
| `BaseImageResolver`: `client.tags(repository).map(Tag::toString)` | `client.tags(RepositoryRef(registry, repository))` (strings) |
| `KircExtensions.Platform.Companion.current()` (own OS/arch mapping) | delete; `Platform.current()` (or `Platform("linux", Platform.current().architecture)` on macOS) |
| `ContainerImageNameConverter` (`Converter<String, ContainerImageName>`) | `Converter<String, ImageReference> { ImageReference.parse(it) }` or drop it (Spring binds via the `String` constructor) |
| `JdbcConfig`: `DockerImageNameToStringConverter`, `StringToDockerImageNameConverter` | same converters for `ImageReference` (`toString()` / `ImageReference.parse`); stored 1.x values like `docker.io/foo:1` parse to `docker.io/library/foo:1` |
| `ScriptJobDefinition.image`, `KanikoConfig`, `DockerFile`, `JobService`, … (`ContainerImageName`) | `ImageReference` (`registry`, `repository`, `tag`, `digest`, `manifestReference`) |
| `EngineConfig`, `RegistryConfig`, `KubernetesConfig`, `Constants`: `image.Registry`, `Registry.DOCKER`, `DOCKER_HUB_REGISTRY_URL` | `model.Registry`, `Registry.DOCKER_HUB`; URL: `https://registry-1.docker.io` (`Registry.DOCKER_HUB_API_HOST`) |
| `spi/oci/config/DockerConfig`, `RegistryConfigProvider.dockerconfigjson` / `kanikoAuthConfig` | `de.cmdjulian.kirc.docker.DockerConfig.builder().auth(registry, user, password).build().toJson()` writes the canonical keys (Docker Hub as `https://index.docker.io/v1/`) |
| Jackson 3 (REST, CBOR) | `KircJacksonModule` above |

### etadeploy (`infrastructure/tools/etadeploy`, native CLI, coroutines)

| Call site | 2.0 |
|---|---|
| `ContainerImagePullClientFactory`: `SuspendingContainerImageClientFactory.create(uri, credentials, …)`, `DOCKER_HUB_REGISTRY_URL`, `ContainerImageNameComponents` | one `SuspendingRegistryClient { credentials { dockerConfig() } }` for all registries |
| `ContainerImagePullClientFactory`: `manifest` + `ManifestList` walk + `Architecture` matching + `config` | `client.images().resolve(image, Platform("linux", arch))` |
| `ContainerImagePullClient` + `ImageExporter` (hand-written `docker save` writer: `config`, `blob` per layer, media types) | `client.images().export(images, Path.of(out), platforms = PlatformFilter.single(platform), compression = Compression.GZIP) { event -> … }`: multi-image, layer dedup, progress (suspending, in the caller's context), streamed |
| `ImageExporter` / `ContainerImageVersionResolver` / `EtaCentralSecretResolver` catch `RegistryClientException` (`NetworkErrorException`, …) | `KircException` / `RegistryException`, `NetworkException`, `UnauthorizedException` |
| `ContainerImageVersionResolver`: `client.tags(image.repository)` | `client.tags(image.repositoryRef)` |
| `EtaCentralSecretResolver`: `client.testConnection()` (credentials check) | `client.ping(registry)` + an authenticated call (`client.tags(repository)`), `UnauthorizedException` on bad credentials |
| `RegistryAuthLocatorImpl` (own `config.json` + credential helper lookup) | delete; `CredentialProvider.dockerConfig()` (`DOCKER_AUTH_CONFIG`, `credHelpers`, `credsStore`, identity tokens) |
| `core/config/model/*`, renderers, `ImageRegistry`, `ContainerImageNameExtensions.slug` (`ContainerImageName`) | `ImageReference`; `slug` = `reference.name` (`registry/repository`) |
| Jackson 2 config files (`additionalImages: List<ContainerImageName>`) | `KircJacksonModule` (Jackson 2 variant) on its `ObjectMapper` |
| `src/main/resources/META-INF/native-image/reachability-metadata.json` (kirc, Jackson-for-kirc and Ktor entries from agent traces) | remove the `de.cmdjulian.kirc.*` entries and those kirc 1.x needed (Ktor; kotlin-logging and SLF4J need none either); kirc 2 needs none |
