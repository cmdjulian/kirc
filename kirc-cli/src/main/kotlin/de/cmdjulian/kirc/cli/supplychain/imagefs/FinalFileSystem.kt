package de.cmdjulian.kirc.cli.supplychain.imagefs

import java.io.InputStream

/** A visible entry of the final filesystem of an image, as handed to the visitors of [walkFinalFileSystem]. */
internal class FsEntry(
    /** The normalized path, relative to the image root. */
    val path: String,
    val kind: EntryKind,
    /** The content size of a regular file, 0 otherwise (a hard link reports its target's size once resolved). */
    val size: Long,
    val mode: Int,
    /** The raw target of a symlink or the image path of a hard link's target. */
    val linkTarget: String?,
    /** The index of the layer that last wrote the entry (0 is the base layer). */
    val layerIndex: Int,
)

/** Raised when a walk exceeds its entry budget. */
internal class ImageFsLimitException(message: String) : IllegalStateException(message)

/**
 * Walks the final filesystem of [layers] (whiteouts and opaque directories applied) top-down, one pass per layer, so
 * every path is reported once, by the layer that last wrote it.
 *
 * [wants] sees every visible entry (whiteouts excluded) and returns whether the content of that regular file or hard
 * link should be handed to [consume]; it can also just observe the entry. [consume] gets a stream of the entry's
 * content that it must not keep: it is read straight from the tar stream and closing it is a no-op. A hard link's
 * target is earlier in the same layer, so the wanted hard links of a layer are resolved in a second pass over it.
 * An exception of [consume] ends the walk. Fails with [ImageFsLimitException] after [maxEntries] entries in total.
 */
internal fun walkFinalFileSystem(
    layers: List<LayerSource>,
    maxEntries: Long = DEFAULT_MAX_WALK_ENTRIES,
    wants: (FsEntry) -> Boolean,
    consume: (FsEntry, InputStream) -> Unit,
) {
    val mask = OverlayMask()
    var seen = 0L
    for (index in layers.indices.reversed()) {
        val layer = layers[index]
        val changes = LayerChanges()
        // hard link target -> the wanted links pointing at it
        val wantedLinks = HashMap<String, MutableList<FsEntry>>()
        scanLayer(layer) { entry, content ->
            if (++seen > maxEntries) throw ImageFsLimitException("Image has more than $maxEntries layer entries")
            if (entry.kind == EntryKind.WHITEOUT || entry.kind == EntryKind.OPAQUE) {
                changes.record(entry)
                return@scanLayer true
            }
            if (mask.hides(entry.path)) return@scanLayer true
            changes.record(entry)
            val fsEntry = FsEntry(entry.path, entry.kind, entry.size, entry.mode, entry.target, index)
            if (wants(fsEntry)) {
                when (entry.kind) {
                    EntryKind.FILE -> consume(fsEntry, content)
                    EntryKind.HARDLINK -> wantedLinks.getOrPut(entry.target!!) { ArrayList() } += fsEntry
                    else -> Unit
                }
            }
            true
        }
        if (wantedLinks.isNotEmpty()) resolveHardLinks(layer, wantedLinks, consume)
        mask.commit(changes)
    }
}

private fun resolveHardLinks(layer: LayerSource, wantedLinks: Map<String, List<FsEntry>>, consume: (FsEntry, InputStream) -> Unit) {
    val pending = HashMap(wantedLinks)
    scanLayer(layer) { entry, content ->
        if (entry.kind == EntryKind.FILE) {
            val links = pending.remove(entry.path)
            if (links != null) {
                // one stream serves one link; further links to the same target are rare and only see the first
                val first = links.first()
                consume(FsEntry(first.path, EntryKind.FILE, entry.size, first.mode, entry.path, first.layerIndex), content)
            }
        }
        pending.isNotEmpty()
    }
}
