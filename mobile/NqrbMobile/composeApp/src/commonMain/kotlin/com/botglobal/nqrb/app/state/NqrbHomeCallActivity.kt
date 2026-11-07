package com.botglobal.nqrb.app.state

import com.botglobal.mobile.platform.calling.CallActivityGateway
import com.botglobal.mobile.platform.calling.CallHistoryFilter
import com.botglobal.mobile.platform.calling.CallHistoryItem
import com.botglobal.mobile.platform.calling.UnavailableCallActivityGateway
import com.botglobal.mobile.platform.identity.MobileSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NqrbHomeOwner(val application: String, val membership: String, val subject: String)

internal fun MobileSession.homeOwner() = NqrbHomeOwner(identity.applicationKey, identity.membershipId, identity.subjectId)

data class NqrbHomeCallSnapshot(
    val owner: NqrbHomeOwner? = null,
    val rows: List<CallHistoryItem> = emptyList(),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val failed: Boolean = false,
    val offline: Boolean = false,
    val hasMore: Boolean = false,
    val generation: Long = 0,
    internal val request: Job? = null,
)

/** Presentation-only, bounded history. It never changes History's filter, detail or badge. */
class NqrbHomeCallActivity(private val gateway: CallActivityGateway = UnavailableCallActivityGateway) {
    val available: Boolean get() = gateway !== UnavailableCallActivityGateway
    private val mutableState = MutableStateFlow(NqrbHomeCallSnapshot())
    val state = mutableState.asStateFlow()

    fun clear() = changeOwner(null, force = true)

    fun changeOwner(owner: NqrbHomeOwner?, force: Boolean = false) {
        while (true) {
            val old = mutableState.value
            if (!force && old.owner == owner) return
            val next = NqrbHomeCallSnapshot(owner = owner, generation = old.generation + 1)
            if (mutableState.compareAndSet(old, next)) {
                old.request?.cancel()
                return
            }
        }
    }

    fun setOffline(owner: NqrbHomeOwner) {
        while (true) {
            val old = mutableState.value
            if (old.owner != owner) return
            val next = old.copy(loading = false, offline = true, generation = old.generation + 1, request = null)
            if (mutableState.compareAndSet(old, next)) { old.request?.cancel(); return }
        }
    }

    suspend fun refresh(owner: NqrbHomeOwner, isCurrent: () -> Boolean) {
        if (!available || !isCurrent()) return
        val job = currentCoroutineContext()[Job]
        val claimed: NqrbHomeCallSnapshot
        while (true) {
            val old = mutableState.value
            if (old.owner != owner || old.loading || !isCurrent()) return
            val next = old.copy(loading = true, failed = false, offline = false, request = job)
            if (mutableState.compareAndSet(old, next)) { claimed = next; break }
        }
        try {
            val page = gateway.history(page = 1, pageSize = 50, filter = CallHistoryFilter.All)
            if (isCurrent()) mutableState.compareAndSet(claimed, claimed.copy(
                rows = page.items.take(50), loading = false, loaded = true, failed = false,
                hasMore = page.hasMore || page.items.size > 50, request = null,
            ))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (isCurrent()) mutableState.compareAndSet(claimed, claimed.copy(loading = false, failed = true, request = null))
        } finally {
            // A cancelled/stale request must release only its own lease, never a newer account's.
            mutableState.compareAndSet(claimed, claimed.copy(loading = false, request = null))
        }
    }
}
