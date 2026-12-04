# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/).

## [Unreleased] – 2.0.0

kirc 2 is a rewrite and not compatible with 1.x. The 1.x line continues on `main`; the design is described in
[docs/v2-plan.md](docs/v2-plan.md).

### Changed

- New modules `kirc`, `kirc-coroutines`, `kirc-reactor` and `kirc-testing` (group `de.cmdjulian.kirc`) replace
  `kirc-core`, `kirc-image`, `kirc-suspending`, `kirc-blocking` and `kirc-reactive`
- JDK 21 baseline; GraalVM native image support is verified by running the test suite natively
- New model in `de.cmdjulian.kirc.model`: `ImageReference` with the Docker CLI's normalization, `Digest` with
  verifying streams, `Platform` with containerd's normalization and `PlatformMatcher`, `ImageManifest`, `ImageIndex`,
  `ManifestResponse` (original bytes, lazy parsing), `ImageConfig`; one sealed `KircException` hierarchy
- High-level image operations in `de.cmdjulian.kirc.image` (`RegistryClient.images()`): `resolve` (nested indexes,
  attestations skipped, config platform fallback, containerd matching), `resolveAll`, `exists`, `manifestDigest`,
  `config`, `pull` into an OCI layout or an `ImageSink`, `push` from an OCI layout or an `ImageSource`, registry to
  registry `copy` (streamed, cross-repository mount, platform subsets, referrers); parallel transfers on virtual
  threads (3 down / 5 up like Docker), digest verification, `Range` resume, progress events, cancellation by interrupt;
  the referrers tag is maintained for manifests with `subject` on registries without referrers API
- Facades with the same methods as the blocking client: `RegistryClient.suspending()` (`kirc-coroutines`:
  `SuspendingRegistryClient`, `SuspendingImageOperations`, `SuspendingImageArchive`, pages as `Flow`) and
  `RegistryClient.reactive()` (`kirc-reactor`: `ReactiveRegistryClient`, `ReactiveImageOperations`,
  `ReactiveImageArchive`, `Mono`s, pages as `Flux`); calls run on virtual threads owned by the facade, cancelling a
  coroutine or disposing a subscription aborts the HTTP exchanges
- An archive push compresses at most two layers with zstd at once (each encoder buffers 8 MiB)

## [Unreleased] – 1.x

### Added

- `ImageExtractor.metadata(platform)` resolves index, the manifest for a platform, its config and `manifest.json` in
  a single read of the archive, independent of the tar entry order; the other `ImageExtractor` methods read the
  archive from the start on every call

## [v1.6.1]

### Added

- `ImageExtractor.index(digest)` to read a nested image index from an image archive

### Changed

- `ImageExtractor.manifest(index, platform)` resolves the manifest matching a platform (default: current platform),
  following nested image indexes and skipping attestation manifests; throws `KircException.PlatformNotMatching` if
  none matches

### Fixed

- Blob stream download now can handle content length of more than ~2GB
- `ImageExtractor.blob(digest)` returns the raw blob bytes instead of failing to deserialize them as JSON

## [v1.4.0] - 2025-12-17

### Added

- Switching between Streamed and Chunked upload modes for image upload

### Changed

- Replaced Fuel http library with Ktor http client
- Error handling improvements
- Improved logging
- Improved basic / bearer authentication handling

### Fixed

- Problems related to fuel library
- Config can be retrieved with either manifest single / list references (matches on current platform)

## [v1.3.4] - 2025-12-10

### Added

- Support for nested manifests, e.g. index containing another index (aka list image)

### Fixed

- Fix chunked image upload

## [v1.3.3] - 2025-10-17

### Fixed

- Fix chunked image upload to be faster

## [v1.3.2] - 2025-10-01

### Fixed

- Update build integration

## [v1.3.1] - 2025-10-01

### Changed

- Allow simultaneous upload of max. 3 blobs

### Fix

- Fix image extractor

## [v1.3.0] - 2025-08-21

### Added

- Image Upload feature
- Image download feature