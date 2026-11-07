package com.botglobal.nqrb.calling

import com.botglobal.mobile.platform.identity.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal enum class AndroidIncomingBinding { Uninitialized, Bound, Revoked }
internal data class AndroidIncomingAccountRevision(val binding: AndroidIncomingBinding, val revision: String, val principal: String? = null)
internal interface AndroidIncomingAccountMutations {
    fun revision(): AndroidIncomingAccountRevision
    fun replace(expected: AndroidIncomingAccountRevision, principal: String?): AndroidIncomingAccountRevision?
    fun revoke()
}

/** Calling has no credential mutation authority and never bootstraps from a disk read. */
internal class AndroidIncomingCallingVault(
    private val raw: SessionVault,
    private val authority: AndroidIncomingAccountMutations,
    private val principal: (MobileSession) -> String,
) : SessionVault {
    override suspend fun restore(): MobileSession? {
        val before = authority.revision()
        if (before.binding != AndroidIncomingBinding.Bound) return null
        val session = raw.restore() ?: return null
        if (authority.revision() != before || session.identity.applicationKey != "nqrb" ||
            principal(session) != before.principal) return null
        return session
    }
    override suspend fun save(session: MobileSession): Unit = error("calling_vault_read_only")
    override suspend fun clear(): Unit = error("calling_vault_read_only")
}

/** This readiness is independent of chat, contacts, push and the general Activity. */
internal class AndroidIncomingCallReadiness(
    private val gateway: FederatedIdentityGateway,
    private val vault: SessionVault,
    private val allowedVersion: suspend () -> Boolean,
) {
    private val mutex = Mutex()
    suspend fun session(currentProcess: Boolean = false): MobileSession? = mutex.withLock {
        if (!allowedVersion()) return@withLock null
        // A trusted warm delivery already has a Bound calling credential. GetIncoming below
        // remains authoritative; refreshing here could rotate its provisional adapter binding.
        if (currentProcess) {
            val stored = vault.restore()
            if (stored != null && runCatching {
                    kotlin.time.Instant.parse(stored.accessExpiresAtUtc).toEpochMilliseconds() > System.currentTimeMillis() + 60_000
                }.getOrDefault(false)) return@withLock stored
        }
        // Only the decorated, authoritative gateway can perform the initial migration.
        gateway.restore() ?: return@withLock null
        vault.restore()
    }
}

/** Reads and refreshes cannot rearm a tombstone. Only a successful interactive exchange can. */
internal class AndroidIncomingSessionVault(
    private val delegate: SessionVault,
    private val tickets: AndroidIncomingAccountMutations,
    private val principal: (MobileSession) -> String,
) : SessionVault {
    private val mutations = Mutex()
    private class Permit(val vault: AndroidIncomingSessionVault, var revision: AndroidIncomingAccountRevision,
        val interactive: Boolean) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Permit>
        var savedPrincipal: String? = null
    }

    override suspend fun restore(): MobileSession? = mutations.withLock { delegate.restore() }
    override suspend fun save(session: MobileSession) = mutations.withLock {
        val permit = currentCoroutineContext()[Permit]?.takeIf { it.vault === this }
        val before = tickets.revision()
        val key = principal(session)
        check(permit == null || permit.revision == before) { "incoming_account_revision_changed" }
        if (permit?.interactive == true) {
            // A partial credential write must leave old capabilities revoked.
            if (permit.savedPrincipal == null) {
                permit.revision = tickets.replace(before, null) ?: error("incoming_account_revision_changed")
            }
        } else {
            check((before.binding == AndroidIncomingBinding.Bound && before.principal == key) ||
                (permit != null && before.binding == AndroidIncomingBinding.Uninitialized)) { "incoming_account_not_bound" }
        }
        delegate.save(session)
        check(tickets.revision() == (permit?.revision ?: before)) { "incoming_account_revision_changed" }
        if (permit != null) permit.savedPrincipal = key
    }
    override suspend fun clear() = mutations.withLock {
        val permit = currentCoroutineContext()[Permit]?.takeIf { it.vault === this }
        check(permit == null || tickets.revision() == permit.revision) { "incoming_account_revision_changed" }
        tickets.revoke()
        if (permit != null) permit.revision = tickets.revision()
        delegate.clear()
    }

    suspend fun <T> observe(action: suspend () -> T): T {
        val revision = tickets.revision()
        check(revision.binding != AndroidIncomingBinding.Revoked) { "incoming_account_revoked" }
        return withContext(Permit(this, revision, false)) { action() }
    }

    fun gateway(delegate: FederatedIdentityGateway): FederatedIdentityGateway = object : FederatedIdentityGateway {
        override suspend fun restore(): MobileSession? {
            val permit = Permit(this@AndroidIncomingSessionVault, tickets.revision(), false)
            if (permit.revision.binding == AndroidIncomingBinding.Revoked) return null
            val restored = withContext(permit) { delegate.restore() } ?: return null
            return mutations.withLock {
                val current = tickets.revision()
                if (current != permit.revision) return@withLock null
                val key = principal(restored)
                when (current.binding) {
                    // One-time migration requires the API's authoritative result, never a raw read.
                    AndroidIncomingBinding.Uninitialized -> if (tickets.replace(current, key) == null) null else restored
                    AndroidIncomingBinding.Bound -> restored.takeIf { current.principal == key }
                    AndroidIncomingBinding.Revoked -> null
                }
            }
        }
        override suspend fun authenticate(credential: FederatedCredential): FederatedSignInResult {
            val permit = Permit(this@AndroidIncomingSessionVault, tickets.revision(), true)
            val result = withContext(permit) { delegate.authenticate(credential) }
            if (result !is FederatedSignInResult.Authenticated) return result
            return mutations.withLock {
                val key = principal(result.session)
                if (permit.savedPrincipal != key || tickets.replace(permit.revision, key) == null)
                    FederatedSignInResult.Failed else result
            }
        }
        override suspend fun logout() = delegate.logout()
    }
}
