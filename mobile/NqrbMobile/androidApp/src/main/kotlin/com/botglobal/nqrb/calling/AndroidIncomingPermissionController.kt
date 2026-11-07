package com.botglobal.nqrb.calling

import com.botglobal.mobile.platform.device.PermissionController
import com.botglobal.mobile.platform.device.PermissionKind
import com.botglobal.mobile.platform.device.PermissionState
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume

internal interface AndroidIncomingPermissionHost {
    fun state(permission: PermissionKind): PermissionState
    /** Registry key is unique to this host AND this request; old results have no new recipient. */
    fun launch(key: String, permission: PermissionKind, result: (PermissionState) -> Unit): () -> Unit
}

/** Nqrb owns this port for both calls and chat. Shared/ENPO permissions are untouched. */
internal class AndroidIncomingPermissionController(
    private val host: AndroidIncomingPermissionHost,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val hostId: String = java.util.UUID.randomUUID().toString(),
) : PermissionController {
    private val requests = Mutex()
    private val cleanupScope = CoroutineScope(SupervisorJob() + main)
    private var serial = 0L
    private var destroyed = false
    private class Pending(val continuation: CancellableContinuation<PermissionState>) {
        var unregister: (() -> Unit)? = null
    }
    private var pending: Pending? = null

    override suspend fun state(permission: PermissionKind): PermissionState = withContext(main) {
        if (destroyed) PermissionState.Unavailable else host.state(permission)
    }
    override suspend fun requestAfterExplanation(permission: PermissionKind): PermissionState = withContext(main) {
        requests.withLock {
            if (destroyed) return@withLock PermissionState.Unavailable
            val state = host.state(permission)
            if (state in setOf(PermissionState.Granted, PermissionState.Unavailable)) return@withLock state
            var request: Pending? = null
            try {
                suspendCancellableCoroutine { continuation ->
                    val own = Pending(continuation)
                    request = own
                    pending = own
                    continuation.invokeOnCancellation {
                        cleanupScope.launch {
                            if (pending === own) pending = null
                            own.unregister?.invoke(); own.unregister = null
                        }
                    }
                    try {
                        own.unregister = host.launch("nqrb-permission:$hostId:${++serial}", permission) { result ->
                            // ActivityResultRegistry delivers on main. Detach BEFORE Main.immediate resumes.
                            if (pending === own && !destroyed) {
                                pending = null
                                if (continuation.isActive) continuation.resume(result)
                            }
                        }
                    } catch (_: Exception) {
                        if (pending === own) pending = null
                        if (continuation.isActive) continuation.resume(PermissionState.Unavailable)
                    }
                }
            } finally {
                request?.let { own ->
                    if (pending === own) pending = null
                    own.unregister?.invoke(); own.unregister = null
                }
            }
        }
    }

    /** Called by the owning Activity on main; no callback can migrate into a recreated host. */
    fun destroy() {
        destroyed = true
        val own = pending
        pending = null
        own?.unregister?.invoke(); own?.unregister = null
        own?.continuation?.cancel()
        cleanupScope.cancel()
    }
}
