package com.botglobal.nqrb.app

import com.botglobal.mobile.platform.identity.FederatedCredential
import com.botglobal.mobile.platform.identity.FederatedCredentialProvider
import com.botglobal.mobile.platform.identity.FederatedCredentialResult
import com.botglobal.mobile.platform.identity.FederatedCredentialType
import com.botglobal.mobile.platform.identity.FederatedIdentityProvider
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.suspendCancellableCoroutine

enum class NqrbIosGoogleCredentialStatus {
    Success,
    Cancelled,
    ConfigurationMissing,
    Unavailable,
    Failed,
}

class NqrbIosGoogleCredentialResult(
    val status: NqrbIosGoogleCredentialStatus,
    val idToken: String? = null,
)

interface NqrbIosGoogleCredentialHost {
    fun acquireGoogleCredential(completion: (NqrbIosGoogleCredentialResult) -> Unit)
}

internal class NqrbIosGoogleCredentialProvider(
    private val host: NqrbIosGoogleCredentialHost,
) : FederatedCredentialProvider {
    @OptIn(InternalCoroutinesApi::class)
    override suspend fun acquire(provider: FederatedIdentityProvider): FederatedCredentialResult {
        if (provider != FederatedIdentityProvider.Google) return FederatedCredentialResult.Unavailable

        return suspendCancellableCoroutine { continuation ->
            fun completeOnce(result: FederatedCredentialResult) {
                val token = continuation.tryResume(result) ?: return
                continuation.completeResume(token)
            }

            try {
                host.acquireGoogleCredential { result ->
                    completeOnce(result.toFederatedResult())
                }
            } catch (_: Exception) {
                completeOnce(FederatedCredentialResult.Failed)
            }
        }
    }
}

private fun NqrbIosGoogleCredentialResult.toFederatedResult(): FederatedCredentialResult = when (status) {
    NqrbIosGoogleCredentialStatus.Success -> idToken
        ?.takeIf(String::isNotBlank)
        ?.let {
            FederatedCredentialResult.Acquired(
                FederatedCredential(
                    provider = FederatedIdentityProvider.Google,
                    type = FederatedCredentialType.IdToken,
                    value = it,
                ),
            )
        }
        ?: FederatedCredentialResult.Failed
    NqrbIosGoogleCredentialStatus.Cancelled -> FederatedCredentialResult.Cancelled
    NqrbIosGoogleCredentialStatus.ConfigurationMissing -> FederatedCredentialResult.ConfigurationMissing
    NqrbIosGoogleCredentialStatus.Unavailable -> FederatedCredentialResult.Unavailable
    NqrbIosGoogleCredentialStatus.Failed -> FederatedCredentialResult.Failed
}

enum class NqrbIosSessionReadStatus {
    Found,
    NotFound,
    ProtectedDataUnavailable,
    Failed,
}

class NqrbIosSessionReadResult(
    val status: NqrbIosSessionReadStatus,
    val value: String? = null,
)

interface NqrbIosSecureSessionStore {
    fun read(): NqrbIosSessionReadResult
    fun save(value: String): Boolean
    fun clear(): Boolean
}

internal object UnavailableNqrbIosSecureSessionStore : NqrbIosSecureSessionStore {
    override fun read() = NqrbIosSessionReadResult(NqrbIosSessionReadStatus.NotFound)
    override fun save(value: String) = false
    override fun clear() = false
}
