package com.botglobal.nqrb.app

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import com.botglobal.mobile.platform.identity.MobileSession
import com.botglobal.mobile.platform.identity.ApplicationIdentity
import com.botglobal.mobile.platform.identity.IdentityKind
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlin.time.Instant

class NqrbIosVoipCallingTests {
    private fun session(expiry: Long, token: String = "old") = MobileSession(token,
        Instant.fromEpochMilliseconds(expiry).toString(), "refresh-$token",
        Instant.fromEpochMilliseconds(1_000_000).toString(),
        ApplicationIdentity("member", "subject", "", IdentityKind.Registered, "nqrb"))

    @Test fun suspendedOnlineRefreshesExpiredAndNearExpiryBeforeProof() = runTest {
        for (expiry in listOf(999L, 1_000L, 60_000L, 91_000L, 200_000L)) {
            var online: MobileSession? = session(expiry)
            var refreshes = 0
            val gate = NqrbIosVoipAuthorizationGate({ online }, {
                refreshes++; session(500_000, "renewed").also { online = it }
            }, { 1 }, { true }, { 1_000 })
            val proof = assertNotNull(gate.authorize())
            assertEquals(if (expiry <= 91_000) 1 else 0, refreshes)
            assertEquals(online!!.accessToken, proof.accessToken)
            assertTrue(gate.current(proof))
            // Exact access AND refresh credentials, not just the principal.
            online = online!!.copy(refreshToken = "different-session")
            assertFalse(gate.current(proof))
        }
    }
    @Test fun authorizationRejectsDeniedRevokedRotatedAndStaleRenewal() = runTest {
        for (failure in listOf("denied", "revoked", "logout", "rotated", "short", "wrong-app")) {
            var online: MobileSession? = session(500)
            var epoch = 1L
            var eligible = true
            val gate = NqrbIosVoipAuthorizationGate({ online }, {
                val renewed = session(500_000, "new")
                when (failure) {
                    "denied" -> { online = null; null }
                    "revoked" -> { eligible = false; online = renewed; renewed }
                    "logout" -> { epoch++; online = renewed; renewed }
                    "rotated" -> { online = session(500_000, "other-session"); renewed }
                    "short" -> session(40_000, "short").also { online = it }
                    else -> renewed.copy(identity = renewed.identity.copy(applicationKey = "other")).also { online = it }
                }
            }, { epoch }, { eligible }, { 1_000 })
            assertNull(gate.authorize(), failure)
        }
    }
    @Test fun concurrentAuthorizationRenewsOnceAndTimeoutHasNoUsableProof() = runTest {
        var online: MobileSession? = session(500)
        var refreshes = 0
        var epoch = 1L
        val release = CompletableDeferred<Unit>()
        val gate = NqrbIosVoipAuthorizationGate({ online }, {
            refreshes++; release.await(); session(500_000, "new").also { online = it }
        }, { epoch }, { true }, { 1_000 + testScheduler.currentTime })
        val a = async { gate.authorize() }; val b = async { gate.authorize() }
        runCurrent(); assertEquals(1, refreshes); release.complete(Unit); runCurrent()
        val proof = assertNotNull(a.await()); assertNotNull(b.await()); assertEquals(1, refreshes)
        epoch++; assertFalse(gate.current(proof))
        online = session(500)
        val late = CompletableDeferred<MobileSession?>()
        val timeoutGate = NqrbIosVoipAuthorizationGate({ online }, { late.await() }, { epoch }, { true }, { 1_000 })
        val timed = async { runCatching { timeoutGate.authorize() }.getOrNull() }
        runCurrent(); advanceTimeBy(6_001); runCurrent(); assertNull(timed.await())
        late.complete(session(500_000, "late")); runCurrent(); assertNull(timed.await())
    }
    @Test fun bothActivationOrdersRequireAcceptanceAndCurrentEpoch() {
        for (activateFirst in listOf(true, false)) {
            var epoch = 7L
            val t = NqrbIosVoipTicket("call", 200, 7, "account", { epoch }, { 100 })
            assertFalse(t.mediaAllowed())
            if (activateFirst) { t.activate(); assertFalse(t.mediaAllowed()); t.accepted = true }
            else { t.accepted = true; assertFalse(t.mediaAllowed()); t.activate() }
            assertTrue(t.mediaAllowed())
            epoch++
            assertFalse(t.mediaAllowed())
            t.activate()
            assertFalse(t.mediaAllowed())
        }
    }
    @Test fun everyRetirementStageRejectsLateActivation() {
        for (stage in 0..3) {
            val t = NqrbIosVoipTicket("call", 200, 1, "a", { 1 }, { 100 })
            if (stage >= 1) t.presented = true
            if (stage >= 2) t.accepted = true
            if (stage >= 3) t.activate()
            t.retire(); t.activate(); t.accepted = true
            assertFalse(t.current()); assertFalse(t.mediaAllowed())
        }
    }
    @Test fun registrationProofRemainsBoundAfterLookupThroughPresentationAndAnswer() {
        for (stage in 0..3) {
            var authorized = true
            val ticket = NqrbIosVoipTicket("call", 200, 1, "a", { 1 }, { 100 }, { authorized })
            if (stage >= 1) ticket.presented = true
            if (stage >= 2) ticket.accepted = true
            if (stage >= 3) ticket.activate()
            authorized = false
            ticket.activate()
            assertFalse(ticket.current())
            assertFalse(ticket.mediaAllowed())
        }
    }
    @Test fun expiryDoesNotBecomeAcceptedCallExpiryButRetirementStillWins() {
        var now = 100L
        val t = NqrbIosVoipTicket("call", 200, 1, "a", { 1 }, { now })
        now = 200; assertFalse(t.current())
        val accepted = NqrbIosVoipTicket("other", 300, 1, "a", { 1 }, { now })
        accepted.accepted = true; accepted.activate(); now = 400
        assertTrue(accepted.mediaAllowed()); accepted.retire(); assertFalse(accepted.current())
    }
    @Test fun lockedReadHasDistinctNonCorruptionStatus() {
        val result = NqrbIosSessionReadResult(NqrbIosSessionReadStatus.ProtectedDataUnavailable)
        assertEquals(null, result.value)
        assertTrue(result.status != NqrbIosSessionReadStatus.Failed)
    }
}
