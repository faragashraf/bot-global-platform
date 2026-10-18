package com.botglobal.nqrb.app

import com.botglobal.mobile.platform.identity.ApplicationIdentity
import com.botglobal.mobile.platform.identity.IdentityKind
import com.botglobal.mobile.platform.identity.MobileSession
import com.botglobal.mobile.platform.identity.SessionVault
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import platform.Foundation.NSUserDefaults

internal class IosSessionVault(
    namespace: String,
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
) : SessionVault {
    private val key = "$namespace.mobile_session"
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun restore(): MobileSession? =
        defaults.stringForKey(key)
            ?.let { runCatching { json.decodeFromString<StoredMobileSession>(it).toDomain() }.getOrNull() }

    override suspend fun save(session: MobileSession) {
        defaults.setObject(json.encodeToString(StoredMobileSession.fromDomain(session)), forKey = key)
    }

    override suspend fun clear() {
        defaults.removeObjectForKey(key)
    }
}

@Serializable
private data class StoredMobileSession(
    val accessToken: String,
    val accessExpiresAtUtc: String,
    val refreshToken: String,
    val refreshExpiresAtUtc: String,
    val membershipId: String,
    val subjectId: String,
    val displayName: String,
    val identityKind: String,
    val applicationKey: String,
) {
    fun toDomain() = MobileSession(
        accessToken = accessToken,
        accessExpiresAtUtc = accessExpiresAtUtc,
        refreshToken = refreshToken,
        refreshExpiresAtUtc = refreshExpiresAtUtc,
        identity = ApplicationIdentity(
            membershipId = membershipId,
            subjectId = subjectId,
            displayName = displayName,
            kind = runCatching { IdentityKind.valueOf(identityKind) }.getOrDefault(IdentityKind.Registered),
            applicationKey = applicationKey,
        ),
    )

    companion object {
        fun fromDomain(session: MobileSession) = StoredMobileSession(
            accessToken = session.accessToken,
            accessExpiresAtUtc = session.accessExpiresAtUtc,
            refreshToken = session.refreshToken,
            refreshExpiresAtUtc = session.refreshExpiresAtUtc,
            membershipId = session.identity.membershipId,
            subjectId = session.identity.subjectId,
            displayName = session.identity.displayName,
            identityKind = session.identity.kind.name,
            applicationKey = session.identity.applicationKey,
        )
    }
}
