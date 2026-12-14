package nocom.rian.clipboardmanager.service

import android.content.ClipData
import android.content.Context
import android.os.IBinder
import android.os.Process
import android.system.Os
import android.util.Log
import androidx.annotation.Keep
import nocom.rian.clipboardmanager.IClipboardUserService

@Keep
class ClipboardUserService : IClipboardUserService.Stub {

    @Keep
    constructor() : super() {
        Log.d(TAG, "ClipboardUserService created (empty constructor), uid=${Process.myUid()}")
        deescalate()
    }

    @Keep
    constructor(context: Context) : super() {
        Log.d(TAG, "ClipboardUserService created (Context constructor), uid=${Process.myUid()}")
        deescalate()
    }

    private fun deescalate() {
        try {
            if (Process.myUid() == 0) {
                Os.setuid(2000)
                Log.i(TAG, "Successfully de-escalated UID from 0 to 2000")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to de-escalate UID: ${t.message}", t)
        }
    }

    override fun destroy() {
        Log.d(TAG, "ClipboardUserService destroy called")
        System.exit(0)
    }

    override fun exit() {
        destroy()
    }

    override fun getPrimaryClip(userId: Int): ClipData? {
        deescalate()
        return try {
            val smClass = Class.forName("android.os.ServiceManager")
            val getServiceMethod = smClass.getMethod("getService", String::class.java)
            val binder = getServiceMethod.invoke(null, Context.CLIPBOARD_SERVICE) as? IBinder ?: run {
                Log.w(TAG, "getService('clipboard') returned null")
                return null
            }

            val stubClass = Class.forName("android.content.IClipboard\$Stub")
            val asInterfaceMethod = stubClass.getMethod("asInterface", IBinder::class.java)
            val clipService = asInterfaceMethod.invoke(null, binder) ?: run {
                Log.w(TAG, "IClipboard.Stub.asInterface returned null")
                return null
            }

            val method = clipService.javaClass.methods.find { it.name == "getPrimaryClip" } ?: run {
                Log.w(TAG, "getPrimaryClip method not found on service")
                return null
            }

            val builtArgs = mutableListOf<Any?>()
            var stringCount = 0

            for (type in method.parameterTypes) {
                when {
                    type == String::class.java -> {
                        builtArgs.add(if (stringCount++ == 0) "com.android.shell" else "clipboard")
                    }
                    type == Int::class.javaPrimitiveType || type == Integer::class.java -> {
                        builtArgs.add(if (builtArgs.isEmpty()) userId else 0)
                    }
                    else -> builtArgs.add(null)
                }
            }

            method.invoke(clipService, *builtArgs.toTypedArray()) as? ClipData
        } catch (t: Throwable) {
            Log.e(TAG, "getPrimaryClip failed in UserService", t)
            null
        }
    }

    companion object {
        private const val TAG = "ClipboardUserService"
    }
}
