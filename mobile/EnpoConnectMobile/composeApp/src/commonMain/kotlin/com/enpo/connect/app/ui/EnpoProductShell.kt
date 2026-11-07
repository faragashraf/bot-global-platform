package com.enpo.connect.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.enpo.connect.app.state.EnpoStartupAnimationSpec
import com.enpo.connect.app.state.EnpoStartupBranding
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class EnpoPairedTab {
    Home,
    Settings,
    Notifications,
}

@Composable
fun EnpoSplash(strings: EnpoStrings) {
    val density = LocalDensity.current
    val travel = with(density) { EnpoStartupAnimationSpec.LogoTravelDp.dp.toPx() }
    val organizationX = androidx.compose.runtime.remember {
        Animatable(travel * EnpoStartupAnimationSpec.EgyptPostInitialTranslationMultiplier)
    }
    val connectX = androidx.compose.runtime.remember {
        Animatable(travel * EnpoStartupAnimationSpec.ConnectInitialTranslationMultiplier)
    }
    val brandAlpha = androidx.compose.runtime.remember { Animatable(0f) }
    val dividerAlpha = androidx.compose.runtime.remember { Animatable(0f) }
    val loadingAlpha = androidx.compose.runtime.remember { Animatable(0f) }
    val sceneScale = androidx.compose.runtime.remember { Animatable(1.045f) }

    LaunchedEffect(Unit) {
        coroutineScope {
            launch {
                organizationX.animateTo(
                    0f,
                    tween(
                        durationMillis = EnpoStartupAnimationSpec.LogoTravelDurationMillis,
                        easing = FastOutSlowInEasing,
                    ),
                )
            }
            launch {
                connectX.animateTo(
                    0f,
                    tween(
                        durationMillis = EnpoStartupAnimationSpec.LogoTravelDurationMillis,
                        easing = FastOutSlowInEasing,
                    ),
                )
            }
            launch {
                brandAlpha.animateTo(
                    1f,
                    tween(durationMillis = EnpoStartupAnimationSpec.BrandFadeDurationMillis),
                )
            }
            launch {
                sceneScale.animateTo(
                    1f,
                    tween(
                        durationMillis = EnpoStartupAnimationSpec.BackgroundScaleDurationMillis,
                        easing = FastOutSlowInEasing,
                    ),
                )
            }
        }

        delay(EnpoStartupAnimationSpec.SecondaryRevealDelayMillis)
        coroutineScope {
            launch {
                dividerAlpha.animateTo(
                    1f,
                    tween(durationMillis = EnpoStartupAnimationSpec.DividerFadeDurationMillis),
                )
            }
            launch {
                loadingAlpha.animateTo(
                    1f,
                    tween(durationMillis = EnpoStartupAnimationSpec.LoadingFadeDurationMillis),
                )
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF050D11)),
    ) {
        Image(
            painter = enpoArtworkPainter(EnpoArtwork.SplashCinematicBackground),
            contentDescription = null,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = sceneScale.value
                    scaleY = sceneScale.value
                },
            contentScale = ContentScale.Crop,
        )
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(
                modifier = Modifier
                    .align(Alignment.Center)
                    .fillMaxWidth()
                    .heightIn(max = 148.dp)
                    .padding(horizontal = 24.dp)
                    .graphicsLayer { translationY = -235f },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    painter = enpoArtworkPainter(EnpoArtwork.ConnectLogoDark),
                    contentDescription = EnpoStartupBranding.Connect,
                    modifier = Modifier
                        .weight(2.2f)
                        .fillMaxHeight()
                        .padding(vertical = 18.dp)
                        .graphicsLayer {
                            translationX = connectX.value
                            alpha = brandAlpha.value
                        },
                    contentScale = ContentScale.Fit,
                )
                Spacer(Modifier.width(12.dp))
                Box(
                    Modifier
                        .width(1.dp)
                        .height(124.dp)
                        .alpha(dividerAlpha.value)
                        .background(Color(0xFF4FE0A4).copy(alpha = .78f)),
                )
                Spacer(Modifier.width(12.dp))
                Image(
                    painter = enpoArtworkPainter(EnpoArtwork.OrganizationLogoDark),
                    contentDescription = EnpoStartupBranding.EgyptPost,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .graphicsLayer {
                            translationX = organizationX.value
                            alpha = brandAlpha.value
                        },
                    contentScale = ContentScale.Fit,
                )
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 68.dp)
                .alpha(loadingAlpha.value),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(42.dp),
                color = Color(0xFF40D89A),
                trackColor = Color.White.copy(alpha = .14f),
                strokeWidth = 3.dp,
            )
            Spacer(Modifier.height(16.dp))
            Text(strings.loading, color = Color.White.copy(alpha = .88f), fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
fun EnpoBrandHeader(isDark: Boolean) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(
            modifier = Modifier.fillMaxWidth().height(72.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(
                painter = enpoArtworkPainter(
                    if (isDark) EnpoArtwork.ConnectLogoDark else EnpoArtwork.ConnectLogoLight,
                ),
                contentDescription = "Connect",
                modifier = Modifier.weight(2.2f).fillMaxHeight().padding(vertical = 6.dp),
                contentScale = ContentScale.Fit,
            )
            Box(
                Modifier
                    .padding(horizontal = 12.dp)
                    .width(1.dp)
                    .height(48.dp)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = .55f)),
            )
            Image(
                painter = enpoArtworkPainter(
                    if (isDark) {
                        EnpoArtwork.OrganizationLogoDark
                    } else {
                        EnpoArtwork.OrganizationLogoLight
                    },
                ),
                contentDescription = "Egypt Post",
                modifier = Modifier.weight(1f).fillMaxHeight().padding(vertical = 6.dp),
                contentScale = ContentScale.Fit,
            )
        }
    }
}

@Composable
fun EnpoPairedScreen(
    strings: EnpoStrings,
    selectedTab: EnpoPairedTab?,
    unreadNotificationCount: Int,
    onHome: () -> Unit,
    onSettings: () -> Unit,
    onNotifications: () -> Unit,
    contentKey: Any? = selectedTab,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scrollState = remember(contentKey) { ScrollState(0) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = EnpoDimensions.ContentMaxWidth)
                    .verticalScroll(scrollState)
                    .padding(
                        horizontal = EnpoDimensions.ScreenHorizontalPadding,
                        vertical = EnpoSpacing.Base,
                    ),
                content = content,
            )
        }
        EnpoBottomBar(
            strings = strings,
            selectedTab = selectedTab,
            unreadNotificationCount = unreadNotificationCount,
            onHome = onHome,
            onSettings = onSettings,
            onNotifications = onNotifications,
        )
    }
}

@Composable
fun EnpoPairedLazyScreen(
    strings: EnpoStrings,
    selectedTab: EnpoPairedTab?,
    unreadNotificationCount: Int,
    onHome: () -> Unit,
    onSettings: () -> Unit,
    onNotifications: () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth()
                    .widthIn(max = EnpoDimensions.ContentMaxWidth),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    horizontal = EnpoDimensions.ScreenHorizontalPadding,
                    vertical = EnpoSpacing.Base,
                ),
                content = content,
            )
        }
        EnpoBottomBar(
            strings = strings,
            selectedTab = selectedTab,
            unreadNotificationCount = unreadNotificationCount,
            onHome = onHome,
            onSettings = onSettings,
            onNotifications = onNotifications,
        )
    }
}

@Composable
private fun EnpoBottomBar(
    strings: EnpoStrings,
    selectedTab: EnpoPairedTab?,
    unreadNotificationCount: Int,
    onHome: () -> Unit,
    onSettings: () -> Unit,
    onNotifications: () -> Unit,
) {
    val navigationColors = NavigationBarItemDefaults.colors(
        selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
        selectedTextColor = MaterialTheme.colorScheme.secondary,
        indicatorColor = MaterialTheme.colorScheme.primaryContainer,
        unselectedIconColor = EnpoDesign.colors.textMuted,
        unselectedTextColor = EnpoDesign.colors.textMuted,
    )
    NavigationBar {
        NavigationBarItem(
            selected = selectedTab == EnpoPairedTab.Home,
            onClick = onHome,
            colors = navigationColors,
            icon = { Icon(Icons.Default.Home, contentDescription = strings.home) },
            label = { Text(strings.home, maxLines = 1) },
        )
        NavigationBarItem(
            selected = selectedTab == EnpoPairedTab.Notifications,
            onClick = onNotifications,
            colors = navigationColors,
            icon = {
                BadgedBox(
                    badge = {
                        if (unreadNotificationCount > 0) {
                            Badge { Text(unreadNotificationCount.coerceAtMost(99).toString()) }
                        }
                    },
                ) {
                    Icon(Icons.Default.Notifications, contentDescription = strings.notifications)
                }
            },
            label = { Text(strings.notifications, maxLines = 1) },
        )
        NavigationBarItem(
            selected = selectedTab == EnpoPairedTab.Settings,
            onClick = onSettings,
            colors = navigationColors,
            icon = { Icon(Icons.Default.Settings, contentDescription = strings.settings) },
            label = { Text(strings.settings, maxLines = 1) },
        )
    }
}
