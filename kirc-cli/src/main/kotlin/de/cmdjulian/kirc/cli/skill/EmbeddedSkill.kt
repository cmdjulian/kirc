package de.cmdjulian.kirc.cli.skill

/**
 * The kirc agent skill built into the CLI: `.agents/skills/kirc/SKILL.md` of the repository, copied into the resources
 * by the build.
 */
internal object EmbeddedSkill {
    /** The skill's name, and the name of its directory in a skills directory. */
    const val NAME: String = "kirc"

    /** The skill's file in its directory. */
    const val FILE_NAME: String = "SKILL.md"

    private const val RESOURCE = "/de/cmdjulian/kirc/cli/skill/SKILL.md"

    /** The skill as the repository has it. */
    fun source(): String {
        val stream = EmbeddedSkill::class.java.getResourceAsStream(RESOURCE) ?: error("missing $RESOURCE resource on classpath")
        return stream.use { String(it.readAllBytes(), Charsets.UTF_8) }
    }

    /** The skill of the CLI [version]: the source with `metadata.version` in its front matter. */
    fun render(version: String): String = withVersion(source(), version)
}

/**
 * [skill] with `metadata: version: "<version>"` added at the end of its YAML front matter, so an installed copy names
 * the CLI it describes and a new CLI version updates it.
 *
 * @throws IllegalArgumentException if [skill] has no front matter or already has `metadata`
 */
internal fun withVersion(skill: String, version: String): String {
    val lines = skill.lines()
    require(lines.firstOrNull()?.trimEnd() == "---") { "the skill has no YAML front matter" }
    val end = lines.drop(1).indexOfFirst { it.trimEnd() == "---" } + 1
    require(end > 0) { "the skill's YAML front matter is not closed" }
    require(lines.subList(1, end).none { it.startsWith("metadata:") }) { "the skill's front matter already has metadata" }
    val quoted = version.replace("\\", "\\\\").replace("\"", "\\\"")
    return (lines.subList(0, end) + listOf("metadata:", "  version: \"$quoted\"") + lines.subList(end, lines.size)).joinToString("\n")
}

/** The `name` of the YAML front matter of [skill], or `null` if it has none. */
internal fun skillName(skill: String): String? {
    val lines = skill.lines()
    if (lines.firstOrNull()?.trimEnd() != "---") return null
    return lines.drop(1)
        .takeWhile { it.trimEnd() != "---" }
        .firstOrNull { it.startsWith("name:") }
        ?.substringAfter("name:")
        ?.trim()
        ?.removeSurrounding("\"")
        ?.removeSurrounding("'")
}
