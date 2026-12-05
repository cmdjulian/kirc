package de.cmdjulian.kirc.kotlin

/** Marks the kirc configuration DSL: a nested block does not see the functions of the blocks around it. */
@DslMarker
@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE)
public annotation class KircDsl
