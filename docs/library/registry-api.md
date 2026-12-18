# Low-level OCI registry API

For direct 1:1 [OCI Distribution Spec 1.1](https://github.com/opencontainers/distribution-spec) calls, invoke methods directly on `RegistryClient` (`de.cmdjulian.kirc.client.RegistryClient`).

## Discovery, catalog & tags

These calls check a registry and list its repositories and tags:

| Method | Behavior |
|---|---|
| `ping(registry)` | Unauthenticated `GET /v2/`; both `200` and `401` succeed and return `PingResult(registry, endpoint, statusCode, authSchemes, apiVersion, requiresAuthentication)` |
| `verifyCredentials(registry)` | Authenticated `GET /v2/` without a repository scope |
| `catalog(registry)` | Lists all repositories by following `Link` pagination |
| `catalogPage(registry, pageSize[, last])` | Returns one `Page(items, last, hasMore)` |
| `tags(repository)` | Lists all tags in `RepositoryRef` |
| `tagPage(repository, pageSize[, last])` | Returns one `Page(items, last, hasMore)` of tags |

## Manifests

Read, write and delete manifests by reference:

- `headManifest(reference): Descriptor?` — returns `null` on `404`; falls back to `GET` if `Docker-Content-Digest`, `Content-Type`, or `Content-Length` is missing.
- `manifest(reference): ManifestResponse` — downloads and verifies the manifest against its digest (or `Docker-Content-Digest`), capped at `ManifestResponse.MAX_SIZE` (4 MiB).
- `putManifest(reference, bytes, mediaType): PushedManifest` / `putManifest(reference, manifestResponse): PushedManifest` — pushes a manifest and returns `PushedManifest(digest, mediaType, size, subject, toDescriptor())`.
- `deleteManifest(reference)` — resolves a tag to its digest first, then sends `DELETE`.
- `deleteTag(repository, tag)` — sends OCI 1.1 `DELETE /v2/<name>/manifests/<tag>` directly.

## Blobs (download & streaming)

Every `blob(...)` overload verifies the content against its digest:

| Method | Behavior |
|---|---|
| `headBlob(repository, digest)` | Returns `Descriptor?` (`null` on `404`) |
| `blob(repository, digest)` | Returns a verifying `InputStream` (verifies when read to EOF; closing early aborts). Uses `BlobCache` if configured and resumes broken connections via `Range`. |
| `blob(repository, descriptor)` | Same verifying stream, bounded by `descriptor.size` (if `>= 0`) |
| `blob(repository, descriptor, listener)` | Same verifying stream with [ProgressEvent](progress.md) notifications |
| `blob(repository, digest, target: Path)` | Streams atomically via a temp file to `target` and returns byte count |
| `blob(repository, digest, output: OutputStream)` | Streams to `output` (does not flush or close `output`) and returns byte count |
| `blob(repository, digest, reader: BlobReader<T>)` | Invokes `reader.read(input)` and drains/verifies the remainder after `reader` returns |
| `blobRange(repository, digest, offset[, length])` / `blobRange(repository, descriptor, offset, length?)` | Returns an unverified partial `InputStream` starting at `offset` (`length` may be `null` to read to the end) |
| `deleteBlob(repository, digest)` | Deletes a blob by digest |

## Uploading & mounting blobs

### High-level `pushBlob`

Assuming a `client` from [Client & transport](client.md):

```kotlin
val pushed: PushedBlob = client.pushBlob(
    repository = RepositoryRef.parse("registry.example.com/team/app"),
    source = BlobSource.of(Path.of("layer.tar.gz")),
    mountFrom = RepositoryRef.parse("registry.example.com/base/app"),
)
// pushed.outcome is PushedBlob.Outcome.EXISTED, MOUNTED, or UPLOADED
```

`BlobSource` factories: `BlobSource.of(ByteArray)`, `of(Path)`, `of(Path, Digest)`, `of(InputStreamOpener)`, and `of(InputStreamOpener, size?, digest?)`.

### Step-by-step upload sessions

For full control over OCI blob uploads:

- `mountBlob(repository, digest, from): MountResult` — attempts cross-repo mount; returns `MountResult(digest, session, isMounted)`.
- `startUpload(repository): UploadSession` — `POST /v2/<name>/blobs/uploads/`.
- `uploadMonolithic(repository, digest, body): UploadSession?` — returns `null` on `201 Created`, or an `UploadSession` on `202 Accepted`.
- `uploadChunk(session, body): UploadSession` — `PATCH` with `Content-Range` (known-length `RequestBody`); handles `416` via `uploadStatus`.
- `uploadStream(session, body): UploadSession` — single streamed `PATCH`.
- `completeUpload(session, digest[, body]): Digest` — finalizes with `PUT ?digest=...`.
- `uploadStatus(session): UploadSession` — queries current offset.
- `cancelUpload(session)` — cancels an open upload session.

## OCI 1.1 referrers

List the artifacts (SBOMs, signatures, attestations) attached to a manifest:

```kotlin
val referrers: List<Descriptor> = client.referrers(
    repository = RepositoryRef.parse("ghcr.io/org/app"),
    subject = manifestDigest,
    artifactType = "application/vnd.example.sbom+json", // optional filter
)
```

Automatically uses the OCI 1.1 `/v2/<name>/referrers/<digest>` API and falls back to the `sha256-<hex>` referrers tag on older registries.

Next steps: for whole images, use the high-level [image operations](image-operations.md) instead.
