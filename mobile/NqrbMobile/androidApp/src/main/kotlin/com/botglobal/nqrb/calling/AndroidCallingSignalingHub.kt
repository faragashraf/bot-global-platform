package com.botglobal.nqrb.calling

import com.microsoft.signalr.HubConnectionBuilder
import com.microsoft.signalr.HubConnectionState
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Single
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Production transport boundary, also used by deterministic JVM fixtures. */
internal interface AndroidCallingSignalingHub {
    val connected: Boolean
    fun start(): Completable
    fun stop(): Completable
    fun command(method: String, argument: Any): Completable
    fun <T : Any> request(type: Class<T>, method: String, argument: Any): Single<T>
    fun <T : Any> on(method: String, type: Class<T>, callback: (T) -> Unit)
    fun onClosed(callback: () -> Unit)
}

internal fun androidCallingSignalingHub(url: String, token: String): AndroidCallingSignalingHub {
    val hub = HubConnectionBuilder.create(url).withAccessTokenProvider(Single.just(token)).build()
    hub.setKeepAliveInterval(5_000)
    hub.setServerTimeout(30_000)
    return object : AndroidCallingSignalingHub {
        override val connected get() = hub.connectionState == HubConnectionState.CONNECTED
        override fun start() = hub.start()
        override fun stop() = hub.stop()
        override fun command(method: String, argument: Any) = hub.invoke(method, argument)
        override fun <T : Any> request(type: Class<T>, method: String, argument: Any): Single<T> = hub.invoke(type, method, argument)
        override fun <T : Any> on(method: String, type: Class<T>, callback: (T) -> Unit) { hub.on(method, { callback(it) }, type) }
        override fun onClosed(callback: () -> Unit) { hub.onClosed { callback() } }
    }
}

internal suspend fun Completable.callingAwait(): Unit = suspendCancellableCoroutine { continuation ->
    val disposable = subscribe({ continuation.resume(Unit) }, { continuation.resumeWithException(it) })
    continuation.invokeOnCancellation { disposable.dispose() }
}

internal suspend fun <T : Any> Single<T>.callingAwait(): T = suspendCancellableCoroutine { continuation ->
    val disposable = subscribe({ continuation.resume(it) }, { continuation.resumeWithException(it) })
    continuation.invokeOnCancellation { disposable.dispose() }
}
