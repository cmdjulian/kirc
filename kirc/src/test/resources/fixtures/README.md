# Manifest fixtures

Byte-exact copies of real registry content (fetched with `crane manifest` / `crane blob`; the file's sha256 is the
registry digest), unless marked as constructed.

| File | Source |
|---|---|
| `docker-manifest-list.json` | `alpine:3.10` manifest list |
| `docker-manifest-v2.json` | `alpine:3.10` linux/amd64 |
| `docker-manifest-v2-arm-v7.json` | `alpine:3.10` linux/arm/v7 |
| `docker-config.json` | config of `docker-manifest-v2.json` (Docker 19.03, with `container_config` and nulls) |
| `oci-index-attestations.json` | `alpine:3.20` OCI index with BuildKit attestation manifests (`unknown/unknown`) |
| `oci-manifest.json` | `alpine:3.20` linux/amd64 |
| `oci-attestation-manifest.json` | its in-toto attestation manifest |
| `oci-config.json` | config of `oci-manifest.json` |
| `windows-manifest-list.json` | `mcr.microsoft.com/windows/nanoserver:10.0.17763.1040` (pretty printed) |
| `windows-manifest-foreign-layers.json` | its amd64 manifest with a foreign layer and `urls` |
| `windows-config.json` | its config (`"rootfS"`, lowercase `"user"`/`"cmd"` keys) |
| `cosign-signature-manifest.json` | cosign signature (`sha256-….sig` tag) of `gcr.io/distroless/static` |
| `cosign-bundle-referrer.json` | constructed: cosign sigstore bundle referrer (`subject`, `artifactType`, empty config) |
| `sbom-referrer.json` | constructed: SPDX SBOM referrer (`subject`, `artifactType`, empty config) |
| `oci-referrers-index.json` | constructed: referrers API response listing the two referrers above |
