package com.enpo.connect.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.botglobal.mobile.platform.appearance.AppearancePreference
import com.enpo.connect.app.pairing.EnpoDeviceUnpairState
import com.enpo.connect.app.pairing.EnpoPairingState
import com.enpo.connect.app.state.EnpoAppState

@Composable
fun EnpoPairingScreen(
    strings: EnpoStrings,
    isDark: Boolean,
    selectedLanguage: String,
    selectedAppearance: AppearancePreference,
    state: EnpoPairingState,
    unpairState: EnpoDeviceUnpairState,
    onStartPairing: () -> Unit,
    onLanguage: (String) -> Unit,
    onAppearance: (AppearancePreference) -> Unit,
) {
    val busy = state == EnpoPairingState.Scanning ||
        state == EnpoPairingState.Validating ||
        state == EnpoPairingState.Claiming ||
        state == EnpoPairingState.PersistingCredential
    val canRetry = state == EnpoPairingState.Unpaired || state is EnpoPairingState.RecoverableError
    val failed = state is EnpoPairingState.RecoverableError || state is EnpoPairingState.FatalError

    EnpoStandaloneScreen(horizontalAlignment = Alignment.CenterHorizontally) {
        EnpoBrandHeader(isDark)
        Spacer(Modifier.height(EnpoSpacing.Xl))
        EnpoScreenTitle(
            title = strings.pairingTitle,
            supportingText = strings.pairingBody,
        )
        Spacer(Modifier.height(EnpoSpacing.Base))
        PairingScannerIllustration(
            busy = busy,
            failed = failed,
            compact = state != EnpoPairingState.Unpaired,
        )
        Spacer(Modifier.height(EnpoSpacing.Base))

        if (state != EnpoPairingState.Unpaired) {
            EnpoStatusBanner(
                title = if (failed) strings.pairingFailureTitle else strings.deviceState,
                body = strings.pairingStateText(state),
                kind = when {
                    failed -> EnpoStatusKind.Error
                    busy -> EnpoStatusKind.Pending
                    else -> EnpoStatusKind.Neutral
                },
            )
            Spacer(Modifier.height(EnpoSpacing.Base))
        }

        if (unpairState == EnpoDeviceUnpairState.Completed) {
            EnpoStatusBanner(
                title = strings.unpairDevice,
                body = strings.unpairCompleted,
                kind = EnpoStatusKind.Verified,
            )
            Spacer(Modifier.height(EnpoSpacing.Base))
        }

        if (canRetry) {
            EnpoPrimaryButton(
                text = if (state is EnpoPairingState.RecoverableError) strings.retry else strings.scanQr,
                onClick = onStartPairing,
                icon = if (state is EnpoPairingState.RecoverableError) Icons.Default.Replay else Icons.Default.QrCodeScanner,
            )
        }
        if (state == EnpoPairingState.Unpaired) {
            Spacer(Modifier.height(EnpoSpacing.Xl))
            PairingTrustFacts(strings)
        }
        Spacer(Modifier.height(EnpoSpacing.Base))
        PairingPreferenceMenus(
            strings = strings,
            selectedLanguage = selectedLanguage,
            selectedAppearance = selectedAppearance,
            onLanguage = onLanguage,
            onAppearance = onAppearance,
        )
    }
}

@Composable
private fun PairingPreferenceMenus(
    strings: EnpoStrings,
    selectedLanguage: String,
    selectedAppearance: AppearancePreference,
    onLanguage: (String) -> Unit,
    onAppearance: (AppearancePreference) -> Unit,
) {
    var languageExpanded by rememberSaveable { mutableStateOf(false) }
    var appearanceExpanded by rememberSaveable { mutableStateOf(false) }
    val languageValue = if (selectedLanguage == EnpoAppState.ArabicLanguageTag) strings.arabic else strings.english
    val appearanceValue = when (selectedAppearance) {
        AppearancePreference.System -> strings.system
        AppearancePreference.Light -> strings.light
        AppearancePreference.Dark -> strings.dark
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            PairingPreferenceButton(
                icon = Icons.Default.Language,
                contentDescription = "${strings.language}: $languageValue",
                onClick = { languageExpanded = true },
            )
            DropdownMenu(
                expanded = languageExpanded,
                onDismissRequest = { languageExpanded = false },
            ) {
                DropdownMenuItem(
                    text = { Text(strings.arabic) },
                    onClick = {
                        languageExpanded = false
                        onLanguage(EnpoAppState.ArabicLanguageTag)
                    },
                    trailingIcon = {
                        if (selectedLanguage == EnpoAppState.ArabicLanguageTag) {
                            Icon(Icons.Default.Check, contentDescription = null)
                        }
                    },
                )
                DropdownMenuItem(
                    text = { Text(strings.english) },
                    onClick = {
                        languageExpanded = false
                        onLanguage(EnpoAppState.EnglishLanguageTag)
                    },
                    trailingIcon = {
                        if (selectedLanguage == EnpoAppState.EnglishLanguageTag) {
                            Icon(Icons.Default.Check, contentDescription = null)
                        }
                    },
                )
            }
        }
        Spacer(Modifier.size(EnpoSpacing.Md))
        Box {
            PairingPreferenceButton(
                icon = when (selectedAppearance) {
                    AppearancePreference.System -> Icons.Default.BrightnessAuto
                    AppearancePreference.Light -> Icons.Default.LightMode
                    AppearancePreference.Dark -> Icons.Default.DarkMode
                },
                contentDescription = "${strings.appearance}: $appearanceValue",
                onClick = { appearanceExpanded = true },
            )
            DropdownMenu(
                expanded = appearanceExpanded,
                onDismissRequest = { appearanceExpanded = false },
            ) {
                listOf(
                    Triple(strings.system, AppearancePreference.System, Icons.Default.BrightnessAuto),
                    Triple(strings.light, AppearancePreference.Light, Icons.Default.LightMode),
                    Triple(strings.dark, AppearancePreference.Dark, Icons.Default.DarkMode),
                ).forEach { (label, value, icon) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = {
                            appearanceExpanded = false
                            onAppearance(value)
                        },
                        leadingIcon = { Icon(icon, contentDescription = null) },
                        trailingIcon = {
                            if (selectedAppearance == value) Icon(Icons.Default.Check, contentDescription = null)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun PairingPreferenceButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(EnpoDimensions.ControlRadius),
        color = EnpoDesign.colors.quietSurface,
        border = BorderStroke(1.dp, EnpoDesign.colors.border),
    ) {
        IconButton(onClick = onClick) {
            Icon(icon, contentDescription = contentDescription, tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
fun EnpoPairingSuccessScreen(
    strings: EnpoStrings,
    isDark: Boolean,
    onEnter: () -> Unit,
) {
    EnpoStandaloneScreen(horizontalAlignment = Alignment.CenterHorizontally) {
        EnpoBrandHeader(isDark)
        Spacer(Modifier.height(EnpoSpacing.Xxl))
        Surface(
            modifier = Modifier.size(104.dp),
            shape = CircleShape,
            color = EnpoDesign.colors.verifiedContainer,
            contentColor = EnpoDesign.colors.onVerifiedContainer,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    Icons.Default.CheckCircle,
                    contentDescription = null,
                    modifier = Modifier.size(58.dp),
                )
            }
        }
        Spacer(Modifier.height(EnpoSpacing.Xl))
        Text(
            text = strings.pairingSuccessTitle,
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.secondary,
            textAlign = TextAlign.Center,
        )
        Text(
            text = strings.pairingSuccessBody,
            style = MaterialTheme.typography.bodyLarge,
            color = EnpoDesign.colors.textMuted,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = EnpoSpacing.Sm),
        )
        Spacer(Modifier.height(EnpoSpacing.Xl))
        EnpoStatusBanner(
            title = strings.pairedAndSecure,
            body = strings.encryptedAndAvailable,
            kind = EnpoStatusKind.Verified,
            icon = Icons.Default.Lock,
        )
        Spacer(Modifier.height(EnpoSpacing.Xl))
        EnpoPrimaryButton(
            text = strings.continueToApp,
            onClick = onEnter,
            icon = Icons.AutoMirrored.Filled.ArrowForward,
        )
    }
}

@Composable
private fun PairingScannerIllustration(busy: Boolean, failed: Boolean, compact: Boolean) {
    val accent = when {
        failed -> MaterialTheme.colorScheme.error
        busy -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    Surface(
        modifier = Modifier.fillMaxWidth().aspectRatio(if (compact) 2.35f else 1.75f),
        shape = RoundedCornerShape(EnpoDimensions.HeroRadius),
        color = EnpoDesign.colors.quietSurface,
        border = androidx.compose.foundation.BorderStroke(1.dp, EnpoDesign.colors.border),
    ) {
        Box(Modifier.padding(EnpoSpacing.Xl), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxWidth().aspectRatio(if (compact) 2.35f else 1.75f)) {
                val length = size.minDimension * 0.17f
                val inset = size.minDimension * 0.07f
                val right = size.width - inset
                val bottom = size.height - inset
                val stroke = 7.dp.toPx()
                fun corner(horizontalStart: Offset, horizontalEnd: Offset, verticalEnd: Offset) {
                    drawLine(accent, horizontalStart, horizontalEnd, stroke, StrokeCap.Round)
                    drawLine(accent, horizontalStart, verticalEnd, stroke, StrokeCap.Round)
                }
                corner(Offset(inset, inset), Offset(inset + length, inset), Offset(inset, inset + length))
                corner(Offset(right, inset), Offset(right - length, inset), Offset(right, inset + length))
                corner(Offset(inset, bottom), Offset(inset + length, bottom), Offset(inset, bottom - length))
                corner(Offset(right, bottom), Offset(right - length, bottom), Offset(right, bottom - length))
            }
            Surface(
                modifier = Modifier.size(if (compact) 68.dp else 82.dp),
                shape = RoundedCornerShape(EnpoDimensions.CardRadius),
                color = MaterialTheme.colorScheme.surface,
                contentColor = accent,
                shadowElevation = 2.dp,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Default.QrCodeScanner,
                        contentDescription = null,
                        modifier = Modifier.size(if (compact) 38.dp else 46.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PairingTrustFacts(strings: EnpoStrings) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(EnpoSpacing.Sm),
    ) {
        TrustFact(strings.temporaryPairingCode, Icons.Default.Schedule, Modifier.weight(1f))
        TrustFact(strings.singleUsePairingCode, Icons.Default.CheckCircle, Modifier.weight(1f))
        TrustFact(strings.encryptedDeviceData, Icons.Default.Lock, Modifier.weight(1f))
    }
}

@Composable
private fun TrustFact(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier) {
    Column(
        modifier = modifier
            .background(EnpoDesign.colors.quietSurface, RoundedCornerShape(EnpoDimensions.ControlRadius))
            .padding(horizontal = EnpoSpacing.Sm, vertical = EnpoSpacing.Md),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(EnpoSpacing.Sm),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
