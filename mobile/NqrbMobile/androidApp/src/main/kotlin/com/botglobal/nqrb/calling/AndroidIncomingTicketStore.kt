package com.botglobal.nqrb.calling

import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import android.net.Uri
import com.botglobal.mobile.platform.calling.CallId
import com.botglobal.mobile.platform.calling.CallOwner
import com.botglobal.mobile.platform.identity.MobileSession
import com.botglobal.nqrb.NqrbIncomingCallActivity
import java.util.UUID
import org.json.JSONObject

internal fun incomingPrincipal(session: MobileSession): String = session.androidCallingSignalingPrincipalKey()

internal class AndroidIncomingPrivateTicketStore(context: Context) : AndroidIncomingTicketStore, AndroidIncomingAccountMutations {
    private val preferences = context.getSharedPreferences("nqrb_incoming_capabilities", Context.MODE_PRIVATE)
    private val lock = Any()
    @Volatile var actionsAllowed: () -> Boolean = { true }
    var onRevoked: () -> Unit = {}

    override fun revision(): AndroidIncomingAccountRevision = synchronized(lock) {
        val principal = preferences.getString("principal", null)
        val epoch = preferences.getString("epoch", null)
        val binding = if (epoch == null) AndroidIncomingBinding.Uninitialized else
            if (principal == null) AndroidIncomingBinding.Revoked else AndroidIncomingBinding.Bound
        AndroidIncomingAccountRevision(binding, epoch.orEmpty(), principal)
    }

    override fun replace(expected: AndroidIncomingAccountRevision, principal: String?): AndroidIncomingAccountRevision? = synchronized(lock) {
        if (revision() != expected) return@synchronized null
        val epoch = UUID.randomUUID().toString()
        // Retain notification records until exact cleanup has run, even across process death.
        val editor = preferences.edit().putString("principal", principal).putString("epoch", epoch)
        preferences.all.keys.filter { it.startsWith("ticket:") }.forEach(editor::remove)
        check(editor.commit())
        onRevoked()
        revision()
    }

    override fun account(): AndroidIncomingAccount? = synchronized(lock) {
        val principal = preferences.getString("principal", null) ?: return@synchronized null
        val epoch = preferences.getString("epoch", null) ?: return@synchronized null
        AndroidIncomingAccount(principal, epoch)
    }

    override fun revoke() = synchronized(lock) {
        replace(revision(), null)
        Unit
    }

    override fun put(ticket: AndroidIncomingTicket) = synchronized(lock) {
        if (!actionsAllowed() || account() != AndroidIncomingAccount(ticket.principal, ticket.accountEpoch)) return@synchronized
        val json = JSONObject().put("action", ticket.action.name).put("owner", ticket.owner.value)
            .put("call", ticket.callId.value).put("app", ticket.application).put("principal", ticket.principal)
            .put("epoch", ticket.accountEpoch).put("expiry", ticket.expiresAt).put("process", ticket.processInstance)
        val editor = preferences.edit()
        // Bound private storage; expired capabilities have no remaining authority.
        preferences.all.filterKeys { it.startsWith("ticket:") }.forEach { (key, value) ->
            val expiry = runCatching { JSONObject(value as String).getLong("expiry") }.getOrDefault(0L)
            if (expiry <= System.currentTimeMillis()) editor.remove(key)
        }
        val liveCount = preferences.all.filterKeys { it.startsWith("ticket:") }.values.count {
            runCatching { JSONObject(it as String).getLong("expiry") > System.currentTimeMillis() }.getOrDefault(false)
        }
        if (liveCount >= 64) return@synchronized
        check(editor.putString("ticket:${ticket.capability}", json.toString()).commit())
    }

    override fun peek(capability: String, action: AndroidIncomingAction): AndroidIncomingTicket? = synchronized(lock) {
        if (!capability.matches(Regex("[a-f0-9-]{36}"))) return@synchronized null
        val key = "ticket:$capability"
        val raw = preferences.getString(key, null) ?: return@synchronized null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return@synchronized null
        if (json.optString("action") != action.name) return@synchronized null
        runCatching {
            AndroidIncomingTicket(capability, action, CallOwner(json.getString("owner")), CallId(json.getString("call")),
                json.getString("app"), json.getString("principal"), json.getString("epoch"), json.getLong("expiry"), json.getString("process"))
        }.getOrNull()
    }

    override fun consume(capability: String, action: AndroidIncomingAction): AndroidIncomingTicket? = synchronized(lock) {
        val ticket = peek(capability, action) ?: return@synchronized null
        if (!preferences.edit().remove("ticket:$capability").commit()) return@synchronized null
        ticket
    }

    fun notificationRecords(): List<AndroidIncomingNotificationRecord> = synchronized(lock) {
        preferences.all.filterKeys { it.startsWith("notification:") }.values.mapNotNull { raw -> runCatching {
            val json = JSONObject(raw as String)
            AndroidIncomingNotificationRecord(CallOwner(json.getString("owner")), CallId(json.getString("call")),
                AndroidIncomingAccount(json.getString("principal"), json.getString("epoch")), json.getLong("expiry"), json.getString("process"))
        }.getOrNull() }
    }

    fun recordNotification(record: AndroidIncomingNotificationRecord) = synchronized(lock) {
        if (!actionsAllowed() || account() != record.account) return@synchronized false
        if (notificationRecords().none { it.owner == record.owner } && notificationRecords().size >= 16) return@synchronized false
        val json = JSONObject().put("owner", record.owner.value).put("call", record.callId.value)
            .put("principal", record.account.principal).put("epoch", record.account.epoch)
            .put("expiry", record.expiresAt).put("process", record.process)
        preferences.edit().putString("notification:${record.owner.value}", json.toString()).commit()
    }
    fun forgetNotification(record: AndroidIncomingNotificationRecord) = synchronized(lock) {
        if (notificationRecords().contains(record)) check(preferences.edit().remove("notification:${record.owner.value}").commit())
    }
    fun withNotificationAuthority(record: AndroidIncomingNotificationRecord, notify: () -> Unit): Boolean = synchronized(lock) {
        if (!actionsAllowed() || account() != record.account || System.currentTimeMillis() >= record.expiresAt ||
            !notificationRecords().contains(record)) return@synchronized false
        notify()
        true
    }
}

internal object AndroidIncomingIntents {
    private const val CapabilityExtra = "nqrb_incoming_capability"
    private const val ActionPrefix = "com.botglobal.nqrb.incoming."

    fun pending(context: Context, ticket: AndroidIncomingTicket): PendingIntent {
        val intent = Intent(context, if (ticket.action == AndroidIncomingAction.Reject) NqrbCallActionReceiver::class.java else NqrbIncomingCallActivity::class.java)
            .setAction(ActionPrefix + ticket.action.name)
            .setData(Uri.parse("nqrb-incoming://capability/${ticket.capability}"))
            .putExtra(CapabilityExtra, ticket.capability)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
        return if (ticket.action == AndroidIncomingAction.Reject) PendingIntent.getBroadcast(context, 0, intent, flags)
        else PendingIntent.getActivity(context, 0, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS), flags)
    }

    /** Legacy MainActivity PIs forward the original capability without consuming or trusting extras. */
    fun forward(context: Context, original: Intent): Intent? {
        val (capability, action) = read(original) ?: return null
        if (action == AndroidIncomingAction.Reject) return null
        return Intent(context, NqrbIncomingCallActivity::class.java)
            .setAction(ActionPrefix + action.name)
            .setData(Uri.parse("nqrb-incoming://capability/$capability"))
            .putExtra(CapabilityExtra, capability)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
    }

    fun read(intent: Intent): Pair<String, AndroidIncomingAction>? {
        val action = AndroidIncomingAction.entries.firstOrNull { intent.action == ActionPrefix + it.name } ?: return null
        return (intent.getStringExtra(CapabilityExtra) ?: return null) to action
    }
}
