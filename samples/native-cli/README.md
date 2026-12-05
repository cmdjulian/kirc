# kirc sample CLI

A small registry CLI on the published API of `kirc` and `kirc-coroutines`, compiled to a GraalVM native image without
any reachability metadata. Not published; it is the native smoke test of the build.

```shell
./gradlew :samples:native-cli:nativeCompile          # build/native/nativeCompile/kirc (GRAALVM_HOME = GraalVM for JDK 21)
./gradlew :samples:native-cli:installDist            # JVM variant: build/install/kirc/bin/kirc

kirc copy alpine:3.21 registry.example.com/mirror/alpine:3.21
kirc copy alpine:3.21 oci:./alpine-layout --all
kirc copy alpine:3.21 docker-archive:alpine.tar.zst
kirc inspect --platform linux/arm64 nginx:1.27
kirc ls docker.io/library/alpine
kirc tag registry.example.com/team/app:1.0 latest
kirc mutate --label org.example=yes registry.example.com/team/app:1.0
kirc index create registry.example.com/team/app:multi app:amd64 app:arm64
kirc sync --src docker --dest docker ghcr.io/org/app mirror.example.com/app
kirc login registry.example.com
kirc completion zsh
```

### Piping via stdout / stdin (`-`)

Streamable archive transports (`oci-archive:-` and `docker-archive:-`) write binary archive bytes to `stdout` and keep
progress/status output on `stderr`:

```shell
# Uncompressed tar to stdout -> push to another registry
kirc copy alpine:3.21 docker-archive:- | kirc copy docker-archive:- mirror.example.com/alpine:3.21

# Compressed tar.zst / tar.gz to stdout (no file extension on '-', so select explicitly)
kirc copy alpine:3.21 oci-archive:- --dest-compress-format zstd | kirc inspect oci-archive:-
kirc copy alpine:3.21 docker-archive:- --dest-compress | docker load

# Unpack an OCI layout stream into a directory (dir:/oci: are multi-file directories and cannot be raw-streamed)
kirc copy alpine:3.21 oci-archive:- | tar -xf - -C ./alpine-layout
```

- **Format**: chosen by the transport prefix (`oci-archive:-` vs `docker-archive:-`, plus `-f/--format oci|v2s2|v2s1` for `docker-archive`).
- **Compression on stdout**: `--dest-compress` selects `gzip`, `--dest-compress-format gzip|zstd` selects `gzip` or `zstd`; omitting both writes uncompressed `tar`.
- **Compression on stdin**: auto-detected by magic bytes (`tar`, `.tar.gz`, `.tar.zst`).

Credentials come from the Docker config (`~/.docker/config.json`, `$DOCKER_CONFIG`, `DOCKER_AUTH_CONFIG`, credential
helpers); results go to stdout, progress to stderr. Exit codes: 0 success, 1 error, 2 usage. kirc's log warnings (an
ignored credential helper) go to stderr through `slf4j-simple`; `JAVA_OPTS=-Dorg.slf4j.simpleLogger.defaultLogLevel=debug`
shows every HTTP exchange of the JVM build.

`./gradlew :samples:native-cli:nativeSmokeTest` (or `smokeTest` for the JVM build) runs [`smoke-test.sh`](smoke-test.sh):
it starts the integration registries (`integration/registries.sh`, needs Docker), builds a tiny OCI layout with shell
tools and runs every command against them, including Basic and token logins from a generated Docker config.
