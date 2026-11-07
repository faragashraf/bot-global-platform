package com.enpo.connect.app.notifications

import com.botglobal.mobile.platform.notifications.PushMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EnpoNotificationContractTests {
    @Test
    fun firebaseIdentityIsEnpoOnly() {
        assertEquals("com.enpo.connect", EnpoNotificationContract.PackageName)
        assertEquals("fcm", EnpoNotificationContract.FirebaseProvider)
        assertEquals(
            "EnpoConnectMobile/androidApp/google-services.json",
            EnpoNotificationContract.FirebaseConfigurationFile,
        )
    }

    @Test
    fun allSixLegacySoundsHaveStableChannelMappings() {
        assertEquals(
            listOf("classic", "soft", "alert", "chime", "bell", "ping"),
            EnpoNotificationContract.sounds.map { it.storageKey },
        )
        EnpoNotificationContract.sounds.forEach { sound ->
            assertEquals(
                "enpo_connect_notifications_normal_${sound.storageKey}",
                EnpoNotificationContract.channelId(false, sound.storageKey),
            )
            assertEquals(
                "enpo_connect_notifications_high_${sound.storageKey}",
                EnpoNotificationContract.channelId(true, sound.storageKey),
            )
        }
    }

    @Test
    fun notificationDestinationsAreAlwaysDiscarded() {
        assertNull(parse(actionUrl = "https://botglobalservice.com/backend/connect/action?id=1").destination)
        assertNull(parse(destination = "notifications").destination)
        assertNull(parse(actionUrl = "https://example.invalid/internal", destination = "internal").destination)
    }

    private fun parse(
        actionUrl: String? = null,
        destination: String? = null,
    ) = EnpoNotificationContract.parser().parse(
        PushMessage(
            messageId = null,
            data = buildMap {
                put("notificationId", "01234567-89ab-cdef-0123-456789abcdef")
                actionUrl?.let { put("actionUrl", it) }
                destination?.let { put("destination", it) }
            },
            sentAtEpochMilliseconds = 0,
            timeToLiveSeconds = 60,
        ),
    )!!
}
