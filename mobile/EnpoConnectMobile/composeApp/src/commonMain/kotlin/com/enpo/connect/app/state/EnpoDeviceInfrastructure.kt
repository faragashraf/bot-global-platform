package com.enpo.connect.app.state

import com.botglobal.mobile.platform.device.InstallationIdentity
import com.botglobal.mobile.platform.notifications.MobileDeviceCredentialAvailability
import com.botglobal.mobile.platform.notifications.MobileDeviceCredentialVault

sealed interface EnpoDeviceBootstrapResult {
    data object Unpaired : EnpoDeviceBootstrapResult
    data object FirebaseAssociationAvailable : EnpoDeviceBootstrapResult
    data object DeviceCredentialAvailable : EnpoDeviceBootstrapResult
    data object CredentialUnreadable : EnpoDeviceBootstrapResult
}

data class EnpoSupportIdentity(
    val environment: String,
    val associationId: String,
)

fun interface EnpoDeviceInfrastructure {
    suspend fun inspect(): EnpoDeviceBootstrapResult

    suspend fun supportIdentity(): EnpoSupportIdentity? = null
}

class PlatformEnpoDeviceInfrastructure(
    private val installationIdentity: InstallationIdentity,
    private val credentialVault: MobileDeviceCredentialVault,
) : EnpoDeviceInfrastructure {
    override suspend fun inspect(): EnpoDeviceBootstrapResult {
        installationIdentity.getOrCreate()
        return when (credentialVault.availability()) {
            MobileDeviceCredentialAvailability.Absent -> EnpoDeviceBootstrapResult.Unpaired
            MobileDeviceCredentialAvailability.Available -> EnpoDeviceBootstrapResult.DeviceCredentialAvailable
            MobileDeviceCredentialAvailability.Unreadable -> EnpoDeviceBootstrapResult.CredentialUnreadable
        }
    }
}

object EmptyEnpoDeviceInfrastructure : EnpoDeviceInfrastructure {
    override suspend fun inspect(): EnpoDeviceBootstrapResult = EnpoDeviceBootstrapResult.Unpaired
}
