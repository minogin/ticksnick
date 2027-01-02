package com.ticksnick

/** The system property that turns every call off when it is `off`, read once as the program starts. */
internal const val LABELS_PROPERTY = "ticksnick"

/** What [Profiler.start] prints with the labels off, so that a missing report is no riddle. */
internal const val LABELS_OFF_LINE = "TickSnick is off (-D$LABELS_PROPERTY=off): labels do nothing, and nothing is measured or saved"

/**
 * **Whether the labels are off**, for labels that stay in the code: with `-Dticksnick=off` each call returns at once, and a block
 * only runs its body. A static final, which the JIT takes for a constant: on, the check is not in the compiled code; off, the label is not.
 *
 * Every entry of the API asks it first. Kotlin's blocks ask it on both sides of the body, which an inline function must not repeat.
 */
@PublishedApi
internal object Labels {
    @JvmField
    val OFF: Boolean = System.getProperty(LABELS_PROPERTY).equals("off", ignoreCase = true)
}
