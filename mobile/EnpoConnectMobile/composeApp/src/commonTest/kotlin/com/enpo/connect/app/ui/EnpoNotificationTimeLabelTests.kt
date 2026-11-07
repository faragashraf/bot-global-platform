package com.enpo.connect.app.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class EnpoNotificationTimeLabelTests {
    private val now = Instant.parse("2026-10-18T17:30:00Z").toEpochMilliseconds()

    @Test
    fun notificationTimestampUsesLocalDateTimeFormatter() {
        var receivedEpochMilliseconds: Long? = null

        assertEquals(
            "18/10/2026 • 20:30",
            enpoNotificationDateTimeLabel("2026-10-18T17:30:00Z") { epochMilliseconds ->
                receivedEpochMilliseconds = epochMilliseconds
                "18/10/2026 • 20:30"
            },
        )
        assertEquals(now, receivedEpochMilliseconds)
    }

    @Test
    fun malformedTimestampIsNotExposedToTheInterface() {
        assertEquals("", enpoNotificationDateTimeLabel("not-a-time") { "unexpected" })
        assertEquals("", enpoNotificationRelativeTimeLabel(enpoStrings("ar"), "not-a-time", now))
    }

    @Test
    fun notificationListUsesRelativeTime() {
        val strings = enpoStrings("ar")

        assertEquals("الآن", enpoNotificationRelativeTimeLabel(strings, "2026-10-18T17:29:40Z", now))
        assertEquals("منذ 7 دقيقة", enpoNotificationRelativeTimeLabel(strings, "2026-10-18T17:23:00Z", now))
        assertEquals("منذ 5 ساعة", enpoNotificationRelativeTimeLabel(strings, "2026-10-18T12:30:00Z", now))
        assertEquals("منذ 2 يوم", enpoNotificationRelativeTimeLabel(strings, "2026-10-16T17:30:00Z", now))
    }
}
