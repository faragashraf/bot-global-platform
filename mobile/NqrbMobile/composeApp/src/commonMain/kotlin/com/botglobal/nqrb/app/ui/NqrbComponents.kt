package com.botglobal.nqrb.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import org.jetbrains.compose.resources.painterResource
import com.botglobal.nqrb.resources.Res
import com.botglobal.nqrb.resources.nqrb_brand
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.botglobal.nqrb.app.state.NqrbDestination

/** One inset owner. The navigation surface paints to the edge, its controls consume the inset. */
@Composable
internal fun NqrbScreenScaffold(
    topBar: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    rail: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    val colors = LocalNqrbColors.current
    BoxWithConstraints(Modifier.fillMaxSize().background(colors.background)) {
        val expanded = maxWidth >= NqrbLayout.ExpandedWidth
        Row(Modifier.fillMaxSize()) {
            if (expanded) rail()
            Scaffold(
                modifier = Modifier.weight(1f),
                containerColor = colors.background,
                contentColor = colors.textPrimary,
                contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
                topBar = topBar,
                bottomBar = { if (!expanded) bottomBar() },
            ) { padding ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    Box(Modifier.widthIn(max = NqrbLayout.ContentMaxWidth).fillMaxSize()) { content(padding) }
                }
            }
        }
    }
}

internal data class NqrbNavigationItem(val destination: NqrbDestination, val glyph: NqrbGlyph, val label: String, val count: Int = 0)

@Composable
internal fun NqrbPrimaryNavigation(
    items: List<NqrbNavigationItem>, current: NqrbDestination, expanded: Boolean,
    onSelect: (NqrbDestination) -> Unit,
) {
    val colors = LocalNqrbColors.current
    @Composable fun itemIcon(item: NqrbNavigationItem) {
        BadgedBox(badge = { if (item.count > 0) Badge { Text(if (item.count > 99) "99+" else item.count.toString()) } }) {
            NqrbIcon(item.glyph, null, if (current == item.destination) colors.accent else colors.textSecondary, Modifier.size(24.dp))
        }
    }
    if (expanded) {
        NavigationRail(containerColor = colors.surface, modifier = Modifier.fillMaxHeight().windowInsetsPadding(
            WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Start + WindowInsetsSides.Vertical),
        ).verticalScroll(rememberScrollState())) {
            Spacer(Modifier.height(NqrbSpacing.Lg))
            BrandMark(Modifier.size(56.dp))
            Spacer(Modifier.height(NqrbSpacing.Lg))
            items.forEach { item ->
                NavigationRailItem(selected = current == item.destination, onClick = { onSelect(item.destination) },
                    icon = { itemIcon(item) }, label = { Text(item.label, textAlign = TextAlign.Center) },
                    modifier = Modifier.padding(vertical = NqrbSpacing.Xs))
            }
        }
    } else {
        Surface(color = colors.surface) {
            Row(Modifier.fillMaxWidth().windowInsetsPadding(
                WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
            ).padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                items.forEach { item ->
                    val selected = current == item.destination
                    Column(Modifier.weight(1f).heightIn(min = 56.dp)
                        .selectable(selected, role = Role.Tab, onClick = { onSelect(item.destination) })
                        .padding(horizontal = 2.dp, vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        itemIcon(item)
                        Text(item.label, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium,
                            color = if (selected) colors.accent else colors.textSecondary,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                    }
                }
            }
        }
    }
}

@Composable
internal fun NqrbAvatar(name: String, modifier: Modifier = Modifier, size: androidx.compose.ui.unit.Dp = 48.dp) {
    val colors = LocalNqrbColors.current
    Box(modifier.size(size).background(colors.accentSoft, CircleShape), contentAlignment = Alignment.Center) {
        Text(name.trim().take(1).uppercase(), style = MaterialTheme.typography.titleLarge,
            color = colors.accent, fontWeight = FontWeight.Bold)
    }
}

@Composable
internal fun NqrbPersonRow(
    name: String, preview: String, time: String?, unread: Int, unreadLabel: String,
    presence: String?, online: Boolean, chatLabel: String, callLabel: String, canCall: Boolean,
    onChat: () -> Unit, onCall: () -> Unit,
) {
    val colors = LocalNqrbColors.current
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = NqrbSpacing.Sm), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NqrbSpacing.Sm)) {
            Row(Modifier.weight(1f).heightIn(min = 64.dp).clickable(role = Role.Button, onClickLabel = chatLabel, onClick = onChat)
                .padding(vertical = NqrbSpacing.Xs), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NqrbSpacing.Md)) {
                NqrbAvatar(name)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(name, style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
                    if (!presence.isNullOrBlank()) Text(presence, style = MaterialTheme.typography.labelMedium,
                        color = if (online) colors.presenceOnline else colors.textSecondary)
                    Text(preview, style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary, maxLines = 2)
                    if (!time.isNullOrBlank()) Text(time, style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                NqrbUnreadBadge(unread, unreadLabel)
                NqrbCallIconButton(callLabel, canCall, onClick = onCall)
            }
        }
        HorizontalDivider(color = colors.border.copy(alpha = .65f))
    }
}

@Composable
internal fun NqrbStatePane(title: String, body: String, modifier: Modifier = Modifier,
    action: String? = null, onAction: (() -> Unit)? = null) {
    val colors = LocalNqrbColors.current
    Column(modifier.padding(NqrbSpacing.Lg), verticalArrangement = Arrangement.spacedBy(NqrbSpacing.Sm)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
        Text(body, style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
        if (action != null && onAction != null) TextButton(onClick = onAction, modifier = Modifier.heightIn(min = 48.dp)) { Text(action) }
    }
}

@Composable
internal fun NqrbAppBar(title: String, backLabel: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val colors = LocalNqrbColors.current
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) { NqrbIcon(NqrbGlyph.Back, backLabel, colors.accent, Modifier.size(24.dp)) }
        Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, color = colors.textPrimary)
    }
}

@Composable
internal fun NqrbSettingsSection(title: String, glyph: NqrbGlyph, content: @Composable () -> Unit) {
    val colors = LocalNqrbColors.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NqrbSpacing.Md)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NqrbSpacing.Sm)) {
            NqrbIcon(glyph, null, colors.accent, Modifier.size(24.dp))
            Text(title, style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
        }
        Surface(color = colors.surface, shape = MaterialTheme.shapes.medium) {
            Column(Modifier.fillMaxWidth().padding(NqrbSpacing.Md), verticalArrangement = Arrangement.spacedBy(NqrbSpacing.Md)) { content() }
        }
    }
}

/** The original app icon is shared unchanged by both native hosts. */
@Composable
internal fun BrandMark(modifier: Modifier = Modifier) {
    Image(
        painter = painterResource(Res.drawable.nqrb_brand),
        contentDescription = null,
        modifier = modifier.clip(MaterialTheme.shapes.small),
        contentScale = ContentScale.Fit,
    )
}
