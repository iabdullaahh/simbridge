package io.github.sparkcyf.voicesipagent.app

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.ContactsContract
import android.telephony.SmsManager
import io.github.sparkcyf.voicesipagent.sip.GatewayAlertKind

/** Number -> contact display name on this phone (needs READ_CONTACTS; returns null otherwise). */
object ContactNames {
    @Volatile private var synced: Map<String, String>? = null

    private fun key(n: String) = n.filter(Char::isDigit).takeLast(9)

    /** Names sent by the main phone (its contacts), kept in a private file on this phone. */
    private fun syncedNames(ctx: Context): Map<String, String> = synced ?: runCatching {
        val o = org.json.JSONObject(java.io.File(ctx.filesDir, "contacts.json").readText())
        o.keys().asSequence().associateWith { o.getString(it) }
    }.getOrDefault(emptyMap()).also { synced = it }

    fun importFromPhone(ctx: Context, list: org.json.JSONArray?) {
        list ?: return
        val o = org.json.JSONObject()
        for (i in 0 until minOf(list.length(), 20_000)) {
            val e = list.optJSONObject(i) ?: continue
            val k = key(e.optString("n")); if (k.length >= 3) o.put(k, e.optString("name").take(80))
        }
        java.io.File(ctx.filesDir, "contacts.json").writeText(o.toString())
        synced = null
        AppLog.i("contacts: ${o.length()} names from the main phone")
    }

    /**
     * Every name and number on this phone, for the main phones: contacts from all accounts here
     * (Samsung, Google, phone storage) plus the SIM card's own list.
     */
    fun everyNumber(ctx: Context): List<Pair<String, String>> {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return emptyList()
        val out = LinkedHashMap<String, Pair<String, String>>()
        fun add(name: String?, n: String?) {
            if (name.isNullOrBlank() || n.isNullOrBlank()) return
            val k = key(n); if (k.length >= 3 && k !in out) out[k] = name.take(80) to n
        }
        runCatching {
            ctx.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)
                ?.use { c -> while (c.moveToNext()) add(c.getString(0), c.getString(1)) }
        }
        runCatching {
            ctx.contentResolver.query(Uri.parse("content://icc/adn"), null, null, null, null)?.use { c ->
                val ni = c.getColumnIndex("name"); val pi = c.getColumnIndex("number")
                if (ni >= 0 && pi >= 0) while (c.moveToNext()) add(c.getString(ni), c.getString(pi))
            }
        }
        return out.values.take(10_000)
    }

    fun lookup(ctx: Context, number: String?): String? {
        if (number.isNullOrBlank()) return null
        val own = ownLookup(ctx, number)
        return own ?: key(number).takeIf { it.length >= 3 }?.let { syncedNames(ctx)[it] }
    }

    private fun ownLookup(ctx: Context, number: String): String? {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        return runCatching {
            ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull()
    }
}

/**
 * Finds an SmsManager that works on Android 11. SmsManager only became a system service in
 * Android 12, so getSystemService() returns null on the Tecno; use the static getters there.
 * On dual-SIM phones set to "ask every time" there is no default SMS SIM, so fall back to
 * the first active SIM.
 */
object SmsManagers {
    @Suppress("DEPRECATION")
    fun forSub(ctx: Context, subId: Int?): SmsManager? {
        val sub = subId?.takeIf { it >= 0 } ?: defaultSub(ctx)
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            val base = ctx.getSystemService(SmsManager::class.java)
            if (base != null) return if (sub != null) runCatching { base.createForSubscriptionId(sub) }.getOrDefault(base) else base
        }
        return runCatching { if (sub != null) SmsManager.getSmsManagerForSubscriptionId(sub) else SmsManager.getDefault() }
            .onFailure { AppLog.w("SmsManager unavailable", it) }.getOrNull()
    }

    private fun defaultSub(ctx: Context): Int? {
        val def = android.telephony.SubscriptionManager.getDefaultSmsSubscriptionId()
        if (def >= 0) return def
        return runCatching {
            ctx.getSystemService(android.telephony.SubscriptionManager::class.java)
                ?.activeSubscriptionInfoList?.firstOrNull()?.subscriptionId
        }.getOrNull()
    }
}

/**
 * Sends an SMS from this phone's SIM on behalf of the main phone. [onResult] fires once when the
 * radio has sent every part; [onDelivered] fires once if the network returns delivery reports
 * (true only when every part was delivered). [subId] picks the SIM on dual-SIM phones.
 */
object SmsSender {
    private const val ACTION_SENT = "io.github.sparkcyf.voicesipagent.SMS_SENT"
    private const val ACTION_DELIVERED = "io.github.sparkcyf.voicesipagent.SMS_DELIVERED"

    /** Returns false immediately if sending cannot even be attempted. */
    fun send(ctx: Context, to: String, text: String, subId: Int? = null,
             onDelivered: ((Boolean) -> Unit)? = null, onResult: (Boolean, String) -> Unit): Boolean {
        if (ctx.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            onResult(false, "SEND_SMS not granted")
            return false
        }
        val dest = to.filter { it.isDigit() || it == '+' }
        if (dest.length < 3) { onResult(false, "invalid number"); return false }
        val sms = SmsManagers.forSub(ctx, subId) ?: run { onResult(false, "no SmsManager"); return false }
        val parts = sms.divideMessage(text)
        val token = System.nanoTime().toString()
        val app = ctx.applicationContext
        val sentReceiver = partsReceiver(token, parts.size) { ok, code ->
            onResult(ok, if (ok) "sent" else "radio error $code")
        }
        app.registerReceiver(sentReceiver, IntentFilter(ACTION_SENT), Context.RECEIVER_NOT_EXPORTED)
        val deliveredReceiver = onDelivered?.let { cb ->
            partsReceiver(token, parts.size, timeoutMs = 6 * 3600_000L, app) { ok, _ -> cb(ok) }
                .also { app.registerReceiver(it, IntentFilter(ACTION_DELIVERED), Context.RECEIVER_NOT_EXPORTED) }
        }
        fun pending(action: String, i: Int, salt: Int) = PendingIntent.getBroadcast(ctx, token.hashCode() * 31 + i * 2 + salt,
            Intent(action).setPackage(ctx.packageName).putExtra("token", token),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        val sent = ArrayList(parts.indices.map { pending(ACTION_SENT, it, 0) })
        val delivered = if (onDelivered != null) ArrayList(parts.indices.map { pending(ACTION_DELIVERED, it, 1) }) else null
        return runCatching {
            if (parts.size == 1) sms.sendTextMessage(dest, null, text, sent[0], delivered?.get(0))
            else sms.sendMultipartTextMessage(dest, null, parts, sent, delivered)
            true
        }.getOrElse {
            runCatching { app.unregisterReceiver(sentReceiver) }
            deliveredReceiver?.let { r -> runCatching { app.unregisterReceiver(r) } }
            onResult(false, it.message ?: it.toString())
            false
        }
    }

    /**
     * Counts the per-part results for one message. A delivery report is "delivered" when the
     * status PDU says so; Android reports it with RESULT_OK and a "format"/"pdu" extra.
     */
    private fun partsReceiver(token: String, parts: Int, timeoutMs: Long = 0, app: Context? = null,
                              done: (Boolean, Int) -> Unit) = object : BroadcastReceiver() {
        var remaining = parts
        var failed = false
        var lastCode = 0
        init {
            if (timeoutMs > 0 && app != null) android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed({ if (remaining > 0) { remaining = 0; runCatching { app.unregisterReceiver(this) } } }, timeoutMs)
        }
        override fun onReceive(c: Context, i: Intent) {
            if (i.getStringExtra("token") != token || remaining <= 0) return
            if (resultCode != android.app.Activity.RESULT_OK || !deliveredOk(i)) { failed = true; lastCode = resultCode }
            if (--remaining <= 0) {
                runCatching { c.applicationContext.unregisterReceiver(this) }
                done(!failed, lastCode)
            }
        }
    }

    /** For delivery reports: the SMS-STATUS-REPORT status (0x00..0x1F = delivered). Sent results have no PDU. */
    private fun deliveredOk(i: Intent): Boolean {
        val pdu = i.getByteArrayExtra("pdu") ?: return true
        val sm = runCatching { android.telephony.SmsMessage.createFromPdu(pdu, i.getStringExtra("format")) }.getOrNull() ?: return true
        val st = sm.status
        return st == android.provider.Telephony.Sms.STATUS_COMPLETE || st in 0..0x1F
    }
}

/**
 * Time until empty, from the real drain of the current discharge. Percent readings are whole
 * numbers, so only the moments the percent drops are used (the battery is then exactly at that
 * level), and the rate comes from the last [WINDOW_MS] when that holds enough drops, so a recent
 * change in use (hotspot on, a long call) shows up without one noisy step swinging the answer.
 */
object BatteryEstimate {
    private const val WINDOW_MS = 3 * 3_600_000L
    private const val KEEP_MS = 24 * 3_600_000L
    /** (time, percent) at each drop while discharging; times from a clock that runs during sleep. */
    private val drops = ArrayDeque<Pair<Long, Int>>()
    private var lastPct = -1

    @Synchronized fun note(nowMs: Long, pct: Int, charging: Boolean) {
        if (charging || (lastPct >= 0 && pct > lastPct)) drops.clear()
        else if (lastPct >= 0 && pct < lastPct) drops.addLast(nowMs to pct)
        lastPct = if (charging) -1 else pct
        while (drops.isNotEmpty() && nowMs - drops.first().first > KEEP_MS) drops.removeFirst()
    }

    /** Minutes until empty, or null until at least 2 % has drained over 10 minutes or more. */
    @Synchronized fun minutesLeft(nowMs: Long): Int? {
        val last = drops.lastOrNull() ?: return null
        val recent = drops.filter { nowMs - it.first <= WINDOW_MS }
        val first = (if (recent.size >= 4) recent else drops).first()
        val drained = first.second - last.second
        val took = last.first - first.first
        if (drained < 2 || took < 10 * 60_000L) return null
        val msPerPct = took.toDouble() / drained
        // At the last drop the battery was exactly at last.second; time has passed since.
        val left = last.second * msPerPct - (nowMs - last.first)
        return (left / 60_000).toInt().coerceAtLeast(0)
    }
}

/**
 * Better estimates from the battery's own meters: its charge counter (µAh left) and average
 * current (µA). Smoothed over about 15 minutes so a short burst doesn't swing the answer, and
 * usable at once (no waiting for whole-percent drops, nothing lost when the app restarts).
 * Falls back to [BatteryEstimate] when the phone doesn't report them.
 */
object BatteryMeter {
    private var avgUa = 0.0
    private var lastAt = 0L
    private var lastCharging: Boolean? = null

    private fun bm(ctx: Context) = ctx.getSystemService(BatteryManager::class.java)
    private fun prop(ctx: Context, id: Int) = runCatching { bm(ctx).getIntProperty(id) }.getOrDefault(Int.MIN_VALUE)
        .takeIf { it != Int.MIN_VALUE && it != 0 }

    /** Takes one reading; call on every battery change and about once a minute. */
    @Synchronized fun sample(ctx: Context, charging: Boolean) {
        val ua = (prop(ctx, BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE) ?: prop(ctx, BatteryManager.BATTERY_PROPERTY_CURRENT_NOW))
            ?.let { kotlin.math.abs(it.toDouble()) }?.let { if (it < 20_000) it * 1000 else it } ?: return   // some phones report mA
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastCharging != charging || lastAt == 0L) avgUa = ua
        else {
            val a = ((now - lastAt) / 900_000.0).coerceIn(0.02, 1.0)   // ~15 min time constant
            avgUa += a * (ua - avgUa)
        }
        lastAt = now; lastCharging = charging
    }

    /** Minutes until empty, or null if the meters aren't available. */
    @Synchronized fun minutesLeft(ctx: Context): Int? {
        if (lastCharging != false || avgUa < 30_000) return null
        val uah = prop(ctx, BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.toDouble() ?: return null
        return (uah / avgUa * 60).toInt().coerceIn(0, 7 * 24 * 60)
    }

    /** Minutes to a full charge: the phone's own figure when it has one, else from the charge rate. */
    @Synchronized fun minutesToFull(ctx: Context, pct: Int): Int? {
        if (pct >= 100) return 0
        runCatching { bm(ctx).computeChargeTimeRemaining() }.getOrNull()?.takeIf { it > 0 }?.let { return (it / 60_000).toInt() }
        if (lastCharging != true || avgUa < 50_000) return null
        val uah = prop(ctx, BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.toDouble() ?: return null
        val full = uah * 100 / pct.coerceAtLeast(1)
        // Charging slows down near full: count the last 20 % at about half speed.
        val fast = ((80 - pct).coerceAtLeast(0) / 100.0) * full
        val slow = (full - uah - fast).coerceAtLeast(0.0)
        return ((fast + slow * 2) / avgUa * 60).toInt().coerceIn(1, 24 * 60)
    }
}

object BatteryInfo {
    data class State(val percent: Int, val charging: Boolean)
    fun read(ctx: Context): State? {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        if (level < 0 || scale <= 0) return null
        return State(level * 100 / scale, plugged)
    }
}

/**
 * Status alerts to the main phone (as chat messages from "SimBridge Gateway").
 * Queued while no phone is registered and delivered on the next registration.
 */
class GatewayAlerts(private val send: (GatewayAlertKind, String) -> Boolean) {
    private data class Alert(val kind: GatewayAlertKind, val text: String)
    private val queue = ArrayDeque<Alert>()
    private var lowBatteryWarned = false
    private var lastPlugged: Boolean? = null
    private var shizukuWasUp = false
    private var shizukuDownSince = 0L
    private var shizukuAlerted = false

    @Synchronized fun post(kind: GatewayAlertKind, text: String) {
        if (!send(kind, text)) { queue.addLast(Alert(kind, text)); while (queue.size > 10) queue.removeFirst() }
    }

    @Synchronized fun flush() {
        while (queue.isNotEmpty()) {
            val alert = queue.first()
            if (!send(alert.kind, alert.text)) return
            queue.removeFirst()
        }
    }

    /** Call on every Shizuku state change and periodically; [up] = helper connected. */
    @Synchronized fun shizuku(up: Boolean, now: Long) {
        if (up) {
            if (shizukuAlerted) post(GatewayAlertKind.SHIZUKU, "✅ Call bridging is working again (Shizuku is back).")
            shizukuAlerted = false; shizukuDownSince = 0; shizukuWasUp = true
        } else {
            if (shizukuDownSince == 0L) shizukuDownSince = now
            // After a reboot it may legitimately take a while (Wi-Fi + wireless debugging), so allow 3 min.
            val grace = if (shizukuWasUp) 45_000L else 180_000L
            if (!shizukuAlerted && now - shizukuDownSince > grace) {
                shizukuAlerted = true
                post(GatewayAlertKind.SHIZUKU, "⚠️ Shizuku stopped on the SIM phone — calls can't be bridged. Texts still work. " +
                    "It should restart by itself; if not, open Shizuku on the SIM phone and tap Start.")
            }
        }
    }

    @Synchronized fun battery(b: BatteryInfo.State?) {
        b ?: return
        if (lastPlugged == true && !b.charging) post(GatewayAlertKind.POWER_DISCONNECTED, "🔌 The SIM phone was unplugged (battery ${b.percent}%).")
        lastPlugged = b.charging
        if (!b.charging && b.percent <= 20 && !lowBatteryWarned) {
            lowBatteryWarned = true
            post(GatewayAlertKind.LOW_BATTERY, "🪫 SIM phone battery is low (${b.percent}%). Plug it in to keep calls and texts working.")
        }
        if (b.percent >= 30 || b.charging) lowBatteryWarned = false
    }
}
