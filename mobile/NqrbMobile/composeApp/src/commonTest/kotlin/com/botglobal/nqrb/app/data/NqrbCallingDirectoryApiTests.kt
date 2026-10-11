package com.botglobal.nqrb.app.data

import com.botglobal.mobile.platform.identity.ApplicationIdentity
import com.botglobal.mobile.platform.calling.CallingParticipantAvailability
import com.botglobal.mobile.platform.calling.CallingDirectoryController
import com.botglobal.nqrb.app.ui.nqrbPresencePresentation
import com.botglobal.nqrb.app.ui.nqrbStrings
import com.botglobal.nqrb.app.ui.nextNqrbPresenceDeadline
import com.botglobal.mobile.platform.identity.IdentityKind
import com.botglobal.mobile.platform.identity.MobileSession
import com.botglobal.mobile.platform.identity.SessionVault
import com.botglobal.mobile.platform.presence.PresenceEvidence
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class NqrbCallingDirectoryApiTests {
    @Test
    fun legacy_online_receipt_expires_when_failed_refresh_retains_the_same_participant() = runTest {
        var now = 100_000L
        var fail = false
        var clockReads = 0
        val api = NqrbCallingDirectoryApi(HttpClient(MockEngine {
            if (fail) respondError(HttpStatusCode.ServiceUnavailable)
            else respond("""[{"membershipId":"peer","displayName":"Peer","availability":"Online"}]""",
                HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }), "https://synthetic.invalid", FixedSessionVault(session()), { clockReads++; now })
        val controller = CallingDirectoryController(api)
        val participant = controller.refresh("self").participants.single()
        assertEquals(100_000L, participant.presenceObservedAtEpochMillis)
        assertEquals(PresenceEvidence.Unknown, participant.presenceEvidence)
        assertNull(participant.presenceFullyCovered)
        assertTrue(nqrbPresencePresentation(nqrbStrings("en"), participant, nowEpochMillis = now).isOnline)
        now = 139_999
        fail = true
        val retained = controller.refresh("self")
        assertTrue(retained.refreshFailed)
        assertEquals(participant, retained.participants.single())
        assertEquals(1, clockReads)
        val deadline = nextNqrbPresenceDeadline(retained.participants, now)!!
        assertEquals(140_000L, deadline)
        // Advance presentation time only: no further network event or unrelated chat emission.
        assertFalse(nqrbPresencePresentation(nqrbStrings("en"), retained.participants.single(), nowEpochMillis = deadline).isOnline)
    }

    @Test
    fun mapper_keeps_server_timestamp_and_never_restamps_missing_connected_or_invalid_evidence() = runTest {
        val api = NqrbCallingDirectoryApi(HttpClient(MockEngine {
            respond("""[
                {"membershipId":"server","displayName":"Server","availability":"Online","presenceObservedAtUtc":"1970-01-01T00:00:05Z"},
                {"membershipId":"connected","displayName":"Connected","availability":"Online","presenceEvidence":"Connected"},
                {"membershipId":"unknown","displayName":"Unknown","availability":"Offline"},
                {"membershipId":"reachable","displayName":"Reachable","availability":"Reachable"},
                {"membershipId":"future","displayName":"Future","availability":"Online","presenceEvidence":"FutureEvidence"},
                {"membershipId":"malformed","displayName":"Malformed","availability":"Online","presenceObservedAtUtc":"invalid"}
            ]""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }), "https://synthetic.invalid", FixedSessionVault(session()), { 100_000L })
        val result = api.loadCallableParticipants()
        assertEquals(5_000L, result.first().presenceObservedAtEpochMillis)
        result.drop(1).forEach { assertNull(it.presenceObservedAtEpochMillis) }
    }

    @Test
    fun maps_membership_and_display_from_the_same_api_participant() = runTest {
        val engine = MockEngine { request ->
            assertEquals(
                "https://api.example/api/mobile/calling/participants?savedOnly=true",
                request.url.toString(),
            )
            assertEquals("Bearer access-token", request.headers[HttpHeaders.Authorization])
            respond(
                content = """[{"membershipId":"remote-member","displayName":"Remote user","availability":"Reachable"}]""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        val api = NqrbCallingDirectoryApi(
            HttpClient(engine),
            "https://api.example/",
            FixedSessionVault(session()),
        )

        val result = api.loadCallableParticipants()

        assertEquals(1, result.size)
        assertEquals("remote-member", result.single().membershipId)
        assertEquals("Remote user", result.single().displayName)
        assertEquals(CallingParticipantAvailability.Reachable, result.single().availability)
    }

    @Test
    fun missing_session_does_not_issue_an_unauthenticated_directory_request() = runTest {
        var requests = 0
        val api = NqrbCallingDirectoryApi(
            HttpClient(MockEngine {
                requests++
                respondError(HttpStatusCode.InternalServerError)
            }),
            "https://api.example",
            FixedSessionVault(null),
        )

        assertFailsWith<NqrbCallingDirectoryAuthenticationException> {
            api.loadCallableParticipants()
        }
        assertEquals(0, requests)
    }

    @Test
    fun non_success_response_is_an_explicit_directory_failure() = runTest {
        val api = NqrbCallingDirectoryApi(
            HttpClient(MockEngine { respondError(HttpStatusCode.Unauthorized) }),
            "https://api.example",
            FixedSessionVault(session()),
        )

        val error = assertFailsWith<NqrbCallingDirectoryRequestException> {
            api.loadCallableParticipants()
        }

        assertEquals(HttpStatusCode.Unauthorized.value, error.statusCode)
    }

    @Test
    fun provider_neutral_evidence_is_optional_and_unknown_values_fail_closed_to_unknown() = runTest {
        val engine = MockEngine {
            respond(
                content = """[
                    {"membershipId":"known","displayName":"Known","availability":"Reachable","presenceEvidence":"Connected","presenceObservedAtUtc":"2026-10-09T12:00:00Z","presenceFullyCovered":true},
                    {"membershipId":"legacy","displayName":"Legacy","availability":"Offline"},
                    {"membershipId":"future","displayName":"Future","availability":"NewWireValue","presenceEvidence":"NewEvidence"}
                ]""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        val api = NqrbCallingDirectoryApi(HttpClient(engine), "https://api.example", FixedSessionVault(session()))

        val result = api.loadCallableParticipants().associateBy { it.membershipId }

        assertEquals(PresenceEvidence.Connected, result.getValue("known").presenceEvidence)
        assertEquals(true, result.getValue("known").presenceFullyCovered)
        assertEquals(PresenceEvidence.Unknown, result.getValue("legacy").presenceEvidence)
        assertEquals(PresenceEvidence.Unknown, result.getValue("future").presenceEvidence)
        assertEquals(CallingParticipantAvailability.Offline, result.getValue("future").availability)
    }

    private class FixedSessionVault(
        private val restored: MobileSession?,
    ) : SessionVault {
        override suspend fun restore() = restored
        override suspend fun save(session: MobileSession) = Unit
        override suspend fun clear() = Unit
    }

    private fun session() = MobileSession(
        accessToken = "access-token",
        accessExpiresAtUtc = "2099-01-01T00:00:00Z",
        refreshToken = "refresh-token",
        refreshExpiresAtUtc = "2099-02-01T00:00:00Z",
        identity = ApplicationIdentity(
            membershipId = "self-member",
            subjectId = "subject",
            displayName = "Current user",
            kind = IdentityKind.Registered,
            applicationKey = "nqrb",
        ),
    )
}
