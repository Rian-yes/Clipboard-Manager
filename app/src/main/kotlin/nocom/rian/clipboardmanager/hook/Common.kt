package nocom.rian.clipboardmanager.hook

import android.app.ActivityManager
import android.content.ClipData
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
internal object Common {
    const val TAG = "ClipboardHook"
    const val PKG = "nocom.rian.clipboardmanager"
    const val CLIP_SVC = "com.android.server.clipboard.ClipboardService"
    const val SERVICE = "$PKG.service.ClipboardService"
    const val ACTION_CLIP = "$PKG.ACTION_HOOK_CLIP"
    const val ACTION_HOOK_HEARTBEAT = "$PKG.ACTION_HOOK_HEARTBEAT"
    const val ACTION_HOOK_PING = "$PKG.ACTION_HOOK_PING"

    private const val PER_USER_RANGE = 100_000
    private val handlerLock = Any()

    @Volatile
    private var handler: Handler? = null

    fun handler(): Handler {
        handler?.let { return it }
        synchronized(handlerLock) {
            handler?.let { return it }
            val worker = HandlerThread("clip-hook", android.os.Process.THREAD_PRIORITY_BACKGROUND)
            worker.start()
            val h = Handler(worker.looper)
            handler = h
            return h
        }
    }

    fun systemContext(): Context? {
        return try {
            val at = Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null)
                ?: return null
            at.javaClass.getMethod("getSystemContext").invoke(at) as? Context
        } catch (t: Throwable) {
            null
        }
    }

    data class Metadata(
        val packageName: String?,
        val appName: String?,
        val activityName: String?,
        val windowLabel: String?,
        val prevPackageName: String?,
        val prevAppName: String?,
        val prevActivityName: String?,
        val prevWindowLabel: String?
    )

    private fun isSelfOrSystem(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return true
        return pkg == PKG
            || pkg == "android"
            || pkg.startsWith("com.android.systemui")
            || pkg.startsWith("com.android.launcher")
            || pkg.startsWith("com.google.android.apps.nexuslauncher")
            || pkg.startsWith("com.miui.home")
            || pkg.startsWith("com.sec.android.app.launcher")
            || pkg.contains("launcher3", ignoreCase = true)
    }

    private fun getAppLabel(pm: PackageManager, packageName: String): String? {
        return try {
            val ai = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(ai).toString().takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            packageName.substringAfterLast(".").replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
    }

    private fun getActivityLabel(pm: PackageManager, component: ComponentName?): String? {
        if (component == null) return null
        return try {
            pm.getActivityInfo(component, 0).loadLabel(pm).toString().takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun getRunningTasks(ctx: Context): List<ActivityManager.RunningTaskInfo> {
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            @Suppress("DEPRECATION")
            val tasks = am?.getRunningTasks(10)
            if (!tasks.isNullOrEmpty()) return tasks
        } catch (_: Throwable) {}

        try {
            val atmClass = Class.forName("android.app.ActivityTaskManager")
            val getService = atmClass.getMethod("getService")
            val atm = getService.invoke(null) ?: return emptyList()
            for (m in atm.javaClass.methods) {
                if (m.name == "getTasks") {
                    val p = m.parameterTypes
                    val result = when (p.size) {
                        1 -> m.invoke(atm, 10)
                        3 -> m.invoke(atm, 10, false, false)
                        4 -> m.invoke(atm, 10, false, false, 0)
                        else -> null
                    }
                    @Suppress("UNCHECKED_CAST")
                    val list = result as? List<ActivityManager.RunningTaskInfo>
                    if (!list.isNullOrEmpty()) return list
                }
            }
        } catch (_: Throwable) {}

        return emptyList()
    }

    private fun getRecentTasks(ctx: Context): List<ActivityManager.RecentTaskInfo> {
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            @Suppress("DEPRECATION")
            val tasks = am?.getRecentTasks(15, ActivityManager.RECENT_IGNORE_UNAVAILABLE)
            if (!tasks.isNullOrEmpty()) return tasks
        } catch (_: Throwable) {}

        try {
            val atmClass = Class.forName("android.app.ActivityTaskManager")
            val getService = atmClass.getMethod("getService")
            val atm = getService.invoke(null) ?: return emptyList()
            for (m in atm.javaClass.methods) {
                if (m.name == "getRecentTasks") {
                    val p = m.parameterTypes
                    val result = when (p.size) {
                        2 -> m.invoke(atm, 15, ActivityManager.RECENT_IGNORE_UNAVAILABLE)
                        3 -> m.invoke(atm, 15, ActivityManager.RECENT_IGNORE_UNAVAILABLE, 0)
                        else -> null
                    }
                    if (result != null) {
                        val rawList = if (result is List<*>) {
                            result
                        } else {
                            try {
                                result.javaClass.getMethod("getList").invoke(result) as? List<*>
                            } catch (_: Throwable) { null }
                        }
                        @Suppress("UNCHECKED_CAST")
                        val recentList = rawList?.filterIsInstance<ActivityManager.RecentTaskInfo>()
                        if (!recentList.isNullOrEmpty()) return recentList
                    }
                }
            }
        } catch (_: Throwable) {}

        return emptyList()
    }

    private fun getTaskPackage(task: android.app.TaskInfo): String? {
        return task.topActivity?.packageName
            ?: task.baseActivity?.packageName
            ?: task.origActivity?.packageName
            ?: task.baseIntent?.component?.packageName
            ?: task.baseIntent?.`package`
    }

    private fun getTaskComponent(task: android.app.TaskInfo): ComponentName? {
        return task.topActivity
            ?: task.baseActivity
            ?: task.origActivity
            ?: task.baseIntent?.component
    }

    private fun getTaskActivity(task: android.app.TaskInfo): String? {
        val comp = getTaskComponent(task)
        return comp?.className?.substringAfterLast('.')
    }

    private fun getAllTasks(ctx: Context): List<android.app.TaskInfo> {
        val result = ArrayList<android.app.TaskInfo>()
        val seenTaskIds = HashSet<Int>()

        // 1. Running tasks first (current active apps)
        for (task in getRunningTasks(ctx)) {
            if (seenTaskIds.add(task.taskId)) {
                result.add(task)
            }
        }

        // 2. Recent tasks next (contains background and recent tasks in overview stack)
        for (task in getRecentTasks(ctx)) {
            if (seenTaskIds.add(task.taskId)) {
                result.add(task)
            }
        }

        return result
    }

    fun resolveMetadata(ctx: Context, sourcePkgHint: String?, uid: Int?): Metadata {
        val pm = ctx.packageManager
        val tasks = getAllTasks(ctx)

        var resolvedPkg: String? = null
        if (uid != null && uid >= 10000) {
            try {
                val pkgs = pm.getPackagesForUid(uid)
                if (!pkgs.isNullOrEmpty()) {
                    resolvedPkg = if (sourcePkgHint != null && pkgs.contains(sourcePkgHint)) {
                        sourcePkgHint
                    } else {
                        pkgs[0]
                    }
                }
            } catch (_: Throwable) {}
        }

        if (resolvedPkg == null && !sourcePkgHint.isNullOrBlank() && sourcePkgHint != "android") {
            resolvedPkg = sourcePkgHint
        }

        // ponytail: If package is resolved, only look for a task matching that package (background apps have no tasks)
        val topTask = if (resolvedPkg != null) {
            tasks.firstOrNull { task ->
                val p = getTaskPackage(task)
                p == resolvedPkg
            }
        } else {
            tasks.firstOrNull { task ->
                val p = getTaskPackage(task)
                !isSelfOrSystem(p)
            }
        }

        if (resolvedPkg == null || resolvedPkg == "android") {
            val taskPkg = topTask?.let { getTaskPackage(it) }
            if (!taskPkg.isNullOrBlank() && !isSelfOrSystem(taskPkg)) {
                resolvedPkg = taskPkg
            }
        }

        val appName = if (resolvedPkg != null) getAppLabel(pm, resolvedPkg) else null
        val topComp = topTask?.let { getTaskComponent(it) }
        val activityName = topTask?.let { getTaskActivity(it) }

        val windowLabel = topTask?.taskDescription?.label?.takeIf { it.isNotBlank() }
            ?: getActivityLabel(pm, topComp)
            ?: appName

        // Find previous task from recent tasks stack (different package from resolvedPkg and not system/self)
        val prevTask = tasks.firstOrNull { task ->
            val p = getTaskPackage(task)
            p != null && p != resolvedPkg && !isSelfOrSystem(p)
        }

        val prevPackageName = prevTask?.let { getTaskPackage(it) }
        val prevAppName = if (prevPackageName != null) getAppLabel(pm, prevPackageName) else null
        val prevComp = prevTask?.let { getTaskComponent(it) }
        val prevActivityName = prevTask?.let { getTaskActivity(it) }
        val prevWindowLabel = prevTask?.taskDescription?.label?.takeIf { it.isNotBlank() }
            ?: getActivityLabel(pm, prevComp)
            ?: prevAppName

        Log.d(TAG, "resolveMetadata: current=[$resolvedPkg, $activityName], prev=[$prevPackageName, $prevActivityName]")

        return Metadata(
            packageName = resolvedPkg,
            appName = appName,
            activityName = activityName,
            windowLabel = windowLabel,
            prevPackageName = prevPackageName,
            prevAppName = prevAppName,
            prevActivityName = prevActivityName,
            prevWindowLabel = prevWindowLabel
        )
    }

    fun pushClip(clip: ClipData?, sourcePackage: String?, uid: Int?) {
        if (clip == null) return
        try {
            val ctx = systemContext()
            // ponytail: transient system wake lock so device stays awake while dispatching to app
            if (ctx != null) {
                try {
                    val pm = ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                    pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "ClipboardHook:push")?.acquire(5000)
                } catch (_: Throwable) {}
            }
            handler().post {
                try {
                    val currentCtx = systemContext() ?: return@post
                    val meta = resolveMetadata(currentCtx, sourcePackage, uid)

                    val i = Intent(ACTION_CLIP).setClassName(PKG, SERVICE)
                    i.clipData = clip
                    val text = try { clip.getItemAt(0)?.text?.toString() } catch (_: Throwable) { null }
                    if (!text.isNullOrBlank()) i.putExtra("text", text)
                    val finalPkg = meta.packageName ?: sourcePackage
                    if (finalPkg != null) i.putExtra("sourcePackage", finalPkg)
                    if (meta.appName != null) i.putExtra("appName", meta.appName)
                    if (meta.windowLabel != null) i.putExtra("windowLabel", meta.windowLabel)
                    if (meta.activityName != null) i.putExtra("activityName", meta.activityName)
                    if (meta.prevPackageName != null) i.putExtra("prevPackageName", meta.prevPackageName)
                    if (meta.prevAppName != null) i.putExtra("prevAppName", meta.prevAppName)
                    if (meta.prevWindowLabel != null) i.putExtra("prevWindowLabel", meta.prevWindowLabel)
                    if (meta.prevActivityName != null) i.putExtra("prevActivityName", meta.prevActivityName)
                    if (uid != null) i.putExtra("uid", uid)
                    i.putExtra("timestamp", System.currentTimeMillis())
                    i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                    try {
                        registerPingReceiver(currentCtx)
                    } catch (_: Throwable) {}
                    try {
                        currentCtx.startService(i)
                    } catch (e: Throwable) {
                        try {
                            // ponytail: broadcast full intent if background startService was denied
                            currentCtx.sendBroadcast(i.setPackage(PKG))
                        } catch (e2: Throwable) {
                            Log.w(TAG, "clip push failed: $e2")
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "clip push failed: $t")
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "clip push not scheduled: $t")
        }
    }

    @Volatile
    private var pingReceiverRegistered = false

    fun registerPingReceiver(ctx: Context) {
        if (pingReceiverRegistered) return
        synchronized(handlerLock) {
            if (pingReceiverRegistered) return
            try {
                val filter = android.content.IntentFilter(ACTION_HOOK_PING)
                val receiver = object : android.content.BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        if (intent.action == ACTION_HOOK_PING) {
                            try {
                                Log.i(TAG, "system_server received ping from app, replying with heartbeat")
                                val reply = Intent(ACTION_HOOK_HEARTBEAT).setPackage(PKG)
                                context.sendBroadcast(reply)
                            } catch (t: Throwable) {
                                Log.w(TAG, "reply to ping failed: $t")
                            }
                        }
                    }
                }
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    ctx.registerReceiver(receiver, filter)
                }
                pingReceiverRegistered = true
                Log.i(TAG, "Ping receiver registered in system_server")
            } catch (t: Throwable) {
                Log.w(TAG, "failed to register ping receiver: $t")
            }
        }
    }

    fun pushHeartbeat() {
        try {
            handler().postDelayed({
                try {
                    val ctx = systemContext() ?: return@postDelayed
                    registerPingReceiver(ctx)
                    val i = Intent(ACTION_HOOK_HEARTBEAT).setClassName(PKG, SERVICE)
                    try {
                        ctx.startService(i)
                    } catch (e: Throwable) {
                        try {
                            ctx.sendBroadcast(Intent(ACTION_HOOK_HEARTBEAT).setPackage(PKG))
                        } catch (_: Throwable) {}
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "heartbeat push failed: $t")
                }
            }, 2000)
        } catch (_: Throwable) {}
    }

    fun clipSetter(svc: Class<*>): Method? {
        for (m in svc.declaredMethods) {
            if (m.name == "setPrimaryClipInternalLocked" && m.parameterTypes.any { it == ClipData::class.java }) return m
        }
        for (m in svc.declaredMethods) {
            if (m.name.startsWith("setPrimaryClipInternal") && m.parameterTypes.any { it == ClipData::class.java }) return m
        }
        for (m in svc.declaredMethods) {
            if (m.name == "setPrimaryClip" && m.parameterTypes.any { it == ClipData::class.java }) return m
        }
        return null
    }

    fun clipArg(m: Method): Int {
        val p = m.parameterTypes
        for (i in p.indices) if (p[i] == ClipData::class.java) return i
        return -1
    }

    fun sourceArg(m: Method): Int {
        val p = m.parameterTypes
        if (m.name == "setPrimaryClip") {
            for (i in p.indices) if (p[i] == String::class.java) return i
        }
        for (i in p.indices.reversed()) if (p[i] == String::class.java) return i
        return -1
    }

    fun uidArg(m: Method): Int {
        val p = m.parameterTypes
        if (m.name == "setPrimaryClip") return -1
        for (i in p.indices) if (p[i] == java.lang.Integer.TYPE) return i
        return -1
    }

    class UriGranter(
        val path: String,
        private val grantItem: (svc: Any, item: ClipData.Item, sourceUid: Int, targetUser: Int) -> Unit,
    ) {
        fun grant(svc: Any, item: ClipData.Item, sourceUid: Int, targetUser: Int) =
            grantItem(svc, item, sourceUid, targetUser)
    }

    fun uriGranter(svc: Class<*>): UriGranter? {
        val intType = java.lang.Integer.TYPE
        declared(svc, "grantItemPermission", ClipData.Item::class.java, intType, String::class.java, intType)
            ?.let { m ->
                return UriGranter("grantItemPermission") { s, item, uid, user -> call(m, s, item, uid, PKG, user) }
            }
        declared(svc, "grantUriPermission", Uri::class.java, intType, String::class.java, intType)
            ?.let { m ->
                return UriGranter("grantUriPermission") { s, item, uid, user ->
                    eachContentUri(item) { uri -> call(m, s, uri, uid, PKG, user) }
                }
            }
        return ownerGranter(svc)
    }

    private fun ownerGranter(svc: Class<*>): UriGranter? {
        return try {
            val ownerField = svc.getDeclaredField("mPermissionOwner").apply { isAccessible = true }
            val ugmField = svc.getDeclaredField("mUgm").apply { isAccessible = true }
            val grant = Class.forName("android.app.IUriGrantsManager").getMethod(
                "grantUriPermissionFromOwner",
                IBinder::class.java,
                java.lang.Integer.TYPE,
                String::class.java,
                Uri::class.java,
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
            )
            UriGranter("IUriGrantsManager") { s, item, uid, user ->
                val owner = ownerField.get(s) as? IBinder ?: return@UriGranter
                val ugm = ugmField.get(s) ?: return@UriGranter
                eachContentUri(item) { uri ->
                    val userFromUri = userOfUri(uri, user)
                    val uriClean = uriWithoutUser(uri)
                    val ident = Binder.clearCallingIdentity()
                    try {
                        call(
                            grant, ugm, owner, uid, PKG, uriClean,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                            userFromUri, user,
                        )
                    } finally {
                        Binder.restoreCallingIdentity(ident)
                    }
                }
            }
        } catch (t: Throwable) {
            null
        }
    }

    private fun declared(c: Class<*>, name: String, vararg params: Class<*>): Method? {
        return try {
            c.getDeclaredMethod(name, *params).apply { isAccessible = true }
        } catch (t: Throwable) {
            null
        }
    }

    private fun call(m: Method, target: Any?, vararg args: Any?): Any? {
        try {
            return m.invoke(target, *args)
        } catch (e: InvocationTargetException) {
            throw e.cause ?: e
        }
    }

    private fun eachContentUri(item: ClipData.Item, grant: (Uri) -> Unit) {
        for (uri in arrayOf(item.uri, item.intent?.data)) {
            if (uri == null || ContentResolver.SCHEME_CONTENT != uri.scheme) continue
            try {
                grant(uri)
            } catch (t: Throwable) {
                Log.w(TAG, "uri grant refused for $uri: $t")
            }
        }
    }

    private const val USER_NULL = -10_000

    private fun userOfUri(uri: Uri, default: Int): Int {
        val auth = uri.authority ?: return default
        val at = auth.lastIndexOf('@')
        if (at < 0) return default
        return auth.substring(0, at).toIntOrNull() ?: USER_NULL
    }

    private fun uriWithoutUser(uri: Uri): Uri {
        val auth = uri.authority ?: return uri
        val at = auth.lastIndexOf('@')
        return if (at < 0) uri else uri.buildUpon().authority(auth.substring(at + 1)).build()
    }

    fun onClipSet(
        svc: Any?,
        args: Array<Any?>,
        clipAt: Int,
        sourceAt: Int,
        uidAt: Int,
        granter: UriGranter?,
        capturedCallingUid: Int = -1
    ) {
        try {
            val clip = (if (clipAt >= 0) args.getOrNull(clipAt) else args.firstOrNull { it is ClipData }) as? ClipData ?: return

            var uid = (if (uidAt >= 0) args.getOrNull(uidAt) else null) as? Int
            if (uid == null || uid <= 0 || uid < 1000) {
                uid = if (capturedCallingUid > 0) capturedCallingUid else try { Binder.getCallingUid() } catch (_: Throwable) { null }
            }

            val stringArgs = args.filterIsInstance<String>()
            val sourcePkg = (if (sourceAt >= 0) args.getOrNull(sourceAt) as? String else null)?.takeIf { it.isNotBlank() && it != "android" }
                ?: stringArgs.firstOrNull { it.contains('.') && it != "com.android.shell" && it != "android" }
                ?: stringArgs.firstOrNull { it != "android" }

            if (PKG == sourcePkg) return
            if (svc != null && granter != null && uid != null) grantReads(svc, granter, clip, uid)
            pushClip(clip, sourcePkg, uid)
        } catch (ignored: Throwable) {}
    }

    private fun grantReads(svc: Any, granter: UriGranter, clip: ClipData, uid: Int) {
        val user = uid / PER_USER_RANGE
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i) ?: continue
            if (item.uri == null && item.intent?.data == null) continue
            try {
                granter.grant(svc, item, uid, user)
            } catch (t: Throwable) {
                Log.w(TAG, "uri grant via ${granter.path} failed: $t")
            }
        }
    }
}
