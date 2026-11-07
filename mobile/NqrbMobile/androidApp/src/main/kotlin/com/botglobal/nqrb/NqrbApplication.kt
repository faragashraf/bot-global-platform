package com.botglobal.nqrb

import android.app.Application
import android.util.Log
import com.botglobal.mobile.platform.identity.AndroidSecureSessionVault
import com.botglobal.mobile.platform.identity.MobileSession
import com.botglobal.mobile.platform.notifications.PushRegistrationController
import com.botglobal.mobile.platform.notifications.AndroidPreferenceNotificationInbox
import com.botglobal.mobile.platform.notifications.firebase.AndroidFirebaseMessagingRuntime
import com.botglobal.mobile.platform.notifications.firebase.AndroidPushDeviceInstallation
import com.botglobal.mobile.platform.notifications.firebase.FirebaseMessageDeliveryPolicy
import com.botglobal.mobile.platform.notifications.firebase.AndroidSecureMobileDeviceCredentialVault
import com.botglobal.mobile.platform.notifications.firebase.FirebaseMessagingRuntimeOwner
import com.botglobal.nqrb.app.data.NqrbPushRegistrationApi
import com.botglobal.nqrb.app.data.NqrbIdentityApi
import com.botglobal.nqrb.app.data.NqrbCallingDirectoryApi
import com.botglobal.nqrb.app.data.NqrbContactBookApi
import com.botglobal.nqrb.app.data.createNqrbHttpClient
import com.botglobal.nqrb.calling.NqrbCallRuntime
import com.botglobal.nqrb.calling.AndroidIncomingPrivateTicketStore
import com.botglobal.nqrb.calling.AndroidIncomingSessionVault
import com.botglobal.nqrb.calling.incomingPrincipal
import com.botglobal.nqrb.calling.AndroidNqrbGeneralNotificationPresenter
import com.botglobal.nqrb.calling.NqrbPushMessageHandler
import com.botglobal.nqrb.calling.NqrbChatPushSynchronizer
import com.botglobal.nqrb.calling.AndroidPendingCallUsageStore
import com.botglobal.nqrb.app.data.NqrbCallActivityApi
import com.botglobal.nqrb.app.data.NqrbAccountDeletionApi
import com.botglobal.nqrb.app.state.NqrbLocalAccountDataCleaner
import com.botglobal.mobile.platform.calling.CallActivityController
import com.botglobal.nqrb.calling.NqrbOngoingCallService
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.botglobal.mobile.platform.chat.AndroidChatDurableStore
import com.botglobal.mobile.platform.chat.AndroidChatVoicePlayer
import com.botglobal.mobile.platform.chat.AndroidChatVoiceRecorder
import com.botglobal.mobile.platform.chat.AndroidChatVoiceStore
import com.botglobal.mobile.platform.chat.ChatActiveCallGuard
import com.botglobal.mobile.platform.chat.ChatController
import com.botglobal.mobile.platform.chat.ChatCredential
import com.botglobal.mobile.platform.chat.ChatCredentialProvider
import com.botglobal.mobile.platform.chat.ChatGatewayDiagnostics
import com.botglobal.mobile.platform.chat.ChatMicrophonePermission
import com.botglobal.mobile.platform.chat.KtorChatGateway
import com.botglobal.mobile.platform.calling.CallState
import com.botglobal.nqrb.chat.NqrbChatRealtime
import com.botglobal.nqrb.presence.NqrbPresenceRuntime
import com.botglobal.mobile.platform.presence.firebase.FirebasePresenceConfiguration
import com.botglobal.mobile.platform.voice.AndroidAudioRouteOwnership
import android.os.Build

class NqrbApplication : Application(), FirebaseMessagingRuntimeOwner {
    internal lateinit var incomingTickets: AndroidIncomingPrivateTicketStore
        private set
    internal lateinit var incomingIdentityGateway: com.botglobal.mobile.platform.identity.FederatedIdentityGateway
        private set
    internal lateinit var incomingAccountProfile: com.botglobal.nqrb.app.data.NqrbAccountProfileGateway
        private set
    internal lateinit var incomingAvailability: com.botglobal.nqrb.app.data.NqrbSessionAvailabilitySource
        private set
    internal lateinit var incomingCallReadiness: com.botglobal.nqrb.calling.AndroidIncomingCallReadiness
        private set
    lateinit var callRuntime: NqrbCallRuntime
        private set
    lateinit var audioRouteOwnership: AndroidAudioRouteOwnership
        private set
    lateinit var sessionVault: AndroidSecureSessionVault
        private set
    lateinit var identityApi: NqrbIdentityApi
        private set
    lateinit var callingDirectoryApi: NqrbCallingDirectoryApi
        private set
    lateinit var contactBookApi: NqrbContactBookApi
        private set
    lateinit var homeCallActivity: com.botglobal.nqrb.app.state.NqrbHomeCallActivity
        private set
    lateinit var callActivity: CallActivityController
        private set
    lateinit var accountDeletionApi: NqrbAccountDeletionApi
        private set
    lateinit var localAccountDataCleaner: NqrbLocalAccountDataCleaner
        private set
    lateinit var notificationInbox: AndroidPreferenceNotificationInbox
        private set
    lateinit var chat: ChatController
        private set
    lateinit var chatVoiceRecorder: AndroidChatVoiceRecorder
        private set
    lateinit var chatVoicePlayer: AndroidChatVoicePlayer
        private set
    lateinit var presenceRuntime: NqrbPresenceRuntime
        private set
    override lateinit var firebaseMessagingRuntime: AndroidFirebaseMessagingRuntime
        private set

    override fun onCreate() {
        super.onCreate()
        sessionVault = AndroidSecureSessionVault(this, "nqrb")
        incomingTickets = AndroidIncomingPrivateTicketStore(this)
        com.botglobal.nqrb.calling.NqrbIncomingCallNotification.initialize(this)
        incomingTickets.onRevoked = { com.botglobal.nqrb.calling.NqrbIncomingCallNotification.revoke(this) }
        val incomingVault = AndroidIncomingSessionVault(sessionVault, incomingTickets, ::incomingPrincipal)
        identityApi = NqrbIdentityApi(createNqrbHttpClient(), BuildConfig.API_BASE_URL, incomingVault) {
            Log.w("NqrbIdentity", it)
        }
        incomingIdentityGateway = incomingVault.gateway(identityApi)
        val callingVault = com.botglobal.nqrb.calling.AndroidIncomingCallingVault(sessionVault, incomingTickets, ::incomingPrincipal)
        incomingCallReadiness = com.botglobal.nqrb.calling.AndroidIncomingCallReadiness(incomingIdentityGateway, callingVault) {
            com.botglobal.mobile.platform.update.UpdatePolicyEngine.decide(
                identityApi.versionPolicy(BuildConfig.VERSION_NAME, "android"),
            ).mode != com.botglobal.mobile.platform.update.UpdateMode.Required
        }
        incomingAccountProfile = com.botglobal.nqrb.app.data.NqrbAccountProfileGateway { session ->
            incomingVault.observe { identityApi.load(session) }
        }
        incomingAvailability = object : com.botglobal.nqrb.app.data.NqrbSessionAvailabilitySource {
            override val availability get() = identityApi.availability
            override suspend fun refreshAuthority() = incomingIdentityGateway.restore()
        }
        accountDeletionApi = NqrbAccountDeletionApi(
            createNqrbHttpClient(),
            BuildConfig.API_BASE_URL,
            sessionVault,
        )
        callingDirectoryApi = NqrbCallingDirectoryApi(
            createNqrbHttpClient(),
            BuildConfig.API_BASE_URL,
            sessionVault,
        )
        contactBookApi = NqrbContactBookApi(
            createNqrbHttpClient(),
            BuildConfig.API_BASE_URL,
            sessionVault,
        )
        presenceRuntime = NqrbPresenceRuntime(
            application = this,
            client = createNqrbHttpClient(),
            apiBaseUrl = BuildConfig.API_BASE_URL,
            sessionVault = sessionVault,
            availability = identityApi.availability,
            configuration = FirebasePresenceConfiguration(
                enabled = BuildConfig.PRESENCE_ENABLED,
                applicationKey = "nqrb",
                projectId = BuildConfig.PRESENCE_PROJECT_ID,
                databaseNamespace = BuildConfig.PRESENCE_DATABASE_NAMESPACE,
                databaseUrl = BuildConfig.PRESENCE_DATABASE_URL,
                allowedDatabaseHost = BuildConfig.PRESENCE_DATABASE_HOST,
                apiKey = BuildConfig.PRESENCE_API_KEY,
                applicationId = BuildConfig.PRESENCE_APPLICATION_ID,
            ),
        )
        val pendingCallUsageStore = AndroidPendingCallUsageStore(this)
        notificationInbox = AndroidPreferenceNotificationInbox(this, "nqrb_notifications")
        val callActivityApi = NqrbCallActivityApi(createNqrbHttpClient(), BuildConfig.API_BASE_URL, sessionVault)
        homeCallActivity = com.botglobal.nqrb.app.state.NqrbHomeCallActivity(callActivityApi)
        callActivity = CallActivityController(
            callActivityApi,
            pendingCallUsageStore,
        )
        val deviceCredentialVault = AndroidSecureMobileDeviceCredentialVault(this, "nqrb")
        val installation = AndroidPushDeviceInstallation(this, BuildConfig.VERSION_NAME).value
        val pushRegistration = NqrbPushRegistrationApi(
            platformClient = createNqrbHttpClient(),
            apiBaseUrl = BuildConfig.API_BASE_URL,
            sessionVault = sessionVault,
            deviceCredentialVault = deviceCredentialVault,
            installation = installation,
        )
        audioRouteOwnership = AndroidAudioRouteOwnership(
            context = this,
            enabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
        )
        callRuntime = NqrbCallRuntime(
            application = this,
            apiBaseUrl = BuildConfig.API_BASE_URL,
            sessionVault = callingVault,
            restoreSession = {
                // Online and raw disk state cannot bypass a persisted revocation tombstone.
                val revision = incomingTickets.revision()
                if (revision.binding == com.botglobal.nqrb.calling.AndroidIncomingBinding.Revoked) false
                else {
                    val stored = callingVault.restore()
                    if (stored != null && !stored.accessExpiresSoon()) true
                    else incomingCallReadiness.session() != null && callingVault.restore()?.accessExpired() == false
                }
            },
        )
        val chatVoiceStore = AndroidChatVoiceStore(this)
        val callGuard = ChatActiveCallGuard {
            callRuntime.session.state.value.state in setOf(
                CallState.Preparing, CallState.Connecting, CallState.Ringing, CallState.Answering,
                CallState.Active, CallState.Reconnecting, CallState.Ending,
            )
        }
        chatVoiceRecorder = AndroidChatVoiceRecorder(
            this,
            chatVoiceStore,
            callGuard,
            ChatMicrophonePermission {
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            },
        )
        chatVoicePlayer = AndroidChatVoicePlayer(
            this,
            chatVoiceStore,
            callGuard,
            proximityRoutingEnabled = true,
            audioOwnership = audioRouteOwnership,
        )
        val chatGateway = KtorChatGateway(
            createNqrbHttpClient(),
            BuildConfig.API_BASE_URL,
            ChatCredentialProvider {
                (identityApi.availability.value as? com.botglobal.nqrb.app.data.NqrbSessionAvailability.Online)?.session?.let { session ->
                    ChatCredential("Bearer ${session.accessToken}")
                }
            },
            ChatGatewayDiagnostics { Log.w("NqrbChat", it) },
        )
        chat = ChatController(
            gateway = chatGateway,
            durableStore = AndroidChatDurableStore(this),
            voiceStore = chatVoiceStore,
            realtime = NqrbChatRealtime(BuildConfig.API_BASE_URL, sessionVault) {
                (identityApi.availability.value as? com.botglobal.nqrb.app.data.NqrbSessionAvailability.Online)?.session?.accessToken
            },
            installationId = { deviceCredentialVault.restore()?.deviceId },
            authenticatedIdentityKey = { sessionVault.restore()?.identity?.let { "${it.applicationKey}\n${it.membershipId}\n${it.subjectId}" } },
        )
        firebaseMessagingRuntime = AndroidFirebaseMessagingRuntime(
            context = this,
            registrationController = PushRegistrationController(pushRegistration),
            messageHandler = NqrbPushMessageHandler(
                callRuntime,
                AndroidNqrbGeneralNotificationPresenter(this, notificationInbox),
                NqrbChatPushSynchronizer { conversationId -> chat.sync(conversationId) },
            ),
            messageDeliveryPolicy = FirebaseMessageDeliveryPolicy(blockOnMessage = true),
        )
        localAccountDataCleaner = NqrbLocalAccountDataCleaner {
            incomingTickets.revoke()
            runCatching { presenceRuntime.controller.clear() }
            runCatching { callRuntime.session.clearForAccountChange() }
            runCatching { sessionVault.clear() }
            runCatching { deviceCredentialVault.clear() }
            runCatching { pendingCallUsageStore.clearAll() }
            runCatching { notificationInbox.clearAll() }
            NqrbOngoingCallService.clearStoredPresentation(this)
        }
    }
}

private fun MobileSession.accessExpiresSoon(): Boolean = runCatching {
    Instant.parse(accessExpiresAtUtc) <= Clock.System.now() + 1.minutes
}.getOrDefault(true)

private fun MobileSession.accessExpired(): Boolean = runCatching {
    Instant.parse(accessExpiresAtUtc) <= Clock.System.now()
}.getOrDefault(true)
