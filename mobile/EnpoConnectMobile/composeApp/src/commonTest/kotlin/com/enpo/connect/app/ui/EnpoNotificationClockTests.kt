package com.enpo.connect.app.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class EnpoNotificationClockTests {
    @Test
    fun emitsImmediatelyAndReadsFreshWallClockAtTheNextMinute() = runTest {
        var wallClock = 1_000L
        val emissions = mutableListOf<Long>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            enpoNotificationClock(
                now = { wallClock },
                intervalMilliseconds = 60_000L,
            ).take(2).toList(emissions)
        }

        assertEquals(listOf(1_000L), emissions)

        wallClock = 301_000L
        advanceTimeBy(60_000L)
        runCurrent()

        assertEquals(listOf(1_000L, 301_000L), emissions)
        collector.join()
    }

    @Test
    fun resubscriptionEmitsTheCurrentWallClockImmediately() = runTest {
        var wallClock = 5_000L
        val clock = enpoNotificationClock(
            now = { wallClock },
            intervalMilliseconds = 60_000L,
        )

        assertEquals(5_000L, clock.first())

        wallClock = 95_000L

        assertEquals(95_000L, clock.first())
    }

    @Test
    fun cancellationStopsFutureEmissions() = runTest {
        var wallClock = 10_000L
        val emissions = mutableListOf<Long>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            enpoNotificationClock(
                now = { wallClock },
                intervalMilliseconds = 60_000L,
            ).collect { emissions += it }
        }

        assertEquals(listOf(10_000L), emissions)

        collector.cancelAndJoin()
        wallClock = 200_000L
        advanceTimeBy(180_000L)
        runCurrent()

        assertEquals(listOf(10_000L), emissions)
    }
}
