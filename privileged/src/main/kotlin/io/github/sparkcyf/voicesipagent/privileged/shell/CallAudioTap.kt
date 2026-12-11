package io.github.sparkcyf.voicesipagent.privileged.shell

import android.content.Context
import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.os.Build
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.github.sparkcyf.voicesipagent.privileged.AudioMethod
import io.github.sparkcyf.voicesipagent.voice.PcmFormat
import java.io.FileDescriptor

/**
 * Shell-side call audio tap: downlink capture -> socket, socket -> uplink injection.
 * PCM stays in memory; only counters are logged.
 */
internal class CallAudioTap(
    private val ctx: Context,
    /** An [AudioMethod] value, plus [AudioMethod.EARLY_FLAG] while the call is still dialing. */
    methodFlags: Int,
    sampleRate: Int,
    /** Runs once when the tap shuts down, from whichever thread closed it. */
    private val onClosed: () -> Unit,
) {
    private val method = methodFlags and 0xFF
    /** Early media (outgoing call still dialing): no HAL or silence probes, which assume an answered call. */
    private val early = (methodFlags and AudioMethod.EARLY_FLAG) != 0
    private val pcm = PcmFormat(sampleRate)
    private val rate = pcm.sampleRate
    private val frameBytes = pcm.frameBytes
    /** Swapped by the silence probe (Automatic), so the downlink loop re-reads it every frame. */
    @Volatile private lateinit var record: AudioRecord
    @Volatile private lateinit var track: AudioTrack
    /** Guards [track] while the uplink loop writes and a probe may swap it (hybrid). */
    private val trackLock = Any()
    @Volatile private var openedAt = 0L
    private lateinit var local: FileDescriptor
    @Volatile private var running = false
    private var closed = false
    private var downThread: Thread? = null
    private var upThread: Thread? = null
    private var modeThread: Thread? = null
    private val audioManager by lazy { ShellEnv.audioManager(ctx) }
    private var backendFailures = ""

    @Volatile var usedMethod = "none"; private set
    @Volatile var downFrames = 0L; private set
    @Volatile var upFrames = 0L; private set
    /** Max sample magnitude seen over the whole tap. */
    @Volatile var downPeak = 0; private set
    @Volatile var upPeak = 0; private set
    /** Frames whose peak exceeds [VOICE_THRESHOLD], i.e. not silence. */
    @Volatile var downVoiced = 0L; private set
    @Volatile var upVoiced = 0L; private set
    private var windowDown = 0
    private var windowUp = 0
    @Volatile var error: String? = null; private set

    /** Opens the audio paths and returns the app's end of the socket pair. */
    fun open(): ParcelFileDescriptor {
        val app = FileDescriptor()
        var result: ParcelFileDescriptor? = null
        try {
            openAudioAndRecord()
            local = FileDescriptor()
            Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_SEQPACKET, 0, local, app)
            val pfd = ParcelFileDescriptor.dup(app)
            result = pfd
            Os.close(app)
            running = true
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "record did not start at $rate Hz" }
            // Two frames of silence absorb scheduling jitter between the app and the track.
            check(track.write(ByteArray(frameBytes * 2), 0, frameBytes * 2, AudioTrack.WRITE_NON_BLOCKING) >= 0) {
                "track prefill failed at $rate Hz"
            }
            track.play()
            check(track.playState == AudioTrack.PLAYSTATE_PLAYING) { "track did not start at $rate Hz" }
            downThread = Thread(::downLoop, "tap-down").apply { priority = Thread.MAX_PRIORITY; start() }
            upThread = Thread(::upLoop, "tap-up").apply { priority = Thread.MAX_PRIORITY; start() }
            modeThread = Thread({
                while (running) {
                    SystemClock.sleep(200)
                    if (running && !isCellularMode(audioManager.mode)) {
                        error = "cellular audio mode lost: ${audioManager.mode}"
                        close()
                    }
                }
            }, "tap-mode").apply { isDaemon = true; start() }
            Log.i(TAG, "tap open method=$usedMethod rate=$rate frameBytes=$frameBytes${if (early) " (early media)" else ""}")
            openedAt = System.currentTimeMillis()
            // Automatic + redirection: check that the HAL really took the uplink stream. Some HALs
            // accept the track and then drop every write; switch the uplink to direct if so.
            if (!early && method == AudioMethod.AUTO && usedMethod.startsWith("redirection") && AudioCapabilities.inspect(ctx).direct) {
                Thread({
                    SystemClock.sleep(1500)
                    if (running && halRefusals() >= 3) swapToDirectTrack("audio HAL refused the redirected uplink")
                    // Some HALs (seen on a Galaxy A52) accept the redirected streams but deliver pure
                    // digital silence: both sides hear nothing. A real call always carries some line
                    // or comfort noise, so 4 s of near-zero samples means the capture is dead.
                    SystemClock.sleep(2500)
                    if (running && downFrames > 100 && downPeak < SILENT_PEAK) swapToDirect("the redirected downlink is silent (peak $downPeak)")
                }, "tap-probe").apply { isDaemon = true; start() }
            }
            return pfd
        } catch (t: Throwable) {
            error = "open at $rate Hz: ${describe(t)}"
            runCatching { result?.close() }
            runCatching { Os.close(app) }
            close()
            throw t
        }
    }

    /**
     * Opens the audio paths and starts the recording. On Android 11 the shell user may only start
     * recording while it is in the foreground, so the shell is brought forward for the start
     * and the open is retried a few times while that takes effect (see [ShellForeground]).
     */
    private fun openAudioAndRecord() {
        if (!ShellForeground.needed) { openAudio(); return }
        ShellForeground.enter()
        try {
            var attempt = 0
            while (true) {
                try {
                    openAudio()
                    record.startRecording()
                    check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "record did not start at $rate Hz" }
                    Log.i(TAG, "android 11: recording started on try ${attempt + 1}")
                    return
                } catch (t: Throwable) {
                    releaseAudio()
                    attempt++
                    if (attempt >= FOREGROUND_TRIES) throw t
                    Log.i(TAG, "android 11: open try $attempt failed (${describe(t)}); retrying")
                    SystemClock.sleep(FOREGROUND_RETRY_MS)
                }
            }
        } finally {
            ShellForeground.exit()
        }
    }

    private fun openAudio() {
        require(method in AudioMethod.AUTO..AudioMethod.LEGACY) { "unknown audio method $method" }
        check(isCellularMode(audioManager.mode)) { "not in a cellular call: audio mode=${audioManager.mode}" }
        val capabilities = AudioCapabilities.inspect(ctx)
        val failures = ArrayList<String>()
        // Automatic found the redirected streams silent on this phone before: open direct at once.
        val skipRedirect = method == AudioMethod.AUTO && capabilities.direct && DirectMemory.known()
        if (skipRedirect) failures += "official: skipped, silent on this phone before"
        if (!skipRedirect && (method == AudioMethod.AUTO || method == AudioMethod.OFFICIAL)) {
            // Use the framework helpers when process attribution matches the helper identity;
            // otherwise construct equivalent objects with the explicit attributed context.
            try {
                check(capabilities.redirect) { capabilities.detail }
                openRedirected()
                // This phone refused the redirected uplink before: go hybrid straight away.
                if (method == AudioMethod.AUTO && capabilities.direct && HybridMemory.known()) {
                    runCatching { val t = buildDirectTrack(); track.release(); track = t; usedMethod = "hybrid" }
                        .onFailure { Log.w(TAG, "hybrid (remembered) failed: ${describe(it)}") }
                }
                return
            } catch (t: Throwable) {
                failures += "official: ${describe(t)}"
                releaseAudio()
                if (method == AudioMethod.OFFICIAL) throw IllegalStateException(failures.joinToString("; "))
            }
        }
        try {
            check(capabilities.direct) { capabilities.detail }
            openLegacy()
            usedMethod = "direct"
            backendFailures = failures.joinToString("; ")
        } catch (t: Throwable) {
            failures += "legacy: ${describe(t)}"
            throw IllegalStateException(failures.joinToString("; "))
        }
    }

    // AudioCapabilities checks the helper UID's grants before either backend opens. Lint only
    // sees the APK permissions, which are deliberately not used for privileged audio.
    @SuppressLint("MissingPermission")
    private fun openRedirected() {
        check(ShellEnv.isPstnCallAudioInterceptable() != false) { "PSTN audio interception unavailable" }
        // Helpers are usable only when their process-default attribution is valid. If Shizuku's
        // bootstrap uses the gateway package, use equivalent construction with the helper context.
        val helperFailure = runCatching {
            check(ShellEnv.hasMatchingDefaultAudioAttribution(ctx)) {
                "process-default audio attribution does not match helper; using explicit context"
            }
            record = AudioManager::class.java.getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat::class.java)
                .invoke(audioManager, format(AudioFormat.CHANNEL_IN_MONO)) as AudioRecord
            track = AudioManager::class.java.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat::class.java)
                .invoke(audioManager, format(AudioFormat.CHANNEL_OUT_MONO)) as AudioTrack
            check(record.state == AudioRecord.STATE_INITIALIZED && track.state == AudioTrack.STATE_INITIALIZED)
        }.exceptionOrNull()
        if (helperFailure == null) {
            usedMethod = "redirection-helper"
            return
        }
        releaseAudio()
        backendFailures = "helper: ${describe(helperFailure)}"
        val pstn = runCatching { AudioManager::class.java.getField("CALL_REDIRECT_PSTN").getInt(null) }.getOrDefault(1)
        val int = Int::class.javaPrimitiveType
        // Attributes must match the AudioManager helpers exactly: without them the record falls back to the
        // mic and the track to media playback on the local speaker, and nothing reaches the call.
        val recAttr = AudioAttributes.Builder().also {
            AudioAttributes.Builder::class.java.getMethod("setInternalCapturePreset", int)
                .invoke(it, MediaRecorder.AudioSource.VOICE_DOWNLINK)
        }.build()
        val rb = AudioRecord.Builder().setAudioFormat(format(AudioFormat.CHANNEL_IN_MONO))
        setContext(rb)
        AudioRecord.Builder::class.java.getMethod("setAudioAttributes", AudioAttributes::class.java).invoke(rb, recAttr)
        AudioRecord.Builder::class.java.getMethod("setCallRedirectionMode", int).invoke(rb, pstn)
        record = rb.build()
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED) { "PSTN record not initialized at $rate Hz" }
            val trackAttr = AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).also {
                AudioAttributes.Builder::class.java.getMethod("setSystemUsage", int).invoke(it, USAGE_CALL_ASSISTANT)
            }.build()
            val tb = AudioTrack.Builder().setAudioAttributes(trackAttr)
                .setAudioFormat(format(AudioFormat.CHANNEL_OUT_MONO))
            setContext(tb)
            AudioTrack.Builder::class.java.getMethod("setCallRedirectionMode", int).invoke(tb, pstn)
            track = tb.build()
            check(track.state == AudioTrack.STATE_INITIALIZED) { "PSTN track not initialized at $rate Hz" }
            usedMethod = "redirection-manual"
            Log.i(TAG, "redirected: record src=${record.audioSource} dev=${record.routedDevice?.type} " +
                "track usage=${track.audioAttributes.usage}")
        } catch (t: Throwable) {
            record.release()
            if (::track.isInitialized) track.release()
            throw t
        }
    }

    /** AirSIM-style fallback for devices without the official interception API. */
    @SuppressLint("MissingPermission")
    private fun openLegacy() {
        record = buildDirectRecord()
        try {
            track = buildDirectTrack()
        } catch (t: Throwable) {
            record.release()
            if (::track.isInitialized) track.release()
            throw t
        }
    }

    /** The caller's audio straight from the voice-call downlink: the record half of "Direct telephony". */
    @SuppressLint("MissingPermission")
    private fun buildDirectRecord(): AudioRecord {
        val minRec = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minRec > 0) { "record buffer size $minRec at $rate Hz" }
        val r = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
            .setAudioFormat(format(AudioFormat.CHANNEL_IN_MONO)).setBufferSizeInBytes(maxOf(minRec, frameBytes * 10))
            .also(::setContext).build()
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); error("VOICE_DOWNLINK record not initialized at $rate Hz") }
        return r
    }

    /**
     * Automatic, mid-call: both redirected streams are dead on this phone, so move the whole call
     * to Direct telephony (record and track) and remember it for this phone's build.
     */
    private fun swapToDirect(why: String) {
        val ok = runCatching {
            val fresh = buildDirectRecord()
            fresh.startRecording()
            check(fresh.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "direct record did not start" }
            val old = record
            record = fresh    // the downlink loop sees the new record before the old one stops
            runCatching { old.stop() }
            runCatching { old.release() }
            true
        }.getOrElse { Log.w(TAG, "direct downlink switch failed: ${describe(it)}"); false }
        if (!ok) return
        if (usedMethod != "hybrid") swapToDirectTrack(why, rememberHybrid = false)
        usedMethod = "direct-auto"
        DirectMemory.remember()
        Log.i(TAG, "switched the call to direct telephony ($why)")
    }

    /** A voice-call track routed to the telephony TX device: the uplink path of "Direct telephony". */
    private fun buildDirectTrack(): AudioTrack {
        val minTrack = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minTrack > 0) { "track buffer size $minTrack at $rate Hz" }
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            )
            .setAudioFormat(format(AudioFormat.CHANNEL_OUT_MONO))
            .setBufferSizeInBytes(maxOf(minTrack, frameBytes * 10))
            .setTransferMode(AudioTrack.MODE_STREAM).also(::setContext).build()
        try {
            check(t.state == AudioTrack.STATE_INITIALIZED) { "telephony track not initialized at $rate Hz" }
            val am = ShellEnv.audioManager(ctx)
            val tx = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
            if (tx == null || !t.setPreferredDevice(tx)) {
                error(if (tx == null) "TYPE_TELEPHONY output unavailable" else "telephony preferred-device request rejected")
            }
        } catch (e: Throwable) { t.release(); throw e }
        return t
    }

    /**
     * Hybrid: keep the redirected (clean) downlink capture, send the uplink through the direct
     * telephony track. Some Qualcomm/PAL HALs (e.g. Galaxy A05s) refuse the redirected uplink
     * stream ("Pal Stream Open Error"), while their direct downlink capture also contains the
     * injected uplink (the user hears an echo of themselves). Hybrid avoids both.
     */
    private fun swapToDirectTrack(why: String, rememberHybrid: Boolean = true): Boolean = runCatching {
        val fresh = buildDirectTrack()
        fresh.write(ByteArray(frameBytes * 2), 0, frameBytes * 2, AudioTrack.WRITE_NON_BLOCKING)
        fresh.play()
        val old: AudioTrack
        synchronized(trackLock) { old = track; track = fresh }
        runCatching { old.pause(); old.flush(); old.stop() }
        runCatching { old.release() }
        usedMethod = "hybrid"
        if (rememberHybrid) HybridMemory.remember()
        Log.i(TAG, "switched uplink to the direct telephony track ($why)")
        true
    }.getOrElse { Log.w(TAG, "hybrid switch failed: ${describe(it)}"); false }

    /**
     * Reads this call's audio HAL errors from the log (the shell user may). Returns how many lines
     * say the HAL refused to open or write the uplink output stream since [openedAt].
     */
    private fun halRefusals(): Int = runCatching {
        val p = ProcessBuilder("logcat", "-d", "-v", "epoch", "-t", "2000", "AHAL:E", "PAL:E", "*:S").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        val since = openedAt / 1000.0
        out.lineSequence().count { line ->
            val t = line.trim().substringBefore(' ').toDoubleOrNull() ?: return@count false
            t >= since && (line.contains("Pal Stream Open Error") || line.contains("failed to open stream") || line.contains("onWriteError"))
        }
    }.getOrDefault(0)

    private fun setContext(builder: Any) {
        AudioBuilderContext.apply(builder, ctx, Context::class.java) {
            ShellEnv.prepareAudioAttribution(ctx)
        }
    }

    private fun releaseAudio() {
        if (::record.isInitialized) runCatching { record.release() }
        if (::track.isInitialized) runCatching { track.release() }
    }

    private fun isCellularMode(mode: Int) = mode == AudioManager.MODE_IN_CALL ||
        (Build.VERSION.SDK_INT >= 33 && mode == 5)

    private val leveler = VoiceLeveler()

    private fun downLoop() {
        val buf = ByteArray(frameBytes)
        try {
            var offset = 0
            while (running) {
                val r = record
                val n = r.read(buf, offset, frameBytes - offset, AudioRecord.READ_BLOCKING)
                if (n <= 0) {
                    if (running && r !== record) { offset = 0; continue }   // swapped to direct mid-read
                    error = "record read $n at $rate Hz"; break
                }
                offset += n
                if (offset < frameBytes) continue
                offset = 0
                val p = peak(buf)
                if (p > downPeak) downPeak = p
                if (p > VOICE_THRESHOLD) downVoiced++
                if (p > windowDown) windowDown = p
                leveler.process(buf, frameBytes, p)   // even out the caller's volume, stop clipping
                check(Os.write(local, buf, 0, frameBytes) == frameBytes) { "short downlink packet write" }
                if (++downFrames % 250 == 0L) {
                    // Every 5 s: levels only, never audio content.
                    Log.i(TAG, "levels t=${downFrames / 50}s downPeak5s=$windowDown upPeak5s=$windowUp up=$upFrames")
                    windowDown = 0
                    windowUp = 0
                }
            }
        } catch (e: ErrnoException) {
            if (running && e.errno != OsConstants.EPIPE && e.errno != OsConstants.ECONNRESET) error = "down: ${e.message}"
        } catch (t: Throwable) {
            if (running) error = "down: $t"
        } finally {
            close()
        }
    }

    private fun upLoop() {
        val buf = ByteArray(frameBytes + 1)
        try {
            while (running) {
                val n = Os.read(local, buf, 0, buf.size)
                if (n <= 0) break // peer closed
                check(n == frameBytes) { "uplink packet size $n, expected $frameBytes" }
                val p = peak(buf, n)
                if (p > upPeak) upPeak = p
                if (p > VOICE_THRESHOLD) upVoiced++
                if (p > windowUp) windowUp = p
                var off = 0
                while (off < n && running) {
                    val w = synchronized(trackLock) { track.write(buf, off, n - off, AudioTrack.WRITE_BLOCKING) }
                    if (w <= 0) { error = "track write $w at $rate Hz"; running = false; break }
                    off += w
                }
                upFrames++
            }
        } catch (e: ErrnoException) {
            if (running && e.errno != OsConstants.ECONNRESET) error = "up: ${e.message}"
        } catch (t: Throwable) {
            if (running) error = "up: $t"
        } finally {
            close()
        }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        running = false
        try { Os.shutdown(local, OsConstants.SHUT_RDWR) } catch (_: Throwable) {}
        try { record.stop() } catch (_: Throwable) {}
        try { track.pause(); track.flush(); track.stop() } catch (_: Throwable) {}
        try { record.release() } catch (_: Throwable) {}
        try { track.release() } catch (_: Throwable) {}
        try { Os.close(local) } catch (_: Throwable) {}
        downThread = null
        upThread = null
        modeThread = null
        Log.i(TAG, "tap closed ${stats()}")
        runCatching(onClosed).onFailure { Log.w(TAG, "onClosed failed: $it") }
    }

    fun stats() = "method=$usedMethod rate=$rate frameBytes=$frameBytes down=$downFrames up=$upFrames downPeak=$downPeak upPeak=$upPeak " +
        "downVoiced=$downVoiced upVoiced=$upVoiced ${leveler.summary()}" +
        " backendFailures=$backendFailures preferred=${if (::track.isInitialized) runCatching { track.preferredDevice?.type }.getOrNull() else null}" +
        " routed=${if (::track.isInitialized) runCatching { track.routedDevice?.type }.getOrNull() else null}" +
        (error?.let { " error=$it" } ?: "")

    private fun peak(b: ByteArray, size: Int = b.size): Int {
        var p = 0
        var i = 0
        while (i + 1 < size) {
            val s = kotlin.math.abs(((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xff)).toShort().toInt())
            if (s > p) p = s
            i += 2
        }
        return p
    }

    private fun format(mask: Int) = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(rate).setChannelMask(mask).build()

    private fun describe(t: Throwable): String {
        var c = t
        while (c is java.lang.reflect.InvocationTargetException && c.cause != null) c = c.cause!!
        return "${c.javaClass.simpleName}: ${c.message}"
    }

    companion object {
        private const val TAG = "VsaTap"
        private const val FOREGROUND_TRIES = 8
        private const val FOREGROUND_RETRY_MS = 150L
        private const val VOICE_THRESHOLD = 300
        /** Below this for the first 4 s, the downlink capture delivers no audio at all. */
        private const val SILENT_PEAK = 24
        /** Hidden AudioAttributes.USAGE_CALL_ASSISTANT, as used by getCallUplinkInjectionAudioTrack. */
        private const val USAGE_CALL_ASSISTANT = 17
    }
}

/**
 * Remembers, across calls and app restarts, that this phone's HAL refuses the redirected uplink,
 * so Automatic opens hybrid at once. Keyed by the build fingerprint: a system update re-checks.
 */
internal object HybridMemory {
    private val file = java.io.File("/data/local/tmp/simbridge-audio-hybrid")
    fun known(): Boolean = runCatching { file.readText().trim() == Build.FINGERPRINT }.getOrDefault(false)
    fun remember() { runCatching { file.writeText(Build.FINGERPRINT) } }
}

/** Like [HybridMemory], for phones whose redirected streams are silent: Automatic opens Direct telephony at once. */
internal object DirectMemory {
    private val file = java.io.File("/data/local/tmp/simbridge-audio-direct")
    fun known(): Boolean = runCatching { file.readText().trim() == Build.FINGERPRINT }.getOrDefault(false)
    fun remember() { runCatching { file.writeText(Build.FINGERPRINT) } }
}
