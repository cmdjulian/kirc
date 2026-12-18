# References, platforms & digests

kirc models image references, repository names, platforms, and content digests as strongly typed value classes with Docker-compatible parsing and normalization.

## Image references (`ImageReference`)

`ImageReference` (`de.cmdjulian.kirc.model.ImageReference`), created with `ImageReference.parse(...)` or the `ImageReference(String)` constructor, follows Docker CLI reference normalization:

```kotlin
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference

val alpine = ImageReference.parse("alpine")
// alpine.registry.value   == "docker.io"
// alpine.repository.path  == "library/alpine"
// alpine.tag?.value       == "latest"
// alpine.familiarString   == "alpine:latest"
// alpine.toString()       == "docker.io/library/alpine:latest"

val pinned = alpine.withDigest(Digest.parse("sha256:4bcff63911fcb4448bd4fdacec207030997caf25e9bea4045fa6b81b4b71abb8"))
```

### Reference types

Each part of a reference has its own type:

| Type | Role | Examples & Helpers |
|---|---|---|
| `ImageReference` | Full reference (`registry`, `repository`, `tag?`, `digest?`) | `parse`, `parseOrNull`, `isValid`, `withTag`, `withDigest`, `withRegistry`, `repositoryRef`, `relative`, `familiarName`, `familiarString`, `manifestReference` |
| `RepositoryRef` | Registry + repository (`registry`, `repository`) | `RepositoryRef.parse("ghcr.io/org/app")`, `withTag(Tag)`, `withDigest(Digest)` |
| `RelativeReference` | Repository + optional tag/digest (no registry) | `RelativeReference.parse("org/app:1.0")`, `withRegistry(Registry)` |
| `Repository` | Repository path | `Repository("library/alpine").components` (`["library", "alpine"]`) |
| `Registry` | Registry host[:port] | `Registry.DOCKER_HUB`, `isDockerHub`, `apiHost` (`registry-1.docker.io` for Docker Hub), `host`, `port` |
| `Tag` | Image tag | `Tag("3.21")`, `Tag.LATEST` |

`index.docker.io/...` is normalized to `docker.io/...`, and bare names like `alpine` expand to `docker.io/library/alpine:latest`.

## Platforms & filtering

Platform types describe and select the OS/architecture of an image.

### `Platform`

`Platform` (`de.cmdjulian.kirc.model.Platform`) represents an OS/architecture/variant tuple:

- `Platform.LINUX_AMD64`, `Platform.LINUX_ARM64`
- `Platform.current()` — detects the current host OS and architecture.
- `Platform.parse("linux/arm/v7")` / `Platform.parseOrNull(...)`
- `normalize()`, `format()` (e.g. `"linux/arm64"`), `formatAll()`.

### `PlatformMatcher` & `PlatformFilter`

- `PlatformMatcher` (`de.cmdjulian.kirc.model.PlatformMatcher`) matches and orders candidate platforms (`PlatformMatcher.only(platform)`, `onlyStrict(platform)`, `host(platform)` for the Docker daemon's matcher on a host running `platform`, and `current()` for this machine).
- `PlatformFilter` (`de.cmdjulian.kirc.image.PlatformFilter`) implements `PullOption`, `PushOption`, `CopyOption`, and `ExportOption` to select which manifests from a multi-platform index are transferred:

| Factory | Behavior |
|---|---|
| `PlatformFilter.current()` | Selects the manifest matching the current machine's platform; a single-manifest image is accepted whatever its platform |
| `PlatformFilter.host(platform)` | Like `current()`, for a machine running `platform`, e.g. `Platform("linux", Platform.current().architecture)` on a Mac |
| `PlatformFilter.all()` | Selects all platform manifests in a multi-platform index |
| `PlatformFilter.single(platform)` | Selects a single exact/compatible platform |
| `PlatformFilter.single(matcher)` | Selects the best single match according to `matcher` |
| `PlatformFilter.matching(matcher)` | Selects all manifests matching `matcher` |
| `PlatformFilter.matching(platforms)` | Selects all manifests matching any platform in the list/varargs |

## Digests (`Digest`)

`Digest` (`de.cmdjulian.kirc.model.Digest`) pairs a `Digest.Algorithm` (`SHA256`, `SHA384`, `SHA512`) with a validated lowercase hex string:

```kotlin
import de.cmdjulian.kirc.model.Digest

val d1 = Digest.parse("sha256:...")
val d2 = Digest.of(byteArray) // defaults to SHA256
val d3 = Digest.compute(inputStream, Digest.Algorithm.SHA256)
```

Every blob and manifest transfer in kirc verifies content against its expected `Digest` and throws `DigestMismatchException` if the computed digest differs.

Next steps: use these types with [image operations](image-operations.md) or the [low-level registry API](registry-api.md).
