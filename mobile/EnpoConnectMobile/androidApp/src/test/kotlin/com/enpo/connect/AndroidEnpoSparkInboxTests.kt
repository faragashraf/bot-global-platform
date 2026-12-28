package com.enpo.connect

import com.enpo.connect.app.pairing.EnpoFirebaseCallFailure
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidEnpoSparkInboxTests {
    @Test
    fun cooldownStartsWhenPriorRequestSettlesRatherThanWhenItWasFound() = runTest {
        awaitEnpoSparkPushCooldown(
            isSettled = { testScheduler.currentTime >= 25_000L },
            isCurrentUser = { true },
        )

        assertEquals(86_000L, testScheduler.currentTime)
    }

    @Test
    fun unresolvedSlotTimesOutWithoutReportingAuthenticationFailure() = runTest {
        val result = runCatching {
            awaitEnpoSparkPushCooldown(isSettled = { false }, isCurrentUser = { true })
        }

        assertEquals("unavailable", (result.exceptionOrNull() as EnpoFirebaseCallFailure).code)
        assertEquals(80_000L, testScheduler.currentTime)
    }

    @Test
    fun cleanupBetweenCreateAndReplaceRecreatesTheSameRequestWithoutWaiting() = runTest {
        val attempts = mutableListOf<Boolean>()
        val result = submitEnpoSparkPushRequest<String>(
            nonce = "rotation",
            submit = { requeue ->
                attempts += requeue
                when (attempts.size) {
                    1 -> 409 // The previous receipt exists.
                    2 -> 404 // Cleanup removed both documents before replacement.
                    3 -> 200
                    else -> error("Unexpected additional commit")
                }
            },
            readOwnReceipt = { null },
            readPendingNonce = { null },
            hasSettledReceipt = { false },
            isCurrentUser = { true },
        )

        assertNull(result)
        assertEquals(listOf(false, true, false), attempts)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun cleanupWhileWaitingForCooldownRecreatesTheRequestAfterReplacementFails() = runTest {
        val attempts = mutableListOf<Boolean>()
        val result = submitEnpoSparkPushRequest<String>(
            nonce = "rotation",
            submit = { requeue ->
                attempts += requeue
                when (attempts.size) {
                    1 -> 409
                    2 -> 403 // The previous receipt is still cooling down.
                    3 -> 403 // Cleanup removed that receipt before the second replacement.
                    4 -> 200
                    else -> error("Unexpected additional commit")
                }
            },
            readOwnReceipt = { null },
            readPendingNonce = { null },
            hasSettledReceipt = { attempts.size == 2 },
            isCurrentUser = { true },
        )

        assertNull(result)
        assertEquals(listOf(false, true, true, false), attempts)
        assertEquals(61_000L, testScheduler.currentTime)
    }

    @Test
    fun invisibleSlotAndDeniedRecreationRemainRetryableWithBoundedCommits() = runTest {
        val attempts = mutableListOf<Boolean>()
        val failure = runCatching {
            submitEnpoSparkPushRequest<String>(
                nonce = "rotation",
                submit = { requeue ->
                    attempts += requeue
                    403
                },
                readOwnReceipt = { null },
                readPendingNonce = { null },
                hasSettledReceipt = { false },
                isCurrentUser = { true },
            )
        }.exceptionOrNull() as EnpoFirebaseCallFailure

        assertEquals("unavailable", failure.code)
        assertEquals(listOf(false, true, false), attempts)
    }

    @Test
    fun authenticationFailureDuringRecreationIsPreserved() = runTest {
        val attempts = mutableListOf<Boolean>()
        val failure = runCatching {
            submitEnpoSparkPushRequest<String>(
                nonce = "rotation",
                submit = { requeue ->
                    attempts += requeue
                    if (attempts.size == 3) 401 else 403
                },
                readOwnReceipt = { null },
                readPendingNonce = { null },
                hasSettledReceipt = { false },
                isCurrentUser = { true },
            )
        }.exceptionOrNull() as EnpoFirebaseCallFailure

        assertEquals("unauthenticated", failure.code)
        assertEquals(listOf(false, true, false), attempts)
    }

    @Test
    fun resultFromTheSameRequestIsReusedWithoutAnotherWrite() = runTest {
        val attempts = mutableListOf<Boolean>()
        val result = submitEnpoSparkPushRequest(
            nonce = "rotation",
            submit = { requeue ->
                attempts += requeue
                409
            },
            readOwnReceipt = { "registered" },
            readPendingNonce = { error("Receipt already available") },
            hasSettledReceipt = { error("Receipt already available") },
            isCurrentUser = { true },
        )

        assertEquals("registered", result)
        assertEquals(listOf(false), attempts)
    }
}
