package io.github.sparkcyf.voicesipagent.app

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Push notifications to an iPhone (or any phone) through ntfy (https://ntfy.sh), for when the
 * softphone app is asleep: an incoming call, a missed call or a text. The iPhone subscribes to
 * the same topic in the free ntfy app. Tapping the call notification and opening the softphone
 * lets it register again; the gateway keeps the call waiting meanwhile (SipConfig.waitForPhoneMs).
 *
 * The topic name is the only secret: anyone who knows it can read the messages, so it is a long
 * random string. Messages pass through the ntfy server (not end-to-end encrypted).
 */
object NtfyPush {
    private const val PREFS = "ntfy"
    private const val DEFAULT_SERVER = "https://ntfy.sh"
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "ntfy").apply { isDaemon = true } }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun topic(ctx: Context): String = prefs(ctx).getString("topic", "").orEmpty()
    fun server(ctx: Context): String = prefs(ctx).getString("server", DEFAULT_SERVER).orEmpty().ifBlank { DEFAULT_SERVER }.trimEnd('/')
    fun includeText(ctx: Context): Boolean = prefs(ctx).getBoolean("include_text", true)
    fun enabled(ctx: Context): Boolean = topic(ctx).isNotBlank()

    fun save(ctx: Context, topic: String, server: String, includeText: Boolean) {
        prefs(ctx).edit()
            .putString("topic", topic.trim())
            .putString("server", server.trim().ifBlank { DEFAULT_SERVER })
            .putBoolean("include_text", includeText)
            .apply()
    }

    /** A long random topic, hard to guess. */
    fun newTopic(): String = "simbridge-" + java.util.UUID.randomUUID().toString().replace("-", "")

    /**
     * Tapping the call notification runs the iPhone Shortcut "Open Linphone" (one "Open App: Linphone"
     * action), which opens Linphone. Linphone itself has no documented URL that only opens the app.
     */
    private const val OPEN_LINPHONE = "shortcuts://run-shortcut?name=Open%20Linphone"

    fun incomingCall(ctx: Context, number: String?, name: String?) =
        send(ctx, "📞 Incoming call", "${who(number, name)} is calling. Tap to open Linphone.", "urgent", "telephone_receiver",
            click = OPEN_LINPHONE)

    fun missedCall(ctx: Context, number: String?, name: String?) =
        send(ctx, "Missed call", "Missed call from ${who(number, name)}.", "high", "x")

    fun sms(ctx: Context, from: String?, name: String?, text: String) {
        val body = if (includeText(ctx)) text else "New text (open Linphone to read it)."
        send(ctx, "💬 ${who(from, name)}", body, "high", "speech_balloon")
    }

    fun test(ctx: Context, done: (Boolean, String) -> Unit) =
        send(ctx, "SimBridge test", "Notifications work. Tap this to check that Linphone opens.", "default", "white_check_mark",
            click = OPEN_LINPHONE, done = done)

    private fun who(number: String?, name: String?): String = when {
        !name.isNullOrBlank() && !number.isNullOrBlank() -> "$name ($number)"
        !name.isNullOrBlank() -> name
        !number.isNullOrBlank() -> number
        else -> "Unknown number"
    }

    private fun send(ctx: Context, title: String, body: String, priority: String, tags: String,
                     click: String? = null, done: ((Boolean, String) -> Unit)? = null) {
        val topic = topic(ctx)
        if (topic.isBlank()) { done?.invoke(false, "no topic set"); return }
        val url = "${server(ctx)}/$topic"
        io.execute {
            val result = runCatching {
                val c = URL(url).openConnection() as HttpURLConnection
                try {
                    c.requestMethod = "POST"
                    c.connectTimeout = 10_000
                    c.readTimeout = 10_000
                    c.doOutput = true
                    // Header values must be ASCII; the emoji-free title goes in the header only when it is.
                    c.setRequestProperty("Title", title.filter { it.code in 32..126 }.trim().ifEmpty { "SimBridge" })
                    c.setRequestProperty("Priority", priority)
                    c.setRequestProperty("Tags", tags)
                    if (click != null) c.setRequestProperty("Click", click)
                    c.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                    c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    c.responseCode
                } finally {
                    c.disconnect()
                }
            }
            val code = result.getOrNull()
            val ok = code != null && code in 200..299
            val why = result.exceptionOrNull()?.message ?: "HTTP $code"
            if (ok) AppLog.i("ntfy: sent \"${title.filter { it.code in 32..126 }.trim()}\"")
            else AppLog.w("ntfy: send failed: $why")
            done?.invoke(ok, if (ok) "sent" else why)
        }
    }
}
