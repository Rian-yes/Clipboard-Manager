package nocom.rian.clipboardmanager.service

import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

/**
 * Explicit classification of Shizuku runtime execution environments based on
 * verified service UID and permission status.
 */
enum class ShizukuExecutionMode(val description: String) {
    UNAVAILABLE("Disconnected or permission denied"),
    ADB_SHELL("ADB / Shell (UID 2000)"),
    ROOT("Root (UID 0)"),
    SYSTEM("System / Android (UID 1000)"),
    UNKNOWN("Unknown Identity");

    val isPrivilegedRoot: Boolean
        get() = this == ROOT

    val isAdbShell: Boolean
        get() = this == ADB_SHELL
}

object ShizukuModeDetector {
    /**
     * Determines the execution mode of the connected Shizuku service.
     * Evaluates actual service UID and permission state without assuming
     * that arbitrary UIDs imply root privileges.
     */
    fun detectMode(): ShizukuExecutionMode {
        return try {
            if (!Shizuku.pingBinder()) {
                return ShizukuExecutionMode.UNAVAILABLE
            }
            val hasPermission = try {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (e: Exception) {
                false
            }
            if (!hasPermission) {
                return ShizukuExecutionMode.UNAVAILABLE
            }

            val uid = try {
                Shizuku.getUid()
            } catch (e: Exception) {
                -1
            }

            when (uid) {
                0 -> ShizukuExecutionMode.ROOT
                2000 -> ShizukuExecutionMode.ADB_SHELL
                1000 -> ShizukuExecutionMode.SYSTEM
                else -> if (uid >= 0) ShizukuExecutionMode.UNKNOWN else ShizukuExecutionMode.UNAVAILABLE
            }
        } catch (e: Exception) {
            ShizukuExecutionMode.UNAVAILABLE
        }
    }
}
