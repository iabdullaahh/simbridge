package io.github.sparkcyf.voicesipagent.privileged

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import io.github.sparkcyf.voicesipagent.privileged.shell.PrivilegedService
import rikka.shizuku.Shizuku
import java.util.concurrent.CopyOnWriteArrayList

/**
 * App-side lifecycle for the Shizuku UserService: waits for the Shizuku binder (it appears ~15 s
 * after boot via wireless debugging), checks permission, binds [PrivilegedService] and reports
 * every transition so the app can re-run setup when the service (re)connects.
 */
class ShizukuConnector(context: Context, private val userServiceTag: String = "vsa-privileged", private val log: (String) -> Unit) {
    enum class State { STOPPED, SHIZUKU_NOT_RUNNING, PERMISSION_REQUIRED, PERMISSION_DENIED, BINDING, CONNECTED, ERROR }

    fun interface Listener {
        fun onChanged(state: State, service: IPrivilegedService?)
    }

    private val app = context.applicationContext
    private val listeners = CopyOnWriteArrayList<Listener>()
    @Volatile var state = State.SHIZUKU_NOT_RUNNING; private set
    @Volatile var service: IPrivilegedService? = null; private set
    @Volatile var detail: String = ""; private set
    @Volatile private var started = false
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0L
    private var connection: ServiceConnection? = null

    private val serviceVersion =
        // Restart the shell process whenever a new APK is installed so it never runs stale code.
        (app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime / 1000 % Int.MAX_VALUE).toInt()

    private fun userServiceArgs(daemon: Boolean) =
        Shizuku.UserServiceArgs(ComponentName(app.packageName, PrivilegedService::class.java.name))
            .daemon(daemon)
            .processNameSuffix("shell")
            .debuggable(false)
            .tag(userServiceTag)
            .version(serviceVersion)

    private var args = userServiceArgs(daemon = false)

    /** Bind attempts since the last successful connection (some vendor ROMs drop the first ones). */
    private var bindAttempts = 0

    private fun connection(epoch: Long) = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
            synchronized(this@ShizukuConnector) {
                if (!started || generation != epoch) return
                if (binder == null || !binder.pingBinder()) {
                    set(State.ERROR, null, "UserService binder dead")
                    return
                }
                val svc = IPrivilegedService.Stub.asInterface(binder)
                val uid = try { svc.uid } catch (e: Exception) { -1 }
                if (uid != 2000 && uid != 0) {
                    set(State.ERROR, null, "unexpected privileged uid $uid")
                    return
                }
                bindAttempts = 0
                set(State.CONNECTED, svc, "uid $uid")
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            synchronized(this@ShizukuConnector) {
                if (!started || generation != epoch) return
                connection = null
                set(State.ERROR, null, "UserService disconnected")
                // Shizuku clears its dead connection after this callback returns. Rebinding
                // inside the callback would reuse the connection it is about to discard.
                main.post {
                    synchronized(this@ShizukuConnector) {
                        if (started && generation == epoch) onBinder()
                    }
                }
            }
        }
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener {
        // A (re)started Shizuku server gets a fresh set of tries.
        synchronized(this) { bindAttempts = 0 }
        onBinder()
    }
    private val binderDead = Shizuku.OnBinderDeadListener {
        synchronized(this) { if (started) set(State.SHIZUKU_NOT_RUNNING, null, "Shizuku binder died") }
    }
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { code, result ->
        synchronized(this) {
            if (!started || code != PERMISSION_REQUEST) return@OnRequestPermissionResultListener
            if (result == PackageManager.PERMISSION_GRANTED) bind() else set(State.PERMISSION_DENIED, null, "denied in Shizuku")
        }
    }

    @Synchronized
    fun start() {
        if (started) return
        started = true
        generation++
        bindAttempts = 0
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permissionResult)
        Shizuku.addBinderReceivedListenerSticky(binderReceived)
    }

    /** Removes this app's listeners and helper; the shared Shizuku server is left running. */
    @Synchronized
    fun stop() {
        if (!started && state == State.STOPPED) return
        started = false
        generation++
        Shizuku.removeBinderReceivedListener(binderReceived)
        Shizuku.removeBinderDeadListener(binderDead)
        Shizuku.removeRequestPermissionResultListener(permissionResult)
        runCatching { service?.closeCallAudio() }.onFailure { log("shizuku: audio cleanup failed: ${it.message}") }
        val bound = connection
        connection = null
        if (bound != null) {
            // Clear the client connection synchronously before killing the helper. Otherwise a
            // rapid restart can reuse the old connection while its death callback is still queued.
            runCatching { Shizuku.unbindUserService(args, bound, false) }
                .onFailure { log("shizuku: connection removal failed: ${it.message}") }
            runCatching { Shizuku.unbindUserService(args, bound, true) }
                .onFailure { log("shizuku: helper removal failed: ${it.message}") }
        }
        set(State.STOPPED, null, "takeover off")
    }

    fun addListener(l: Listener) {
        listeners.addIfAbsent(l)
        l.onChanged(state, service)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    /** Asks Shizuku for permission (shows Shizuku's dialog). Call from the UI. */
    @Synchronized
    fun requestPermission() {
        if (!started) return
        bindAttempts = 0  // a tap by the user starts a fresh set of tries
        try {
            if (!Shizuku.pingBinder()) return set(State.SHIZUKU_NOT_RUNNING, null, "start Shizuku first")
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) bind()
            else Shizuku.requestPermission(PERMISSION_REQUEST)
        } catch (e: RuntimeException) {
            set(State.ERROR, null, "permission request failed: ${e.message}")
        }
    }

    @Synchronized
    private fun onBinder() {
        if (!started) return
        try {
            if (!Shizuku.pingBinder()) return set(State.SHIZUKU_NOT_RUNNING, null, "start Shizuku first")
            if (Shizuku.isPreV11() || Shizuku.getVersion() < 13) return set(State.ERROR, null, "Shizuku v13+ required")
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) bindSoon()
            else set(State.PERMISSION_REQUIRED, null, "grant access in Shizuku")
        } catch (e: RuntimeException) {
            set(State.ERROR, null, "Shizuku check failed: ${e.message}")
        }
    }

    /**
     * Binds after a short pause. Right after Shizuku (re)starts, its manager app may still be
     * settling; binding at once is a known cause of a helper that never connects (Shizuku #475).
     */
    private fun bindSoon() {
        val epoch = generation
        main.postDelayed({
            synchronized(this@ShizukuConnector) { if (started && generation == epoch) bind() }
        }, SETTLE_MS)
    }

    private fun bind() {
        if (!started || state == State.BINDING) return
        if (state == State.CONNECTED && service?.asBinder()?.pingBinder() == true) return
        bindAttempts++
        // From the third try on, run the helper as a daemon: on some vendor ROMs (e.g. Tecno/HiOS)
        // a non-daemon helper is killed together with the app's process group before it connects.
        val daemon = bindAttempts >= DAEMON_FROM_ATTEMPT
        args = userServiceArgs(daemon)
        set(State.BINDING, null, "binding UserService (try $bindAttempts/$MAX_BIND_ATTEMPTS${if (daemon) ", daemon" else ""})")
        try {
            val epoch = ++generation
            val bound = connection(epoch)
            connection = bound
            Shizuku.bindUserService(args, bound)
            main.postDelayed({ onBindTimeout(epoch) }, BIND_TIMEOUT_MS)
        } catch (e: RuntimeException) {
            set(State.ERROR, null, "bindUserService failed: ${e.message}")
        }
    }

    /** The helper never reported back: drop the stuck request and try again, a few times. */
    @Synchronized
    private fun onBindTimeout(epoch: Long) {
        if (!started || generation != epoch || state != State.BINDING) return
        val stuck = connection
        connection = null
        if (stuck != null) {
            runCatching { Shizuku.unbindUserService(args, stuck, false) }
            runCatching { Shizuku.unbindUserService(args, stuck, true) }
        }
        val waited = BIND_TIMEOUT_MS / 1000
        if (bindAttempts >= MAX_BIND_ATTEMPTS) {
            set(State.ERROR, null, "helper did not start after $bindAttempts tries (${waited}s each). " +
                "Allow Shizuku and SimBridge Gateway to auto-start and run without battery limits, then tap Re-run setup.")
            return
        }
        set(State.ERROR, null, "helper did not connect in ${waited}s; retrying")
        val next = ++generation
        main.postDelayed({
            synchronized(this@ShizukuConnector) { if (started && generation == next) onBinder() }
        }, RETRY_DELAY_MS)
    }

    private fun set(s: State, svc: IPrivilegedService?, why: String) {
        state = s
        service = svc
        detail = why
        log("shizuku: $s ($why)")
        listeners.forEach { it.onChanged(s, svc) }
    }

    companion object {
        private const val PERMISSION_REQUEST = 4101
        private const val SETTLE_MS = 1_000L
        private const val BIND_TIMEOUT_MS = 20_000L
        private const val RETRY_DELAY_MS = 3_000L
        private const val MAX_BIND_ATTEMPTS = 5
        private const val DAEMON_FROM_ATTEMPT = 3
    }
}
