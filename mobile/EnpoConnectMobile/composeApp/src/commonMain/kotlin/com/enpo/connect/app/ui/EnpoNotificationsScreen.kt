package com.enpo.connect.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.NotificationsNone
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.botglobal.mobile.platform.notifications.SemanticNotification
import com.botglobal.mobile.platform.notifications.SemanticNotificationPriority
import kotlin.time.Clock
import kotlin.time.Instant

@Composable
fun EnpoNotificationsScreen(
    strings: EnpoStrings,
    isArabic: Boolean,
    notifications: List<SemanticNotification>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    onCloseDetail: () -> Unit,
    onMarkRead: (String) -> Unit,
    onMarkAllRead: () -> Unit,
    onHome: () -> Unit,
    onSettings: () -> Unit,
    onNotifications: () -> Unit,
) {
    val initialNowEpochMilliseconds = remember { Clock.System.now().toEpochMilliseconds() }
    val nowEpochMilliseconds by remember { enpoNotificationClock() }
        .collectAsState(initialNowEpochMilliseconds)
    val selected = notifications.firstOrNull { it.id == selectedId }
    LaunchedEffect(selected?.id) {
        selected?.takeIf { !it.isRead }?.let { onMarkRead(it.id) }
    }

    if (selected != null) {
        NotificationDetail(strings, isArabic, selected, nowEpochMilliseconds, onCloseDetail)
        return
    }

    EnpoPairedLazyScreen(
        strings = strings,
        selectedTab = EnpoPairedTab.Notifications,
        unreadNotificationCount = notifications.count { !it.isRead },
        onHome = onHome,
        onSettings = onSettings,
        onNotifications = onNotifications,
    ) {
        item(key = "notification-header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(EnpoSpacing.Md),
            ) {
                EnpoScreenTitle(
                    title = strings.notifications,
                    supportingText = strings.notificationInboxSubtitle,
                    modifier = Modifier.weight(1f),
                )
                if (notifications.any { !it.isRead }) {
                    TextButton(onClick = onMarkAllRead) { Text(strings.markAllRead) }
                }
            }
        }
        item(key = "notification-header-space") { Spacer(Modifier.height(EnpoSpacing.Xl)) }
        if (notifications.isEmpty()) {
            item(key = "notification-empty") { EmptyNotificationState(strings) }
        } else {
            items(items = notifications, key = SemanticNotification::id) { notification ->
                NotificationCard(strings, isArabic, notification, nowEpochMilliseconds) {
                    onSelect(notification.id)
                }
                Spacer(Modifier.height(EnpoSpacing.Md))
            }
        }
    }
}

@Composable
private fun EmptyNotificationState(strings: EnpoStrings) {
    EnpoSectionSurface {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = EnpoSpacing.Xl, vertical = EnpoSpacing.Xxl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(EnpoSpacing.Md),
        ) {
            Surface(shape = CircleShape, color = EnpoDesign.colors.quietSurface) {
                Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Default.NotificationsNone,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(34.dp),
                    )
                }
            }
            Text(strings.noNotifications, style = MaterialTheme.typography.titleMedium)
            Text(strings.communicationsBody, style = MaterialTheme.typography.bodyMedium, color = EnpoDesign.colors.textMuted)
        }
    }
}

@Composable
private fun NotificationCard(
    strings: EnpoStrings,
    isArabic: Boolean,
    notification: SemanticNotification,
    nowEpochMilliseconds: Long,
    onClick: () -> Unit,
) {
    val highPriority = notification.priority == SemanticNotificationPriority.High
    val accent = if (highPriority) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
    val priorityLabelColor = if (highPriority) EnpoDesign.colors.onAttentionContainer else accent
    val relativeTime = enpoNotificationRelativeTimeLabel(strings, notification.createdAtUtc, nowEpochMilliseconds)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick,
        shape = RoundedCornerShape(EnpoDimensions.CardRadius),
        color = when {
            notification.isRead -> MaterialTheme.colorScheme.surface
            highPriority -> EnpoDesign.colors.attentionContainer
            else -> EnpoDesign.colors.verifiedContainer
        },
        border = BorderStroke(1.dp, EnpoDesign.colors.border),
    ) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).heightIn(min = 116.dp)) {
            Box(Modifier.fillMaxHeight().width(5.dp).background(accent))
            Row(
                modifier = Modifier.weight(1f).padding(EnpoSpacing.Base),
                horizontalArrangement = Arrangement.spacedBy(EnpoSpacing.Md),
                verticalAlignment = Alignment.Top,
            ) {
                Surface(
                    shape = RoundedCornerShape(EnpoDimensions.ControlRadius),
                    color = if (highPriority) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.primaryContainer,
                    contentColor = if (highPriority) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                ) {
                    Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                        Icon(if (highPriority) Icons.Default.Warning else Icons.Default.Campaign, contentDescription = null)
                    }
                }
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = notification.enpoLocalizedTitle(isArabic),
                            modifier = Modifier.weight(1f),
                            fontWeight = if (notification.isRead) FontWeight.SemiBold else FontWeight.Bold,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!notification.isRead) {
                            Box(Modifier.size(9.dp).background(EnpoDesign.colors.unreadDot, CircleShape))
                        }
                    }
                    Text(
                        text = notification.enpoLocalizedBody(isArabic),
                        color = EnpoDesign.colors.textMuted,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = EnpoSpacing.Xs),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = EnpoSpacing.Sm),
                        horizontalArrangement = Arrangement.spacedBy(EnpoSpacing.Sm),
                    ) {
                        Text(
                            buildString {
                                append(if (highPriority) strings.highPriority else strings.normalPriority)
                                append(" • ")
                                append(if (notification.isRead) strings.read else strings.unread)
                            },
                            modifier = Modifier.weight(1f),
                            color = priorityLabelColor,
                            style = MaterialTheme.typography.labelMedium,
                        )
                        if (relativeTime.isNotBlank()) {
                            Text(relativeTime, color = EnpoDesign.colors.textMuted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NotificationDetail(
    strings: EnpoStrings,
    isArabic: Boolean,
    notification: SemanticNotification,
    nowEpochMilliseconds: Long,
    onClose: () -> Unit,
) {
    val highPriority = notification.priority == SemanticNotificationPriority.High
    val timestamp = enpoNotificationDateTimeLabel(notification.createdAtUtc)
    val relativeTime = enpoNotificationRelativeTimeLabel(strings, notification.createdAtUtc, nowEpochMilliseconds)
    EnpoStandaloneScreen(scrollable = true, contentKey = "notification-${notification.id}") {
        EnpoTopBar(strings.notificationDetails, strings.back, onClose)
        Spacer(Modifier.height(EnpoSpacing.Base))
        EnpoStatusBanner(
            title = notification.enpoLocalizedTitle(isArabic),
            body = if (highPriority) strings.highPriority else strings.normalPriority,
            kind = if (highPriority) EnpoStatusKind.Attention else EnpoStatusKind.Neutral,
            icon = if (highPriority) Icons.Default.Warning else Icons.Default.Campaign,
        )
        Spacer(Modifier.height(EnpoSpacing.Xl))
        if (relativeTime.isNotBlank() || timestamp.isNotBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(EnpoSpacing.Xs)) {
                if (relativeTime.isNotBlank()) {
                    Text(relativeTime, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                }
                if (timestamp.isNotBlank()) {
                    Text(timestamp, color = EnpoDesign.colors.textMuted, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        Text(
            notification.enpoLocalizedBody(isArabic),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(top = EnpoSpacing.Md),
        )
    }
}

internal fun SemanticNotification.enpoLocalizedTitle(isArabic: Boolean): String =
    if (isArabic) titleAr.ifBlank { titleEn } else titleEn.ifBlank { titleAr }

internal fun SemanticNotification.enpoLocalizedBody(isArabic: Boolean): String =
    if (isArabic) bodyAr.ifBlank { bodyEn } else bodyEn.ifBlank { bodyAr }

internal fun enpoNotificationDateTimeLabel(
    createdAtUtc: String,
    formatter: (Long) -> String = ::enpoLocalDateTimeLabel,
): String {
    val createdAt = runCatching { Instant.parse(createdAtUtc).toEpochMilliseconds() }.getOrNull()
        ?: return ""
    return formatter(createdAt)
}

internal fun enpoNotificationRelativeTimeLabel(
    strings: EnpoStrings,
    createdAtUtc: String,
    nowEpochMilliseconds: Long,
): String {
    val createdAt = runCatching { Instant.parse(createdAtUtc).toEpochMilliseconds() }.getOrNull()
        ?: return ""
    val elapsedMinutes = ((nowEpochMilliseconds - createdAt).coerceAtLeast(0L) / 60_000L)
    return when {
        elapsedMinutes < 1 -> strings.justNow
        elapsedMinutes < 60 -> strings.minutesAgo.replace("%d", elapsedMinutes.toString())
        elapsedMinutes < 24 * 60 -> strings.hoursAgo.replace("%d", (elapsedMinutes / 60).toString())
        else -> strings.daysAgo.replace("%d", (elapsedMinutes / (24 * 60)).toString())
    }
}
