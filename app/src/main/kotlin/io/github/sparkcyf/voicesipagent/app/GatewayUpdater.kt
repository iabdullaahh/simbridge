package io.github.sparkcyf.voicesipagent.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import io.github.sparkcyf.voicesipagent.voice.GitHubRelease
import java.io.File

/**
 * Keeps SimBridge Gateway up to date from GitHub releases, without anyone touching the SIM
 * phone: download the release APK, check it against SHA256SUMS.txt, then install it silently
 * through Shizuku (pm install). Without Shizuku it uses Android's package installer, which is
 * silent after the first update on Android 12+. Checks once a day, or when a main phone asks.
 */
object GatewayUpdater {
    private const val PREFS = "gateway_update"
    private const val TECNO_FORK = true
    @Volatile private var running = false

    fun autoEnabled(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("auto", true)

    private fun current(ctx: Context) =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "0"

    /**
     * Updates if a newer release exists. [force]: now, even if checked today (a main phone asked).
     * [privileged] runs a Shizuku action and returns its text, or null when Shizuku isn't running.
     * [say] tells the main phones what is happening.
     */
    fun check(ctx: Context, force: Boolean, privileged: (String, String) -> String?, say: (String) -> Unit = {}) {
        // Tecno fork: never pull the original project's releases over this build (they lack the
        // Tecno fixes, are signed with another key, and the daily check hit GitHub's rate limit).
        // Updates are the fork's own GitHub Actions APK, installed by hand.
        if (TECNO_FORK) {
            if (force) say("ℹ️ This Tecno build updates by hand: install the APK from your GitHub Actions build.")
            return
        }
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!force && (!autoEnabled(ctx) || System.currentTimeMillis() - p.getLong("at", 0) < 86_400_000L)) return
        if (running) return
        running = true
        Thread({
            try {
                p.edit().putLong("at", System.currentTimeMillis()).apply()
                val rel = GitHubRelease.latest()
                val mine = current(ctx)
                if (!GitHubRelease.newer(rel.version, mine)) { if (force) say("✅ SIM phone already has SimBridge Gateway $mine."); return@Thread }
                say("⬇️ SIM phone: updating SimBridge Gateway $mine → ${rel.version}…")
                // The external files folder: the shell user (Shizuku) can read it, other apps can't.
                val dir = ctx.getExternalFilesDir("update") ?: File(ctx.cacheDir, "update")
                val apk = GitHubRelease.fetchVerified(rel, "SimBridge-Gateway-${rel.version}.apk", File(dir, "gateway.apk"))
                AppLog.i("update: installing gateway ${rel.version}")
                val r = privileged("self-update", apk.absolutePath)
                if (r == null || r.startsWith("error")) {
                    AppLog.w("update: Shizuku install unavailable ($r), using the package installer")
                    commit(ctx, apk)
                }
                // On success the app is replaced and restarts (MY_PACKAGE_REPLACED).
            } catch (e: Exception) {
                AppLog.w("update: gateway update failed: ${e.message}")
                say("⚠️ SIM phone update failed: ${e.message}")
            } finally { running = false }
        }, "gateway-update").start()
    }

    private fun commit(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("gateway.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            s.commit(PendingIntent.getBroadcast(ctx, id, Intent(ctx, GatewayUpdateReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender)
        }
    }

    internal fun result(ctx: Context, i: Intent) {
        when (val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // First update without Shizuku: one tap on the SIM phone.
                @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                val nm = ctx.getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(NotificationChannel("update", ctx.getString(R.string.update_channel), NotificationManager.IMPORTANCE_HIGH))
                nm.notify(77, Notification.Builder(ctx, "update").setSmallIcon(R.drawable.ic_gateway)
                    .setContentTitle(ctx.getString(R.string.update_tap_title))
                    .setContentText(ctx.getString(R.string.update_tap_text))
                    .setContentIntent(PendingIntent.getActivity(ctx, 77, confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                    .setAutoCancel(true).build())
            }
            PackageInstaller.STATUS_SUCCESS -> AppLog.i("update: gateway installed")
            else -> AppLog.w("update: gateway install failed: ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: st}")
        }
    }
}

/** The package installer's answer for a gateway update. */
class GatewayUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = GatewayUpdater.result(context, intent)
}
