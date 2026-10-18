package com.botglobal.nqrb.app

import androidx.compose.runtime.remember
import androidx.compose.ui.window.ComposeUIViewController
import com.botglobal.nqrb.app.ui.NqrbApp

fun MainViewController(
    apiBaseUrl: String = NqrbIosDefaults.ApiBaseUrl,
    currentVersion: String = NqrbIosDefaults.CurrentVersion,
    onShareInvite: (String) -> Boolean = { false },
    onOpenNotificationSettings: () -> Unit = {},
    onOpenStoreDestination: (String) -> Unit = {},
) = ComposeUIViewController {
    val appState = remember(apiBaseUrl, currentVersion) {
        createNqrbIosAppState(
            apiBaseUrl = apiBaseUrl,
            currentVersion = currentVersion,
        )
    }
    NqrbApp(
        appState = appState,
        onShareInvite = onShareInvite,
        notificationsEnabled = false,
        onOpenNotificationSettings = onOpenNotificationSettings,
        onOpenStoreDestination = onOpenStoreDestination,
    )
}
