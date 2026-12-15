package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import de.cmdjulian.kirc.KircVersion
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.URI
import java.net.URL
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Locale

private const val DEFAULT_GITHUB_API_BASE = "https://api.github.com"
private const val GITHUB_REPO = "cmdjulian/kirc"

private val UpdateJson: Json = Json {
    ignoreUnknownKeys = true
}

@Serializable
internal data class GitHubRelease(
    @SerialName("tag_name") val tagName: String,
    val prerelease: Boolean = false,
    val draft: Boolean = false,
    @SerialName("html_url") val htmlUrl: String = "",
    val assets: List<GitHubAsset> = emptyList(),
)

@Serializable
internal data class GitHubAsset(val name: String, val size: Long = 0L, @SerialName("browser_download_url") val browserDownloadUrl: String)

@Serializable
internal data class UpdateOutput(
    val currentVersion: String,
    val latestVersion: String,
    val updateAvailable: Boolean,
    val updated: Boolean,
    val asset: String,
    val target: String,
)

/**
 * What `kirc update` replaces: [assetName] is the GitHub release asset downloaded into [targetPath]. [executable] marks
 * a file run directly (native binary or the `kirc-jvm` shell stub with the fat JAR appended), which keeps its execute
 * permission and is re-run as `sudo <path> update` rather than `sudo java -jar <path> update`.
 */
internal data class SelfUpdateTarget(
    val isNative: Boolean,
    val assetName: String,
    val targetPath: Path,
    val executable: Boolean = isNative,
)

/**
 * Self-updates the `kirc` CLI binary (native executable for the current OS/architecture, standalone fat JAR or the
 * `kirc-jvm` executable JVM binary) in place from GitHub Releases. With [interactiveConsole] the download draws a live
 * progress bar; by default when stderr, where progress goes, is a terminal (see [isStderrTerminal]).
 */
internal class UpdateCommand(
    private val githubApiBase: String = DEFAULT_GITHUB_API_BASE,
    private val currentVersionProvider: () -> String = { CliVersion.VERSION },
    private val targetResolver: () -> SelfUpdateTarget = ::resolveSelfUpdateTarget,
    private val writableChecker: (SelfUpdateTarget) -> Boolean = ::isTargetWritable,
    private val interactiveConsole: Boolean = isStderrTerminal(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : CoreSuspendingCliktCommand(name = "update") {
    private val checkOnly: Boolean by option("--check", help = "Check if a newer version is available without updating").flag()
    private val includePrereleases: Boolean by option(
        "--pre",
        "--prerelease",
        help = "Include pre-release versions (enabled automatically when running a pre-release)",
    ).flag()
    private val force: Boolean by option("--force", help = "Re-install even if already on the latest version").flag()
    private val insecureSkipVerify: Boolean by option(
        "--insecure-skip-verify",
        help = "Install even when the release has no <asset>.sha256 to verify the download against (not recommended)",
    ).flag()
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress progress output").flag()
    private val json: Boolean by option("--json", help = "Output JSON").flag()
    private val outputFormat: String by option("--output-format", help = "Output format (text, json)")
        .choice("text", "json")
        .default("text")

    private fun isJsonOutput(): Boolean = json || outputFormat == "json" || globalConfig().json

    override fun help(context: Context): String =
        "Update the kirc CLI (native binary, fat JAR or kirc-jvm executable) in place from GitHub Releases."

    override suspend fun run() {
        val currentVersion = currentVersionProvider()
        val currentSemver = Semver.parse(currentVersion)
        val allowPre = includePrereleases || (currentSemver?.prerelease?.isNotEmpty() == true)
        val target = targetResolver()

        val http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build()

        val release = runInterruptibly(ioDispatcher) {
            fetchTargetRelease(http, githubApiBase, currentVersion, allowPre)
        }
        val latestVersion = release.tagName.removePrefix("v").removePrefix("V")
        val updateAvailable = isNewerVersion(currentVersion, latestVersion)

        if (!updateAvailable && !force) {
            printResult(
                UpdateOutput(
                    currentVersion = currentVersion,
                    latestVersion = latestVersion,
                    updateAvailable = false,
                    updated = false,
                    asset = target.assetName,
                    target = target.targetPath.toString(),
                ),
                message = "kirc is already up to date ($currentVersion).",
            )
            return
        }

        if (checkOnly) {
            printResult(
                UpdateOutput(
                    currentVersion = currentVersion,
                    latestVersion = latestVersion,
                    updateAvailable = updateAvailable,
                    updated = false,
                    asset = target.assetName,
                    target = target.targetPath.toString(),
                ),
                // --force only matters for the install, a check still reports the truth
                message = if (updateAvailable) {
                    "Update available: $currentVersion -> $latestVersion (${target.assetName})"
                } else {
                    "kirc is already up to date ($currentVersion)."
                },
            )
            return
        }

        val asset = release.assets.firstOrNull { it.name == target.assetName }
            ?: throw CliExecutionError(
                "release ${release.tagName} does not contain asset '${target.assetName}' " +
                    "(available: ${release.assets.joinToString { it.name }.ifEmpty { "none" }})",
            )
        if (!writableChecker(target)) {
            throw CliExecutionError(sudoPromptMessage(target))
        }
        // every release asset has a .sha256 (jreleaser.yml); a missing one means a partial or tampered release
        val checksumAsset = release.assets.firstOrNull { it.name == "${target.assetName}.sha256" }
        if (checksumAsset == null && !insecureSkipVerify) {
            throw CliExecutionError(
                "release ${release.tagName} does not contain '${target.assetName}.sha256', the download cannot be verified " +
                    "(re-run with --insecure-skip-verify to install it anyway)",
            )
        }
        val effectiveQuiet = quiet || globalConfig().quiet
        val showProgress = !effectiveQuiet && !isJsonOutput()

        runInterruptibly(ioDispatcher) {
            downloadAndReplace(http, asset, checksumAsset, target, currentVersion, showProgress, interactiveConsole)
        }

        printResult(
            UpdateOutput(
                currentVersion = currentVersion,
                latestVersion = latestVersion,
                updateAvailable = updateAvailable,
                updated = true,
                asset = target.assetName,
                target = target.targetPath.toString(),
            ),
            message = "Updated kirc: $currentVersion -> $latestVersion (${target.targetPath})",
        )
    }

    private fun printResult(output: UpdateOutput, message: String) {
        if (isJsonOutput()) {
            println(CliJson.encodeToString(UpdateOutput.serializer(), output))
        } else {
            println(message)
        }
    }
}

internal fun isNativeImageRuntime(): Boolean = System.getProperty("org.graalvm.nativeimage.imagecode") != null

internal fun resolveReleaseAssetName(
    isNative: Boolean,
    osName: String = System.getProperty("os.name").orEmpty(),
    osArch: String = System.getProperty("os.arch").orEmpty(),
): String {
    if (!isNative) return "kirc.jar"

    val os = osName.lowercase()
    val normalizedOs = when {
        "linux" in os -> "linux"
        "mac" in os || "darwin" in os -> "darwin"
        "win" in os -> "windows"
        else -> throw CliExecutionError("unsupported OS for native self-update: $osName")
    }

    val arch = osArch.lowercase()
    val normalizedArch = when (arch) {
        "amd64", "x86_64", "x64" -> "amd64"
        "aarch64", "arm64" -> "arm64"
        else -> throw CliExecutionError("unsupported CPU architecture for native self-update: $osArch")
    }

    val asset = "kirc-$normalizedOs-$normalizedArch"
    return if (normalizedOs == "windows") "$asset.exe" else asset
}

internal fun resolveSelfUpdateTarget(): SelfUpdateTarget = if (isNativeImageRuntime()) {
    SelfUpdateTarget(isNative = true, assetName = resolveReleaseAssetName(isNative = true), targetPath = resolveNativeExecutablePath())
} else {
    resolveJvmSelfUpdateTarget(resolveRunningJarPath())
}

/** Release asset of the single-file executable JVM binary (`#!/bin/sh` stub with the fat JAR appended). */
internal const val JVM_EXECUTABLE_ASSET = "kirc-jvm"

/**
 * Maps the running JVM distribution file to the release asset replacing it: the `kirc-jvm` / `kirc-<version>-jvm`
 * executable stub is updated from `kirc-jvm` (keeping it executable), a `kirc.jar` / `kirc-<version>.jar` from `kirc.jar`.
 */
internal fun resolveJvmSelfUpdateTarget(path: Path): SelfUpdateTarget = if (isJvmExecutableStub(path)) {
    SelfUpdateTarget(isNative = false, assetName = JVM_EXECUTABLE_ASSET, targetPath = path, executable = true)
} else {
    SelfUpdateTarget(isNative = false, assetName = resolveReleaseAssetName(isNative = false), targetPath = path)
}

/** Whether [path] is the executable JVM binary: not named `*.jar` and starting with a `#!` shell stub. */
internal fun isJvmExecutableStub(path: Path): Boolean {
    if (path.fileName.toString().endsWith(".jar", ignoreCase = true) || !Files.isRegularFile(path)) return false
    return try {
        Files.newInputStream(path).use { input ->
            val header = input.readNBytes(2)
            header.size == 2 && header[0] == '#'.code.toByte() && header[1] == '!'.code.toByte()
        }
    } catch (_: IOException) {
        false
    }
}

private fun resolveNativeExecutablePath(): Path {
    val cmd = ProcessHandle.current().info().command().orElse(null)
    if (!cmd.isNullOrBlank()) {
        val candidate = Path.of(cmd)
        if (Files.isRegularFile(candidate)) {
            return candidate.toRealPath()
        }
    }
    val procSelfExe = Path.of("/proc/self/exe")
    if (Files.exists(procSelfExe)) {
        return procSelfExe.toRealPath()
    }
    throw CliExecutionError("cannot determine path of running native binary")
}

internal fun resolveRunningJarPath(
    cliLocation: URL? = UpdateCommand::class.java.protectionDomain?.codeSource?.location,
    coreLocation: URL? = KircVersion::class.java.protectionDomain?.codeSource?.location,
): Path {
    val location = cliLocation ?: throw CliExecutionError("cannot determine running JAR location")
    val path = runCatching { Path.of(location.toURI()) }.getOrNull()
        ?: throw CliExecutionError("cannot resolve running JAR path from $location")
    val isJar = Files.isRegularFile(path) && path.fileName.toString().endsWith(".jar", ignoreCase = true)
    if (!isJar && !isJvmExecutableStub(path)) {
        throw CliExecutionError("self-update requires running from a standalone fat JAR or native binary (found: $path)")
    }
    if (coreLocation != null && location != coreLocation) {
        throw CliExecutionError(
            "self-update is only supported for the standalone fat JAR or native binary, not a multi-JAR distribution (found: $path)",
        )
    }
    return path.toRealPath()
}

internal fun fetchTargetRelease(http: HttpClient, apiBase: String, currentVersion: String, includePrereleases: Boolean): GitHubRelease {
    val base = apiBase.trimEnd('/')
    if (!includePrereleases) {
        val latestUrl = "$base/repos/$GITHUB_REPO/releases/latest"
        val res = sendGet(http, latestUrl, currentVersion)
        if (res.statusCode() == 200) {
            return decodeRelease(latestUrl) { UpdateJson.decodeFromString(GitHubRelease.serializer(), res.body()) }
        }
        if (res.statusCode() != 404) {
            throw releaseApiError(res.statusCode(), latestUrl)
        }
    }

    val listUrl = "$base/repos/$GITHUB_REPO/releases?per_page=20"
    val res = sendGet(http, listUrl, currentVersion)
    if (res.statusCode() != 200) {
        throw releaseApiError(res.statusCode(), listUrl)
    }
    val releases = decodeRelease(listUrl) { UpdateJson.decodeFromString(ListSerializer(GitHubRelease.serializer()), res.body()) }
        .filter { !it.draft && (includePrereleases || !it.prerelease) }

    return releases.maxWithOrNull { a, b ->
        compareVersions(a.tagName, b.tagName)
    } ?: throw CliExecutionError("no matching GitHub releases found for $GITHUB_REPO")
}

/**
 * [decode] of a GitHub response from [url]; a body that is no release JSON (a proxy or captive portal answering
 * with HTML, for example) is a failed request, not a usage error.
 */
@Suppress("SwallowedException") // CliExecutionError carries no cause, the message keeps the parser's
private inline fun <T> decodeRelease(url: String, decode: () -> T): T = try {
    decode()
} catch (e: SerializationException) {
    throw CliExecutionError("unexpected response from $url (no GitHub release JSON): ${e.message}")
}

private fun sendGet(http: HttpClient, url: String, currentVersion: String): HttpResponse<String> {
    val req = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(30))
        .header("Accept", "application/vnd.github+json")
        .header("User-Agent", "kirc/$currentVersion")
        .GET()
        .build()
    return http.send(req, HttpResponse.BodyHandlers.ofString())
}

private fun releaseApiError(status: Int, url: String): CliExecutionError = when (status) {
    403, 429 -> CliExecutionError("GitHub API rate limit exceeded when checking $url (try again later)")
    else -> CliExecutionError("GitHub API request failed with HTTP $status ($url)")
}

@Suppress("LongParameterList") // the release assets, the target and how to show progress
private fun downloadAndReplace(
    http: HttpClient,
    asset: GitHubAsset,
    checksumAsset: GitHubAsset?,
    target: SelfUpdateTarget,
    currentVersion: String,
    showProgress: Boolean,
    interactiveConsole: Boolean,
) {
    val parent = target.targetPath.parent
        ?: throw CliExecutionError("target path has no parent directory: ${target.targetPath}")
    deleteStaleUpdateTempFiles(parent)
    val tempFile = try {
        Files.createTempFile(parent, UPDATE_TEMP_PREFIX, UPDATE_TEMP_SUFFIX)
    } catch (_: AccessDeniedException) {
        throw CliExecutionError(sudoPromptMessage(target))
    }
    // finally does not run when the process is terminated (Ctrl+C, SIGTERM), but shutdown hooks do (the JVM and native
    // executables both run them on these signals), so the partial download is removed in both cases
    val cleanup = Thread { deleteQuietly(tempFile) }
    Runtime.getRuntime().addShutdownHook(cleanup)
    try {
        downloadToTempFile(http, asset, tempFile, currentVersion, showProgress, interactiveConsole)

        if (checksumAsset != null) {
            val expectedSha = fetchExpectedSha256(http, checksumAsset, currentVersion)
            val actualSha = computeSha256(tempFile)
            if (!expectedSha.equals(actualSha, ignoreCase = true)) {
                throw CliExecutionError(
                    "checksum mismatch for ${asset.name}: expected $expectedSha, got $actualSha",
                )
            }
        }

        applyPermissions(tempFile, target)
        moveIntoPlace(tempFile, target)
    } finally {
        deleteQuietly(tempFile)
        try {
            Runtime.getRuntime().removeShutdownHook(cleanup)
        } catch (_: IllegalStateException) {
            // the JVM is already shutting down, the hook runs anyway
        }
    }
}

private const val UPDATE_TEMP_PREFIX = ".kirc-update-"
private const val UPDATE_TEMP_SUFFIX = ".tmp"

/** How old a leftover download must be before it is deleted; a running download keeps its file's mtime fresh. */
internal val STALE_UPDATE_TEMP_AGE: Duration = Duration.ofMinutes(10)

/**
 * Deletes downloads in [directory] left behind by updates that were killed (SIGKILL, power loss), which no cleanup
 * hook could remove. Files modified within [STALE_UPDATE_TEMP_AGE] are kept, as they may belong to a running update.
 */
internal fun deleteStaleUpdateTempFiles(directory: Path, now: Instant = Instant.now()) {
    val cutoff = FileTime.from(now.minus(STALE_UPDATE_TEMP_AGE))
    try {
        Files.newDirectoryStream(directory, "$UPDATE_TEMP_PREFIX*$UPDATE_TEMP_SUFFIX").use { files ->
            files.filter { Files.isRegularFile(it) && Files.getLastModifiedTime(it) < cutoff }.forEach(::deleteQuietly)
        }
    } catch (_: IOException) {
        // best effort: an unreadable directory fails the update itself with a clearer error
    }
}

private fun deleteQuietly(file: Path) {
    try {
        Files.deleteIfExists(file)
    } catch (_: IOException) {
        // best effort
    }
}

internal fun isTargetWritable(target: SelfUpdateTarget): Boolean {
    val path = target.targetPath
    val parent = path.parent ?: return false
    if (!Files.isWritable(parent)) return false
    return !Files.exists(path) || Files.isWritable(path)
}

internal fun sudoPromptMessage(target: SelfUpdateTarget): String {
    val sudoCmd = if (target.executable) {
        "sudo ${target.targetPath} update"
    } else {
        "sudo java -jar ${target.targetPath} update"
    }
    return "cannot update ${target.targetPath}: location is not writable\nhint: re-run with sudo: $sudoCmd"
}

private class UpdateDownloadProgress(
    private val label: String,
    private val total: Long,
    private val enabled: Boolean,
    private val interactive: Boolean,
) {
    private var lastDrawNanos = 0L

    init {
        if (enabled && !interactive) {
            val sizeText = if (total > 0L) " (${ProgressRenderer.formatBytes(total)})" else ""
            System.err.println("  Downloading $label$sizeText...")
        }
    }

    fun update(transferred: Long) {
        if (!enabled || !interactive) return
        val now = System.nanoTime()
        if (lastDrawNanos != 0L && now - lastDrawNanos < REDRAW_INTERVAL_NANOS) return
        lastDrawNanos = now
        System.err.print("\r\u001B[K${formatProgressBar(label, transferred, total)}")
        System.err.flush()
    }

    fun complete(transferred: Long) {
        if (!enabled) return
        val sizeText = if (transferred > 0L) " (${ProgressRenderer.formatBytes(transferred)})" else ""
        if (interactive) {
            System.err.println("\r\u001B[K  $label: done$sizeText")
        } else {
            System.err.println("  $label: done$sizeText")
        }
        System.err.flush()
    }

    companion object {
        private const val REDRAW_INTERVAL_NANOS = 100_000_000L
        private const val BAR_WIDTH = 20

        internal fun formatProgressBar(label: String, transferred: Long, total: Long): String {
            if (total <= 0L) {
                return "  $label: ${ProgressRenderer.formatBytes(transferred)}"
            }
            val ratio = (transferred.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
            val filled = (ratio * BAR_WIDTH).toInt()
            val bar = "=".repeat(filled) + if (filled < BAR_WIDTH) ">" + " ".repeat(BAR_WIDTH - filled - 1) else ""
            val pct = (ratio * 100).toInt()
            return "  $label [$bar] %3d%% %s / %s".format(
                Locale.ROOT,
                pct,
                ProgressRenderer.formatBytes(transferred),
                ProgressRenderer.formatBytes(total),
            )
        }
    }
}

private fun fetchExpectedSha256(http: HttpClient, checksumAsset: GitHubAsset, currentVersion: String): String {
    val req = HttpRequest.newBuilder(URI.create(checksumAsset.browserDownloadUrl))
        .timeout(Duration.ofSeconds(30))
        .header("User-Agent", "kirc/$currentVersion")
        .GET()
        .build()
    val res = http.send(req, HttpResponse.BodyHandlers.ofString())
    if (res.statusCode() !in 200..299) {
        throw CliExecutionError("failed to download ${checksumAsset.name}: HTTP ${res.statusCode()}")
    }
    val token = res.body().trim().split(Regex("\\s+")).firstOrNull()?.lowercase().orEmpty()
    if (token.length != 64 || !token.all { it in '0'..'9' || it in 'a'..'f' }) {
        throw CliExecutionError("invalid SHA-256 checksum file ${checksumAsset.name}: '${res.body().trim()}'")
    }
    return token
}

private fun computeSha256(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(file).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun applyPermissions(tempFile: Path, target: SelfUpdateTarget) {
    runCatching {
        val existing = Files.getPosixFilePermissions(target.targetPath).toMutableSet()
        if (target.executable) {
            existing.add(PosixFilePermission.OWNER_EXECUTE)
        }
        Files.setPosixFilePermissions(tempFile, existing)
    }.onFailure {
        if (target.executable) {
            try {
                Files.setPosixFilePermissions(
                    tempFile,
                    setOf(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE,
                        PosixFilePermission.GROUP_READ,
                        PosixFilePermission.GROUP_EXECUTE,
                        PosixFilePermission.OTHERS_READ,
                        PosixFilePermission.OTHERS_EXECUTE,
                    ),
                )
            } catch (_: Throwable) {
            }
        }
    }
}

private fun moveIntoPlace(tempFile: Path, target: SelfUpdateTarget) {
    val targetPath = target.targetPath
    try {
        Files.move(tempFile, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
        try {
            Files.move(tempFile, targetPath, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AccessDeniedException) {
            moveLockedTarget(tempFile, target, e)
        } catch (e: FileSystemException) {
            moveLockedTarget(tempFile, target, e)
        }
    } catch (e: AccessDeniedException) {
        moveLockedTarget(tempFile, target, e)
    } catch (e: FileSystemException) {
        moveLockedTarget(tempFile, target, e)
    }
}

private fun moveLockedTarget(tempFile: Path, target: SelfUpdateTarget, cause: IOException) {
    val targetPath = target.targetPath
    val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    if (!isWindows) {
        if (cause is AccessDeniedException) {
            throw CliExecutionError(sudoPromptMessage(target))
        }
        throw CliExecutionError("cannot replace $targetPath: ${cause.message}")
    }
    // On Windows a running .exe cannot be overwritten directly, but can usually be renamed aside.
    val backup = targetPath.resolveSibling("${targetPath.fileName}.old")
    @Suppress("SwallowedException")
    try {
        Files.deleteIfExists(backup)
        Files.move(targetPath, backup, StandardCopyOption.REPLACE_EXISTING)
        Files.move(tempFile, targetPath, StandardCopyOption.REPLACE_EXISTING)
    } catch (e: IOException) {
        throw CliExecutionError("cannot replace $targetPath while in use: ${e.message}")
    }
}

@Suppress("LongParameterList") // the asset, the target file and how to show progress
private fun downloadToTempFile(
    http: HttpClient,
    asset: GitHubAsset,
    tempFile: Path,
    currentVersion: String,
    showProgress: Boolean,
    interactiveConsole: Boolean,
) {
    val downloadReq = HttpRequest.newBuilder(URI.create(asset.browserDownloadUrl))
        .timeout(Duration.ofMinutes(5))
        .header("User-Agent", "kirc/$currentVersion")
        .GET()
        .build()
    val downloadRes = http.send(downloadReq, HttpResponse.BodyHandlers.ofInputStream())
    if (downloadRes.statusCode() !in 200..299) {
        downloadRes.body().close()
        throw CliExecutionError("failed to download ${asset.name}: HTTP ${downloadRes.statusCode()}")
    }

    val totalBytes = downloadRes.headers().firstValueAsLong("content-length").orElse(asset.size)
    val progress = UpdateDownloadProgress(asset.name, totalBytes, showProgress, interactiveConsole)
    downloadRes.body().use { input ->
        Files.newOutputStream(tempFile).use { output ->
            val buffer = ByteArray(64 * 1024)
            var transferred = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                transferred += read
                progress.update(transferred)
            }
            progress.complete(transferred)
        }
    }
}

internal data class Semver(val major: Long, val minor: Long, val patch: Long, val prerelease: List<String>) : Comparable<Semver> {
    override fun compareTo(other: Semver): Int {
        major.compareTo(other.major).let { if (it != 0) return it }
        minor.compareTo(other.minor).let { if (it != 0) return it }
        patch.compareTo(other.patch).let { if (it != 0) return it }
        if (prerelease.isEmpty() && other.prerelease.isEmpty()) return 0
        if (prerelease.isEmpty()) return 1
        if (other.prerelease.isEmpty()) return -1
        val max = maxOf(prerelease.size, other.prerelease.size)
        for (i in 0 until max) {
            val a = prerelease.getOrNull(i) ?: return -1
            val b = other.prerelease.getOrNull(i) ?: return 1
            val cmp = comparePrereleasePart(a, b)
            if (cmp != 0) return cmp
        }
        return 0
    }

    companion object {
        private val PATTERN = Regex("""^[vV]?(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:-([0-9A-Za-z.-]+))?(?:\+.*)?$""")

        fun parse(raw: String): Semver? {
            val match = PATTERN.matchEntire(raw.trim()) ?: return null
            val major = match.groupValues[1].toLongOrNull() ?: return null
            val minor = match.groupValues[2].toLongOrNull() ?: 0L
            val patch = match.groupValues[3].toLongOrNull() ?: 0L
            val pre = match.groupValues[4].takeIf { it.isNotEmpty() }?.split('.').orEmpty()
            return Semver(major, minor, patch, pre)
        }

        private fun comparePrereleasePart(a: String, b: String): Int {
            val na = a.toLongOrNull()
            val nb = b.toLongOrNull()
            if (na != null && nb != null) return na.compareTo(nb)
            if (na != null) return -1
            if (nb != null) return 1
            return compareNatural(a, b)
        }

        private fun compareNatural(a: String, b: String): Int {
            val partsA = NATURAL_SPLIT.findAll(a).map { it.value }.toList()
            val partsB = NATURAL_SPLIT.findAll(b).map { it.value }.toList()
            val max = maxOf(partsA.size, partsB.size)
            for (i in 0 until max) {
                val pa = partsA.getOrNull(i) ?: return -1
                val pb = partsB.getOrNull(i) ?: return 1
                val na = pa.toLongOrNull()
                val nb = pb.toLongOrNull()
                val cmp = if (na != null && nb != null) na.compareTo(nb) else pa.compareTo(pb)
                if (cmp != 0) return cmp
            }
            return 0
        }

        private val NATURAL_SPLIT = Regex("""\d+|\D+""")
    }
}

internal fun compareVersions(a: String, b: String): Int {
    val sa = Semver.parse(a)
    val sb = Semver.parse(b)
    return when {
        sa != null && sb != null -> sa.compareTo(sb)
        else -> a.removePrefix("v").removePrefix("V").compareTo(b.removePrefix("v").removePrefix("V"))
    }
}

internal fun isNewerVersion(current: String, candidate: String): Boolean = compareVersions(candidate, current) > 0
