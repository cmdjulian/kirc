// SpreadOperator: the functions forward their options to the vararg core API; copying a handful of options costs nothing.
@file:Suppress("SpreadOperator")

package de.cmdjulian.kirc.kotlin

import de.cmdjulian.kirc.archive.ArchiveOption
import de.cmdjulian.kirc.archive.ImageArchive
import java.io.InputStream
import java.nio.file.Path

/**
 * Opens the archive file [path], see [ImageArchive.open]. A call with only [path] resolves to the member, which has
 * the same defaults.
 *
 * @param verifyDiffIds whether pushing an image of the archive first checks every compressed layer against the diff
 *   id of its config, see [ArchiveOption.NO_DIFF_ID_VERIFICATION]
 * @param maxZstdWindow the largest zstd window accepted, see [ArchiveOption.maxZstdWindow]; `null` for 128 MiB
 * @param maxMetadata how many bytes of JSON a compressed archive may keep in memory, see [ArchiveOption.maxMetadata];
 *   `null` for 64 MiB
 * @param maxEntries how many file and link entries the archive may have, see [ArchiveOption.maxEntries]; `null` for
 *   100,000
 */
public fun ImageArchive.Companion.open(
    path: Path,
    verifyDiffIds: Boolean = true,
    maxZstdWindow: Long? = null,
    maxMetadata: Long? = null,
    maxEntries: Int? = null,
): ImageArchive = ImageArchive.open(path, *archiveOptions(verifyDiffIds, maxZstdWindow, maxMetadata, maxEntries))

/**
 * Reads the archive [input] into a temporary file, see [ImageArchive.open] and the overload with a [Path] for the
 * arguments.
 */
public fun ImageArchive.Companion.open(
    input: InputStream,
    verifyDiffIds: Boolean = true,
    maxZstdWindow: Long? = null,
    maxMetadata: Long? = null,
    maxEntries: Int? = null,
): ImageArchive = ImageArchive.open(input, *archiveOptions(verifyDiffIds, maxZstdWindow, maxMetadata, maxEntries))

private fun archiveOptions(verifyDiffIds: Boolean, maxZstdWindow: Long?, maxMetadata: Long?, maxEntries: Int?): Array<ArchiveOption> =
    listOfNotNull(
        ArchiveOption.NO_DIFF_ID_VERIFICATION.takeUnless { verifyDiffIds },
        maxZstdWindow?.let(ArchiveOption::maxZstdWindow),
        maxMetadata?.let(ArchiveOption::maxMetadata),
        maxEntries?.let(ArchiveOption::maxEntries),
    ).toTypedArray()
