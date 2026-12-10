package io.github.sparkcyf.voicesipagent.privileged.shell

import android.os.Build
import android.util.Log

/**
 * Android 11 only lets a UID start recording while it is in the foreground ("while-in-use"
 * microphone rule). The helper runs as the shell user (uid 2000), which normally sits in the
 * cached state with no microphone capability, so AudioPolicy refuses the record
 * ("Request denied by app op: 27"). Android 12+ exempts the shell; Android 11 does not.
 *
 * Workaround (as scrcpy does for Android 11): briefly bring a shell-owned activity to the front
 * so uid 2000 counts as foreground, start the AudioRecord, then close the shell package again.
 * Once a recording has started it keeps running in the background.
 */
internal object ShellForeground {
    private const val TAG = "VsaTap"
    private const val ACTIVITY = "com.android.shell/.HeapDumpActivity"

    /** True on the one Android version that needs this. */
    val needed: Boolean get() = Build.VERSION.SDK_INT == 30

    /** Wakes the screen, dismisses a non-secure keyguard and shows the shell activity. */
    fun enter(): Boolean {
        if (!needed) return false
        runCatching { ShellEnv.run("input", "keyevent", "KEYCODE_WAKEUP", timeoutSec = 3) }
        runCatching { ShellEnv.run("wm", "dismiss-keyguard", timeoutSec = 3) }
        val r = runCatching { ShellEnv.run("am", "start", "-W", "-n", ACTIVITY, timeoutSec = 6) }.getOrNull()
        val ok = r != null && r.exit == 0 && !r.out.contains("Error", ignoreCase = true)
        Log.i(TAG, "android 11: shell brought to the foreground for recording: ok=$ok ${r?.out?.lineSequence()?.firstOrNull { it.contains("Status") || it.contains("Error") }.orEmpty()}")
        return ok
    }

    /** Closes the shell activity again (the helper process is not part of that package). */
    fun exit() {
        if (!needed) return
        runCatching { ShellEnv.run("am", "force-stop", "com.android.shell", timeoutSec = 4) }
    }
}
