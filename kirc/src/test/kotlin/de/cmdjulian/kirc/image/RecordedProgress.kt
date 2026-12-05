package de.cmdjulian.kirc.image

/** A progress [listener] for tests that records every event it gets in [events]. */
class RecordedProgress(val listener: ProgressListener, val events: MutableList<ProgressEvent>)
