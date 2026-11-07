package com.botglobal.nqrb.app.state

import com.botglobal.mobile.platform.calling.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class NqrbHomeCallActivityTests {
    private val owner = NqrbHomeOwner("nqrb", "member-a", "subject-a")
    private fun item(id: String = "call") = CallHistoryItem(id, "incoming", "Synthetic", "completed", "2026-11-06T10:00:00Z", 1, 0)
    private class Gateway : CallActivityGateway by UnavailableCallActivityGateway {
        val requests = mutableListOf<Triple<Int, Int, CallHistoryFilter>>()
        var answer: suspend () -> CallHistoryPage = { CallHistoryPage(emptyList(), 1, 50, false) }
        override suspend fun history(page: Int, pageSize: Int, filter: CallHistoryFilter): CallHistoryPage {
            requests += Triple(page, pageSize, filter)
            return answer()
        }
    }

    @Test fun boundedReadUsesOneAllRequestAndDoesNotChangeHistoryState() = runTest {
        val gateway = Gateway()
        val history = CallActivityController(gateway)
        history.loadHistory(CallHistoryFilter.Missed)
        val historyBefore = history.state.value
        gateway.requests.clear()
        gateway.answer = { CallHistoryPage((1..55).map { item("call-$it") }, 1, 50, true) }
        val home = NqrbHomeCallActivity(gateway)
        home.changeOwner(owner)
        home.refresh(owner) { true }
        assertEquals(listOf(Triple(1, 50, CallHistoryFilter.All)), gateway.requests)
        assertEquals(50, home.state.value.rows.size)
        assertTrue(home.state.value.hasMore)
        assertEquals(historyBefore, history.state.value)
    }

    @Test fun concurrentSameOwnerRefreshesCoalesce() = runTest {
        val gate = CompletableDeferred<Unit>()
        val gateway = Gateway().apply { answer = { gate.await(); CallHistoryPage(listOf(item()), 1, 50, false) } }
        val home = NqrbHomeCallActivity(gateway)
        home.changeOwner(owner)
        val first = launch { home.refresh(owner) { true } }
        runCurrent()
        home.refresh(owner) { true }
        assertEquals(1, gateway.requests.size)
        gate.complete(Unit); first.join()
        assertEquals(1, home.state.value.rows.size)
    }

    @Test fun slowNonCooperativeResponseCannotSurviveClearOrABA() = runTest {
        val gate = CompletableDeferred<Unit>()
        val gateway = Gateway().apply { answer = { withContext(NonCancellable) { gate.await() }; CallHistoryPage(listOf(item()), 1, 50, false) } }
        val home = NqrbHomeCallActivity(gateway)
        home.changeOwner(owner)
        val first = launch { home.refresh(owner) { true } }
        runCurrent()
        home.changeOwner(NqrbHomeOwner("nqrb", "member-b", "subject-b"))
        home.changeOwner(owner)
        gate.complete(Unit); first.join()
        assertTrue(home.state.value.rows.isEmpty())
        assertFalse(home.state.value.loaded)
    }

    @Test fun staleAuthorityAtPublicationIsIgnored() = runTest {
        var current = true
        val gateway = Gateway().apply { answer = { current = false; CallHistoryPage(listOf(item()), 1, 50, false) } }
        val home = NqrbHomeCallActivity(gateway)
        home.changeOwner(owner); home.refresh(owner) { current }
        assertTrue(home.state.value.rows.isEmpty())
        assertFalse(home.state.value.loading)
    }

    @Test fun sameOwnerTransientFailureRetainsRowsAndMarksFailure() = runTest {
        val gateway = Gateway().apply { answer = { CallHistoryPage(listOf(item()), 1, 50, false) } }
        val home = NqrbHomeCallActivity(gateway)
        home.changeOwner(owner); home.refresh(owner) { true }
        val successful = home.state.value.rows
        gateway.answer = { error("offline") }
        home.refresh(owner) { true }
        assertEquals(successful, home.state.value.rows)
        assertTrue(home.state.value.failed)
        assertTrue(home.state.value.loaded)
    }

    @Test fun cancellationIsNotReportedAsNetworkFailure() = runTest {
        val gateway = Gateway().apply { answer = { throw CancellationException("cancelled") } }
        val home = NqrbHomeCallActivity(gateway)
        home.changeOwner(owner)
        assertFailsWith<CancellationException> { home.refresh(owner) { true } }
        assertFalse(home.state.value.failed)
        assertFalse(home.state.value.loading)
    }

    @Test fun offlineRetainsOnlySameOwnerAndNoReadForUnknownAuthority() = runTest {
        val gateway = Gateway().apply { answer = { CallHistoryPage(listOf(item()), 1, 50, false) } }
        val home = NqrbHomeCallActivity(gateway)
        home.refresh(owner) { true }
        home.changeOwner(owner); home.refresh(owner) { false }
        assertTrue(gateway.requests.isEmpty())
        home.refresh(owner) { true }; home.setOffline(owner)
        assertTrue(home.state.value.offline)
        assertEquals(1, home.state.value.rows.size)
        home.changeOwner(owner.copy(subject = "other"))
        assertTrue(home.state.value.rows.isEmpty())
        val unavailable = NqrbHomeCallActivity()
        unavailable.changeOwner(owner); unavailable.refresh(owner) { true }
        assertFalse(unavailable.state.value.loaded)
    }

    @Test fun samePrincipalTokenRefreshDoesNotInvalidateInFlightRead() = runTest {
        val gate = CompletableDeferred<Unit>()
        val gateway = Gateway().apply { answer = { gate.await(); CallHistoryPage(listOf(item()), 1, 50, false) } }
        val home = NqrbHomeCallActivity(gateway)
        home.changeOwner(owner)
        val request = launch { home.refresh(owner) { true } }; runCurrent()
        val generation = home.state.value.generation
        home.changeOwner(owner.copy())
        gate.complete(Unit); request.join()
        assertEquals(generation, home.state.value.generation)
        assertTrue(home.state.value.loaded)
    }
}
