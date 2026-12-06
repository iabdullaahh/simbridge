package io.github.sparkcyf.voicesipagent.voice

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Finds and downloads an app update from the project's latest GitHub release, and checks the
 * download against the release's SHA256SUMS.txt. Android itself then refuses any APK that isn't
 * signed with the installed app's key. Plain JVM code, shared by both apps.
 */
object GitHubRelease {
    const val REPO = "ttabouch12/simbridge"

    data class Release(val version: String, val assets: Map<String, String>)

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000; readTimeout = 30_000
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", "SimBridge")
    }

    /** The latest release: version without the "v" and asset name -> download URL. */
    fun latest(repo: String = REPO): Release {
        val c = open("https://api.github.com/repos/$repo/releases/latest").apply { setRequestProperty("Accept", "application/vnd.github+json") }
        val json = c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        val tag = Regex(""""tag_name"\s*:\s*"v?([^"]+)"""").find(json)?.groupValues?.get(1) ?: error("no release tag")
        // Each asset's download URL ends with its file name.
        val assets = Regex(""""browser_download_url"\s*:\s*"([^"]+)"""").findAll(json)
            .map { it.groupValues[1] }
            .associateBy { java.net.URLDecoder.decode(it.substringAfterLast('/'), "UTF-8") }
        return Release(tag, assets)
    }

    /** Downloads [url] to [to], reporting progress 0..100. */
    fun download(url: String, to: File, onProgress: (Int) -> Unit = {}) {
        to.parentFile?.mkdirs()
        val c = open(url)
        val total = c.contentLengthLong
        var done = 0L
        var last = -1
        c.inputStream.use { input ->
            to.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (total > 0) { val p = (done * 100 / total).toInt(); if (p != last) { last = p; onProgress(p) } }
                }
            }
        }
        if (total > 0 && done != total) error("download incomplete")
    }

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s -> val b = ByteArray(64 * 1024); while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Downloads asset [name] of [release] to [to] and checks it against SHA256SUMS.txt.
     * Throws when the asset or its checksum is missing or doesn't match.
     */
    fun fetchVerified(release: Release, name: String, to: File, onProgress: (Int) -> Unit = {}): File {
        val url = release.assets[name] ?: error("$name is not in release ${release.version}")
        val sumsUrl = release.assets["SHA256SUMS.txt"] ?: error("release has no SHA256SUMS.txt")
        val sums = open(sumsUrl).inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        // "<64 hex>  <name>" anywhere, so a file without line breaks still works.
        val want = Regex("([0-9a-fA-F]{64})\\s+\\*?" + Regex.escape(name) + "(?=\\s|\$|[0-9a-fA-F]{64})").find(sums)?.groupValues?.get(1)?.lowercase()
            ?: error("$name has no checksum")
        download(url, to, onProgress)
        val got = sha256(to)
        if (got != want) { to.delete(); error("checksum mismatch for $name") }
        return to
    }

    /** "2.10.0" > "2.9.3"; ignores suffixes like "-beta". */
    fun newer(a: String, b: String): Boolean {
        fun parts(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        // Same numbers: a final release beats its test builds (2.10.0 > 2.10.0-rc1), and test
        // builds compare by label then number (beta9 < beta10 < rc1).
        val sa = a.substringAfter('-', ""); val sb = b.substringAfter('-', "")
        if (sa.isEmpty() || sb.isEmpty()) return sa.isEmpty() && sb.isNotEmpty()
        fun label(s: String) = s.takeWhile { !it.isDigit() }
        fun num(s: String) = s.dropWhile { !it.isDigit() }.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        val l = label(sa).compareTo(label(sb))
        return if (l != 0) l > 0 else num(sa) > num(sb)
    }
}
