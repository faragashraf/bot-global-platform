package com.enpo.connect

import android.app.Application
import com.botglobal.mobile.platform.networking.NetworkEnvironment
import com.botglobal.mobile.platform.notifications.AndroidDeviceCredentialStorageConfig
import com.botglobal.mobile.platform.notifications.AndroidPreferenceNotificationInbox
import com.botglobal.mobile.platform.notifications.AndroidSecureMobileDeviceCredentialVault
import com.botglobal.mobile.platform.notifications.PushRegistrationController
import com.botglobal.mobile.platform.notifications.SemanticPushMessageHandler
import com.botglobal.mobile.platform.notifications.firebase.AndroidFirebaseMessagingRuntime
import com.botglobal.mobile.platform.notifications.firebase.FirebaseMessagingRuntimeOwner
import com.botglobal.mobile.platform.preferences.AndroidPreferenceStore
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

    lateinit var preferences: AndroidPreferenceStore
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
        preferences = AndroidPreferenceStore(
            this,
            EnpoLegacyStorageCompatibility.ApplicationPreferencesFile,
        )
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
            registrationController = PushRegistrationController(firebasePairing),
            messageHandler = pairedPushGate,
        )
        unpairCoordinator = EnpoDeviceUnpairCoordinator(
            client = EnpoDeviceUnpairClient { EnpoDeviceUnpairResponse.Unavailable },
            credentialVault = credentialVault,
            firebaseInstallation = true,
        )
        activatePushIfPaired()
    }

    fun activatePushIfPaired() {
        applicationScope.launch {
            if (!pairedPushGate.isBlocked() &&
                firebasePairing.inspect() == EnpoDeviceBootstrapResult.FirebaseAssociationAvailable
            ) {
                runCatching { firebaseMessagingRuntime.activate() }
            }
        }
    }

    fun resumePushAfterPairing() {
        applicationScope.launch {
            runCatching {
                check(firebasePairing.inspect() == EnpoDeviceBootstrapResult.FirebaseAssociationAvailable)
                pairedPushGate.resume()
                firebaseMessagingRuntime.activate()
            }
        }
    }
}
