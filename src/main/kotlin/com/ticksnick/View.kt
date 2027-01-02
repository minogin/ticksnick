package com.ticksnick

/**
 * **What a report shows**, of the same profile and in the same words: [Profile.render] and [Profile.diff]
 * take one. A view only leaves out; how a figure is written is the same in every view, so a brief report
 * never says what the full one contradicts.
 */
enum class View {
    /**
     * The everyday look, and the default. The tables show the basis - each operation's time, its share,
     * how many times it ran, and the price of one -, and the [Lens]es opened, and name the ones left out. A
     * figure measured well enough to be used as one value is written without its interval; a diff is one line a
     * row.
     */
    BRIEF,

    /** Every lens and every interval, a diff three lines a row: for a deep look or a presentation. */
    FULL,

    /**
     * For an AI agent: every lens at once, as text without drawn columns, each fact named on its op's line. What is usual or small
     * is left out by rules the report says on top, and a diff writes only what moved. A few times shorter than the full view, and it
     * says more than the brief one. The [Lens]es do not apply.
     */
    AI,
}

/**
 * **A group of measures the brief view shows only when asked**: one question about the operations, opened when it
 * is the problem. [Profile.render] and [Profile.diff] take the ones to open; the full view has them all.
 */
enum class Lens {
    /**
     * How its work waits, apart from threads: how many of it were open at once, the share of its time when nothing under
     * it ran, and how short its forks' waiting could be had they all waited together, as a share of how long it was.
     */
    CONCURRENCY,

    /**
     * How an operation spreads over threads: how many threads were inside it on average, running or blocked, and the
     * most at once.
     */
    PARALLELISM,

    /** What it allocated, and the collector's pauses charged to it. */
    MEMORY,

    /** How its times are spread: the percentiles and the largest, the calls that outlived a tick. */
    LATENCY,
}
