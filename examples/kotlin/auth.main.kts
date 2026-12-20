#!/usr/bin/env kotlinr
@file:DependsOn("de.cmdjulian.kirc:kirc-kotlin:2.3.0")

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.Registry

// Usage: kotlinr auth.main.kts [registry]
val registry = Registry(args.getOrElse(0) { "docker.io" })
val user = System.getenv("REGISTRY_USER")
val token = System.getenv("REGISTRY_TOKEN")

RegistryClient {
    credentials {
        if (user != null && token != null) registry(registry) { basic(user, token) }
        dockerConfig()
    }
    hosts { insecure("localhost:5000") }
}.use { client ->
    val ping = client.ping(registry)
    println("Ping $registry: HTTP ${ping.statusCode} (auth: ${ping.requiresAuthentication}, schemes: ${ping.authSchemes})")
    client.verifyCredentials(registry)
    println("Credentials verified.")
}
