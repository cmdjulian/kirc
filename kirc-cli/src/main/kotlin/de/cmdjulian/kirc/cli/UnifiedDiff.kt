package de.cmdjulian.kirc.cli

/** The lines of context around a change in a [unifiedDiff]. */
internal const val DIFF_CONTEXT_LINES: Int = 3

/** Above this many differing lines the changed middle is shown as replaced as a whole (the search is quadratic in it). */
private const val MAX_EDIT_DISTANCE = 2_000

private const val NO_NEWLINE = "\\ No newline at end of file"

/**
 * The hunks of a unified diff of [a] and [b] (texts, split at `\n`): `@@ -1,7 +1,6 @@` headers, then the lines with
 * ` ` (context), `-` (only in A) and `+` (only in B), [context] lines around each change, like `diff -u` without the
 * `---`/`+++` header. A missing newline at the end is marked as `diff` does. Empty when the texts are equal.
 */
internal fun unifiedDiff(a: String, b: String, context: Int = DIFF_CONTEXT_LINES): List<String> {
    val linesA = textLines(a)
    val linesB = textLines(b)
    val edits = editScript(linesA, linesB)
    val changes = edits.indices.filter { edits[it].kind != EditKind.EQUAL }
    if (changes.isEmpty()) return emptyList()
    // positions in A and B before each edit
    val beforeA = IntArray(edits.size + 1)
    val beforeB = IntArray(edits.size + 1)
    for ((i, edit) in edits.withIndex()) {
        beforeA[i + 1] = beforeA[i] + if (edit.kind != EditKind.INSERT) 1 else 0
        beforeB[i + 1] = beforeB[i] + if (edit.kind != EditKind.DELETE) 1 else 0
    }
    val out = ArrayList<String>()
    var group = 0
    while (group < changes.size) {
        var last = group
        while (last + 1 < changes.size && changes[last + 1] - changes[last] <= 2 * context + 1) last++
        val start = (changes[group] - context).coerceAtLeast(0)
        val end = (changes[last] + context).coerceAtMost(edits.size - 1)
        val countA = beforeA[end + 1] - beforeA[start]
        val countB = beforeB[end + 1] - beforeB[start]
        out += "@@ -${range(beforeA[start], countA)} +${range(beforeB[start], countB)} @@"
        for (i in start..end) {
            val edit = edits[i]
            val line = if (edit.kind == EditKind.INSERT) linesB[edit.indexB] else linesA[edit.indexA]
            out += edit.kind.prefix + line.text
            if (!line.newline) out += NO_NEWLINE
        }
        group = last + 1
    }
    return out
}

/** `start,count` of a hunk (1-based; the line before an empty range), `,count` left out for one line like GNU diff. */
private fun range(before: Int, count: Int): String = when (count) {
    0 -> "$before,0"
    1 -> "${before + 1}"
    else -> "${before + 1},$count"
}

private data class Line(val text: String, val newline: Boolean)

private fun textLines(text: String): List<Line> {
    if (text.isEmpty()) return emptyList()
    val parts = text.split('\n')
    val endsWithNewline = parts.last().isEmpty()
    val lines = if (endsWithNewline) parts.dropLast(1) else parts
    return lines.mapIndexed { i, line -> Line(line.removeSuffix("\r"), newline = endsWithNewline || i < lines.lastIndex) }
}

private enum class EditKind(val prefix: String) {
    EQUAL(" "),
    DELETE("-"),
    INSERT("+"),
}

private class Edit(val kind: EditKind, val indexA: Int, val indexB: Int)

/** The edits turning [a] into [b]: a shortest edit script (Myers) between the common prefix and suffix. */
private fun <T> editScript(a: List<T>, b: List<T>): List<Edit> {
    var prefix = 0
    while (prefix < a.size && prefix < b.size && a[prefix] == b[prefix]) prefix++
    var suffix = 0
    while (suffix < a.size - prefix && suffix < b.size - prefix && a[a.size - 1 - suffix] == b[b.size - 1 - suffix]) suffix++
    val edits = ArrayList<Edit>()
    for (i in 0 until prefix) edits += Edit(EditKind.EQUAL, i, i)
    val midA = a.subList(prefix, a.size - suffix)
    val midB = b.subList(prefix, b.size - suffix)
    val middle =
        myers(midA, midB) ?: (midA.indices.map { Edit(EditKind.DELETE, it, 0) } + midB.indices.map { Edit(EditKind.INSERT, 0, it) })
    for (edit in middle) edits += Edit(edit.kind, edit.indexA + prefix, edit.indexB + prefix)
    for (k in suffix downTo 1) edits += Edit(EditKind.EQUAL, a.size - k, b.size - k)
    return edits
}

/** Myers' greedy shortest edit script of [a] into [b], `null` when it needs more than [MAX_EDIT_DISTANCE] edits. */
private fun <T> myers(a: List<T>, b: List<T>): List<Edit>? {
    val n = a.size
    val m = b.size
    if (n == 0 || m == 0) return a.indices.map { Edit(EditKind.DELETE, it, 0) } + b.indices.map { Edit(EditKind.INSERT, 0, it) }
    val limit = minOf(n + m, MAX_EDIT_DISTANCE)
    val offset = limit + 1
    val v = IntArray(2 * limit + 3)
    // the furthest x of each diagonal k (-d..d) after round d, for the way back
    val trace = ArrayList<IntArray>()
    for (d in 0..limit) {
        for (k in -d..d step 2) {
            var x = if (k == -d || (k != d && v[offset + k - 1] < v[offset + k + 1])) v[offset + k + 1] else v[offset + k - 1] + 1
            var y = x - k
            while (x < n && y < m && a[x] == b[y]) {
                x++
                y++
            }
            v[offset + k] = x
            if (x >= n && y >= m) {
                trace += v.copyOfRange(offset - d, offset + d + 1)
                return backtrack(trace, n, m)
            }
        }
        trace += v.copyOfRange(offset - d, offset + d + 1)
    }
    return null
}

private fun backtrack(trace: List<IntArray>, n: Int, m: Int): List<Edit> {
    val edits = ArrayList<Edit>()
    var x = n
    var y = m
    for (d in trace.lastIndex downTo 1) {
        val previous = trace[d - 1]
        fun at(k: Int) = previous[k + d - 1]
        val k = x - y
        val down = k == -d || (k != d && at(k - 1) < at(k + 1))
        val previousK = if (down) k + 1 else k - 1
        val previousX = at(previousK)
        val previousY = previousX - previousK
        while (x > previousX && y > previousY) {
            x--
            y--
            edits += Edit(EditKind.EQUAL, x, y)
        }
        if (down) {
            y--
            edits += Edit(EditKind.INSERT, x, y)
        } else {
            x--
            edits += Edit(EditKind.DELETE, x, y)
        }
    }
    while (x > 0 && y > 0) {
        x--
        y--
        edits += Edit(EditKind.EQUAL, x, y)
    }
    edits.reverse()
    return edits
}
