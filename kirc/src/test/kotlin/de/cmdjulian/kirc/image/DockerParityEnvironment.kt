package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.client.IntegrationRegistries
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.transport.RegistryHosts
import org.junit.jupiter.api.Assumptions
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.lifecycle.Startables
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/** The image store of a Docker daemon: what `docker save` writes and `docker load` accepts depends on it. */
enum class DockerImageStore(val containerdSnapshotter: Boolean) {
    /** The classic graphdriver store (overlay2), the default before Docker 29 and on upgraded hosts. */
    GRAPHDRIVER(false),

    /** The containerd image store (dockerd feature `containerd-snapshotter`), the default of new Docker 29 installs. */
    CONTAINERD(true),
}

/**
 * The environment of the Docker parity tests, the same on every machine and in CI: nothing comes from the host but a
 * Docker daemon that Testcontainers can use, and every image the tests start is pinned by digest (the tag in the comment
 * next to it). Testcontainers' own Ryuk reaper (`testcontainers/ryuk`) is the exception: Testcontainers pulls it by its
 * tag; it only removes containers after the run and has no effect on what the tests compare.
 *
 * In one Testcontainers network:
 * - a registry ([REGISTRY], `registry:2.8.3`), the alias `parity-registry` on port 5000. The Docker daemons and crane
 *   reach it by that name; kirc, on the host, through its published port ([RegistryHosts] maps the name to it). So an
 *   image reference means the same image for every tool, and its digests can be compared directly.
 * - one Docker daemon per [DockerImageStore] (`docker:29.10.1-dind`, privileged, unix socket only), started with
 *   `--insecure-registry` [REGISTRY] and the image store set explicitly. The tests run its own Docker CLI (and buildx)
 *   inside the container ([DockerDaemon.docker]); files go in and out by copying, so nothing depends on host paths.
 * - crane (`gcr.io/go-containerregistry/crane/debug:v0.22.1`, which has a busybox shell) and zstd (`fedora:43`,
 *   zstd 1.5.7), idle containers the tests run their CLIs in.
 *
 * A separate registry (rather than the integration registries of `integration/compose.yaml`, which listen on the host's
 * loopback interface only) keeps the daemons away from the host network: a daemon on the host network would change the
 * host's iptables. Like the other integration tests, the parity tests are skipped when the integration tests are
 * (`-Pkirc.integration=false`) or no Docker is available, unless `KIRC_IT_REQUIRED=true` (CI).
 *
 * The containers start once per JVM, when a parity test first needs them, and stop with it (Testcontainers' Ryuk).
 */
object DockerParityEnvironment {
    /** The registry every tool reaches by this name. */
    const val REGISTRY = "parity-registry:5000"

    /** `busybox:1.37.0`, the base of the images the tests build; pulled from Docker Hub by each daemon. */
    const val BUSYBOX = "busybox:1.37.0@sha256:a7dbc319b1438115a207e11930dc4bb3e643dcb3ec0bdd694bb36cd8fad289ec"

    /** The tag [BUSYBOX] has in each daemon (pulled by digest, then tagged). */
    const val BUSYBOX_TAG = "busybox:1.37.0"

    /** The BuildKit image of `docker buildx create --driver docker-container` (the default, `buildx-stable-1`, floats). */
    const val BUILDKIT = "moby/buildkit:v0.35.1@sha256:baf6138eb8c37644800c7c913fba051e840ebb9ba13eaf92d92ef9a1712d0b4c"

    // docker:29.10.1-dind
    private val DIND = DockerImageName.parse("docker@sha256:788c403e819858c41171119a6fa32ac79431d3ea5b50596a9712a5a7db5a1679")

    // registry:2.8.3
    private val REGISTRY_IMAGE = DockerImageName.parse("registry@sha256:a3d8aaa63ed8681a604f1dea0aa03f100d5895b6a58ace528858a7b332415373")

    // gcr.io/go-containerregistry/crane/debug:v0.22.1
    private val CRANE =
        DockerImageName.parse(
            "gcr.io/go-containerregistry/crane/debug@sha256:e78770b31258a3846f878036d9c1f63fbe4c871f9f56990bf77fd95c013e3c1b",
        )

    // fedora:43 (zstd 1.5.7)
    private val ZSTD = DockerImageName.parse("fedora@sha256:f01112b9a1f1d0504ad962d9adfa401425033f8ab067e0a821904ebdde5b8ca5")

    private const val SLEEP = "1000000000"

    /** The output of a command run in a container. */
    class Result(val exit: Int, val output: String, val error: String)

    /** A Docker daemon with the image store [store]; its CLI runs inside its container. */
    class DockerDaemon internal constructor(val store: DockerImageStore, private val container: GenericContainer<*>) {
        /** Runs `docker` with [arguments]. */
        fun exec(vararg arguments: String): Result = container.run("docker", *arguments)

        /** Runs `docker` with [arguments], fails unless it succeeds, and returns its output. */
        fun docker(vararg arguments: String): String = exec(*arguments).checked("docker", arguments)

        /** Builds [dockerfile] (an empty context) as [tag]. */
        fun build(tag: String, dockerfile: String): Result = exec("build", "--quiet", "-t", tag, context(dockerfile))

        /** A new build context in the container with only [dockerfile]; returns its path there. */
        fun context(dockerfile: String): String =
            path("context").also { container.copyFileToContainer(Transferable.of(dockerfile), "$it/Dockerfile") }

        /** Copies [file] into the container and returns its path there. */
        fun copyIn(file: Path): String =
            path(file.fileName.toString()).also { container.copyFileToContainer(MountableFile.forHostPath(file), it) }

        /** Copies the file at [path] in the container to [target] and returns [target]. */
        fun copyOut(path: String, target: Path): Path = target.also { container.copyFileFromContainer(path, it.toString()) }

        /** A new path in the container for a file named [name] (in a new directory). */
        fun path(name: String): String = container.newDirectory() + "/" + name

        override fun toString(): String = store.toString()
    }

    private class Environment(
        val registry: GenericContainer<*>,
        val crane: GenericContainer<*>,
        val zstd: GenericContainer<*>,
        val daemons: Map<DockerImageStore, DockerDaemon>,
    ) {
        val client: RegistryClient = RegistryClient.builder()
            .registryHosts(
                RegistryHosts.builder().endpoint(REGISTRY, URI("http://${registry.host}:${registry.getMappedPort(5000)}")).build(),
            )
            .maxAttempts(2)
            .build()
    }

    private val environment: kotlin.Result<Environment> by lazy { runCatching { start() } }

    /** Skips the calling test without the environment (fails if the integration tests are required, as in CI). */
    fun assumeAvailable() {
        Assumptions.assumeTrue(System.getProperty("org.graalvm.nativeimage.imagecode") == null) { "Docker parity runs on the JVM only" }
        IntegrationRegistries.assumeAvailable()
        require(
            "Docker",
            runCatching {
                DockerClientFactory.instance().isDockerAvailable
            }.getOrDefault(false),
        ) { "no Docker daemon for Testcontainers" }
        val failure = environment.exceptionOrNull()
        require("the Docker parity environment", failure == null) { "cannot start it: $failure" }
    }

    /** Skips without [available], fails if the integration tests are required (CI). */
    fun require(what: String, available: Boolean, reason: () -> String) {
        if (System.getenv("KIRC_IT_REQUIRED") == "true") check(available) { "$what required: ${reason()}" }
        Assumptions.assumeTrue(available) { "$what unavailable: ${reason()}" }
    }

    /** A kirc client that reaches [REGISTRY]. */
    val client: RegistryClient get() = env().client

    /** The Docker daemon with the image store [store], with [BUSYBOX_TAG] pulled. */
    fun daemon(store: DockerImageStore): DockerDaemon = env().daemons.getValue(store)

    /** Runs `crane --insecure` with [arguments] and returns its output. */
    fun crane(vararg arguments: String): String = env().crane.run("crane", "--insecure", *arguments).checked("crane", arguments)

    /** The bytes `crane <command> <reference>` prints (e.g. a blob), saved to a new file in [dir]. */
    fun craneBytes(dir: Path, command: String, reference: String): ByteArray {
        val crane = env().crane
        val out = "/crane-${unique()}.out"
        crane.run("sh", "-c", "crane --insecure \"$1\" \"$2\" > \"$3\"", "sh", command, reference, out).checked(
            "crane",
            arrayOf(command, reference),
        )
        val file = Files.createTempFile(dir, "crane", ".out")
        crane.copyFileFromContainer(out, file.toString())
        return Files.readAllBytes(file)
    }

    /** Compresses [file] with the zstd CLI (`zstd -q file -o file.zst`, like `docker save | zstd`); returns the `.zst`. */
    fun zstd(file: Path): Path {
        val zstd = env().zstd
        val name = zstd.newDirectory()
        zstd.copyFileToContainer(MountableFile.forHostPath(file), "$name/in")
        zstd.run("zstd", "-q", "$name/in", "-o", "$name/out.zst").checked("zstd", arrayOf(file.toString()))
        val target = file.resolveSibling("${file.fileName}.zst")
        zstd.copyFileFromContainer("$name/out.zst", target.toString())
        return target
    }

    fun unique(): String = UUID.randomUUID().toString().take(8)

    private fun env(): Environment {
        assumeAvailable()
        return environment.getOrThrow()
    }

    private fun start(): Environment {
        val network = Network.newNetwork()
        val registry = GenericContainer(REGISTRY_IMAGE)
            .withNetwork(network)
            .withNetworkAliases(REGISTRY.substringBefore(':'))
            .withEnv("REGISTRY_STORAGE_DELETE_ENABLED", "true")
            .withExposedPorts(5000)
            .waitingFor(Wait.forHttp("/v2/").forStatusCode(200))
        val crane = idle(CRANE, network).withCreateContainerCmdModifier { it.withEntrypoint("sh", "-c", "sleep $SLEEP") }
        val zstd = idle(ZSTD, network).withCommand("sleep", SLEEP)
        val daemons = DockerImageStore.entries.associateWith { store ->
            GenericContainer(DIND)
                .withNetwork(network)
                .withPrivilegedMode(true)
                // no TCP socket and no TLS certificates: the CLI runs in the container on the unix socket
                .withEnv("DOCKER_TLS_CERTDIR", "")
                .withCommand(
                    *listOfNotNull(
                        "dockerd",
                        "--host=unix:///var/run/docker.sock",
                        "--feature=containerd-snapshotter=${store.containerdSnapshotter}",
                        if (store == DockerImageStore.GRAPHDRIVER) "--storage-driver=overlay2" else null,
                        "--insecure-registry=$REGISTRY",
                    ).toTypedArray(),
                )
                .waitingFor(Wait.forLogMessage(".*API listen on /var/run/docker\\.sock.*", 1).withStartupTimeout(Duration.ofMinutes(2)))
        }
        Startables.deepStart(listOf(registry, crane, zstd) + daemons.values).join()
        return Environment(
            registry,
            crane,
            zstd,
            daemons.mapValues { [store, container] -> DockerDaemon(store, container).also { it.prepare() } },
        )
    }

    private fun idle(image: DockerImageName, network: Network): GenericContainer<*> = GenericContainer(image).withNetwork(network)

    // checks the image store and pulls busybox: the tests build on it and the archive tests save it
    private fun DockerDaemon.prepare() {
        val driverStatus = docker("info", "--format", "{{json .DriverStatus}}")
        check(("io.containerd.snapshotter" in driverStatus) == store.containerdSnapshotter) {
            "$store: unexpected image store $driverStatus"
        }
        docker("pull", "--quiet", BUSYBOX)
        docker("tag", BUSYBOX, BUSYBOX_TAG)
    }

    // Copying into a container needs the directory to exist. Not in /tmp: the dind script mounts a tmpfs there, which
    // the commands run in the container see, but not the copy API of the Docker daemon running the container.
    private fun GenericContainer<*>.newDirectory(): String =
        "/parity/${unique()}".also { run("mkdir", "-p", it).checked("mkdir", arrayOf(it)) }

    private fun GenericContainer<*>.run(vararg command: String): Result {
        val result = execInContainer(*command)
        return Result(result.exitCode, result.stdout, result.stderr)
    }

    private fun Result.checked(tool: String, arguments: Array<out String>): String {
        check(exit == 0) { "$tool ${arguments.joinToString(" ")} failed ($exit): $error$output" }
        return output
    }
}
