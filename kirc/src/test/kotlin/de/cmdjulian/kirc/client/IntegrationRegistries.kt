package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import org.junit.jupiter.api.Assumptions
import java.io.File
import java.util.Properties
import java.util.UUID

/**
 * The registries started by `integration/registries.sh` (Gradle `startRegistries`), read from the properties file
 * named by the system property `kirc.it.endpoints`. Integration tests call [assumeAvailable] first, so they are skipped
 * with the reason when the registries are not running.
 */
object IntegrationRegistries {
    const val USER = "kirc"
    const val PASSWORD = "kirc-secret"
    const val READER = "reader"
    const val READER_PASSWORD = "reader-secret"

    /** The [endpoints] of the running registries, or the [reason] they are unavailable. */
    private class Loaded(val endpoints: Properties?, val reason: String?)

    private val loaded: Loaded by lazy {
        val path = System.getProperty("kirc.it.endpoints")
            ?: return@lazy Loaded(null, "system property kirc.it.endpoints not set (run the tests with Gradle)")
        val file = File(path)
        if (!file.isFile) return@lazy Loaded(null, "$path does not exist (Gradle task startRegistries did not run)")
        val properties = Properties().apply { file.inputStream().use { load(it) } }
        properties.getProperty("unavailable")?.let { return@lazy Loaded(null, it) }
        Loaded(properties, null)
    }

    /** Skips the calling test if the registries are not running. */
    fun assumeAvailable() {
        val reason = loaded.reason
        Assumptions.assumeTrue(reason == null) { "integration registries unavailable: $reason" }
    }

    /** `127.0.0.1:<port>` of the registry [key], e.g. `zot.basic`. */
    fun endpoint(key: String): String {
        assumeAvailable()
        return requireNotNull(loaded.endpoints!!.getProperty(key)) { "no registry $key in ${System.getProperty("kirc.it.endpoints")}" }
    }

    /** A repository name no other test uses. */
    fun uniqueName(prefix: String): String = "it/$prefix-" + UUID.randomUUID().toString().replace("-", "").take(12)

    enum class Kind { REGISTRY2, REGISTRY3, ZOT }

    enum class Auth { ANONYMOUS, BASIC, TOKEN }

    /** One registry of the matrix. */
    enum class Target(val key: String, val kind: Kind, val auth: Auth) {
        REGISTRY2_ANONYMOUS("registry2.anonymous", Kind.REGISTRY2, Auth.ANONYMOUS),
        REGISTRY2_BASIC("registry2.basic", Kind.REGISTRY2, Auth.BASIC),
        REGISTRY2_TOKEN("registry2.token", Kind.REGISTRY2, Auth.TOKEN),
        REGISTRY3_ANONYMOUS("registry3.anonymous", Kind.REGISTRY3, Auth.ANONYMOUS),
        REGISTRY3_BASIC("registry3.basic", Kind.REGISTRY3, Auth.BASIC),
        REGISTRY3_TOKEN("registry3.token", Kind.REGISTRY3, Auth.TOKEN),
        ZOT_ANONYMOUS("zot.anonymous", Kind.ZOT, Auth.ANONYMOUS),
        ZOT_BASIC("zot.basic", Kind.ZOT, Auth.BASIC),
        ZOT_TOKEN("zot.token", Kind.ZOT, Auth.TOKEN),
        ;

        val registry: Registry get() = Registry(endpoint(key))

        /** A new repository in this registry. */
        fun repository(prefix: String): RepositoryRef = RepositoryRef(registry, Repository(uniqueName(prefix)))

        /** Credentials with full access (anonymous for anonymous registries). */
        fun admin(): CredentialProvider = credentials(USER, PASSWORD)

        /** Credentials with pull access only. */
        fun reader(): CredentialProvider = credentials(READER, READER_PASSWORD)

        fun credentials(user: String, password: String): CredentialProvider = if (auth ==
            Auth.ANONYMOUS
        ) {
            CredentialProvider.anonymous()
        } else {
            CredentialProvider.of(registry.value, Credentials.Basic(user, password))
        }

        fun client(credentials: CredentialProvider = admin(), configure: RegistryClient.Builder.() -> Unit = {}): RegistryClient =
            RegistryClient.builder().credentials(credentials).maxAttempts(2).apply(configure).build()

        override fun toString(): String = key
    }
}
