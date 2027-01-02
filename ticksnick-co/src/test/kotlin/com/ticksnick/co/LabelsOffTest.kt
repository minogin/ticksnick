package com.ticksnick.co

import com.ticksnick.Profiler
import com.ticksnick.currentStrand
import com.ticksnick.op
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** Coroutines with `TickSnick` in their context run as they would without it when the labels are off, `-Dticksnick=off`. */
class LabelsOffTest {
    @Test
    fun `coroutines run, and nothing is followed or written`() {
        val fetch = Profiler.registerCoarse("off:fetch")
        Profiler.start()
        val sum = runBlocking(Dispatchers.Default + TickSnick) {
            (1..50).map { async { op(fetch) { delay(1); assertNull(currentStrand()); it } } }.awaitAll().sum()
        }
        assertEquals(1275, sum)
        val folder = Files.createTempDirectory("labels-off").resolve("profile")
        Profiler.stop().save(folder)
        assertFalse(Files.exists(folder))
    }
}
