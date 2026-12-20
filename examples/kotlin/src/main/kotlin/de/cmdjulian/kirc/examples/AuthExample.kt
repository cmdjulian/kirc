package de.cmdjulian.kirc.examples

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.Registry

/**
 * Mirrors `kirc login` / registry checks: shows Docker config authentication, explicit per-registry
 * credentials (Basic / token / anonymous), `ping`, and `verifyCredentials`.
 *
 * Run:
 * ```shell
 * ./gradlew run -Pexample=AuthExample --args="ghcr.io"
 * ```
 */
fun main(args: Array<String>) {
    val registry = Registry(args.getOrElse(0) { "docker.io" })
    val user = System.getenv("REGISTRY_USER")
    val token = System.getenv("REGISTRY_TOKEN")

    RegistryClient {
        credentials {
            if (user != null && token != null) {
                registry(registry) { basic(user, token) }
            }
            // Fall back to ~/.docker/config.json, $DOCKER_CONFIG, DOCKER_AUTH_CONFIG & credential helpers
            dockerConfig()
        }
        hosts {
            insecure("localhost:5000")
        }
    }.use { client ->
        val ping = client.ping(registry)
        println("Ping $registry -> HTTP ${ping.statusCode} (auth required: ${ping.requiresAuthentication}, schemes: ${ping.authSchemes})")

        // Authenticated GET /v2/ without a repository scope
        client.verifyCredentials(registry)
        println("Credentials verified for $registry")
    }
}
