# kirc sample CLI

A small registry CLI on the published API of `kirc` and `kirc-coroutines`, compiled to a GraalVM native image without
any reachability metadata. Not published; it is the native smoke test of the build.

```shell
./gradlew :samples:native-cli:nativeCompile          # build/native/nativeCompile/kirc (GRAALVM_HOME = GraalVM for JDK 21)
./gradlew :samples:native-cli:installDist            # JVM variant: build/install/kirc/bin/kirc

kirc resolve nginx:1.27 --platform linux/arm64
kirc pull alpine:3.21 ./alpine-layout --all-platforms
kirc push ./app.tar registry.example.com/team/app:1.0
kirc export nginx:1.27 alpine:3.21 -o bundle.tar.zst
kirc import ./bundle.tar.zst
kirc copy alpine:3.21 registry.example.com/mirror/alpine:3.21
kirc tags docker.io/library/alpine
kirc login registry.example.com team/app
```

Credentials come from the Docker config (`~/.docker/config.json`, `$DOCKER_CONFIG`, `DOCKER_AUTH_CONFIG`, credential
helpers); results go to stdout, progress to stderr. Exit codes: 0 success, 1 error, 2 usage. kirc's log warnings (an
ignored credential helper) go to stderr through `slf4j-simple`; `JAVA_OPTS=-Dorg.slf4j.simpleLogger.defaultLogLevel=debug`
shows every HTTP exchange of the JVM build.

`./gradlew :samples:native-cli:nativeSmokeTest` (or `smokeTest` for the JVM build) runs [`smoke-test.sh`](smoke-test.sh):
it starts the integration registries (`integration/registries.sh`, needs Docker), builds a tiny OCI layout with shell
tools and runs every command against them, including Basic and token logins from a generated Docker config.
