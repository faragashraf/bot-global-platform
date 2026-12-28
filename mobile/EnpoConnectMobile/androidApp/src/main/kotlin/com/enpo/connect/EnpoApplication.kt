package com.enpo.connect

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.botglobal.mobile.platform.networking.NetworkEnvironment
import com.botglobal.mobile.platform.notifications.AndroidDeviceCredentialStorageConfig
import com.botglobal.mobile.platform.notifications.AndroidPreferenceNotificationInbox
import com.botglobal.mobile.platform.notifications.AndroidSecureMobileDeviceCredentialVault
import com.botglobal.mobile.platform.notifications.PushDestination
import com.botglobal.mobile.platform.notifications.PushRegistration
import com.botglobal.mobile.platform.notifications.PushRegistrationController
import com.botglobal.mobile.platform.notifications.PushRegistrationOutcome
import com.botglobal.mobile.platform.notifications.SemanticPushMessageHandler
import com.botglobal.mobile.platform.notifications.firebase.AndroidFirebaseMessagingRuntime
import com.botglobal.mobile.platform.notifications.firebase.FirebaseMessagingRuntimeOwner
import com.botglobal.mobile.platform.preferences.AndroidPreferenceStore
import com.botglobal.mobile.platform.preferences.PreferenceStore
import com.enpo.connect.app.network.EnpoNetworkConfiguration
import com.enpo.connect.app.notifications.EnpoNotificationContract
import com.enpo.connect.app.notifications.EnpoPairedPushGate
import com.enpo.connect.app.pairing.EnpoDeviceUnpairClient
import com.enpo.connect.app.pairing.EnpoDeviceUnpairResponse
import com.enpo.connect.app.pairing.EnpoDeviceUnpairCoordinator
import com.enpo.connect.app.pairing.EnpoFirebasePairing
import com.enpo.connect.app.state.EnpoDeviceBootstrapResult
import com.enpo.connect.app.state.EnpoLegacyStorageCompatibility
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class EnpoApplication : Application(), FirebaseMessagingRuntimeOwner {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pushRegistration = EnpoPushRegistrationLifecycle(
        scope = applicationScope,
        canActivate = { resumeAfterPairing ->
            (resumeAfterPairing || !pairedPushGate.isBlocked()) &&
                firebasePairing.inspect() == EnpoDeviceBootstrapResult.FirebaseAssociationAvailable
        },
        activate = { resumeAfterPairing ->
            if (resumeAfterPairing) pairedPushGate.resume()
            firebaseMessagingRuntime.activate()
        },
        recover = { firebaseMessagingRuntime.recoverRegistration() },
    )

    val pushRegistrationOutcome = pushRegistration.outcome

    lateinit var preferences: PreferenceStore
        private set
    lateinit var credentialVault: AndroidSecureMobileDeviceCredentialVault
        private set
    lateinit var notificationInbox: AndroidPreferenceNotificationInbox
        private set
    lateinit var networkConfiguration: EnpoNetworkConfiguration
        private set
    override lateinit var firebaseMessagingRuntime: AndroidFirebaseMessagingRuntime
        private set
    lateinit var pairedPushGate: EnpoPairedPushGate
        private set
    lateinit var unpairCoordinator: EnpoDeviceUnpairCoordinator
        private set

    lateinit var firebasePairing: EnpoFirebasePairing
        private set

    override fun onCreate() {
        super.onCreate()
        val storedPreferences = AndroidPreferenceStore(
            this,
            EnpoLegacyStorageCompatibility.ApplicationPreferencesFile,
        )
        preferences = if (BuildConfig.FIREBASE_ENVIRONMENT == "test") {
            EnpoAndroidSoundPreferenceStore(storedPreferences)
        } else {
            storedPreferences
        }
        credentialVault = AndroidSecureMobileDeviceCredentialVault(
            this,
            AndroidDeviceCredentialStorageConfig(
                preferencesFile = EnpoLegacyStorageCompatibility.DevicePreferencesFile,
                deviceIdKey = EnpoLegacyStorageCompatibility.DeviceIdKey,
                credentialPayloadKey = EnpoLegacyStorageCompatibility.DeviceCredentialPayloadKey,
                credentialIvKey = EnpoLegacyStorageCompatibility.DeviceCredentialIvKey,
                keyAlias = EnpoLegacyStorageCompatibility.AndroidKeystoreAlias,
            ),
        )
        notificationInbox = AndroidPreferenceNotificationInbox(
            this,
            EnpoNotificationContract.InboxStorageName,
        )
        networkConfiguration = EnpoNetworkConfiguration.from(
            BuildConfig.PUBLIC_BASE_URL,
            if (BuildConfig.NETWORK_ENVIRONMENT == "production") {
                NetworkEnvironment.Production
            } else {
                NetworkEnvironment.Development
            },
        )
        firebasePairing = createEnpoFirebasePairing(this, applicationScope)
        pairedPushGate = EnpoPairedPushGate(
            preferences = preferences,
            credentialVault = credentialVault,
            delegate = SemanticPushMessageHandler(
                parser = EnpoNotificationContract.parser(),
                inbox = notificationInbox,
                presenter = EnpoAndroidNotificationPresenter(this, preferences),
            ),
            firebasePaired = { firebasePairing.inspect() == EnpoDeviceBootstrapResult.FirebaseAssociationAvailable },
        )
        firebaseMessagingRuntime = AndroidFirebaseMessagingRuntime(
            context = this,
            registrationController = PushRegistrationController(
                object : PushRegistration by firebasePairing {
                    override suspend fun register(destination: PushDestination): PushRegistrationOutcome =
                        pushRegistration.register { firebasePairing.register(destination) }
                },
            ),
            messageHandler = pairedPushGate,
        )
        unpairCoordinator = EnpoDeviceUnpairCoordinator(
            client = EnpoDeviceUnpairClient { EnpoDeviceUnpairResponse.Unavailable },
            credentialVault = credentialVault,
            firebaseInstallation = true,
        )
        if (BuildConfig.FIREBASE_ENVIRONMENT == "test") {
            getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(
                EnpoDefaultNetworkCallback(pushRegistration::onValidatedInternetChanged),
            )
        }
        activatePushIfPaired()
    }

    fun activatePushIfPaired() {
        applicationScope.launch { pushRegistration.activateIfPaired() }
    }

    fun resumePushAfterPairing() {
        applicationScope.launch { pushRegistration.activateIfPaired(resumeAfterPairing = true) }
    }
}

/** One callback for the application process. Only capabilities can confirm Internet access. */
private class EnpoDefaultNetworkCallback(
    private val onValidatedInternetChanged: (Boolean) -> Unit,
) : ConnectivityManager.NetworkCallback() {
    private var defaultNetwork: Network? = null

    override fun onAvailable(network: Network) {
        if (defaultNetwork == network) return
        defaultNetwork = network
        onValidatedInternetChanged(false)
    }

    override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
        if (defaultNetwork != network) return
        onValidatedInternetChanged(
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        )
    }

    override fun onLost(network: Network) {
        if (defaultNetwork != network) return
        defaultNetwork = null
        onValidatedInternetChanged(false)
    }
}
