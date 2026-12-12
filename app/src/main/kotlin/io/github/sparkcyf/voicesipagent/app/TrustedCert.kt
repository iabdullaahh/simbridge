package io.github.sparkcyf.voicesipagent.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.sparkcyf.voicesipagent.app.acme.AcmeClient
import io.github.sparkcyf.voicesipagent.app.acme.DuckDns
import io.github.sparkcyf.voicesipagent.app.acme.TlsCertStore
import java.io.File
import javax.net.ssl.SSLContext

/**
 * A real (Let's Encrypt) certificate for a free DuckDNS name, so Linphone trusts the gateway's
 * TLS 1.2 port with full certificate checks. Linphone refuses the gateway's own self-made
 * certificate, and on iPhone it cannot be told to trust it. The phone gets and renews the
 * certificate itself (dns-01 challenge through the DuckDNS API).
 */
object TrustedCert {
    private const val PREFS = "trusted_cert"
    private const val CHECK_EVERY_MS = 12 * 3600_000L
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @Volatile var lastStatus: String = ""
        private set
    private var renewalsStarted = false

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun store(ctx: Context) = TlsCertStore(File(ctx.filesDir, "letsencrypt"))

    fun name(ctx: Context): String = prefs(ctx).getString("name", "") ?: ""
    fun token(ctx: Context): String = prefs(ctx).getString("token", "") ?: ""
    /** The address the DuckDNS name points to (what the iPhone connects to). */
    fun address(ctx: Context): String = prefs(ctx).getString("ip", "") ?: ""

    fun configured(ctx: Context) = name(ctx).isNotBlank() && token(ctx).isNotBlank()

    /**
     * The relay server's public IPv4 when the name points at one (not a home/LAN or Tailscale
     * address): phones then reach this phone through that server, and SIP must advertise it.
     */
    fun relayAddress(ctx: Context): String? {
        val ip = address(ctx).trim()
        val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return null
        val (a, b) = parts[0] to parts[1]
        val private = a == 10 || a == 127 || a == 0 || (a == 172 && b in 16..31) || (a == 192 && b == 168) ||
            (a == 169 && b == 254) || (a == 100 && b in 64..127) || a >= 224
        return if (private) null else ip
    }

    fun save(ctx: Context, name: String, token: String, ip: String) {
        prefs(ctx).edit().putString("name", DuckDns.sub(name)).putString("token", token.trim()).putString("ip", ip.trim()).apply()
    }

    /** Full name, e.g. myname.duckdns.org, when a valid certificate for the saved name is installed. */
    fun domain(ctx: Context): String? {
        if (!configured(ctx)) return null
        val st = store(ctx)
        val d = st.domain() ?: return null
        return if (st.hasCert() && d == DuckDns.fqdn(name(ctx)) && st.notAfter() > System.currentTimeMillis()) d else null
    }

    /** Server context with the Let's Encrypt chain, or null (the port then uses the self-made key). */
    fun sslContext(ctx: Context): SSLContext? {
        if (domain(ctx) == null) return null
        return runCatching { store(ctx).serverContext() }.onFailure { AppLog.w("cert: cannot load", it) }.getOrNull()
    }

    fun describe(ctx: Context): String {
        if (running) return lastStatus.ifEmpty { "Working…" }
        val d = domain(ctx) ?: return if (lastStatus.isNotEmpty()) lastStatus else "No certificate yet"
        val days = (store(ctx).notAfter() - System.currentTimeMillis()) / 86_400_000L
        return "Certificate for $d, valid $days more days (renews by itself)"
    }

    /**
     * Points the name at the saved address and gets a certificate. Runs in the background
     * (it takes about a minute) and restarts SIP when done. [done] runs on the main thread.
     */
    fun issue(ctx: Context, rt: GatewayRuntime, done: (Boolean, String) -> Unit = { _, _ -> }) {
        val app = ctx.applicationContext
        if (running) { done(false, "Already working"); return }
        if (!configured(app)) { done(false, "Enter the DuckDNS name and token first"); return }
        running = true
        status("Starting…")
        Thread({
            val result = runCatching {
                val duck = DuckDns(name(app), token(app))
                address(app).takeIf { it.isNotBlank() }?.let {
                    status("Pointing ${DuckDns.fqdn(name(app))} at $it")
                    duck.setAddress(it)
                }
                val st = store(app)
                val fqdn = DuckDns.fqdn(name(app))
                val client = AcmeClient(AcmeClient.LETS_ENCRYPT, st.accountKey(), null) { m -> status(m) }
                val pem = client.issue(fqdn, st.newDomainKey(), duck)
                st.saveChain(pem, fqdn)
                fqdn
            }
            running = false
            result.onSuccess { fqdn ->
                status("Certificate ready for $fqdn")
                AppLog.i("cert: Let's Encrypt certificate installed for $fqdn")
                rt.restartSip()
                main.post { done(true, describe(app)) }
            }.onFailure { e ->
                status("Failed: ${e.message ?: e.toString()}")
                AppLog.w("cert: failed", e)
                main.post { done(false, lastStatus) }
            }
        }, "acme").apply { isDaemon = true }.start()
    }

    /** Only updates the address record (e.g. after the home IP or the Tailscale IP changed). */
    fun updateAddress(ctx: Context, rt: GatewayRuntime, done: (Boolean, String) -> Unit) {
        val app = ctx.applicationContext
        Thread({
            val r = runCatching { DuckDns(name(app), token(app)).setAddress(address(app)) }
            // Switching between home and relay changes what SIP advertises: apply it now.
            if (r.isSuccess) {
                AppLog.i("cert: ${DuckDns.fqdn(name(app))} now points at ${address(app)}" +
                    (relayAddress(app)?.let { " (relay server)" } ?: ""))
                rt.restartSip()
            }
            main.post { done(r.isSuccess, r.exceptionOrNull()?.message ?: "${DuckDns.fqdn(name(app))} → ${address(app)}") }
        }, "duckdns").apply { isDaemon = true }.start()
    }

    /** Checks twice a day and renews when less than a third of the certificate's life is left. */
    fun startRenewals(ctx: Context, rt: GatewayRuntime) {
        val app = ctx.applicationContext
        if (renewalsStarted) return
        renewalsStarted = true
        val check = object : Runnable {
            override fun run() {
                if (configured(app) && store(app).hasCert() && store(app).needsRenewal(System.currentTimeMillis())) {
                    AppLog.i("cert: renewing")
                    issue(app, rt)
                }
                main.postDelayed(this, CHECK_EVERY_MS)
            }
        }
        main.postDelayed(check, 60_000L)
    }

    private fun status(s: String) {
        lastStatus = s
        AppLog.i("cert: $s")
    }
}
