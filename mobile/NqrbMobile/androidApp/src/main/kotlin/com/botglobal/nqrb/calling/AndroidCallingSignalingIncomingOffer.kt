package com.botglobal.nqrb.calling

import com.botglobal.mobile.platform.calling.CallId
import com.botglobal.mobile.platform.calling.CallParticipant
import com.botglobal.mobile.platform.calling.CallSignalingEvent
import com.botglobal.mobile.platform.identity.MobileSession
import java.security.MessageDigest
import java.util.UUID

/** Opaque validation ticket. Deliberately has no generated copy or payload toString. */
internal class AndroidCallingSignalingIncomingOffer internal constructor(
    val callId: CallId,
    val applicationContext: String,
    val caller: CallParticipant,
    val expiresAtEpochMillis: Long,
    val principalKey: String,
    internal val adapter: Any,
    internal val stamp: Any,
) {
    internal fun event() = CallSignalingEvent.IncomingOffered(callId, applicationContext, caller)
}

internal fun MobileSession.androidCallingSignalingPrincipalKey(): String {
    val bytes = "${identity.applicationKey}\u0000${identity.membershipId}\u0000${identity.subjectId}".toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

internal fun canonicalCallId(value: String?): String? {
    if (value == null) return null
    return try {
        UUID.fromString(value).toString().takeIf { it.equals(value, ignoreCase = true) }
    } catch (_: IllegalArgumentException) { null }
}
