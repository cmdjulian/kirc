package de.cmdjulian.kirc.cli.service

/**
 * `1 package`, `2 packages`: [count] with the singular or the plural noun, the one helper for every count kirc prints
 * (CLI views, receipts, progress steps, MCP summaries).
 */
internal fun plural(count: Int, singular: String, plural: String = singular + "s"): String = plural(count.toLong(), singular, plural)

/** `1 package`, `2 packages`: [count] with the singular or the plural noun. */
internal fun plural(count: Long, singular: String, plural: String = singular + "s"): String =
    "$count ${if (count == 1L) singular else plural}"
