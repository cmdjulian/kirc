@file:OptIn(ExperimentalSerializationApi::class)

package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.InvalidManifestException
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonObject

/**
 * The image config of the OCI image spec, which is also the Docker image config (`application/vnd.docker.container
 * .image.v1+json`). Docker specific fields that are not part of the OCI spec (`container_config`, `docker_version`,
 * …) are ignored; the original bytes are available through [ConfigResponse].
 *
 * Keys are matched case-insensitively when there is no exact match, like Go's `encoding/json` (some Windows images
 * write `"rootfS"`).
 *
 * @property architecture the CPU architecture, e.g. `amd64`
 * @property os the operating system, e.g. `linux`
 * @property osVersion the operating system version (Windows), `null` if none
 * @property osFeatures required operating system features, empty if none
 * @property variant the CPU variant, e.g. `v7`, `null` if none
 * @property created the creation time as RFC 3339 string, `null` if unknown
 * @property author the author, `null` if unknown
 * @property config the default execution parameters, `null` if none
 * @property rootfs the layer diff ids
 * @property history the build history, one entry per layer or empty layer
 */
@Serializable
public data class ImageConfig @JvmOverloads constructor(
    val architecture: String = "",
    val os: String = "",
    @SerialName("os.version") val osVersion: String? = null,
    @SerialName("os.features") val osFeatures: List<String> = emptyList(),
    val variant: String? = null,
    val created: String? = null,
    val author: String? = null,
    val config: ContainerConfig? = null,
    @EncodeDefault val rootfs: RootFs = RootFs(),
    val history: List<History> = emptyList(),
) {
    /** The platform of the image. */
    public val platform: Platform get() = Platform(os, architecture, variant, osVersion, osFeatures)

    /** Encodes this config as compact JSON. Only for configs kirc builds itself; pushes use the original bytes. */
    public fun encode(): ByteArray = ModelJson.encodeToString(serializer(), this).encodeToByteArray()

    public companion object {
        /**
         * Parses [bytes] as an image config, ignoring unknown fields.
         *
         * @throws InvalidManifestException if [bytes] is not a valid image config
         */
        @JvmStatic
        public fun parse(bytes: ByteArray): ImageConfig = decodeModel(serializer(), bytes, "image config")
    }
}

/**
 * The execution parameters of an image (`config` of the image config). Field names follow Docker's capitalized keys.
 *
 * @property user the user (and group) to run as
 * @property exposedPorts exposed ports, e.g. `80/tcp`
 * @property env environment variables as `KEY=value`
 * @property entrypoint the entrypoint, `null` if not set
 * @property cmd the default arguments, `null` if not set
 * @property volumes volume mount points
 * @property workingDir the working directory
 * @property labels labels
 * @property stopSignal the stop signal, e.g. `SIGTERM`
 * @property argsEscaped Windows only: whether `cmd`/`entrypoint` are already escaped
 * @property healthcheck the health check (Docker), `null` if not set
 * @property onBuild `ONBUILD` triggers (Docker)
 * @property shell the shell for shell-form commands (Docker), `null` if not set
 */
@Serializable
public data class ContainerConfig @JvmOverloads constructor(
    @SerialName("User") val user: String? = null,
    @Serializable(with = EmptyObjectKeySetSerializer::class)
    @SerialName("ExposedPorts") val exposedPorts: Set<String> = emptySet(),
    @SerialName("Env") val env: List<String> = emptyList(),
    @SerialName("Entrypoint") val entrypoint: List<String>? = null,
    @SerialName("Cmd") val cmd: List<String>? = null,
    @Serializable(with = EmptyObjectKeySetSerializer::class)
    @SerialName("Volumes") val volumes: Set<String> = emptySet(),
    @SerialName("WorkingDir") val workingDir: String? = null,
    @SerialName("Labels") val labels: Map<String, String> = emptyMap(),
    @SerialName("StopSignal") val stopSignal: String? = null,
    @SerialName("ArgsEscaped") val argsEscaped: Boolean? = null,
    @SerialName("Healthcheck") val healthcheck: Healthcheck? = null,
    @SerialName("OnBuild") val onBuild: List<String> = emptyList(),
    @SerialName("Shell") val shell: List<String>? = null,
)

/**
 * A Docker health check. Durations are in nanoseconds, `0` means inherit.
 *
 * @property test the test, e.g. `["CMD-SHELL", "curl -f http://localhost/"]`, or `["NONE"]` to disable
 * @property interval the time between checks
 * @property timeout the time after which a check is considered hung
 * @property startPeriod the start period during which failures do not count
 * @property startInterval the time between checks during the start period
 * @property retries the number of consecutive failures to consider the container unhealthy
 */
@Serializable
public data class Healthcheck @JvmOverloads constructor(
    @SerialName("Test") val test: List<String> = emptyList(),
    @SerialName("Interval") val interval: Long = 0,
    @SerialName("Timeout") val timeout: Long = 0,
    @SerialName("StartPeriod") val startPeriod: Long = 0,
    @SerialName("StartInterval") val startInterval: Long = 0,
    @SerialName("Retries") val retries: Int = 0,
)

/**
 * The root filesystem of an image.
 *
 * @property type always `layers`
 * @property diffIds the digests of the uncompressed layers, base layer first
 */
@Serializable
public data class RootFs @JvmOverloads constructor(
    @EncodeDefault val type: String = "layers",
    @EncodeDefault @SerialName("diff_ids") val diffIds: List<Digest> = emptyList(),
)

/**
 * One entry of the build history.
 *
 * @property created the creation time as RFC 3339 string
 * @property createdBy the command that created the layer
 * @property author the author
 * @property comment a comment
 * @property emptyLayer whether the step created no layer
 */
@Serializable
public data class History @JvmOverloads constructor(
    val created: String? = null,
    @SerialName("created_by") val createdBy: String? = null,
    val author: String? = null,
    val comment: String? = null,
    @SerialName("empty_layer") val emptyLayer: Boolean = false,
)

/**
 * An image config exactly as stored: its bytes and digest, with a lazily [parsed] view. Pushes use the bytes, so the
 * digest never changes.
 *
 * @property digest the digest of the bytes
 */
public class ConfigResponse private constructor(bytes: ByteArray, public val digest: Digest, verify: Boolean) {
    private val content: ByteArray = checkSize(bytes, "image config").copyOf()

    init {
        if (verify) verifyDigest(content, digest)
    }

    /**
     * Creates a config for [bytes] with a known [digest], e.g. from the manifest.
     *
     * @throws InvalidManifestException if [bytes] is larger than [ManifestResponse.MAX_SIZE]
     * @throws DigestMismatchException if [bytes] do not match [digest]
     */
    public constructor(bytes: ByteArray, digest: Digest) : this(bytes, digest, true)

    /**
     * Creates a config for [bytes], computing the sha256 digest.
     *
     * @throws InvalidManifestException if [bytes] is larger than [ManifestResponse.MAX_SIZE]
     */
    public constructor(bytes: ByteArray) : this(bytes, Digest.of(checkSize(bytes, "image config")), false)

    /** The size of the config in bytes. */
    public val size: Int get() = content.size

    /** Returns a copy of the config bytes. */
    public fun bytes(): ByteArray = content.copyOf()

    /** The config as UTF-8 text. */
    public fun text(): String = content.decodeToString()

    internal val rawBytes: ByteArray get() = content

    /**
     * The parsed config.
     *
     * @throws InvalidManifestException if the bytes are not a valid image config
     */
    public val parsed: ImageConfig by lazy(LazyThreadSafetyMode.PUBLICATION) { ImageConfig.parse(content) }

    override fun toString(): String = "ConfigResponse(digest=$digest, size=$size)"
}

/** Maps Go's `map[string]struct{}` (`{"80/tcp":{}}`) to a set of its keys. */
internal object EmptyObjectKeySetSerializer : KSerializer<Set<String>> {
    private val delegate = MapSerializer(String.serializer(), JsonObject.serializer())

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: Set<String>): Unit =
        encoder.encodeSerializableValue(delegate, value.associateWith { JsonObject(emptyMap()) })

    override fun deserialize(decoder: Decoder): Set<String> = decoder.decodeSerializableValue(delegate).keys
}
