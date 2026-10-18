package com.botglobal.nqrb.app

import com.botglobal.mobile.platform.appearance.AppearanceController
import com.botglobal.mobile.platform.appearance.AppearancePreference
import com.botglobal.mobile.platform.calling.CallActivityController
import com.botglobal.mobile.platform.calling.CallingDirectoryController
import com.botglobal.mobile.platform.chat.ChatController
import com.botglobal.mobile.platform.chat.ChatCredential
import com.botglobal.mobile.platform.chat.ChatCredentialProvider
import com.botglobal.mobile.platform.chat.KtorChatGateway
import com.botglobal.mobile.platform.chat.UnavailableChatDurableStore
import com.botglobal.mobile.platform.chat.UnavailableChatRealtime
import com.botglobal.mobile.platform.chat.UnavailableChatVoiceStore
import com.botglobal.mobile.platform.identity.FederatedIdentityController
import com.botglobal.mobile.platform.identity.UnavailableFederatedCredentialProvider
import com.botglobal.mobile.platform.notifications.InMemoryNotificationInbox
import com.botglobal.nqrb.app.data.NqrbAccountDeletionApi
import com.botglobal.nqrb.app.data.NqrbCallActivityApi
import com.botglobal.nqrb.app.data.NqrbCallingDirectoryApi
import com.botglobal.nqrb.app.data.NqrbContactBookApi
import com.botglobal.nqrb.app.data.NqrbIdentityApi
import com.botglobal.nqrb.app.data.NqrbSessionAvailability
import com.botglobal.nqrb.app.data.createNqrbHttpClient
import com.botglobal.nqrb.app.state.NqrbAppState
import com.botglobal.nqrb.app.state.NqrbContactBookController
import com.botglobal.nqrb.app.state.NqrbLocalAccountDataCleaner
import com.botglobal.nqrb.app.state.NqrbRingtoneSettings

internal object NqrbIosDefaults {
    const val ApiBaseUrl = "https://api.botglobalservice.com"
    const val CurrentVersion = "0.2.9"
}

internal fun createNqrbIosAppState(
    apiBaseUrl: String,
    currentVersion: String,
): NqrbAppState {
    val sessionVault = IosSessionVault("nqrb_session")
    val client = createNqrbHttpClient()
    val identityApi = NqrbIdentityApi(client, apiBaseUrl, sessionVault)
    val appearanceStore = IosPreferenceStore("nqrb_appearance")
    val chatPreferences = IosPreferenceStore("nqrb_chat")
    val savedAppearance = AppearancePreference.entries.firstOrNull {
        it.name == appearanceStore.string(AppearancePreferenceKey)
    } ?: AppearancePreference.Light
    val chatGateway = KtorChatGateway(
        client,
        apiBaseUrl,
        ChatCredentialProvider {
            (identityApi.availability.value as? NqrbSessionAvailability.Online)?.session?.accessToken
                ?.let { ChatCredential("Bearer $it") }
        },
    )
    val chat = ChatController(
        gateway = chatGateway,
        durableStore = UnavailableChatDurableStore,
        voiceStore = UnavailableChatVoiceStore,
        realtime = UnavailableChatRealtime,
        installationId = { null },
        authenticatedIdentityKey = {
            sessionVault.restore()?.identity?.let {
                "${it.applicationKey}\n${it.membershipId}\n${it.subjectId}"
            }
        },
    )
    return NqrbAppState(
        appearance = AppearanceController(
            initialPreference = savedAppearance,
            onPreferenceSelected = { appearanceStore.putString(AppearancePreferenceKey, it.name) },
        ),
        identity = FederatedIdentityController(
            credentials = UnavailableFederatedCredentialProvider,
            gateway = identityApi,
        ),
        callingDirectory = CallingDirectoryController(
            NqrbCallingDirectoryApi(client, apiBaseUrl, sessionVault),
        ),
        contactBook = NqrbContactBookController(
            NqrbContactBookApi(client, apiBaseUrl, sessionVault),
        ),
        callActivity = CallActivityController(
            NqrbCallActivityApi(client, apiBaseUrl, sessionVault),
        ),
        chat = chat,
        notificationInbox = InMemoryNotificationInbox(),
        accountDeletion = NqrbAccountDeletionApi(client, apiBaseUrl, sessionVault),
        accountProfile = identityApi,
        localAccountDataCleaner = NqrbLocalAccountDataCleaner {
            sessionVault.clear()
        },
        ringtone = NqrbRingtoneSettings(IosPreferenceStore("nqrb_ringtone")),
        updatePolicy = identityApi,
        chatPreferences = chatPreferences,
        currentVersion = currentVersion,
        platform = "ios",
    )
}

private const val AppearancePreferenceKey = "appearance_preference"
