package nocom.rian.clipboardmanager.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.Keep
import nocom.rian.clipboardmanager.service.ClipboardService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Standard Xposed self-hook bridge.
 * [isModuleActive] is intercepted by [Entry.onPackageLoaded] to return true
 * when the LSPosed module is loaded into the application process.
 */
@Keep
object LsposedBridge {
    private const val KEY_HOOK_CONFIRMED_BOOT = "hook_confirmed_boot"
    private const val LEGACY_KEY_HOOK_ACTIVE = "lsposed_hook_active"

    @Keep
    @JvmStatic
    fun isModuleActive(): Boolean {
        // Dynamic property query to prevent compiler / R8 from constant-folding or inlining 'false'
        return java.lang.Boolean.getBoolean("nocom.rian.lsposed.active")
    }

    /** In-memory confirmation of at least one clip or heartbeat received this boot session. */
    val sessionCaptureConfirmed = AtomicBoolean(false)

    /**
     * Unique identifier for the current boot session.
     * Uses Settings.Global.BOOT_COUNT where available, with elapsedRealtime fallback.
     */
    fun getBootIdentifier(context: Context): Long {
        val bootCount = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: Throwable) { -1 }
        if (bootCount != -1) {
            return bootCount.toLong()
        }
        val bootTimeMs = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        return bootTimeMs / 60_000L
    }

    fun markActive(context: Context) {
        sessionCaptureConfirmed.set(true)
        ClipboardService.isHookActive = true
        val bootId = getBootIdentifier(context)
        context.getSharedPreferences("clipboard_settings", Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_HOOK_CONFIRMED_BOOT, bootId)
            .remove(LEGACY_KEY_HOOK_ACTIVE)
            .apply()
    }

    fun markInactive(context: Context) {
        sessionCaptureConfirmed.set(false)
        ClipboardService.isHookActive = false
        context.getSharedPreferences("clipboard_settings", Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_HOOK_CONFIRMED_BOOT)
            .remove(LEGACY_KEY_HOOK_ACTIVE)
            .apply()
    }

    /**
     * Checks whether the LSPosed hook is active in the current boot session.
     * 1. In-memory session confirmation (clip or heartbeat received from system_server)
     * 2. Live in-memory service flag (ClipboardService.isHookActive)
     * 3. Self-hook active in this process (app in LSPosed scope)
     * 4. Boot-scoped verification in SharedPreferences (matches current boot ID)
     */
    fun isHookCurrentlyActive(context: Context): Boolean {
        if (sessionCaptureConfirmed.get() || ClipboardService.isHookActive) {
            return true
        }

        if (isModuleActive()) {
            return true
        }

        val prefs = context.getSharedPreferences("clipboard_settings", Context.MODE_PRIVATE)
        val confirmedBoot = prefs.getLong(KEY_HOOK_CONFIRMED_BOOT, -1L)
        if (confirmedBoot != -1L) {
            val currentBoot = getBootIdentifier(context)
            if (confirmedBoot == currentBoot) {
                return true
            } else {
                // Boot id changed (device was rebooted) - clear stale boot flag
                prefs.edit().remove(KEY_HOOK_CONFIRMED_BOOT).remove(LEGACY_KEY_HOOK_ACTIVE).apply()
            }
        }

        return false
    }

    /**
     * Sends an ACTION_HOOK_PING broadcast to verify if the hook is alive in system_server.
     * If [onResponse] is provided, awaits an ACTION_HOOK_HEARTBEAT reply with a 1.5s timeout.
     */
    fun pingHook(context: Context, onResponse: ((Boolean) -> Unit)? = null) {
        val appContext = context.applicationContext
        val pingIntent = Intent(Common.ACTION_HOOK_PING)
        try {
            appContext.sendBroadcast(pingIntent)
        } catch (t: Throwable) {
            android.util.Log.w("LsposedBridge", "Failed to send hook ping: $t")
        }

        if (onResponse != null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    if (intent.action == Common.ACTION_HOOK_HEARTBEAT) {
                        try { appContext.unregisterReceiver(this) } catch (_: Throwable) {}
                        markActive(appContext)
                        onResponse(true)
                    }
                }
            }
            val filter = IntentFilter(Common.ACTION_HOOK_HEARTBEAT)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    appContext.registerReceiver(receiver, filter)
                }
            } catch (t: Throwable) {
                onResponse(false)
                return
            }

            Handler(Looper.getMainLooper()).postDelayed({
                try { appContext.unregisterReceiver(receiver) } catch (_: Throwable) {}
                if (!sessionCaptureConfirmed.get() && !isModuleActive()) {
                    markInactive(appContext)
                    onResponse(false)
                }
            }, 1500)
        }
    }
}
