package io.github.simbridge

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Once a day: is there a newer SimBridge release on GitHub? (Off in the F-Droid build.) */
object UpdateCheck {
    const val RELEASES = "https://github.com/ttabouch12/simbridge/releases/latest"
    private const val API = "https://api.github.com/repos/ttabouch12/simbridge/releases/latest"
    private val _latest = MutableStateFlow<String?>(null)
    /** Newer version name, or null when up to date / unknown. */
    val latest: StateFlow<String?> = _latest

    /** The newest release seen on GitHub (also when this phone already has it), or null. */
    fun releaseVersion(ctx: Context): String? = ctx.getSharedPreferences("update", Context.MODE_PRIVATE).getString("latest", null)

    fun maybeCheck(ctx: Context, force: Boolean = false) {
        val core = LinkApp.core(ctx)
        if (!core.prefs.updateCheck && !force) return
        val p = ctx.getSharedPreferences("update", Context.MODE_PRIVATE)
        p.getString("latest", null)?.let { if (newer(it, BuildConfig.VERSION_NAME)) _latest.value = it }
        if (!force && System.currentTimeMillis() - p.getLong("at", 0) < 86_400_000L) return
        Thread {
            runCatching {
                val c = (URL(API).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000; readTimeout = 10_000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "SimBridge")
                }
                val tag = c.inputStream.use { JSONObject(it.readBytes().toString(Charsets.UTF_8)).optString("tag_name") }.removePrefix("v")
                p.edit().putString("latest", tag).putLong("at", System.currentTimeMillis()).apply()
                _latest.value = tag.takeIf { newer(it, BuildConfig.VERSION_NAME) }
                // Install by itself, but never in the middle of a call.
                if (_latest.value != null && core.prefs.autoUpdate && ActiveCall.current == null && ActiveCall.shown == null)
                    Updater.install(ctx, tag)
            }.onFailure { Log.w("update check failed: ${it.message}") }
        }.start()
    }

    /** "2.1.0" > "2.0.3", and a final release beats its test builds ("2.10.0" > "2.10.0-rc1"). */
    fun newer(a: String, b: String): Boolean = io.github.sparkcyf.voicesipagent.voice.GitHubRelease.newer(a, b)
}
