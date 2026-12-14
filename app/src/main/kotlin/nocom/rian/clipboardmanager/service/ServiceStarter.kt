package nocom.rian.clipboardmanager.service

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import nocom.rian.clipboardmanager.SettingsActivity
import nocom.rian.clipboardmanager.hook.LsposedBridge

object ServiceStarter {
    private const val TAG = "ServiceStarter"

    /**
     * Starts ClipboardService if appropriate.
     * In confirmed LSPosed hook mode with hook preferred, the persistent background service is NOT needed
     * because the system hook directly pushes clips to the service via ephemeral starts.
     * Otherwise (e.g. Shizuku mode or standard clipboard listener), starts as a foreground service.
     */
    fun start(context: Context) {
        val prefs = context.getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val monitoringEnabled = prefs.getBoolean(SettingsActivity.KEY_MONITORING_ENABLED, true)
        if (!monitoringEnabled) {
            Log.d(TAG, "Monitoring disabled — not starting service")
            return
        }

        val preferHook = prefs.getBoolean(SettingsActivity.KEY_USE_LSPOSED_HOOK, true)
        val hookActive = LsposedBridge.isHookCurrentlyActive(context)

        // In confirmed hook mode when preferred, passive ephemeral service handles clips.
        // Persistent service is NOT started.
        if (preferHook && hookActive) {
            Log.d(TAG, "LSPosed hook mode active and preferred — skipping persistent service start")
            return
        }

        val intent = Intent(context, ClipboardService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (e: Throwable) {
            // Catches ForegroundServiceStartNotAllowedException on Android 12+ and SecurityException
            Log.w(TAG, "Failed to start foreground service: ${e.message}")
        }
    }
}
