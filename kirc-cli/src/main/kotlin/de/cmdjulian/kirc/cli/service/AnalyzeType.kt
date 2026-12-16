package de.cmdjulian.kirc.cli.service

/**
 * What `analyze` reads from an image's layers, one value naming the type and its argument: `packages[=NAME]`,
 * `files[=PATH]` or `file=PATH`. The argument belongs to its type, so no option can contradict it.
 */
internal sealed interface AnalyzeType {
    /** The installed packages, only those named like [name] when set. */
    data class Packages(val name: String? = null) : AnalyzeType

    /** The paths of the directory or glob [path] (default: the root directory). */
    data class Files(val path: String? = null) : AnalyzeType

    /** The content of the file [path]. */
    data class File(val path: String) : AnalyzeType

    companion object {
        /** The syntax [parse] accepts, for help texts and errors. */
        const val SYNTAX: String = "packages[=NAME], files[=PATH] or file=PATH"

        /** The type [raw] names, [Packages] for null. */
        fun parse(raw: String?): AnalyzeType {
            val value = raw?.trim() ?: return Packages()
            val name = value.substringBefore('=').trim().lowercase()
            val argument = if ('=' in value) value.substringAfter('=').trim() else null
            return when (name) {
                "packages" -> Packages(argument?.takeIf { it.isNotEmpty() })

                "files" -> Files(argument?.takeIf { it.isNotEmpty() })

                "file" -> File(
                    argument?.takeIf { it.isNotEmpty() }
                        ?: throw InvalidRequestException("file needs a path, e.g. file=/etc/os-release"),
                )

                else -> throw InvalidRequestException("unknown type '$value', expected $SYNTAX")
            }
        }
    }
}
