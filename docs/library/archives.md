# Image archives

`ImageArchive` (`de.cmdjulian.kirc.archive.ImageArchive`) reads `docker save` archives (Docker 25+ OCI-in-save and legacy), plain OCI tar archives, gzip/zstd compressed archives, and partial multi-platform containerd archives — streaming directly without extracting to disk.

## Opening & inspecting an archive

Assuming a `client` from [Client & transport](client.md) for the push:

```kotlin
import de.cmdjulian.kirc.archive.ArchiveOption
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import java.nio.file.Path

ImageArchive.open(Path.of("app.tar.gz"), ArchiveOption.VERIFY_DIFF_IDS).use { archive ->
    println("${archive.format} ${archive.compression} ${archive.repoTags()}")
    val metadata = archive.metadata(Platform.LINUX_AMD64) // offline inspection
    println(metadata.config.parsed.config?.labels)

    // Push directly to a registry
    client.images().push(
        ImageReference.parse("registry.example.com/app:1.0"),
        archive.image().source(),
    )
}
```

### Formats, compression & options

| Type | Values | Notes |
|---|---|---|
| `ArchiveFormat` | `DOCKER_25`, `OCI`, `LEGACY` | `DOCKER_25` (default for `export`) writes an OCI layout + `manifest.json` compatible with `docker load` |
| `Compression` | `NONE`, `GZIP`, `ZSTD` | `ImageArchive.open` auto-sniffs `.tar`, `.tar.gz`, `.tar.zst` from magic bytes; `Compression.decompress(input)` auto-detects too |
| `ArchiveOption` | `VERIFY_DIFF_IDS`, `maxZstdWindow(bytes)`, `maxMetadata(bytes)`, `maxEntries(count)` | Defaults: `128 MiB` zstd window, `64 MiB` metadata cap, `100,000` entries |

### Multi-image archives

An archive can contain multiple images (for example exported with `images.export(listOf(app, sidecar), ...)`):

- `archive.images(): List<ArchiveImage>` — lists all images in the archive.
- `archive.repoTags(): List<String>` — lists all `repoTags` across images.
- `archive.image()` — returns the single `ArchiveImage` (throws `ArchiveException` if there are 0 or > 1 images).
- `archive.image(name: String)` — selects one image by `repoTag` or `refName`.
- `archive.verify()` — verifies all layers against their manifest digests and config `diff_ids`.
- `archive.blob(digest, reader)` — reads a single blob from the archive via a `BlobReader`.

### Deterministic digests on push

When pushing an archive with uncompressed layers (such as legacy `docker save` tars), kirc compresses layers on the fly (parallel gzip across cores, or zstd) with **deterministic digests**: the same input always produces the exact same blob digest. Already-compressed blobs are passed through untouched so their digests match `docker push`.

Next steps: write archives with [`export`](image-operations.md), or test against a real registry with [`kirc-testing`](testing.md).
