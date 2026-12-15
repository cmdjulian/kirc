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
 * [skill] with `version: "<version>"` in the `metadata` of its YAML front matter (added at its end if there is none, an
 * existing `version` replaced), so an installed copy names the CLI it describes and a new CLI version updates it.
 *
 * @throws IllegalArgumentException if [skill] has no front matter
 */
internal fun withVersion(skill: String, version: String): String {
    val lines = skill.lines()
    require(lines.firstOrNull()?.trimEnd() == "---") { "the skill has no YAML front matter" }
    val end = lines.drop(1).indexOfFirst { it.trimEnd() == "---" } + 1
    require(end > 0) { "the skill's YAML front matter is not closed" }
    val quoted = version.replace("\\", "\\\\").replace("\"", "\\\"")
    val entry = "  version: \"$quoted\""
    val front = lines.subList(1, end).toMutableList()
    val metadata = front.indexOfFirst { it.trimEnd() == "metadata:" }
    if (metadata < 0) {
        front += listOf("metadata:", entry)
    } else {
        var i = metadata + 1
        while (i < front.size && front[i].startsWith(" ")) {
            if (front[i].trimStart().startsWith("version:")) front.removeAt(i) else i++
        }
        front.add(metadata + 1, entry)
    }
    return (listOf(lines[0]) + front + lines.subList(end, lines.size)).joinToString("\n")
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
