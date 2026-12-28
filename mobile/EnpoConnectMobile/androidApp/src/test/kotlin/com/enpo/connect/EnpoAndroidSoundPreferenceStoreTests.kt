package com.enpo.connect

import com.botglobal.mobile.platform.preferences.InMemoryPreferenceStore
import com.botglobal.mobile.platform.preferences.PreferenceStore
import com.enpo.connect.app.notifications.EnpoNotificationSound
import com.enpo.connect.app.state.EnpoLegacyStorageCompatibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class EnpoAndroidSoundPreferenceStoreTests {
    private val soundKey = EnpoLegacyStorageCompatibility.NotificationSoundPreferenceKey
    private val languageKey = EnpoLegacyStorageCompatibility.LanguagePreferenceKey
    private val enabledKey = EnpoLegacyStorageCompatibility.NotificationsEnabledPreferenceKey

    @Test
    fun missingSoundIsReadLazilyAsAlertEvenWhenWritesFail() {
        val stringReads = mutableListOf<String>()
        val delegate = object : PreferenceStore {
            override fun string(key: String): String? {
                stringReads += key
                return null
            }

            override fun boolean(key: String): Boolean? = error("Unexpected boolean read")
            override fun putString(key: String, value: String): Unit = error("Storage is read-only")
            override fun putBoolean(key: String, value: Boolean): Unit = error("Storage is read-only")
        }

        val preferences = EnpoAndroidSoundPreferenceStore(delegate)

        assertEquals(emptyList<String>(), stringReads)
        assertEquals(EnpoNotificationSound.Alert.storageKey, preferences.string(soundKey))
        assertEquals(listOf(soundKey), stringReads)
        assertNull(preferences.string(languageKey))
        assertEquals(listOf(soundKey, languageKey), stringReads)
    }

    @Test
    fun everySavedSoundIncludingSoftSurvivesAndUserWritesReachStorage() {
        val delegate = InMemoryPreferenceStore(mapOf(soundKey to EnpoNotificationSound.Soft.storageKey))
        val preferences = EnpoAndroidSoundPreferenceStore(delegate)

        assertEquals(EnpoNotificationSound.Soft.storageKey, preferences.string(soundKey))
        for (sound in EnpoNotificationSound.entries) {
            preferences.putString(soundKey, sound.storageKey)
            assertEquals(sound.storageKey, delegate.string(soundKey))
            assertEquals(sound.storageKey, preferences.string(soundKey))
        }
        preferences.putString(soundKey, "")
        assertEquals("", preferences.string(soundKey))
    }

    @Test
    fun unrelatedStringAndBooleanKeysDelegate() {
        val delegate = InMemoryPreferenceStore()
        val preferences = EnpoAndroidSoundPreferenceStore(delegate)

        assertNull(preferences.string(languageKey))
        assertNull(preferences.boolean(enabledKey))
        preferences.putString(languageKey, "ar")
        preferences.putBoolean(enabledKey, false)
        assertEquals("ar", delegate.string(languageKey))
        assertEquals(false, delegate.boolean(enabledKey))
        assertEquals("ar", preferences.string(languageKey))
        assertEquals(false, preferences.boolean(enabledKey))
        assertNull(delegate.string(soundKey))
    }

    @Test
    fun ordinaryWritesPropagateTheDelegateFailure() {
        val failure = IllegalStateException("Storage is read-only")
        val delegate = object : PreferenceStore by InMemoryPreferenceStore() {
            override fun putString(key: String, value: String): Unit = throw failure
            override fun putBoolean(key: String, value: Boolean): Unit = throw failure
        }
        val preferences = EnpoAndroidSoundPreferenceStore(delegate)

        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            preferences.putString(soundKey, EnpoNotificationSound.Soft.storageKey)
        })
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            preferences.putString(languageKey, "ar")
        })
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            preferences.putBoolean(enabledKey, true)
        })
    }
}
