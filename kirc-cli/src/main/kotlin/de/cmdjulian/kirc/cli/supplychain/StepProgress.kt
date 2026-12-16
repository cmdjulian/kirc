package de.cmdjulian.kirc.cli.supplychain

/**
 * Receives the steps of a long supply-chain operation (`scan`, `sbom`) as they happen, so the CLI can show what is
 * going on. Implementations must be thread-safe.
 */
internal interface StepProgress {
    /** A new step started, e.g. `Querying OSV for 52 packages`; the previous one is done. */
    fun step(text: String)

    /** [done] of [total] units of the current step are finished. */
    fun advance(done: Int, total: Int) = Unit

    /** Discards all progress. */
    object None : StepProgress {
        override fun step(text: String) = Unit
    }
}
