package com.ticksnick

import org.junit.jupiter.api.Assumptions.assumeTrue

/** Skips the calling test on a Java without virtual threads, before 21. */
internal fun needsVirtualThreads() = assumeTrue(Runtime.version().feature() >= 21, "no virtual threads on this Java")
