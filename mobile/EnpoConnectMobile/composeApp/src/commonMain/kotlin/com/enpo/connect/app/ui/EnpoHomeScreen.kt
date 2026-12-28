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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Mail
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.botglobal.mobile.platform.notifications.SemanticNotification
import com.botglobal.mobile.platform.notifications.SemanticNotificationPriority
import com.enpo.connect.app.state.EnpoBootstrapState

@Composable
fun EnpoHomeScreen(
    strings: EnpoStrings,
    isDark: Boolean,
    isArabic: Boolean,
    bootstrapState: EnpoBootstrapState,
    notifications: List<SemanticNotification>,
    onHome: () -> Unit,
    onSettings: () -> Unit,
    onNotifications: () -> Unit,
    onSelectNotification: (String) -> Unit,
    pushRegistrationMessage: String? = null,
) {
    val unreadCount = notifications.count { !it.isRead }
    EnpoPairedScreen(strings, EnpoPairedTab.Home, unreadCount, onHome, onSettings, onNotifications) {
        EnpoBrandHeader(isDark)
        Spacer(Modifier.height(EnpoSpacing.Xl))
        EnpoScreenTitle(
            title = strings.welcome,
            supportingText = strings.foundationBody,
        )
        Spacer(Modifier.height(EnpoSpacing.Xl))
        EnpoStatusBanner(
            title = strings.linkedAndSecure,
            body = strings.deviceStateText(bootstrapState),
            kind = if (bootstrapState == EnpoBootstrapState.DeviceCredentialAvailable) {
                EnpoStatusKind.Verified
            } else {
                EnpoStatusKind.Attention
            },
            icon = Icons.Default.Shield,
        )
        Spacer(Modifier.height(EnpoSpacing.Xl))
        if (pushRegistrationMessage != null) {
            EnpoStatusBanner(
                title = strings.pushRegistrationFailureTitle,
                body = pushRegistrationMessage,
                kind = EnpoStatusKind.Attention,
                icon = Icons.Default.NotificationsActive,
            )
            Spacer(Modifier.height(EnpoSpacing.Xl))
        }
        InboxSummaryCard(
            strings = strings,
            unreadCount = unreadCount,
            onOpen = onNotifications,
        )
        Spacer(Modifier.height(EnpoSpacing.Xl))
        Text(
            text = strings.communications,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.secondary,
        )
        Text(
            text = strings.notificationInboxSubtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = EnpoDesign.colors.textMuted,
            modifier = Modifier.padding(top = EnpoSpacing.Xs, bottom = EnpoSpacing.Md),
        )
        if (notifications.isEmpty()) {
            EnpoSectionSurface {
                Row(
                    modifier = Modifier.padding(EnpoSpacing.Lg),
                    horizontalArrangement = Arrangement.spacedBy(EnpoSpacing.Md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.Mail, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text(strings.noNotifications, color = EnpoDesign.colors.textMuted)
                }
            }
        } else {
            notifications.take(3).forEach { notification ->
                HomeNotificationRow(notification, isArabic) { onSelectNotification(notification.id) }
                Spacer(Modifier.height(EnpoSpacing.Sm))
            }
        }
    }
}

@Composable
private fun InboxSummaryCard(strings: EnpoStrings, unreadCount: Int, onOpen: () -> Unit) {
    Surface(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(EnpoDimensions.HeroRadius),
        color = MaterialTheme.colorScheme.secondary,
        contentColor = MaterialTheme.colorScheme.onSecondary,
    ) {
        Row(
            modifier = Modifier.padding(EnpoSpacing.Lg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(EnpoSpacing.Base),
        ) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary) {
                Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.NotificationsActive, contentDescription = null)
                }
            }
            Column(Modifier.weight(1f)) {
                Text(strings.notifications, style = MaterialTheme.typography.titleLarge)
                Text(
                    text = if (unreadCount > 0) "$unreadCount ${strings.unread}" else strings.noNotifications,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSecondary.copy(alpha = 0.75f),
                    modifier = Modifier.padding(top = EnpoSpacing.Xs),
                )
            }
            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = strings.viewDetails)
        }
    }
}

@Composable
private fun HomeNotificationRow(
    notification: SemanticNotification,
    isArabic: Boolean,
    onOpen: () -> Unit,
) {
    val highPriority = notification.priority == SemanticNotificationPriority.High
    val accent = if (highPriority) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
    Surface(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(EnpoDimensions.CardRadius),
        color = when {
            notification.isRead -> MaterialTheme.colorScheme.surface
            highPriority -> EnpoDesign.colors.attentionContainer
            else -> EnpoDesign.colors.verifiedContainer
        },
        border = BorderStroke(1.dp, EnpoDesign.colors.border),
    ) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Box(Modifier.fillMaxHeight().width(4.dp).background(accent))
            Row(
                modifier = Modifier.weight(1f).padding(EnpoSpacing.Base),
                horizontalArrangement = Arrangement.spacedBy(EnpoSpacing.Md),
                verticalAlignment = Alignment.Top,
            ) {
                if (!notification.isRead) {
                    Box(Modifier.padding(top = 7.dp).size(8.dp).background(accent, CircleShape))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = notification.enpoLocalizedTitle(isArabic),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = if (notification.isRead) FontWeight.SemiBold else FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = notification.enpoLocalizedBody(isArabic),
                        style = MaterialTheme.typography.bodyMedium,
                        color = EnpoDesign.colors.textMuted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = EnpoSpacing.Xs),
                    )
                }
            }
        }
    }
}
