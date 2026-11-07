package com.enpo.connect

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.botglobal.mobile.platform.notifications.PushMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class EnpoDebugNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val application = context.applicationContext as? EnpoApplication ?: return
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                when (intent.action) {
                    SeedAction -> seed(application)
                    ClearAction -> application.notificationInbox.clearAll()
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun seed(application: EnpoApplication) {
        application.notificationInbox.clearAll()
        testMessages().forEach { application.pairedPushGate.onMessage(it) }
        ReadNotificationIds.forEach { application.notificationInbox.markRead(it) }
    }

    private fun testMessages(): List<PushMessage> {
        val now = System.currentTimeMillis()
        return listOf(
            pushMessage(
                id = "10000000-0000-0000-0000-000000000001",
                type = "security_reminder",
                titleAr = "تذكير أمني",
                titleEn = "Security reminder",
                bodyAr = "لا تشارك رمز الاقتران أو بيانات الدخول، واستخدم القنوات الرسمية عند طلب الدعم.",
                bodyEn = "Never share pairing codes or sign-in details. Use official support channels when needed.",
                sentAt = now - 5L * DayMillis,
                sound = "soft",
            ),
            pushMessage(
                id = "10000000-0000-0000-0000-000000000002",
                type = "notification_status",
                titleAr = "الإشعارات الرسمية مفعلة",
                titleEn = "Official notifications are enabled",
                bodyAr = "سيعرض التطبيق تنبيهات عامة وآمنة فقط دون بيانات أو تفاصيل داخلية.",
                bodyEn = "The app displays safe general alerts without internal data or details.",
                sentAt = now - 2L * DayMillis,
                sound = "classic",
            ),
            pushMessage(
                id = "10000000-0000-0000-0000-000000000003",
                type = "general",
                titleAr = "لديك إشعار عام جديد",
                titleEn = "You have a new general notification",
                bodyAr = "راجع القنوات الرسمية المعتمدة إذا كان الإشعار يتطلب متابعة إضافية.",
                bodyEn = "Use approved official channels if this notification requires further follow-up.",
                sentAt = now - 5L * HourMillis,
                sound = "chime",
            ),
            pushMessage(
                id = "10000000-0000-0000-0000-000000000004",
                type = "maintenance",
                titleAr = "تنبيه بموعد صيانة مخططة",
                titleEn = "Planned maintenance notice",
                bodyAr = "قد تتأثر خدمات Connect لفترة قصيرة. لا يتضمن هذا التنبيه أي تفاصيل تشغيلية داخلية.",
                bodyEn = "Connect services may be briefly affected. This alert includes no internal operational details.",
                sentAt = now - 45L * MinuteMillis,
                sound = "bell",
            ),
            pushMessage(
                id = "10000000-0000-0000-0000-000000000005",
                type = "security_alert",
                titleAr = "تنبيه أمني عاجل",
                titleEn = "Urgent security alert",
                bodyAr = "إذا لم تتعرف على عملية الاقتران الحالية، تواصل فورًا مع الدعم عبر القنوات الرسمية.",
                bodyEn = "If you do not recognize the current pairing, contact support immediately through official channels.",
                sentAt = now - 7L * MinuteMillis,
                priority = "high",
                sound = "alert",
            ),
        )
    }

    private fun pushMessage(
        id: String,
        type: String,
        titleAr: String,
        titleEn: String,
        bodyAr: String,
        bodyEn: String,
        sentAt: Long,
        priority: String = "normal",
        sound: String,
    ) = PushMessage(
        messageId = "debug-$id",
        data = buildMap {
            put("notificationId", id)
            put("type", type)
            put("titleAr", titleAr)
            put("titleEn", titleEn)
            put("bodyAr", bodyAr)
            put("bodyEn", bodyEn)
            put("priority", priority)
            put("sound", sound)
        },
        sentAtEpochMilliseconds = sentAt,
        timeToLiveSeconds = 3_600,
    )

    companion object {
        private const val SeedAction = "com.enpo.connect.test.SEED_NOTIFICATIONS"
        private const val ClearAction = "com.enpo.connect.test.CLEAR_NOTIFICATIONS"
        private const val MinuteMillis = 60_000L
        private const val HourMillis = 60L * MinuteMillis
        private const val DayMillis = 24L * HourMillis
        private val ReadNotificationIds = setOf(
            "10000000-0000-0000-0000-000000000001",
            "10000000-0000-0000-0000-000000000002",
        )
    }
}
