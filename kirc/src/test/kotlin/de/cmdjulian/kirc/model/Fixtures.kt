package de.cmdjulian.kirc.model

/** Loads the byte-exact fixtures of `src/test/resources/fixtures`. */
object Fixtures {
    fun bytes(name: String): ByteArray = requireNotNull(Fixtures::class.java.getResourceAsStream("/fixtures/$name")) {
        "fixture $name not found"
    }.use { it.readAllBytes() }
}
