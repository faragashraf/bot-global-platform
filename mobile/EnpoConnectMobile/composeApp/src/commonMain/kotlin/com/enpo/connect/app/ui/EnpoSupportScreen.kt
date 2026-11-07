package com.enpo.connect.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import com.enpo.connect.app.state.EnpoSupportIdentity

@Composable
fun EnpoSupportScreen(
    strings: EnpoStrings,
    supportIdentity: EnpoSupportIdentity?,
    versionName: String,
    onBack: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val supportId = supportIdentity?.associationId
    var revealed by rememberSaveable(supportId) { mutableStateOf(false) }
    var copied by rememberSaveable(supportId) { mutableStateOf(false) }
    val displayedSupportId = remember(supportId, revealed) {
        when {
            supportId == null -> strings.supportUnavailable
            revealed -> supportId
            else -> supportId.maskedSupportId()
        }
    }

    EnpoStandaloneScreen(contentKey = "support") {
        EnpoTopBar(strings.helpAndSupport, strings.back, onBack)
        Spacer(Modifier.height(EnpoSpacing.Base))
        EnpoScreenTitle(strings.helpAndSupport, strings.supportScreenBody)
        Spacer(Modifier.height(EnpoSpacing.Xl))
        EnpoSectionSurface {
            Column(
                modifier = Modifier.fillMaxWidth().padding(EnpoSpacing.Base),
                verticalArrangement = Arrangement.spacedBy(EnpoSpacing.Md),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EnpoSpacing.Sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text(strings.supportId, style = MaterialTheme.typography.titleMedium)
                }
                Text(
                    text = displayedSupportId,
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontFamily = FontFamily.Monospace,
                        textDirection = TextDirection.Ltr,
                    ),
                    color = if (supportId == null) EnpoDesign.colors.textMuted else MaterialTheme.colorScheme.secondary,
                )
                if (supportId != null) {
                    EnpoSecondaryButton(
                        text = if (revealed) strings.hideSupportId else strings.showSupportId,
                        onClick = { revealed = !revealed },
                        icon = if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    )
                    EnpoPrimaryButton(
                        text = if (copied) strings.supportIdCopied else strings.copySupportId,
                        onClick = {
                            clipboard.setText(AnnotatedString(supportId))
                            copied = true
                        },
                        icon = if (copied) Icons.Default.CheckCircle else Icons.Default.ContentCopy,
                    )
                }
            }
        }
        Spacer(Modifier.height(EnpoSpacing.Base))
        EnpoStatusBanner(
            title = strings.supportIdDisclaimerTitle,
            body = strings.supportIdDisclaimerBody,
            kind = EnpoStatusKind.Verified,
            icon = Icons.Default.Security,
        )
        Spacer(Modifier.height(EnpoSpacing.Base))
        EnpoStatusBanner(
            title = strings.supportTechnicalDetails,
            body = strings.supportTechnicalDetailsBody(
                environment = supportIdentity?.environment,
                versionName = versionName,
            ),
            kind = EnpoStatusKind.Neutral,
            icon = Icons.Default.Info,
        )
    }
}

internal fun String.maskedSupportId(): String = when {
    length <= 12 -> "••••••••"
    else -> take(6) + "••••••••" + takeLast(6)
}
