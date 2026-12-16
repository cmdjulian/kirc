package de.cmdjulian.kirc.cli

import kotlin.math.abs

/**
 * How `diff` draws the file changes: [entries] are the changed paths to draw (every one, see [changedEntries]; `null`:
 * the report's rolled up entries), siblings ordered by [sort], at most [depth] levels deep (0: all).
 */
internal class FileTreeOptions(val entries: List<FileDiffEntry>? = null, val sort: DiffSort = DiffSort.NAME, val depth: Int = 0)

/**
 * One line of the drawn file tree: the `│   ` lines of its open ancestors and its `├── `/`└── ` connector ([prefix]),
 * its [name] (a directory ends with `/`), its [entry] and [hidden], the changed paths below it that are not drawn (the
 * depth cap, or a directory added or removed as a whole that the entries list as one).
 */
internal class FileTreeRow(val prefix: String, val name: String, val entry: FileDiffEntry, val hidden: Int)

/** A path of the tree; [entry] is `null` until a directory that only holds listed changes gets its totals. */
private class ChangeTreeNode(val name: String, val path: String) {
    var entry: FileDiffEntry? = null
    val children: MutableMap<String, ChangeTreeNode> = LinkedHashMap()
}

/**
 * The lines of the tree of [entries] (paths such as `/usr/lib/` or `/etc/passwd`): directories without an entry of
 * their own get the totals of their changed children, siblings are ordered by [sort], and below [maxDepth] levels (0:
 * no cap) the changes are counted into the directory line at the cap instead of drawn.
 */
internal fun fileTreeRows(entries: List<FileDiffEntry>, sort: DiffSort = DiffSort.NAME, maxDepth: Int = 0): List<FileTreeRow> {
    val root = ChangeTreeNode("", "")
    for (entry in entries) {
        val parts = entry.path.trim('/').split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) continue
        var node = root
        for (part in parts) {
            node = node.children.getOrPut(part) { ChangeTreeNode(part, if (node.path.isEmpty()) part else "${node.path}/$part") }
        }
        node.entry = entry
    }
    root.children.values.forEach(::fillTotals)
    val rows = ArrayList<FileTreeRow>()
    fun draw(node: ChangeTreeNode, lines: String, last: Boolean, depth: Int) {
        val entry = node.entry ?: return
        val collapsed = maxDepth in 1..depth && node.children.isNotEmpty()
        val hidden = when {
            collapsed -> changesBelow(node)
            node.children.isEmpty() && entry.change != FileChange.MODIFIED -> (entry.entries ?: 1) - 1
            node.children.isEmpty() && CHILDREN_CHANGED in entry.changed -> entry.entries ?: 0
            else -> 0
        }
        val name = node.name + if (entry.type == "dir") "/" else ""
        rows += FileTreeRow(lines + if (last) "└── " else "├── ", name, entry, hidden)
        if (collapsed) return
        val children = sorted(node.children.values, sort)
        children.forEachIndexed { index, child ->
            draw(child, lines + if (last) "    " else "│   ", index == children.lastIndex, depth + 1)
        }
    }
    val top = sorted(root.children.values, sort)
    top.forEachIndexed { index, child -> draw(child, "", index == top.lastIndex, 1) }
    return rows
}

/** Gives [node] and the directories below it without an entry the totals of their changed children. */
private fun fillTotals(node: ChangeTreeNode) {
    node.children.values.forEach(::fillTotals)
    if (node.entry != null) return
    val children = node.children.values.mapNotNull { it.entry }
    val sizeA = children.sumOf { it.sizeA ?: 0L }
    val sizeB = children.sumOf { it.sizeB ?: 0L }
    node.entry = FileDiffEntry("/${node.path}/", FileChange.MODIFIED, "dir", sizeA, sizeB, sizeB - sizeA)
}

/** The changed paths below [node]: its descendants, and the paths an added or removed directory among them stands for. */
private fun changesBelow(node: ChangeTreeNode): Int = node.children.values.sumOf { child ->
    val entry = child.entry
    when {
        child.children.isNotEmpty() -> 1 + changesBelow(child)
        entry != null && entry.change != FileChange.MODIFIED -> entry.entries ?: 1
        entry != null && CHILDREN_CHANGED in entry.changed -> 1 + (entry.entries ?: 0)
        else -> 1
    }
}

private fun sorted(nodes: Collection<ChangeTreeNode>, sort: DiffSort): List<ChangeTreeNode> = when (sort) {
    DiffSort.NAME -> nodes.sortedBy { it.name }
    DiffSort.SIZE -> nodes.sortedWith(compareByDescending<ChangeTreeNode> { abs(it.entry?.delta ?: 0L) }.thenBy { it.name })
}
