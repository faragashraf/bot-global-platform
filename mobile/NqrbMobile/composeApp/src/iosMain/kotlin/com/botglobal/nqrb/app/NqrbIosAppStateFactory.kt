package com.botglobal.nqrb.app

import com.botglobal.mobile.platform.appearance.AppearanceController
import com.botglobal.mobile.platform.appearance.AppearancePreference
import com.botglobal.mobile.platform.calling.CallActivityController
import com.botglobal.mobile.platform.calling.CallSessionController
import com.botglobal.mobile.platform.calling.CallSignaling
import com.botglobal.mobile.platform.calling.CallingDirectoryController
import com.botglobal.mobile.platform.calling.OutgoingCallRequest
import com.botglobal.mobile.platform.calling.UnavailableCallPlatformLifecycle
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
import com.botglobal.mobile.platform.voice.ManagedVoiceRoomController
import com.botglobal.mobile.platform.voice.VoiceIceConfiguration
import com.botglobal.mobile.platform.voice.VoiceJoinResult
import com.botglobal.mobile.platform.voice.VoiceMediaPeerFactory
import com.botglobal.mobile.platform.voice.VoiceSignal
import com.botglobal.mobile.platform.voice.VoiceSignalingTransport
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import com.botglobal.mobile.platform.calling.CallState
import com.botglobal.mobile.platform.calling.CallTerminationReason
import com.botglobal.mobile.platform.identity.MobileSession
import kotlin.time.Clock

internal object NqrbIosDefaults {
    const val ApiBaseUrl = "https://api.botglobalservice.com"
    const val CurrentVersion = "0.2.9"
}

/** Contains no UI, directory, contacts, chat, update-policy or account-screen work. */
class NqrbIosProcessCore(
    apiBaseUrl: String,
    secureSessionStore: NqrbIosSecureSessionStore?,
    callingHost: NqrbIosCallingHost?,
    googleCredentialHost: NqrbIosGoogleCredentialHost?,
    headless: Boolean,
    private val voipEvents: NqrbIosVoipEvents? = null,
) {
    internal val sessionVault = IosSessionVault("nqrb_session", secureSessionStore ?: UnavailableNqrbIosSecureSessionStore)
    internal val client = createNqrbHttpClient()
    internal val identityApi = NqrbIdentityApi(client, apiBaseUrl, sessionVault)
    internal val nativeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val callingBridge = callingHost?.let { host -> NqrbIosCallingBridge(
        nativeScope, "${apiBaseUrl.trimEnd('/')}/hubs/calling", host,
        sessionProvider = { refresh -> if (refresh) identityApi.refreshAuthority() else online() },
        liveSession = { online() },
    ) }
    internal val calling = callingBridge?.let { bridge -> CallSessionController(
        nativeScope, bridge, ManagedVoiceRoomController(nativeScope, bridge, bridge, logTopologyIdentifiers = false),
        bridge, nowEpochMillis = { Clock.System.now().toEpochMilliseconds() }, requirePresentationForRingback = true,
    ) } ?: unavailableIosCalling(nativeScope)
    internal val identity = FederatedIdentityController(
        credentials = googleCredentialHost?.let(::NqrbIosGoogleCredentialProvider) ?: UnavailableFederatedCredentialProvider,
        gateway = callingBridge?.identityGateway(identityApi) ?: identityApi,
    )
    private var epoch = 0L
    private val incoming = NqrbIosVoipCallController(nativeScope, callingBridge, calling,
        account = { (online() ?: identityApi.refreshAuthority())?.accountKey() },
        now = { Clock.System.now().toEpochMilliseconds() }, ended = { voipEvents?.callEnded(it) })
    init {
        if (headless) callingBridge?.beginHeadless()
        callingBridge?.callSnapshot = { calling.state.value }
        nativeScope.launch { identityApi.availability.collect {
            callingBridge?.authorityChanged()
            if (it is NqrbSessionAvailability.Online) {
                voipEvents?.authorityObserved(it.session.refreshExpiresAtUtc)
                voipEvents?.accountAvailable()
            }
        } }
    }
    private fun online() = (identityApi.availability.value as? NqrbSessionAvailability.Online)?.session
    private fun MobileSession.accountKey() = listOf(identity.applicationKey, identity.membershipId, identity.subjectId).joinToString("\u0000")
    private val voipAuthorization = NqrbIosVoipAuthorizationGate(::online,
        { identityApi.refreshAuthority() }, { epoch }, { callingBridge?.accountEligible() != false },
        { Clock.System.now().toEpochMilliseconds() })

    fun authorization(completion: (NqrbIosVoipAuthorization?) -> Unit) {
        nativeScope.launch {
            completion(runCatching { voipAuthorization.authorize() }.getOrNull())
        }
    }
    fun receiveVoip(callId: String, expiresAt: Long, presented: Boolean,
        authorization: NqrbIosVoipAuthorization, completion: (Boolean) -> Unit) =
        incoming.receive(callId, expiresAt, presented, isAuthorized = {
            voipAuthorization.current(authorization)
        }, completion = completion)
    fun presentVoip(callId: String, completion: (Boolean) -> Unit) = incoming.present(callId, completion)
    fun answerVoip(callId: String, acknowledgement: (Boolean) -> Unit) = incoming.answer(callId, acknowledgement)
    fun activateVoip(callId: String) = incoming.activate(callId)
    fun endVoip(callId: String) = incoming.end(callId)
    internal fun beforeTeardown() {
        online()?.let { voipEvents?.authorityObserved(it.refreshExpiresAtUtc) }
        epoch += 1
        incoming.reset()
        voipEvents?.accountRetired()
        callingBridge?.beforeAccountTeardown()
    }
}

internal fun createNqrbIosAppState(
    apiBaseUrl: String,
    currentVersion: String,
    googleCredentialHost: NqrbIosGoogleCredentialHost?,
    secureSessionStore: NqrbIosSecureSessionStore?,
    callingHost: NqrbIosCallingHost?,
    chatHost: NqrbIosChatHost? = null,
    processCore: NqrbIosProcessCore? = null,
): NqrbAppState {
    val core = processCore ?: NqrbIosProcessCore(apiBaseUrl, secureSessionStore, callingHost, googleCredentialHost, false)
    val sessionVault = core.sessionVault
    val client = core.client
    val identityApi = core.identityApi
    val nativeScope = core.nativeScope
    val callingBridge = core.callingBridge
    val calling = core.calling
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
    val chatStorage = chatHost?.let(::NqrbIosChatStorage)
    val chatMedia = chatHost?.let(::NqrbIosChatMedia)
    val chatRealtime = if (chatHost != null && chatMedia != null) NqrbIosChatRealtime(
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), chatHost, "${apiBaseUrl.trimEnd('/')}/hubs/chat",
        sessionProvider = { (identityApi.availability.value as? NqrbSessionAvailability.Online)?.session },
        media = chatMedia,
    ) else null
    val chat = ChatController(
        gateway = chatGateway,
        durableStore = chatStorage ?: UnavailableChatDurableStore,
        voiceStore = chatStorage ?: UnavailableChatVoiceStore,
        realtime = chatRealtime ?: UnavailableChatRealtime,
        installationId = { null },
        authenticatedIdentityKey = {
            sessionVault.restore()?.identity?.let {
                "${it.applicationKey}\n${it.membershipId}\n${it.subjectId}"
            }
        },
    )
    val callActivityApi = NqrbCallActivityApi(client, apiBaseUrl, sessionVault)
    val appState = NqrbAppState(
        appearance = AppearanceController(
            initialPreference = savedAppearance,
            onPreferenceSelected = { appearanceStore.putString(AppearancePreferenceKey, it.name) },
        ),
        identity = core.identity,
        calling = calling,
        callingDirectory = CallingDirectoryController(
            NqrbCallingDirectoryApi(client, apiBaseUrl, sessionVault),
        ),
        contactBook = NqrbContactBookController(
            NqrbContactBookApi(client, apiBaseUrl, sessionVault),
        ),
        callActivity = CallActivityController(callActivityApi),
        homeCallActivity = com.botglobal.nqrb.app.state.NqrbHomeCallActivity(callActivityApi),
        chat = chat,
        chatVoiceRecorder = chatMedia?.recorder ?: com.botglobal.mobile.platform.chat.UnavailableChatVoiceRecorder,
        chatVoicePlayer = chatMedia?.player ?: com.botglobal.mobile.platform.chat.UnavailableChatVoicePlayer,
        notificationInbox = InMemoryNotificationInbox(),
        accountDeletion = NqrbAccountDeletionApi(client, apiBaseUrl, sessionVault),
        accountProfile = identityApi,
        localAccountDataCleaner = NqrbLocalAccountDataCleaner {
            chat.state.value.account?.let { chatStorage?.deleteAccount(it) }
            sessionVault.clear()
        },
        ringtone = NqrbRingtoneSettings(IosPreferenceStore("nqrb_ringtone")),
        updatePolicy = identityApi,
        chatPreferences = chatPreferences,
        currentVersion = currentVersion,
        platform = "ios",
        onBeforeAccountTeardown = { core.beforeTeardown() },
        permissions = callingBridge ?: com.botglobal.mobile.platform.device.UnavailablePermissionController,
        openMicrophoneSettings = { callingHost?.openApplicationSettings() },
    )
    if (chatHost != null && chatRealtime != null) {
        val chatLifecycle = NqrbIosChatLifecycle(chatHost, chatRealtime)
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            combine(identityApi.availability, chat.state) { _, _ -> Unit }.collect {
                // Read current values at execution, rather than invalidating from
                // an older queued availability callback after a newer binding.
                val current = identityApi.availability.value
                val session = when (current) {
                    is NqrbSessionAvailability.Online -> current.session
                    is NqrbSessionAvailability.CachedLocal -> current.session
                    NqrbSessionAvailability.Unavailable -> null
                }
                chatLifecycle.reconcile(session, current is NqrbSessionAvailability.Online, chat.state.value.account)
            }
        }
    }
    if (callingBridge != null && callingHost != null) {
        callingHost.attachLifecycleController(
            NqrbIosLifecycleController(
                scope = nativeScope,
                bridge = callingBridge,
                onForegroundAction = { chatRealtime?.setForeground(true); appState.onForeground() },
                onBackgroundAction = { chatRealtime?.setForeground(false); appState.onBackground() },
                disconnectCalling = appState.calling::disconnectSignaling,
                callState = appState.calling.state,
            ),
        )
    }
    return appState
}

private fun unavailableIosCalling(scope: CoroutineScope): CallSessionController {
    val signaling = object : VoiceSignalingTransport {
        override val signals = emptyFlow<VoiceSignal>()
        override suspend fun iceConfiguration(roomId: String) = VoiceIceConfiguration(emptyList(), "")
        override suspend fun join(roomId: String, generation: Long) = VoiceJoinResult(roomId, generation, "", false, false)
        override suspend fun leave(roomId: String, generation: Long) = Unit
        override suspend fun offer(roomId: String, generation: Long, sessionDescription: String) = Unit
        override suspend fun answer(roomId: String, generation: Long, sessionDescription: String) = Unit
        override suspend fun iceCandidate(roomId: String, generation: Long, candidate: String, sdpMid: String?, sdpMLineIndex: Int) = Unit
        override suspend fun muted(roomId: String, generation: Long, muted: Boolean) = Unit
    }
    return CallSessionController(
        scope = scope,
        signaling = object : CallSignaling {
            override suspend fun startOutgoing(request: OutgoingCallRequest) = error("Calling unavailable")
            override suspend fun end(callId: com.botglobal.mobile.platform.calling.CallId, reason: com.botglobal.mobile.platform.calling.CallTerminationReason) = Unit
        },
        voice = ManagedVoiceRoomController(scope, signaling, VoiceMediaPeerFactory { _, _, _ -> error("Calling unavailable") }),
        platform = UnavailableCallPlatformLifecycle,
    )
}

private const val AppearancePreferenceKey = "appearance_preference"
