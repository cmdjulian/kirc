# kirc CLI (`samples/native-cli`)

A Skopeo + crane-style container registry CLI built on `kirc`, `kirc-kotlin`, `kirc-coroutines`, and Clikt (`CoreSuspendingCliktCommand` + `suspend fun main`), compiled to a GraalVM native executable (using `-H:+StaticExecutableWithDynamicLibC` on Linux) without any reachability metadata.

**Main idea:** combine Skopeo's multi-transport transfers (`docker://`, `oci:`, `dir:`, `oci-archive:`, `docker-archive:`, `docker-daemon:`) and repository mirroring (`sync`) with crane's ergonomic commands (`ls`, `tag`, `mutate`, `index create`), rich terminal inspection (`inspect`), and an interactive `dive`-style layer explorer (`dive`) in a single ~48 MB native binary.

### Install

Install the latest native binary into `/usr/local/bin/kirc`:

```shell
curl -fsSL https://raw.githubusercontent.com/cmdjulian/kirc/main/install.sh | sudo sh
```

Or download prebuilt binaries (`kirc-linux-amd64`, `kirc-linux-arm64`, `kirc-darwin-arm64`, `kirc-windows-amd64.exe`), the versioned fat JAR (`kirc-<version>.jar` / `kirc.jar`, Java 25+), or the single-file executable JVM binary (`kirc-jvm` for Linux/macOS) directly from the [GitHub Releases page](https://github.com/cmdjulian/kirc/releases). Update anytime with `sudo kirc update` (or `kirc update`; `kirc-jvm` updates itself from the `kirc-jvm` asset and stays executable).

### Build & Usage

```shell
./gradlew :samples:native-cli:nativeCompile          # build/native/nativeCompile/kirc (GRAALVM_HOME = GraalVM for JDK 25)
./gradlew :samples:native-cli:installDist            # JVM variant: build/install/kirc/bin/kirc
./gradlew :samples:native-cli:fatJar                 # standalone fat JAR: build/libs/native-cli-*-all.jar
./gradlew :samples:native-cli:executableJar          # single-file executable JVM binary: build/libs/kirc-<version>

# Inspect & list (rich terminal views by default; --json / --plain / -1 for scripts)
kirc inspect alpine:3.21                             # Manifest Tree + Layers & Build History waterfall + config/labels/env
kirc inspect --platform linux/arm64 nginx:1.27       # inspect a specific platform from a multi-arch index
kirc inspect --json alpine:3.21 | jq .Digest         # Skopeo-compatible JSON output
kirc ls docker.io/library/alpine --limit 10          # newest SemVer tags with sizes, platforms, and layer counts
kirc ls registry.example.com --wide                         # catalog with tag counts, latest digest, platforms, size, and created

# Copy, sync, mutate, tag, and index management
kirc copy alpine:3.21 registry.example.com/mirror/alpine:3.21 -j 8
kirc copy alpine:3.21 oci:./alpine-layout --platform linux/amd64,linux/arm64
kirc copy alpine:3.21 docker-archive:alpine.tar.zst
kirc sync --src docker --dest docker ghcr.io/org/app mirror.example.com/app --tag-regex '^v5\.'
kirc tag registry.example.com/team/app:1.0 latest
kirc mutate --label org.example=yes --env FOO=bar registry.example.com/team/app:1.0
kirc mutate --attach sbom.json --artifact-type application/spdx+json registry.example.com/team/app:1.0
kirc index create registry.example.com/team/app:multi app:amd64 app:arm64
kirc login registry.example.com
kirc update --check                                  # check / self-update native binary, fat JAR or kirc-jvm from GitHub Releases
kirc completion zsh
```

Default blob parallelism is `-j 8` (benchmarked against local registries on an 8 x 16 MiB multi-layer image: `0.62s` at `-j 1` down to `0.32s` at `-j 8`, plateauing at `0.31s` for `-j 12..16`). Note that `docker-archive:` / `oci-archive:` tar exports write a single sequential tar stream.

`kirc mutate` on a multi-platform tag mutates one platform (this machine's, or `--platform`) and pushes a new index to the destination in which only that platform's entry is replaced; the other platforms are kept, and BuildKit attestations of the replaced image are dropped.

### Piping via stdout / stdin (`-`)

Streamable archive transports (`oci-archive:-` and `docker-archive:-`) write binary archive bytes to `stdout` and keep
progress/status output on `stderr`:

```shell
# Uncompressed tar to stdout -> push to another registry
kirc copy alpine:3.21 docker-archive:- | kirc copy docker-archive:- mirror.example.com/alpine:3.21

# Compress in the pipeline with standard Unix tools
kirc copy alpine:3.21 oci-archive:- | zstd > alpine.tar.zst
kirc copy alpine:3.21 docker-archive:- | gzip | docker load

# Unpack an OCI layout stream into a directory (dir:/oci: are multi-file directories and cannot be raw-streamed)
kirc copy alpine:3.21 oci-archive:- | tar -xf - -C ./alpine-layout
```

- **Format**: chosen by the transport prefix (`oci-archive:-` vs `docker-archive:-`, plus `-f/--format oci|v2s2|v2s1` for `docker-archive`).
- **Stdout (`-`)**: always streams uncompressed `tar` (pipe to `gzip` or `zstd` if compressed output is needed).
- **Stdin (`-`)**: compression (`tar`, `.tar.gz`, `.tar.zst`) is auto-detected by magic bytes.

Credentials come from the Docker config (`~/.docker/config.json`, `$DOCKER_CONFIG`, `DOCKER_AUTH_CONFIG`, credential
helpers); results go to stdout, progress to stderr. Exit codes: 0 success, 1 error, 2 usage. kirc's log warnings (an
ignored credential helper) go to stderr through `slf4j-simple`; `JAVA_OPTS=-Dorg.slf4j.simpleLogger.defaultLogLevel=debug`
shows every HTTP exchange of the JVM build.

`./gradlew :samples:native-cli:nativeSmokeTest` (or `smokeTest` for the JVM build) runs [`smoke-test.sh`](smoke-test.sh):
it starts the integration registries (`integration/registries.sh`, needs Docker), builds a tiny OCI layout with shell
tools and runs every command against them, including Basic and token logins from a generated Docker config.
