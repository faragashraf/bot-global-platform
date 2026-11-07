package com.botglobal.nqrb.app

import androidx.compose.runtime.remember
import androidx.compose.ui.window.ComposeUIViewController
import com.botglobal.nqrb.app.ui.NqrbApp

fun MainViewController(
    apiBaseUrl: String = NqrbIosDefaults.ApiBaseUrl,
    currentVersion: String = NqrbIosDefaults.CurrentVersion,
    googleCredentialHost: NqrbIosGoogleCredentialHost? = null,
    secureSessionStore: NqrbIosSecureSessionStore? = null,
    callingHost: NqrbIosCallingHost? = null,
    chatHost: NqrbIosChatHost? = null,
    processCore: NqrbIosProcessCore? = null,
    onShareInvite: (String) -> Boolean = { false },
    onOpenNotificationSettings: () -> Unit = {},
    onOpenStoreDestination: (String) -> Unit = {},
    onAppearancePreferenceChanged: (String) -> Unit = {},
) = ComposeUIViewController {
    val appState = remember(apiBaseUrl, currentVersion) {
        createNqrbIosAppState(
            apiBaseUrl = apiBaseUrl,
            currentVersion = currentVersion,
            googleCredentialHost = googleCredentialHost,
            secureSessionStore = secureSessionStore,
            callingHost = callingHost,
            chatHost = chatHost,
            processCore = processCore,
        )
    }
    NqrbApp(
        appState = appState,
        onResolvedAppearanceChanged = {
            // Publish the preference, so returning to System removes the native override.
            onAppearancePreferenceChanged(appState.appearance.state.value.preference.name)
        },
        onShareInvite = onShareInvite,
        notificationsEnabled = null,
        onOpenNotificationSettings = onOpenNotificationSettings,
        onOpenStoreDestination = onOpenStoreDestination,
    )
}
