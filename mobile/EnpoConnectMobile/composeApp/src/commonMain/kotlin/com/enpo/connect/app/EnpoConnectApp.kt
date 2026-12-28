package com.enpo.connect.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.botglobal.mobile.platform.appearance.AppearancePreference
import com.botglobal.mobile.platform.appearance.ResolvedAppearance
import com.botglobal.mobile.platform.localization.ContentDirection
import com.botglobal.mobile.platform.notifications.InMemoryNotificationInbox
import com.botglobal.mobile.platform.notifications.InMemoryMobileDeviceCredentialVault
import com.botglobal.mobile.platform.notifications.NotificationInbox
import com.botglobal.mobile.platform.notifications.PushRegistrationOutcome
import com.botglobal.mobile.platform.notifications.SemanticNotification
import com.botglobal.mobile.platform.notifications.isSemanticNotificationId
import com.botglobal.mobile.platform.preferences.InMemoryPreferenceStore
import com.botglobal.mobile.platform.preferences.PreferenceStore
import com.botglobal.mobile.platform.reviews.ReviewCoordinator
import com.botglobal.mobile.platform.reviews.RatingInvitationCoordinator
import com.enpo.connect.app.network.EnpoNetworkConfiguration
import com.enpo.connect.app.notifications.EnpoNotificationPermissionRequester
import com.enpo.connect.app.notifications.EnpoNotificationSound
import com.enpo.connect.app.notifications.NoOpNotificationPermissionRequester
import com.enpo.connect.app.pairing.EnpoPairingCoordinator
import com.enpo.connect.app.pairing.EnpoPairingState
import com.enpo.connect.app.pairing.EnpoDeviceUnpairClient
import com.enpo.connect.app.pairing.EnpoDeviceUnpairCoordinator
import com.enpo.connect.app.pairing.EnpoDeviceUnpairResponse
import com.enpo.connect.app.pairing.EnpoDeviceUnpairState
import com.enpo.connect.app.state.EmptyEnpoDeviceInfrastructure
import com.enpo.connect.app.state.EnpoAppState
import com.enpo.connect.app.state.EnpoBootstrapState
import com.enpo.connect.app.state.EnpoDestination
import com.enpo.connect.app.state.EnpoDeviceInfrastructure
import com.enpo.connect.app.state.EnpoStartupAnimationSpec
import com.enpo.connect.app.state.EnpoVisibleLaunchState
import com.enpo.connect.app.ui.EnpoAboutScreen
import com.enpo.connect.app.ui.EnpoDeviceStatusScreen
import com.enpo.connect.app.ui.EnpoNotificationsScreen
import com.enpo.connect.app.ui.EnpoHomeScreen
import com.enpo.connect.app.ui.EnpoNotificationSettingsScreen
import com.enpo.connect.app.ui.EnpoPairingInfoScreen
import com.enpo.connect.app.ui.EnpoPairingScreen
import com.enpo.connect.app.ui.EnpoPairingSuccessScreen
import com.enpo.connect.app.ui.EnpoSelectionScreen
import com.enpo.connect.app.ui.EnpoSettingsScreen
import com.enpo.connect.app.ui.EnpoSplash
import com.enpo.connect.app.ui.EnpoStrings
import com.enpo.connect.app.ui.EnpoSupportScreen
import com.enpo.connect.app.ui.EnpoSystemBackHandler
import com.enpo.connect.app.ui.EnpoTheme
import com.enpo.connect.app.ui.enpoStrings
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun EnpoConnectApp(
    runtimeVersionName: String,
    preferences: PreferenceStore = InMemoryPreferenceStore(),
    deviceInfrastructure: EnpoDeviceInfrastructure = EmptyEnpoDeviceInfrastructure,
    networkConfiguration: EnpoNetworkConfiguration? = null,
    pairingCoordinator: EnpoPairingCoordinator = EnpoPairingCoordinator(),
    unpairCoordinator: EnpoDeviceUnpairCoordinator = EnpoDeviceUnpairCoordinator(
        EnpoDeviceUnpairClient { EnpoDeviceUnpairResponse.Unavailable },
        InMemoryMobileDeviceCredentialVault(),
    ),
    notificationInbox: NotificationInbox = InMemoryNotificationInbox(),
    notificationId: String? = null,
    onNotificationHandled: () -> Unit = {},
    notificationPermissionRequester: EnpoNotificationPermissionRequester =
        NoOpNotificationPermissionRequester,
    onPairingCompleted: () -> Unit = {},
    onResolvedAppearanceChanged: (ResolvedAppearance) -> Unit = {},
    reviews: ReviewCoordinator? = null,
    ratingInvitation: RatingInvitationCoordinator? = null,
    onRateApp: () -> Boolean = { false },
    pushRegistrationOutcome: PushRegistrationOutcome? = null,
    retriesPushRegistrationOnReconnect: Boolean = false,
) {
    val state = remember(preferences, deviceInfrastructure, networkConfiguration, pairingCoordinator, unpairCoordinator, reviews, ratingInvitation) {
        EnpoAppState(preferences, deviceInfrastructure, networkConfiguration, pairingCoordinator, unpairCoordinator, reviews,
            ratingInvitation = ratingInvitation)
    }
    val locale by state.locale.state.collectAsState()
    val appearance by state.appearance.state.collectAsState()
    val backStack by state.navigation.backStack.collectAsState()
    val bootstrapState by state.bootstrapState.collectAsState()
    val supportIdentity by state.supportIdentity.collectAsState()
    val pairingState by state.pairingState.collectAsState()
    val unpairState by state.unpairState.collectAsState()
    val selectedNotificationId by state.selectedNotificationId.collectAsState()
    val notificationsEnabled by state.notificationsEnabled.collectAsState()
    val notificationSound by state.notificationSound.collectAsState()
    val notifications by notificationInbox.notifications.collectAsState()
    val ratingInvitationVisible = ratingInvitation?.visible?.collectAsState()?.value == true
    val scope = rememberCoroutineScope()
    val systemIsDark = isSystemInDarkTheme()
    val visibleLaunch = rememberSaveable(saver = EnpoVisibleLaunchState.Saver) {
        EnpoVisibleLaunchState()
    }

    LaunchedEffect(state) { state.bootstrap() }
    LaunchedEffect(state, unpairState) {
        if (unpairState == EnpoDeviceUnpairState.Completed) state.syncCompletedUnpair()
    }
    LaunchedEffect(visibleLaunch) {
        if (!visibleLaunch.isComplete) {
            delay(EnpoStartupAnimationSpec.VisibleLaunchDurationMillis)
            visibleLaunch.complete()
        }
    }
    LaunchedEffect(systemIsDark) { state.appearance.updateSystemAppearance(systemIsDark) }
    LaunchedEffect(appearance.resolved, visibleLaunch.isComplete) {
        if (visibleLaunch.isComplete) {
            onResolvedAppearanceChanged(appearance.resolved)
        }
    }
    LaunchedEffect(notificationId, bootstrapState) {
        if (notificationId == null) return@LaunchedEffect
        if (!isSemanticNotificationId(notificationId) ||
            bootstrapState != EnpoBootstrapState.DeviceCredentialAvailable
        ) {
            onNotificationHandled()
            return@LaunchedEffect
        }
        if (notificationInbox.list().any { it.id == notificationId }) {
            notificationInbox.markRead(notificationId)
            state.openNotification(notificationId)
        }
        onNotificationHandled()
    }

    val strings = enpoStrings(locale.languageTag)
    val layoutDirection = if (locale.direction == ContentDirection.RightToLeft) {
        LayoutDirection.Rtl
    } else {
        LayoutDirection.Ltr
    }
    CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
        EnpoTheme(appearance.resolved) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Box(Modifier.fillMaxSize()) {
                    if (bootstrapState == EnpoBootstrapState.Initializing || !visibleLaunch.isComplete) {
                        EnpoSplash(strings)
                    } else {
                        EnpoShell(
                            destination = backStack.last(),
                            strings = strings,
                            isDark = appearance.resolved == ResolvedAppearance.Dark,
                            runtimeVersionName = runtimeVersionName,
                            selectedLanguage = locale.languageTag,
                            selectedAppearance = appearance.preference,
                            bootstrapState = bootstrapState,
                            supportIdentity = supportIdentity,
                            pairingState = pairingState,
                            unpairState = unpairState,
                            notificationsEnabled = notificationsEnabled,
                            pushRegistrationOutcome = pushRegistrationOutcome,
                            retriesPushRegistrationOnReconnect = retriesPushRegistrationOnReconnect,
                            notificationSound = notificationSound,
                            notifications = notifications,
                            selectedNotificationId = selectedNotificationId,
                            onOpen = state::open,
                            onOpenPaired = state::openPairedDestination,
                            onHome = { state.openPairedDestination(EnpoDestination.Home) },
                            onOpenNotifications = {
                                notificationPermissionRequester.requestIfAppropriate()
                                state.openPairedDestination(EnpoDestination.Notifications)
                            },
                            onSelectNotification = state::openNotification,
                            onCloseNotificationDetail = state::closeNotificationDetail,
                            onMarkNotificationRead = { id -> scope.launch { notificationInbox.markRead(id) } },
                            onMarkAllNotificationsRead = { scope.launch { notificationInbox.markAllRead() } },
                            onBack = state::navigateBack,
                            onLanguage = state::selectLanguage,
                            onAppearance = state::selectAppearance,
                            onNotificationsEnabled = state::setNotificationsEnabled,
                            onNotificationSound = state::selectNotificationSound,
                            onStartPairing = {
                                scope.launch {
                                    state.startPairing(strings.scannerPrompt)
                                    if (state.pairingState.value == EnpoPairingState.Paired) {
                                        onPairingCompleted()
                                    }
                                }
                            },
                            onUnpair = { scope.launch { state.unpairDevice() } },
                            onEnterPairedShell = state::enterPairedShell,
                        )
                    }
                    if (ratingInvitationVisible && backStack.last() == EnpoDestination.Home &&
                        bootstrapState == EnpoBootstrapState.DeviceCredentialAvailable
                    ) {
                        EnpoRatingInvitationCard(
                            isArabic = locale.languageTag == EnpoAppState.ArabicLanguageTag,
                            modifier = Modifier.align(Alignment.BottomCenter),
                            onRate = { if (onRateApp()) ratingInvitation?.openedStore() },
                            onLater = { ratingInvitation?.later() },
                        )
                    }
                }
            }
        }
    }

    EnpoSystemBackHandler(
        enabled = selectedNotificationId != null || backStack.size > 1,
        onBack = {
            if (selectedNotificationId != null) state.closeNotificationDetail()
            else state.navigateBack()
        },
    )
}
@Composable
private fun EnpoShell(
    destination: EnpoDestination,
    strings: EnpoStrings,
    isDark: Boolean,
    runtimeVersionName: String,
    selectedLanguage: String,
    selectedAppearance: AppearancePreference,
    bootstrapState: EnpoBootstrapState,
    supportIdentity: com.enpo.connect.app.state.EnpoSupportIdentity?,
    pairingState: EnpoPairingState,
    unpairState: EnpoDeviceUnpairState,
    notificationsEnabled: Boolean,
    pushRegistrationOutcome: PushRegistrationOutcome?,
    retriesPushRegistrationOnReconnect: Boolean,
    notificationSound: EnpoNotificationSound,
    notifications: List<SemanticNotification>,
    selectedNotificationId: String?,
    onOpen: (EnpoDestination) -> Unit,
    onOpenPaired: (EnpoDestination) -> Unit,
    onHome: () -> Unit,
    onOpenNotifications: () -> Unit,
    onSelectNotification: (String) -> Unit,
    onCloseNotificationDetail: () -> Unit,
    onMarkNotificationRead: (String) -> Unit,
    onMarkAllNotificationsRead: () -> Unit,
    onBack: () -> Boolean,
    onLanguage: (String) -> Unit,
    onAppearance: (AppearancePreference) -> Unit,
    onNotificationsEnabled: (Boolean) -> Unit,
    onNotificationSound: (EnpoNotificationSound) -> Unit,
    onStartPairing: () -> Unit,
    onUnpair: () -> Unit,
    onEnterPairedShell: () -> Unit,
) {
    val unreadCount = notifications.count { !it.isRead }
    val openSettings = { onOpenPaired(EnpoDestination.Settings) }
    when (destination) {
        EnpoDestination.Pairing -> EnpoPairingScreen(
            strings = strings,
            isDark = isDark,
            selectedLanguage = selectedLanguage,
            selectedAppearance = selectedAppearance,
            state = pairingState,
            unpairState = unpairState,
            onStartPairing = onStartPairing,
            onLanguage = onLanguage,
            onAppearance = onAppearance,
        )
        EnpoDestination.PairingSuccess -> EnpoPairingSuccessScreen(strings, isDark, onEnterPairedShell)
        EnpoDestination.Home -> EnpoHomeScreen(
            strings = strings,
            isDark = isDark,
            isArabic = selectedLanguage == EnpoAppState.ArabicLanguageTag,
            bootstrapState = bootstrapState,
            notifications = notifications,
            pushRegistrationMessage = if (notificationsEnabled) {
                strings.pushRegistrationMessage(pushRegistrationOutcome, retriesPushRegistrationOnReconnect)
            } else {
                null
            },
            onHome = onHome,
            onSettings = openSettings,
            onNotifications = onOpenNotifications,
            onSelectNotification = onSelectNotification,
        )
        EnpoDestination.Notifications -> EnpoNotificationsScreen(
            strings = strings,
            isArabic = selectedLanguage == EnpoAppState.ArabicLanguageTag,
            notifications = notifications,
            selectedId = selectedNotificationId,
            onSelect = onSelectNotification,
            onCloseDetail = onCloseNotificationDetail,
            onMarkRead = onMarkNotificationRead,
            onMarkAllRead = onMarkAllNotificationsRead,
            onHome = onHome,
            onSettings = openSettings,
            onNotifications = onOpenNotifications,
        )
        EnpoDestination.NotificationSettings -> EnpoNotificationSettingsScreen(
            strings = strings,
            enabled = notificationsEnabled,
            selectedSound = notificationSound,
            onEnabled = onNotificationsEnabled,
            onSound = onNotificationSound,
            onBack = { onBack() },
        )
        EnpoDestination.Settings -> EnpoSettingsScreen(
            strings = strings,
            unreadCount = unreadCount,
            languageValue = if (selectedLanguage == EnpoAppState.ArabicLanguageTag) strings.arabic else strings.english,
            appearanceValue = when (selectedAppearance) {
                AppearancePreference.System -> strings.system
                AppearancePreference.Light -> strings.light
                AppearancePreference.Dark -> strings.dark
            },
            onHome = onHome,
            onOpenNotifications = onOpenNotifications,
            onOpen = onOpen,
            onSettings = openSettings,
        )
        EnpoDestination.Language -> EnpoSelectionScreen(
            strings.language,
            listOf(strings.arabic to EnpoAppState.ArabicLanguageTag, strings.english to EnpoAppState.EnglishLanguageTag),
            selectedLanguage,
            onLanguage,
            strings,
            { onBack() },
        )
        EnpoDestination.Theme -> EnpoSelectionScreen(
            strings.appearance,
            listOf(
                strings.system to AppearancePreference.System,
                strings.light to AppearancePreference.Light,
                strings.dark to AppearancePreference.Dark,
            ),
            selectedAppearance,
            onAppearance,
            strings,
            { onBack() },
        )
        EnpoDestination.DeviceStatus -> EnpoDeviceStatusScreen(strings, bootstrapState) { onBack() }
        EnpoDestination.PairingInfo -> EnpoPairingInfoScreen(strings, bootstrapState, unpairState, onUnpair) { onBack() }
        EnpoDestination.Support -> EnpoSupportScreen(strings, supportIdentity, runtimeVersionName) { onBack() }
        EnpoDestination.About -> EnpoAboutScreen(strings, isDark, runtimeVersionName) { onBack() }
    }
}
