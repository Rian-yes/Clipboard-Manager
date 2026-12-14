package nocom.rian.clipboardmanager.hook

import android.os.Binder
import android.util.Log
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

class Entry : XposedModule() {
    companion object {
        const val ACTION_HOOK_CLIP = Common.ACTION_CLIP
        const val ACTION_HOOK_HEARTBEAT = Common.ACTION_HOOK_HEARTBEAT
        const val ACTION_HOOK_PING = Common.ACTION_HOOK_PING

        fun stringAt(m: Method, i: Int): Boolean = m.parameterCount > i && m.parameterTypes[i] == String::class.java
    }

    private val installed = AtomicBoolean(false)

    private fun both(level: Int, msg: String, t: Throwable? = null) {
        try {
            if (t != null) {
                Log.println(level, Common.TAG, msg + "\n" + Log.getStackTraceString(t))
                log(level, Common.TAG, msg, t)
            } else {
                Log.println(level, Common.TAG, msg)
                log(level, Common.TAG, msg)
            }
        } catch (ignored: Throwable) {}
    }

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        try {
            both(Log.INFO, "module loaded in " + param.processName + " (libxposed)")
        } catch (ignored: Throwable) {}
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        if (param.packageName == Common.PKG) {
            try {
                val cl = param.defaultClassLoader
                val clazz = cl.loadClass("nocom.rian.clipboardmanager.hook.LsposedBridge")
                val method = clazz.getDeclaredMethod("isModuleActive")
                hook(method).setExceptionMode(ExceptionMode.PROTECTIVE).intercept { java.lang.Boolean.TRUE }
                both(Log.INFO, "self-hook active: isModuleActive -> true")
            } catch (t: Throwable) {
                both(Log.ERROR, "self-hook failed", t)
            }
        }
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        try {
            install(param.classLoader)
        } catch (t: Throwable) {
            both(Log.ERROR, "install failed", t)
        }
    }

    private fun install(cl: ClassLoader?) {
        if (cl == null) return
        if (!installed.compareAndSet(false, true)) return
        val hooked = ArrayList<String>()

        try {
            val svc = cl.loadClass(Common.CLIP_SVC)
            val targetClasses = ArrayList<Class<*>>()
            targetClasses.add(svc)
            for (c in svc.declaredClasses) {
                targetClasses.add(c)
            }

            for (clazz in targetClasses) {
                for (m in clazz.declaredMethods) {
                    when (m.name) {
                        "clipboardAccessAllowed" -> {
                            if (!stringAt(m, 1)) continue
                            hook(m).setId("access").setExceptionMode(ExceptionMode.PROTECTIVE)
                                .intercept { chain ->
                                    val arg = chain.getArg(1) as? String
                                    val ours = Common.PKG == arg || "com.android.shell" == arg
                                    if (ours) java.lang.Boolean.TRUE else chain.proceed()
                                }
                            hooked.add("clipboardAccessAllowed")
                        }
                        "showAccessNotificationLocked" -> {
                            if (!stringAt(m, 0)) continue
                            val skip: Any? = if (m.returnType == java.lang.Boolean.TYPE) java.lang.Boolean.FALSE else null
                            hook(m).setId("toast").setExceptionMode(ExceptionMode.PROTECTIVE)
                                .intercept { chain ->
                                    val arg = chain.getArg(0) as? String
                                    val ours = Common.PKG == arg || "com.android.shell" == arg
                                    if (ours) skip else chain.proceed()
                                }
                            hooked.add("showAccessNotificationLocked")
                        }
                    }
                }
            }

            var setter: Method? = null
            for (clazz in targetClasses) {
                setter = Common.clipSetter(clazz)
                if (setter != null) break
            }
            if (setter != null) {
                val argc = setter.parameterCount
                val clipAt = Common.clipArg(setter)
                val sourceAt = Common.sourceArg(setter)
                val uidAt = Common.uidArg(setter)
                val granter = Common.uriGranter(svc)

                hook(setter).setId("push").setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        // ponytail: capture calling UID before chain.proceed clears or mutates identity
                        val callingUid = try { Binder.getCallingUid() } catch (_: Throwable) { -1 }
                        val args = arrayOfNulls<Any>(argc)
                        for (k in 0 until argc) args[k] = chain.getArg(k)
                        val r = chain.proceed()
                        try {
                            Common.onClipSet(chain.getThisObject(), args, clipAt, sourceAt, uidAt, granter, callingUid)
                        } catch (ignored: Throwable) {}
                        r
                    }
                hooked.add(setter.name + " hooked to push")
            }
            both(Log.INFO, "hooked (libxposed) $hooked")
            Common.pushHeartbeat()
        } catch (t: Throwable) {
            both(Log.ERROR, "clipboard hook failed", t)
        }
    }

}
