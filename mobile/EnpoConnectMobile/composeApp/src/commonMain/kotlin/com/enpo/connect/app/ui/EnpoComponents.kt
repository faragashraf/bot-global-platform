package com.enpo.connect.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

enum class EnpoStatusKind {
    Verified,
    Attention,
    Error,
    Pending,
    Neutral,
}

@Composable
fun EnpoScreenTitle(
    title: String,
    supportingText: String? = null,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.semantics { heading() },
        )
        supportingText?.takeIf(String::isNotBlank)?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodyMedium,
                color = EnpoDesign.colors.textMuted,
                modifier = Modifier.padding(top = EnpoSpacing.Sm),
            )
        }
    }
}

@Composable
fun EnpoPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().heightIn(min = EnpoDimensions.MinimumTouchTarget),
        shape = RoundedCornerShape(EnpoDimensions.ControlRadius),
        contentPadding = ButtonDefaults.ContentPadding,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(EnpoSpacing.Sm))
        }
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun EnpoSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    destructive: Boolean = false,
) {
    val contentColor = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().heightIn(min = EnpoDimensions.MinimumTouchTarget),
        shape = RoundedCornerShape(EnpoDimensions.ControlRadius),
        border = BorderStroke(1.dp, if (enabled) contentColor else MaterialTheme.colorScheme.outlineVariant),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = contentColor),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(EnpoSpacing.Sm))
        }
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun EnpoStatusBanner(
    title: String,
    body: String,
    kind: EnpoStatusKind,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    val colors = statusColors(kind)
    val statusIcon = icon ?: when (kind) {
        EnpoStatusKind.Verified -> Icons.Default.CheckCircle
        EnpoStatusKind.Attention -> Icons.Default.Warning
        EnpoStatusKind.Error -> Icons.Default.Error
        EnpoStatusKind.Pending -> Icons.Default.Schedule
        EnpoStatusKind.Neutral -> Icons.Default.Info
    }
    Surface(
        modifier = modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        shape = RoundedCornerShape(EnpoDimensions.HeroRadius),
        color = colors.container,
        contentColor = colors.content,
    ) {
        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .width(5.dp)
                    .background(colors.rail),
            )
            Row(
                modifier = Modifier.weight(1f).padding(EnpoSpacing.Lg),
                horizontalArrangement = Arrangement.spacedBy(EnpoSpacing.Md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(EnpoDimensions.ControlRadius),
                    color = colors.iconContainer,
                    contentColor = colors.content,
                ) {
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        Icon(statusIcon, contentDescription = null, modifier = Modifier.size(26.dp))
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleLarge)
                    Text(
                        body,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.content.copy(alpha = 0.82f),
                        modifier = Modifier.padding(top = EnpoSpacing.Xs),
                    )
                }
            }
        }
    }
}

@Composable
fun EnpoSettingsRow(
    title: String,
    supportingText: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    value: String? = null,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().heightIn(min = 72.dp).semantics(mergeDescendants = true) {
            role = Role.Button
        },
        color = Color.Transparent,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = EnpoSpacing.Base, vertical = EnpoSpacing.Md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(EnpoSpacing.Md),
        ) {
            Surface(
                shape = RoundedCornerShape(EnpoDimensions.ControlRadius),
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(23.dp))
                }
            }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                value?.takeIf(String::isNotBlank)?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.padding(top = EnpoSpacing.Xs),
                    )
                }
                Text(
                    supportingText,
                    style = MaterialTheme.typography.bodySmall,
                    color = EnpoDesign.colors.textMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = EnpoSpacing.Xs),
                )
            }
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
fun EnpoSectionSurface(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(EnpoDimensions.CardRadius),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, EnpoDesign.colors.border),
        content = content,
    )
}

@Composable
fun EnpoTopBar(
    title: String,
    backDescription: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = backDescription)
        }
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.secondary,
        )
        Spacer(Modifier.size(48.dp))
    }
}

@Composable
fun EnpoStandaloneScreen(
    modifier: Modifier = Modifier,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    scrollable: Boolean = true,
    contentKey: Any? = Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        val contentModifier = Modifier
            .fillMaxWidth()
            .widthIn(max = EnpoDimensions.ContentMaxWidth)
        val scrollState = remember(contentKey) { ScrollState(0) }
        Column(
            modifier = (if (scrollable) {
                contentModifier.verticalScroll(scrollState)
            } else {
                contentModifier
            }).padding(
                horizontal = EnpoDimensions.ScreenHorizontalPadding,
                vertical = EnpoSpacing.Base,
            ),
            horizontalAlignment = horizontalAlignment,
            content = content,
        )
    }
}

private data class EnpoStatusColors(
    val container: Color,
    val content: Color,
    val rail: Color,
    val iconContainer: Color,
)

@Composable
private fun statusColors(kind: EnpoStatusKind): EnpoStatusColors = when (kind) {
    EnpoStatusKind.Verified -> EnpoStatusColors(
        EnpoDesign.colors.verifiedContainer,
        EnpoDesign.colors.onVerifiedContainer,
        MaterialTheme.colorScheme.primary,
        MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
    )
    EnpoStatusKind.Attention -> EnpoStatusColors(
        EnpoDesign.colors.attentionContainer,
        EnpoDesign.colors.onAttentionContainer,
        MaterialTheme.colorScheme.tertiary,
        MaterialTheme.colorScheme.tertiary.copy(alpha = 0.14f),
    )
    EnpoStatusKind.Error -> EnpoStatusColors(
        MaterialTheme.colorScheme.errorContainer,
        MaterialTheme.colorScheme.onErrorContainer,
        MaterialTheme.colorScheme.error,
        MaterialTheme.colorScheme.error.copy(alpha = 0.12f),
    )
    EnpoStatusKind.Pending -> EnpoStatusColors(
        EnpoDesign.colors.institutionalContainer,
        EnpoDesign.colors.onInstitutionalContainer,
        MaterialTheme.colorScheme.secondary,
        MaterialTheme.colorScheme.secondary.copy(alpha = 0.12f),
    )
    EnpoStatusKind.Neutral -> EnpoStatusColors(
        EnpoDesign.colors.quietSurface,
        MaterialTheme.colorScheme.onSurface,
        MaterialTheme.colorScheme.outline,
        MaterialTheme.colorScheme.outline.copy(alpha = 0.12f),
    )
}
