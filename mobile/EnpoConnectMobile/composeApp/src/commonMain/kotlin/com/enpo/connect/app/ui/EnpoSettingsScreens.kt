package com.enpo.connect.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PhonelinkLock
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.SupportAgent
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import com.enpo.connect.app.notifications.EnpoNotificationSound
import com.enpo.connect.app.pairing.EnpoDeviceUnpairState
import com.enpo.connect.app.state.EnpoBootstrapState
import com.enpo.connect.app.state.EnpoDestination

@Composable
fun EnpoSettingsScreen(
    strings: EnpoStrings,
    unreadCount: Int,
    languageValue: String,
    appearanceValue: String,
    onHome: () -> Unit,
    onOpenNotifications: () -> Unit,
    onOpen: (EnpoDestination) -> Unit,
    onSettings: () -> Unit,
) {
    EnpoPairedScreen(strings, EnpoPairedTab.Settings, unreadCount, onHome, onSettings, onOpenNotifications) {
        EnpoScreenTitle(strings.settings, strings.settingsBody)
        Spacer(Modifier.height(EnpoSpacing.Xl))
        SettingsGroup(strings.appearanceAndLanguage) {
            EnpoSettingsRow(strings.language, strings.languageSettingBody, Icons.Default.Language, { onOpen(EnpoDestination.Language) }, value = languageValue)
            HorizontalDivider(color = EnpoDesign.colors.border)
            EnpoSettingsRow(strings.appearance, strings.appearanceSettingBody, Icons.Default.DarkMode, { onOpen(EnpoDestination.Theme) }, value = appearanceValue)
        }
        Spacer(Modifier.height(EnpoSpacing.Xl))
        SettingsGroup(strings.deviceAndPairing) {
            EnpoSettingsRow(strings.deviceStatus, strings.deviceStatusSettingBody, Icons.Default.Smartphone, { onOpen(EnpoDestination.DeviceStatus) })
            HorizontalDivider(color = EnpoDesign.colors.border)
            EnpoSettingsRow(strings.pairingInformation, strings.pairingSettingBody, Icons.Default.Link, { onOpen(EnpoDestination.PairingInfo) })
        }
        Spacer(Modifier.height(EnpoSpacing.Xl))
        SettingsGroup(strings.notifications) {
            EnpoSettingsRow(strings.notificationSettings, strings.notificationPermissionBody, Icons.Default.Notifications, { onOpen(EnpoDestination.NotificationSettings) })
        }
        Spacer(Modifier.height(EnpoSpacing.Xl))
        SettingsGroup(strings.helpAndSupport) {
            EnpoSettingsRow(strings.helpAndSupport, strings.supportSettingBody, Icons.Default.SupportAgent, { onOpen(EnpoDestination.Support) })
        }
        Spacer(Modifier.height(EnpoSpacing.Xl))
        SettingsGroup(strings.about) {
            EnpoSettingsRow(strings.about, strings.aboutSettingBody, Icons.Default.Info, { onOpen(EnpoDestination.About) })
        }
    }
}

@Composable
fun EnpoNotificationSettingsScreen(
    strings: EnpoStrings,
    enabled: Boolean,
    selectedSound: EnpoNotificationSound,
    onEnabled: (Boolean) -> Unit,
    onSound: (EnpoNotificationSound) -> Unit,
    onBack: () -> Unit,
) {
    EnpoStandaloneScreen(scrollable = true, contentKey = "notification-settings") {
        EnpoTopBar(strings.notificationSettings, strings.back, onBack)
        Spacer(Modifier.height(EnpoSpacing.Base))
        EnpoSectionSurface {
            Row(
                modifier = Modifier.fillMaxWidth().padding(EnpoSpacing.Base),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(EnpoSpacing.Md),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(strings.enableNotifications, style = MaterialTheme.typography.titleMedium)
                    Text(strings.enableNotificationsBody, style = MaterialTheme.typography.bodySmall, color = EnpoDesign.colors.textMuted)
                }
                Switch(checked = enabled, onCheckedChange = onEnabled)
            }
        }
        Spacer(Modifier.height(EnpoSpacing.Xl))
        EnpoScreenTitle(strings.enpoSounds, strings.notificationSoundBody)
        Spacer(Modifier.height(EnpoSpacing.Md))
        EnpoSectionSurface {
            Column {
                EnpoNotificationSound.entries.forEachIndexed { index, sound ->
                    Surface(onClick = { onSound(sound) }, color = MaterialTheme.colorScheme.surface) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = EnpoSpacing.Base, vertical = EnpoSpacing.Md),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            androidx.compose.material3.Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text(strings.notificationSoundLabel(sound), modifier = Modifier.weight(1f).padding(horizontal = EnpoSpacing.Md))
                            RadioButton(selected = sound == selectedSound, onClick = { onSound(sound) })
                        }
                    }
                    if (index < EnpoNotificationSound.entries.lastIndex) HorizontalDivider(color = EnpoDesign.colors.border)
                }
            }
        }
    }
}

@Composable
fun EnpoDeviceStatusScreen(strings: EnpoStrings, state: EnpoBootstrapState, onBack: () -> Unit) {
    EnpoStandaloneScreen {
        EnpoTopBar(strings.deviceStatus, strings.back, onBack)
        Spacer(Modifier.height(EnpoSpacing.Base))
        EnpoStatusBanner(
            title = strings.deviceState,
            body = strings.deviceStateText(state),
            kind = if (state == EnpoBootstrapState.DeviceCredentialAvailable) EnpoStatusKind.Verified else EnpoStatusKind.Attention,
            icon = Icons.Default.PhonelinkLock,
        )
        Spacer(Modifier.height(EnpoSpacing.Base))
        EnpoStatusBanner(
            title = strings.credentialStorage,
            body = if (state == EnpoBootstrapState.DeviceCredentialAvailable) strings.encryptedAndAvailable else strings.credentialUnreadable,
            kind = if (state == EnpoBootstrapState.DeviceCredentialAvailable) EnpoStatusKind.Verified else EnpoStatusKind.Error,
            icon = Icons.Default.Lock,
        )
    }
}

@Composable
fun EnpoPairingInfoScreen(
    strings: EnpoStrings,
    state: EnpoBootstrapState,
    unpairState: EnpoDeviceUnpairState,
    onUnpair: () -> Unit,
    onBack: () -> Unit,
) {
    var confirmUnpair by rememberSaveable { mutableStateOf(false) }
    val working = unpairState == EnpoDeviceUnpairState.Working
    EnpoStandaloneScreen(scrollable = true, contentKey = "pairing-information") {
        EnpoTopBar(strings.pairingInformation, strings.back, onBack)
        Spacer(Modifier.height(EnpoSpacing.Base))
        EnpoStatusBanner(
            strings.deviceState,
            if (state == EnpoBootstrapState.DeviceCredentialAvailable) strings.productionPublicService else strings.unpaired,
            if (state == EnpoBootstrapState.DeviceCredentialAvailable) EnpoStatusKind.Verified else EnpoStatusKind.Attention,
            icon = Icons.Default.Smartphone,
        )
        Spacer(Modifier.height(EnpoSpacing.Xl))
        EnpoScreenTitle(strings.pairingProtectionTitle, strings.securityBody)
        Spacer(Modifier.height(EnpoSpacing.Md))
        SecurityFact(strings.credentialStorage, strings.encryptedAndAvailable, Icons.Default.Lock)
        Spacer(Modifier.height(EnpoSpacing.Sm))
        SecurityFact(strings.pairingMode, strings.pairingCodeProtection, Icons.Default.Link)
        Spacer(Modifier.height(EnpoSpacing.Sm))
        SecurityFact(strings.security, strings.pairingServerProtection, Icons.Default.Security)

        if (state == EnpoBootstrapState.DeviceCredentialAvailable) {
            Spacer(Modifier.height(EnpoSpacing.Xl))
            EnpoSecondaryButton(
                text = if (working) strings.unpairWorking else strings.unpairDevice,
                onClick = { confirmUnpair = true },
                enabled = !working,
                destructive = true,
            )
        }
        val failure = when (unpairState) {
            EnpoDeviceUnpairState.ServiceUnavailable -> strings.unpairServiceUnavailable
            EnpoDeviceUnpairState.LocalCleanupFailed -> strings.unpairLocalCleanupFailed
            EnpoDeviceUnpairState.CredentialUnreadable -> strings.unpairCredentialUnreadable
            else -> null
        }
        if (failure != null) {
            Spacer(Modifier.height(EnpoSpacing.Md))
            EnpoStatusBanner(strings.unpairFailureTitle, failure, EnpoStatusKind.Error)
        }
    }
    if (confirmUnpair) {
        AlertDialog(
            onDismissRequest = { confirmUnpair = false },
            title = { Text(strings.unpairConfirmTitle) },
            text = { Text(strings.unpairConfirmBody) },
            confirmButton = {
                TextButton(onClick = { confirmUnpair = false; onUnpair() }) {
                    Text(strings.unpairDevice, color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmUnpair = false }) { Text(strings.unpairCancel) } },
        )
    }
}

@Composable
fun <Value> EnpoSelectionScreen(
    title: String,
    options: List<Pair<String, Value>>,
    selected: Value,
    onSelect: (Value) -> Unit,
    strings: EnpoStrings,
    onBack: () -> Unit,
) {
    EnpoStandaloneScreen {
        EnpoTopBar(title, strings.back, onBack)
        Spacer(Modifier.height(EnpoSpacing.Base))
        EnpoSectionSurface {
            Column {
                options.forEachIndexed { index, (label, value) ->
                    Surface(onClick = { onSelect(value) }, color = MaterialTheme.colorScheme.surface) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = EnpoSpacing.Base, vertical = EnpoSpacing.Md),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            RadioButton(selected = value == selected, onClick = { onSelect(value) })
                        }
                    }
                    if (index < options.lastIndex) HorizontalDivider(color = EnpoDesign.colors.border)
                }
            }
        }
    }
}

@Composable
fun EnpoAboutScreen(strings: EnpoStrings, isDark: Boolean, versionName: String, onBack: () -> Unit) {
    EnpoStandaloneScreen(horizontalAlignment = Alignment.CenterHorizontally) {
        EnpoTopBar(strings.about, strings.back, onBack)
        Spacer(Modifier.height(EnpoSpacing.Xl))
        EnpoBrandHeader(isDark)
        Spacer(Modifier.height(EnpoSpacing.Xl))
        Text(strings.foundationTitle, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.secondary)
        Text(strings.foundationBody, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium, color = EnpoDesign.colors.textMuted, modifier = Modifier.padding(top = EnpoSpacing.Sm))
        Spacer(Modifier.height(EnpoSpacing.Xl))
        EnpoStatusBanner(strings.version, versionName.ifBlank { "-" }, EnpoStatusKind.Neutral, icon = Icons.Default.Info)
    }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable () -> Unit) {
    Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.secondary)
    Spacer(Modifier.height(EnpoSpacing.Sm))
    EnpoSectionSurface { Column { content() } }
}

@Composable
private fun SecurityFact(title: String, body: String, icon: ImageVector) {
    EnpoStatusBanner(title, body, EnpoStatusKind.Neutral, icon = icon)
}

private fun EnpoStrings.notificationSoundLabel(sound: EnpoNotificationSound): String = when (sound) {
    EnpoNotificationSound.Classic -> soundClassic
    EnpoNotificationSound.Soft -> soundSoft
    EnpoNotificationSound.Alert -> soundAlert
    EnpoNotificationSound.Chime -> soundChime
    EnpoNotificationSound.Bell -> soundBell
    EnpoNotificationSound.Ping -> soundPing
}
