package com.enpo.connect

import com.enpo.connect.app.pairing.EnpoFirebaseCallFailure
import com.enpo.connect.app.pairing.EnpoFirebaseConfiguration
import com.enpo.connect.app.pairing.EnpoFirebaseQrContract
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.auth.FirebaseAuth
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal class AndroidEnpoSparkInbox(
    private val auth: FirebaseAuth,
    private val appCheck: FirebaseAppCheck,
    private val configuration: EnpoFirebaseConfiguration,
    private val serverId: String,
) {
    suspend fun call(name: String, payload: Map<String, Any>): Map<String, Any?> {
        check(configuration.isApproved && configuration.environment == "test")
        val user = auth.currentUser?.takeIf { it.isAnonymous && uidPattern.matches(it.uid) }
            ?: throw EnpoFirebaseCallFailure("unauthenticated")
        val idToken = user.getIdToken(false).awaitEnpo().token?.takeIf { it.isNotEmpty() }
            ?: throw EnpoFirebaseCallFailure("unauthenticated")
        val appToken = if (configuration.isLocalEmulator) "local-emulator" else
            appCheck.getAppCheckToken(false).awaitEnpo().token.takeIf { it.isNotEmpty() }
                ?: throw EnpoFirebaseCallFailure("unauthenticated")
        if (auth.currentUser?.uid != user.uid) throw EnpoFirebaseCallFailure("unauthenticated")

        val data = payload.toMutableMap()
        val requestId: String
        val operation: String
        val nonce: String
        when (name) {
            "claimConnectPairingV1" -> {
                val qr = data.remove("qrPayload") as? String
                    ?: throw EnpoFirebaseCallFailure("invalid-argument")
                if (!EnpoFirebaseQrContract.accepts(qr, "test")) throw EnpoFirebaseCallFailure("invalid-argument")
                val challengeId = qr.substringAfterLast(':').substringBefore('.')
                val qrSecret = qr.substringAfter('.')
                val proof = sha256Hex("enpo-spark-test-proof-v1:$qrSecret".toByteArray(Charsets.UTF_8))
                data["challengeId"] = challengeId
                data["sparkProof"] = proof
                requestId = "pair_$challengeId"
                nonce = sha256Hex(("enpo-spark-receipt-v1:$proof:${data["stableDeviceId"]}:" +
                    "${data["installationId"]}:${user.uid}").toByteArray(Charsets.UTF_8))
                operation = "pair"
            }
            "updateConnectPushTokenV1" -> {
                val associationId = data["associationId"] as? String
                    ?: throw EnpoFirebaseCallFailure("invalid-argument")
                if (!associationIdPattern.matches(associationId)) throw EnpoFirebaseCallFailure("invalid-argument")
                requestId = "push_$associationId"
                nonce = UUID.randomUUID().toString()
                operation = "push"
            }
            else -> error("Unexpected ENPO Spark inbox operation.")
        }
        val root = if (configuration.isLocalEmulator) {
            "http://${checkNotNull(configuration.emulatorHost)}:8080"
        } else {
            "https://firestore.googleapis.com"
        }
        val database = "projects/${configuration.projectId}/databases/(default)/documents"
        val server = "connectServers/$serverId"
        val requestPath = "$server/sparkRequests/$requestId"
        val markerPath = "$server/sparkAdmissions/$requestId"
        val documentRoot = "$root/v1/$database"
        val requestUrl = "$documentRoot/$requestPath"
        val markerUrl = "$documentRoot/$markerPath"
        val requestFields = JSONObject(linkedMapOf(
            "state" to field("pending"),
            "firebaseUid" to field(user.uid),
            "operation" to field(operation),
            "nonce" to field(nonce),
            "attestation" to field(appToken),
            "data" to JSONObject().put("mapValue", JSONObject().put("fields", fields(data))),
        ))
        val markerFields = fields(mapOf("firebaseUid" to user.uid, "nonce" to nonce))

        suspend fun submit(requeue: Boolean): Int {
            fun write(path: String, fields: JSONObject) = JSONObject()
                .put("update", JSONObject().put("name", "$database/$path").put("fields", fields))
                .put("currentDocument", JSONObject().put("exists", requeue))
            val envelope = JSONObject().put(
                "writes", JSONArray().put(write(requestPath, requestFields)).put(write(markerPath, markerFields)),
            )
            return exchange("$documentRoot:commit", idToken, appToken, envelope).code
        }

        suspend fun readDocument(url: String): JSONObject? {
            val response = exchange(url, idToken, appToken)
            return when (response.code) {
                200 -> response.body ?: throw EnpoFirebaseCallFailure("invalid-response")
                403, 404 -> null
                else -> throw sparkStatusFailure(response.code)
            }
        }

        suspend fun readReceipt(): Map<String, Any?>? {
            val body = readDocument(requestUrl) ?: return null
            return if (body.optJSONObject("fields")?.optJSONObject("nonce")?.optString("stringValue") == nonce) {
                decodeReceipt(body, user.uid)
            } else {
                null
            }
        }

        suspend fun readPendingNonce(): String? =
            readDocument(markerUrl)?.optJSONObject("fields")?.optJSONObject("nonce")?.optString("stringValue")

        if (operation == "push") {
            submitEnpoSparkPushRequest(
                nonce = nonce,
                submit = ::submit,
                readOwnReceipt = ::readReceipt,
                readPendingNonce = ::readPendingNonce,
                hasSettledReceipt = { readDocument(requestUrl) != null },
                isCurrentUser = { auth.currentUser?.uid == user.uid },
            )?.let { return it }
        } else {
            val initial = submit(requeue = false)
            if (initial !in 200..299) {
                if (initial !in sparkAdmissionConflicts) throw sparkStatusFailure(initial)
                readReceipt()?.let { return it }
                if (readPendingNonce() != nonce) {
                    readReceipt()?.let { return it } // The worker may have finished between reads.
                    throw EnpoFirebaseCallFailure("failed-precondition")
                }
            }
        }

        return withTimeoutOrNull(42_000) {
            while (auth.currentUser?.uid == user.uid) {
                readReceipt()?.let { return@withTimeoutOrNull it }
                delay(2_500)
            }
            throw EnpoFirebaseCallFailure("unauthenticated")
        } ?: throw EnpoFirebaseCallFailure("unavailable")
    }

    private suspend fun exchange(
        url: String,
        idToken: String,
        appToken: String,
        request: JSONObject? = null,
    ): Reply = withContext(Dispatchers.IO) {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.setRequestProperty("Authorization", "Bearer $idToken")
            if (!configuration.isLocalEmulator) connection.setRequestProperty("X-Firebase-AppCheck", appToken)
            if (request != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(request.toString()) }
            }
            val status = connection.responseCode
            val body = if (request == null && status == 200) {
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
            } else {
                null
            }
            Reply(status, body)
        } finally {
            connection.disconnect()
        }
    }

    private fun decodeReceipt(document: JSONObject, uid: String): Map<String, Any?> {
        val receipt = document.getJSONObject("fields")
        if (receipt.optJSONObject("state")?.optString("stringValue") != "done" ||
            receipt.optJSONObject("firebaseUid")?.optString("stringValue") != uid
        ) throw EnpoFirebaseCallFailure("invalid-response")
        receipt.optJSONObject("error")?.optString("stringValue")?.takeIf { it in errorCodes }?.let {
            throw EnpoFirebaseCallFailure(it)
        }
        val result = receipt.optJSONObject("result")?.optJSONObject("mapValue")?.optJSONObject("fields")
            ?: throw EnpoFirebaseCallFailure("invalid-response")
        return result.keys().asSequence().associateWith { key ->
            val value = result.getJSONObject(key)
            when {
                value.has("stringValue") -> value.getString("stringValue")
                value.has("integerValue") -> value.getString("integerValue").toLongOrNull()
                else -> null
            }
        }
    }

    private fun sha256Hex(value: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }

    private fun fields(values: Map<String, Any>) = JSONObject(values.mapValues { field(it.value) })

    private fun field(value: Any) = when (value) {
        is String -> JSONObject().put("stringValue", value)
        is Int, is Long -> JSONObject().put("integerValue", value.toString())
        else -> error("Unexpected ENPO Spark request field.")
    }

    private data class Reply(val code: Int, val body: JSONObject?)

    private companion object {
        val uidPattern = Regex("[A-Za-z0-9_-]{1,128}")
        val associationIdPattern = Regex("[A-Za-z0-9_-]{43}")
        val errorCodes = setOf(
            "invalid-argument", "not-found", "permission-denied", "failed-precondition",
            "deadline-exceeded", "unauthenticated", "already-exists",
        )
    }
}

private val sparkAdmissionConflicts = setOf(403, 404, 409)

private fun sparkStatusFailure(status: Int) = EnpoFirebaseCallFailure(
    when (status) {
        400 -> "invalid-argument"
        401 -> "unauthenticated"
        403 -> "permission-denied"
        else -> "unavailable"
    },
)

internal suspend fun <Receipt : Any> submitEnpoSparkPushRequest(
    nonce: String,
    submit: suspend (requeue: Boolean) -> Int,
    readOwnReceipt: suspend () -> Receipt?,
    readPendingNonce: suspend () -> String?,
    hasSettledReceipt: suspend () -> Boolean,
    isCurrentUser: () -> Boolean,
): Receipt? {
    suspend fun trySubmit(requeue: Boolean): Boolean {
        if (!isCurrentUser()) throw EnpoFirebaseCallFailure("unauthenticated")
        val status = submit(requeue)
        if (status in 200..299) return true
        if (status in sparkAdmissionConflicts) return false
        throw sparkStatusFailure(status)
    }

    suspend fun recreateRequest(): Receipt? {
        // The same immutable commit uses exists=false for both documents. Firestore still
        // enforces ownership and rejects the whole commit if either document exists.
        if (trySubmit(requeue = false)) return null
        readOwnReceipt()?.let { return it }
        if (readPendingNonce() == nonce) return null
        // These reads cannot distinguish a missing slot from a rule-denied slot.
        throw EnpoFirebaseCallFailure("unavailable")
    }

    if (trySubmit(requeue = false)) return null
    readOwnReceipt()?.let { return it }
    if (trySubmit(requeue = true)) return null

    readOwnReceipt()?.let { return it }
    val settled = hasSettledReceipt()
    if (!settled) {
        val pendingNonce = readPendingNonce()
        if (pendingNonce == nonce) return null
        if (pendingNonce == null) return recreateRequest()
    }

    awaitEnpoSparkPushCooldown(
        isSettled = { settled || hasSettledReceipt() },
        isCurrentUser = isCurrentUser,
    )
    readOwnReceipt()?.let { return it }
    if (trySubmit(requeue = true)) return null

    readOwnReceipt()?.let { return it }
    if (!hasSettledReceipt()) {
        val pendingNonce = readPendingNonce()
        if (pendingNonce == nonce) return null
        if (pendingNonce == null) return recreateRequest()
    }
    throw EnpoFirebaseCallFailure("unavailable")
}

internal suspend fun awaitEnpoSparkPushCooldown(
    isSettled: suspend () -> Boolean,
    isCurrentUser: () -> Boolean,
) {
    val settled = withTimeoutOrNull(80_000) {
        while (isCurrentUser()) {
            if (isSettled()) return@withTimeoutOrNull true
            delay(2_500)
        }
        throw EnpoFirebaseCallFailure("unauthenticated")
    }
    if (settled != true) throw EnpoFirebaseCallFailure("unavailable")

    // The server starts this cooldown when it publishes the receipt.
    delay(61_000)
    if (!isCurrentUser()) throw EnpoFirebaseCallFailure("unauthenticated")
}
