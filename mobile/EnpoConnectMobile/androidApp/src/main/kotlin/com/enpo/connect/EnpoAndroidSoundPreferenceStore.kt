package com.enpo.connect

import com.botglobal.mobile.platform.preferences.PreferenceStore
import com.enpo.connect.app.notifications.EnpoNotificationSound
import com.enpo.connect.app.state.EnpoLegacyStorageCompatibility

internal class EnpoAndroidSoundPreferenceStore(
    private val delegate: PreferenceStore,
) : PreferenceStore by delegate {
    override fun string(key: String): String? {
        val storedValue = delegate.string(key)
        return if (storedValue == null && key == EnpoLegacyStorageCompatibility.NotificationSoundPreferenceKey) {
            EnpoNotificationSound.Alert.storageKey
        } else {
            storedValue
        }
    }
}
