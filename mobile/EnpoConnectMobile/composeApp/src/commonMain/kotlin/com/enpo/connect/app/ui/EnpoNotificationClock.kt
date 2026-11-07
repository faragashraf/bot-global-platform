package com.enpo.connect.app.ui

import kotlin.time.Clock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

private const val NotificationClockIntervalMilliseconds = 60_000L

internal fun enpoNotificationClock(
    now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    intervalMilliseconds: Long = NotificationClockIntervalMilliseconds,
): Flow<Long> = flow {
    while (true) {
        emit(now())
        delay(intervalMilliseconds)
    }
}
