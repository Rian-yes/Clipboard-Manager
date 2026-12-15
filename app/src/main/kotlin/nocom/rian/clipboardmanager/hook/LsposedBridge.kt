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
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import nocom.rian.clipboardmanager.service.ClipboardService
import java.util.concurrent.atomic.AtomicBoolean

enum class HookStatus {
    ACTIVE,
    REBOOT_REQUIRED,
    NOT_ENABLED
}

/**
 * Bridge between the app UI/service and the LSPosed hook in system_server.
 * Uses [XposedServiceHelper] to detect whether the module is enabled in LSPosed,
 * and [pingHook] to verify whether the hook is actually loaded in system_server.
 */
@Keep
object LsposedBridge {
    private const val KEY_HOOK_CONFIRMED_BOOT = "hook_confirmed_boot"
    private const val LEGACY_KEY_HOOK_ACTIVE = "lsposed_hook_active"

    @Volatile
    var xposedService: XposedService? = null
        private set

    private val initialized = AtomicBoolean(false)

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        try {
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    xposedService = service
                    pingHook(appContext)
                }

                override fun onServiceDied(service: XposedService) {
                    if (xposedService === service) {
                        xposedService = null
                    }
                }
            })
        } catch (t: Throwable) {
            android.util.Log.w("LsposedBridge", "XposedServiceHelper.registerListener failed: $t")
        }
        pingHook(appContext)
    }

    fun isModuleEnabledInLsposed(): Boolean = xposedService != null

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

    fun checkHookStatus(context: Context, onResult: (HookStatus) -> Unit) {
        if (isHookCurrentlyActive(context)) {
            onResult(HookStatus.ACTIVE)
            return
        }
        pingHook(context) { alive ->
            when {
                alive -> onResult(HookStatus.ACTIVE)
                isModuleEnabledInLsposed() -> onResult(HookStatus.REBOOT_REQUIRED)
                else -> onResult(HookStatus.NOT_ENABLED)
            }
        }
    }

    /**
     * Sends an ACTION_HOOK_PING broadcast to verify if the hook is alive in system_server.
     * Always listens for ACTION_HOOK_HEARTBEAT to update active state; if [onResponse] is
     * provided, invokes it with true on reply or false after a 1.5s timeout.
     */
    fun pingHook(context: Context, onResponse: ((Boolean) -> Unit)? = null) {
        val appContext = context.applicationContext
        val responded = AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action == Common.ACTION_HOOK_HEARTBEAT) {
                    try { appContext.unregisterReceiver(this) } catch (_: Throwable) {}
                    markActive(appContext)
                    if (responded.compareAndSet(false, true)) {
                        onResponse?.invoke(true)
                    }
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
            onResponse?.invoke(false)
            return
        }

        val pingIntent = Intent(Common.ACTION_HOOK_PING)
        try {
            appContext.sendBroadcast(pingIntent)
        } catch (t: Throwable) {
            android.util.Log.w("LsposedBridge", "Failed to send hook ping: $t")
        }

        Handler(Looper.getMainLooper()).postDelayed({
            try { appContext.unregisterReceiver(receiver) } catch (_: Throwable) {}
            if (!sessionCaptureConfirmed.get()) {
                markInactive(appContext)
                if (responded.compareAndSet(false, true)) {
                    onResponse?.invoke(false)
                }
            }
        }, 1500)
    }
}
