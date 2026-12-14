package nocom.rian.clipboardmanager.service

import nocom.rian.clipboardmanager.R
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.os.*
import androidx.core.app.NotificationCompat
import android.service.quicksettings.TileService
import nocom.rian.clipboardmanager.MainActivity
import nocom.rian.clipboardmanager.SettingsActivity
import nocom.rian.clipboardmanager.db.AppDatabase
import nocom.rian.clipboardmanager.db.ClipboardItem
import nocom.rian.clipboardmanager.db.ClipboardRepository
import nocom.rian.clipboardmanager.db.matchPatternSafely
import kotlinx.coroutines.*
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.ShizukuProvider
import android.content.IClipboard
import android.content.IOnPrimaryClipChangedListener
import android.app.IActivityManager
import android.content.pm.IPackageManager
import nocom.rian.clipboardmanager.hook.Entry
import nocom.rian.clipboardmanager.hook.Common
import nocom.rian.clipboardmanager.hook.LsposedBridge
import nocom.rian.clipboardmanager.IClipboardUserService
private data class ImageSaveResult(val filePath: String, val hash: String)

private data class ClipSource(
    val appName: String,
    val packageName: String,
    val userId: Int = 0,
    val windowLabel: String? = null,
    val activityName: String? = null,
    val prevAppName: String? = null,
    val prevPackageName: String? = null,
    val prevWindowLabel: String? = null,
    val prevActivityName: String? = null
)

class ClipboardService : Service() {

    // region Properties, Fields & Configurations
    // Cached once, reused on every clip event
    private lateinit var repository: ClipboardRepository

    // Pref caches — nulled out by the listener when the relevant key changes
    @Volatile private var cachedExcludedPackages: Set<String>? = null
    @Volatile private var cachedSensitivePackages: Set<String>? = null
    @Volatile private var cachedLogPrefs: LogPrefs? = null
    @Volatile private var cachedAutomationRules: List<nocom.rian.clipboardmanager.db.AutomationRule>? = null

    // Debounce handle for notification updates
    private var notificationUpdateJob: kotlinx.coroutines.Job? = null

    private val coroutineExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
        if (throwable !is kotlinx.coroutines.CancellationException) {
            android.util.Log.e("ClipboardService", "Unhandled coroutine exception in serviceScope", throwable)
        }
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + coroutineExceptionHandler)
    private val inFlightHookTasks = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var clipboardService: IClipboard? = null
    @Volatile private var activityManager: IActivityManager? = null
    @Volatile private var iPackageManager: IPackageManager? = null
    private var overlayWindowManager: OverlayWindowManager? = null
    @Volatile private var clipboardUserService: IClipboardUserService? = null
    @Volatile private var wasPersistentRunning = false

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(packageName, ClipboardUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("clipboard_service")
            .version(1)
    }

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            android.util.Log.i("ClipboardService", "ClipboardUserService connected")
            clipboardUserService = IClipboardUserService.Stub.asInterface(service)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            android.util.Log.i("ClipboardService", "ClipboardUserService disconnected")
            clipboardUserService = null
        }
    }

    private var lastCopiedText: String? = null
    private var lastTimestamp: Long = 0
    private val CHANNEL_ID = "clipboard_monitor_channel"

    @Volatile private var isListenerRegistered = false
    @Volatile private var isMonitoringActive = false
    private var pendingClipRead = false
    @Volatile private var activeMode: ShizukuExecutionMode = ShizukuExecutionMode.UNAVAILABLE

    private data class LogPrefs(
        val logAppName: Boolean, val logPackage: Boolean,
        val logWindow: Boolean,  val logActivity: Boolean,
        val logPrevAppName: Boolean, val logPrevPackage: Boolean,
        val logPrevWindow: Boolean,  val logPrevActivity: Boolean,
        val syncSensitiveFromClipboard: Boolean          // ← add this
    )

    // region Companion Object
    companion object {
        @Volatile var isRunning = false
        @Volatile var isHookActive = false
        const val ACTION_STOP_MONITORING = "nocom.rian.clipboardmanager.STOP_MONITORING"
        const val ACTION_SET_TRIGGER_VISIBILITY = "nocom.rian.ACTION_SET_TRIGGER_VISIBILITY"
        const val EXTRA_IS_VISIBLE = "extra_is_visible"
    }
    
    private val overlayToggleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == "nocom.rian.ACTION_TOGGLE_OVERLAY") {
                val enabled = intent.getBooleanExtra("enabled", true)
                if (enabled && SettingsActivity.isOverlayFeatureAllowed(context)) {
                    overlayWindowManager?.showFloatingTrigger()
                } else {
                    overlayWindowManager?.removeAll()
                }
            }
        }
    }
    
    private val overlayVisibilityReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_SET_TRIGGER_VISIBILITY) {
                val isVisible = intent.getBooleanExtra(EXTRA_IS_VISIBLE, true)
                // Use standard null-checks instead of .isInitialized
                overlayWindowManager?.setTriggerVisibility(isVisible)
            }
        }
    }
    
    // region Asynchronous Callbacks & Broadcast Receivers
    private val prefChangeListener =
    android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when {
            key == SettingsActivity.KEY_EXCLUDED_PACKAGES             -> cachedExcludedPackages = null
            key == SettingsActivity.KEY_SENSITIVE_PACKAGES            -> cachedSensitivePackages = null
            key == SettingsActivity.KEY_SYNC_SENSITIVE_FROM_CLIPBOARD -> cachedLogPrefs = null
            key == SettingsActivity.KEY_USE_LSPOSED_HOOK             -> applyEnginePreference()
            key == nocom.rian.clipboardmanager.db.PREFS_KEY_AUTOMATION_RULES -> cachedAutomationRules = null
            key?.startsWith("log_field") == true                      -> cachedLogPrefs = null
        }
    }

    private val screenUnlockReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_PRESENT && pendingClipRead) {
                android.util.Log.d("ClipboardService", "Screen unlocked — retrying pending clip read")
                pendingClipRead = false
                fetchAndSaveClipboard()
            }
        }
    }

    private val hookReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
            val monitoringEnabled = prefs.getBoolean(SettingsActivity.KEY_MONITORING_ENABLED, true)
            if (!monitoringEnabled) {
                android.util.Log.d("ClipboardService", "Monitoring disabled — ignoring broadcast hook intent")
                return
            }

            when (intent.action) {
                Entry.ACTION_HOOK_HEARTBEAT -> {
                    val preferHook = prefs.getBoolean(SettingsActivity.KEY_USE_LSPOSED_HOOK, true)
                    if (preferHook) {
                        LsposedBridge.markActive(this@ClipboardService)
                        android.util.Log.i("ClipboardService", "LSPosed system-server hook is ACTIVE (broadcast heartbeat).")
                        updateNotification()
                    }
                }
                Entry.ACTION_HOOK_CLIP -> {
                    val preferHook = prefs.getBoolean(SettingsActivity.KEY_USE_LSPOSED_HOOK, true)
                    if (!preferHook && isShizukuAvailable()) {
                        android.util.Log.d("ClipboardService", "Bypassing LSPosed broadcast clip: user preferred Shizuku")
                        return
                    }
                    LsposedBridge.markActive(this@ClipboardService)
                    android.util.Log.i("ClipboardService", "LSPosed system-server hook is ACTIVE (broadcast clip).")
                    updateNotification()
                    val text = intent.getStringExtra("text")
                    val uriStr = intent.getStringExtra("uri")
                    val mimeType = intent.getStringExtra("mimeType") ?: "text/plain"
                    val sourcePackage = intent.getStringExtra("sourcePackage")
                    val uid = intent.getIntExtra("uid", 0)
                    val isSensitive = intent.getBooleanExtra("isSensitive", false)

                    val clipData = intent.clipData ?: if (!uriStr.isNullOrBlank()) {
                        try {
                            val uri = android.net.Uri.parse(uriStr)
                            val desc = android.content.ClipDescription("HookImage", arrayOf(mimeType))
                            ClipData(desc, ClipData.Item(uri))
                        } catch (e: Exception) {
                            null
                        }
                    } else if (!text.isNullOrBlank()) {
                        ClipData.newPlainText("HookText", text)
                    } else null
                    if (clipData != null) {
                        val appName = intent.getStringExtra("appName")
                        val windowLabel = intent.getStringExtra("windowLabel")
                        val activityName = intent.getStringExtra("activityName")
                        val prevPackageName = intent.getStringExtra("prevPackageName")
                        val prevAppName = intent.getStringExtra("prevAppName")
                        val prevWindowLabel = intent.getStringExtra("prevWindowLabel")
                        val prevActivityName = intent.getStringExtra("prevActivityName")

                        val explicitSource = if (!sourcePackage.isNullOrBlank()) {
                            ClipSource(
                                appName = appName ?: getSafeAppLabel(sourcePackage),
                                packageName = sourcePackage,
                                userId = if (uid >= 100000) uid / 100000 else 0,
                                windowLabel = windowLabel,
                                activityName = activityName,
                                prevAppName = prevAppName,
                                prevPackageName = prevPackageName,
                                prevWindowLabel = prevWindowLabel,
                                prevActivityName = prevActivityName
                            )
                        } else null

                        android.util.Log.d("ClipboardService", "Received write-time clip from LSPosed hook (source=$sourcePackage, app=$appName, act=$activityName, prevPkg=$prevPackageName, prevApp=$prevAppName, uid=$uid)")
                        serviceScope.launch {
                            processIncomingClip(clipData, explicitSource, isSensitive)
                        }
                    }
                }
            }
        }
    }


    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        android.util.Log.w("ClipboardService", "Shizuku binder died — clearing services")
        // Dispatch to IO — teardown makes synchronous IPC calls that must NOT run on main thread
        serviceScope.launch(Dispatchers.IO) {
            teardownShizukuServices()
        }
    }
    
    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        android.util.Log.d("ClipboardService", "Shizuku binder restored — connecting")
        serviceScope.launch(Dispatchers.IO) {
            setupShizukuServices()
        }
    }
    
    private val shizukuPermissionResultListener =
        Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            if (grantResult != PackageManager.PERMISSION_GRANTED) {
                android.util.Log.w("ClipboardService", "Shizuku permission revoked — tearing down")
                serviceScope.launch(Dispatchers.IO) {
                    teardownShizukuServices()
                }
            } else {
                android.util.Log.d("ClipboardService", "Shizuku permission granted — connecting")
                serviceScope.launch(Dispatchers.IO) {
                    setupShizukuServices()
                }
            }
        }
    
    private val standardClipListener = android.content.ClipboardManager.OnPrimaryClipChangedListener {
        // ponytail: skip standard pull if LSPosed push hook is actively handling events
        if (isHookActive) {
            android.util.Log.d("ClipboardService", "standardClipListener: hook active, skipping duplicate pull")
            return@OnPrimaryClipChangedListener
        }
        android.util.Log.d("ClipboardService", "standardClipListener: clipboard changed")
        fetchAndSaveClipboard()
    }

    private val clipListener = object : IOnPrimaryClipChangedListener.Stub() {
        override fun dispatchPrimaryClipChanged() {
            try {
                if (!isShizukuAvailable()) {
                    if (isHookActive) return
                    android.util.Log.w("ClipboardService", "Permission lost — triggering teardown from callback")
                    serviceScope.launch(Dispatchers.IO) { teardownShizukuServices() }
                    return
                }
                fetchAndSaveClipboard()
            } catch (e: Throwable) {
                android.util.Log.e("ClipboardService", "dispatchPrimaryClipChanged crashed", e)
            }
        }
    }
    private fun applyEnginePreference() {
        val prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val hookActive = LsposedBridge.isHookCurrentlyActive(this)
        val preferHook = prefs.getBoolean(SettingsActivity.KEY_USE_LSPOSED_HOOK, true)
        val targetHookActive = hookActive && preferHook

        if (targetHookActive != isHookActive) {
            isHookActive = targetHookActive
            android.util.Log.i("ClipboardService", "Engine preference applied: isHookActive=$isHookActive (hookActive=$hookActive, preferHook=$preferHook)")
            if (isHookActive) {
                isMonitoringActive = true
            } else {
                if (clipboardService == null && Shizuku.pingBinder()) {
                    serviceScope.launch(Dispatchers.IO) {
                        setupShizukuServices()
                    }
                }
            }
            updateNotification()
        }
    }


    // region 1. Core Android Service Lifecycle
    override fun onCreate() {
        super.onCreate()
        isRunning = true

        applyEnginePreference()

        repository = ClipboardRepository(AppDatabase.getDatabase(applicationContext).clipboardDao())

        getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(prefChangeListener)

        val visibilityFilter = IntentFilter(ACTION_SET_TRIGGER_VISIBILITY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(overlayVisibilityReceiver, visibilityFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(overlayVisibilityReceiver, visibilityFilter)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(overlayToggleReceiver, IntentFilter("nocom.rian.ACTION_TOGGLE_OVERLAY"), RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(overlayToggleReceiver, IntentFilter("nocom.rian.ACTION_TOGGLE_OVERLAY"))
        }

        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        Shizuku.addBinderReceivedListener(shizukuBinderReceivedListener)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionResultListener)
        val filter = android.content.IntentFilter(Intent.ACTION_USER_PRESENT)
        registerReceiver(screenUnlockReceiver, filter)

        val hookFilter = android.content.IntentFilter().apply {
            addAction(Entry.ACTION_HOOK_CLIP)
            addAction(Entry.ACTION_HOOK_HEARTBEAT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(hookReceiver, hookFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(hookReceiver, hookFilter)
        }

        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            cm?.addPrimaryClipChangedListener(standardClipListener)
        } catch (_: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Handle stop action from notification button
        if (intent?.action == ACTION_STOP_MONITORING) {
            getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(SettingsActivity.KEY_MONITORING_ENABLED, false).apply()
            stopSelf()
            return START_NOT_STICKY
        }
        // Direct clip push or heartbeat from LSPosed system_server hook (ClipSync pattern)
        if (intent?.action == Common.ACTION_CLIP || intent?.action == Common.ACTION_HOOK_HEARTBEAT) {
            val prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
            val monitoringEnabled = prefs.getBoolean(SettingsActivity.KEY_MONITORING_ENABLED, true)
            if (!monitoringEnabled) {
                android.util.Log.d("ClipboardService", "Monitoring disabled — ignoring hook intent")
                if (inFlightHookTasks.get() == 0 && !wasPersistentRunning) {
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }

            val preferHook = prefs.getBoolean(SettingsActivity.KEY_USE_LSPOSED_HOOK, true)
            if (!preferHook && isShizukuAvailable()) {
                android.util.Log.d("ClipboardService", "Bypassing LSPosed push clip: user preferred Shizuku")
                if (inFlightHookTasks.get() == 0 && !wasPersistentRunning) {
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }

            LsposedBridge.markActive(this)

            val clip = intent.clipData ?: intent.getStringExtra("text")?.let { ClipData.newPlainText("HookText", it) }
            if (clip != null) {
                inFlightHookTasks.incrementAndGet()
                val sourcePkg = intent.getStringExtra("sourcePackage")
                val appName = intent.getStringExtra("appName")
                val windowLabel = intent.getStringExtra("windowLabel")
                val activityName = intent.getStringExtra("activityName")
                val prevPackageName = intent.getStringExtra("prevPackageName")
                val prevAppName = intent.getStringExtra("prevAppName")
                val prevWindowLabel = intent.getStringExtra("prevWindowLabel")
                val prevActivityName = intent.getStringExtra("prevActivityName")
                val uid = intent.getIntExtra("uid", 0)

                val explicitSource = if (!sourcePkg.isNullOrBlank()) {
                    ClipSource(
                        appName = appName ?: getSafeAppLabel(sourcePkg),
                        packageName = sourcePkg,
                        userId = if (uid >= 100000) uid / 100000 else 0,
                        windowLabel = windowLabel,
                        activityName = activityName,
                        prevAppName = prevAppName,
                        prevPackageName = prevPackageName,
                        prevWindowLabel = prevWindowLabel,
                        prevActivityName = prevActivityName
                    )
                } else null

                android.util.Log.d("ClipboardService", "Received push clip from LSPosed hook (source=$sourcePkg, app=$appName, act=$activityName, uid=$uid)")
                
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "clipboardmanager:hook_push")
                wakeLock?.acquire(15_000)

                serviceScope.launch {
                    try {
                        processIncomingClip(clip, explicitSource, false)
                    } finally {
                        try {
                            val remaining = inFlightHookTasks.decrementAndGet()
                            if (remaining == 0 && !wasPersistentRunning) {
                                android.util.Log.d("ClipboardService", "Ephemeral hook task finished (startId=$startId) — stopping self")
                                stopSelf(startId)
                            }
                        } finally {
                            try { if (wakeLock?.isHeld == true) wakeLock.release() } catch (_: Throwable) {}
                        }
                    }
                }
            } else {
                android.util.Log.d("ClipboardService", "Received hook heartbeat — confirmed active")
                if (inFlightHookTasks.get() == 0 && !wasPersistentRunning) {
                    stopSelf(startId)
                }
            }
            return START_NOT_STICKY
        }
        
        wasPersistentRunning = true
        createNotificationChannel()
        try {
            startForeground(1, createNotification())
        } catch (e: Exception) {
            android.util.Log.w("ClipboardService", "startForeground failed: ${e.message}")
        }
        updateNotification()
    
        if (clipboardService == null && Shizuku.pingBinder()) {
            serviceScope.launch(Dispatchers.IO) {
                setupShizukuServices()
            }
        }

        if (SettingsActivity.isOverlayFeatureAllowed(this) && overlayWindowManager == null) {
            overlayWindowManager = OverlayWindowManager(this, repository, serviceScope)
            overlayWindowManager?.showFloatingTrigger()
        }
        
        try {
            TileService.requestListeningState(
                this,
                ComponentName(this, ClipboardTileService::class.java)
            )
        } catch (e: Exception) {
            android.util.Log.e("ClipboardService", "Failed to update tile on startup", e)
        }
    
        serviceScope.launch {
            val prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
            val days = prefs.getInt(SettingsActivity.KEY_AUTO_DELETE_DAYS, 0)
            if (days > 0) {
                val cutoff = System.currentTimeMillis() - (days * 24L * 60 * 60 * 1000)
                val db = AppDatabase.getDatabase(applicationContext)
                val repository = ClipboardRepository(db.clipboardDao())
                repository.deleteOlderThanWithImages(
                    cutoffMs = cutoff,
                    onEachDeleted = { item -> deleteImageFileIfNeeded(item) },
                    database = db
                )
                android.util.Log.d("ClipboardService", "Auto-delete on start: safely removed clips and images older than $days days")
            }
        }
        return START_STICKY
    }
    
    override fun onBind(intent: Intent?): IBinder? = null
    
    override fun onDestroy() {
        overlayWindowManager?.removeAll()
        overlayWindowManager = null
        isRunning = false
        wasPersistentRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java)?.cancel(1)
        getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(prefChangeListener)
        serviceScope.cancel()
        Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionResultListener)
        teardownShizukuServices()
        try { unregisterReceiver(screenUnlockReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(overlayToggleReceiver) } catch (e: Exception) {}
        try { unregisterReceiver(overlayVisibilityReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(hookReceiver) } catch (_: Exception) {}
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            cm?.removePrimaryClipChangedListener(standardClipListener)
        } catch (_: Exception) {}
        try {
            TileService.requestListeningState(
            this,
            ComponentName(this, ClipboardTileService::class.java)
            )
        } catch (e: Exception) {
            android.util.Log.e("ClipboardService", "Failed to update tile on destroy", e)
        }
        super.onDestroy()
    }

    // region 2. Shizuku & IPC Lifecycle Management
    private fun isBinderAlive(): Boolean {
        return try {
            clipboardService?.asBinder()?.isBinderAlive == true
        } catch (e: Exception) {
            false
        }
    }
    
    private fun isShizukuAvailable(): Boolean {
        return try {
            if (Shizuku.pingBinder()) {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } else {
                false
            }
        } catch (e: Exception) {
            false
        }
    }

    @Synchronized
    private fun setupShizukuServices() {
        if (!isShizukuAvailable()) {
            android.util.Log.w("ClipboardService", "Shizuku not available or permission denied — aborting setup")
            teardownShizukuServices()
            return
        }

        if (isListenerRegistered && isBinderAlive()) {
            android.util.Log.d("ClipboardService", "Binder already alive, skipping setup")
            return
        }

        if (clipboardService != null && !isBinderAlive()) {
            android.util.Log.w("ClipboardService", "Stale binder detected — tearing down before reconnect")
            teardownShizukuServices()
        }

        try {
            val serviceManagerClass = Class.forName("android.os.ServiceManager")
            val getServiceMethod = serviceManagerClass.getMethod("getService", String::class.java)

            val clipBinder = getServiceMethod.invoke(null, Context.CLIPBOARD_SERVICE) as IBinder
            clipboardService = IClipboard.Stub.asInterface(ShizukuBinderWrapper(clipBinder) as IBinder)

            val amBinder = getServiceMethod.invoke(null, Context.ACTIVITY_SERVICE) as IBinder
            activityManager = IActivityManager.Stub.asInterface(ShizukuBinderWrapper(amBinder) as IBinder)

            val pmBinder = getServiceMethod.invoke(null, "package") as IBinder
            iPackageManager = IPackageManager.Stub.asInterface(ShizukuBinderWrapper(pmBinder) as IBinder)

            invokeClipboard("addPrimaryClipChangedListener", clipListener)
            isListenerRegistered = true
            isMonitoringActive = true
            activeMode = ShizukuModeDetector.detectMode()
            android.util.Log.d("ClipboardService", "Shizuku services connected successfully in ${activeMode.name} mode")

            updateNotification()

            if (Shizuku.getVersion() >= 10) {
                try {
                    Shizuku.bindUserService(userServiceArgs, userServiceConnection)
                    android.util.Log.d("ClipboardService", "Requested bindUserService for ClipboardUserService")
                } catch (e: Exception) {
                    android.util.Log.w("ClipboardService", "bindUserService failed: ${e.message}")
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("ClipboardService", "Setup failed", e)
            teardownShizukuServices()
        }
    }

    @Synchronized
    private fun teardownShizukuServices() {
        try {
            if (isListenerRegistered) {
                invokeClipboard("removePrimaryClipChangedListener", clipListener)
            }
        } catch (e: Exception) {
            android.util.Log.w("ClipboardService", "Error removing listener during teardown", e)
        } finally {
            if (clipboardUserService != null) {
                try {
                    Shizuku.unbindUserService(userServiceArgs, userServiceConnection, true)
                } catch (ignored: Exception) {}
                clipboardUserService = null
            }
            clipboardService = null
            activityManager = null
            iPackageManager = null
            isListenerRegistered = false
            if (!isHookActive) {
                isMonitoringActive = false
            }
            activeMode = ShizukuExecutionMode.UNAVAILABLE
        }
        updateNotification()
    }

    // region 3. Main Transaction Logic (Clipboard Processing)
    private fun fetchAndSaveClipboard() {
        serviceScope.launch {
            try {
                val keyguardManager = getSystemService(android.app.KeyguardManager::class.java)
                val isLocked = keyguardManager?.isKeyguardLocked == true
                if (!isHookActive && isLocked) {
                    android.util.Log.d("ClipboardService", "Screen locked and hook inactive — deferring clip read until unlock")
                    pendingClipRead = true
                    return@launch
                }

                val targetUserId = try {
                    val getCurrentUserMethod = activityManager?.javaClass?.getMethod("getCurrentUser")
                    getCurrentUserMethod?.invoke(activityManager) as? Int ?: 0
                } catch (e: Exception) {
                    0
                }

                var clipData: ClipData? = null

                // 1. If LSPosed hook is active, read directly via system ClipboardManager (bypassing Shizuku)
                if (isHookActive) {
                    try {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        clipData = cm?.primaryClip
                        android.util.Log.d("ClipboardService", "Fetched clip via framework ClipboardManager (LSPosed hook active): count=${clipData?.itemCount}")
                    } catch (e: Exception) {
                        android.util.Log.w("ClipboardService", "Framework ClipboardManager read failed: ${e.message}")
                    }
                }

                // 2. Try Shizuku UserService (runs under UID 2000, pure Java/AIDL, handles Root & ADB seamlessly)
                if (clipData == null || clipData.itemCount == 0) {
                    val uService = clipboardUserService
                    if (uService != null) {
                        try {
                            clipData = uService.getPrimaryClip(targetUserId)
                            android.util.Log.d("ClipboardService", "Fetched clip via UserService: count=${clipData?.itemCount}")
                        } catch (e: Exception) {
                            android.util.Log.w("ClipboardService", "UserService getPrimaryClip failed: ${e.message}")
                        }
                    }
                }

                // 3. Direct Shizuku via invokeClipboard (works in ADB Shell mode)
                if (clipData == null || clipData.itemCount == 0) {
                    clipData = invokeClipboard("getPrimaryClip") as? ClipData
                }

                // 4. Fallback to system ClipboardManager
                if (clipData == null || clipData.itemCount == 0) {
                    try {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        clipData = cm?.primaryClip
                    } catch (e: Exception) {
                        android.util.Log.w("ClipboardService", "System ClipboardManager read fallback failed: ${e.message}")
                    }
                }

                if (clipData == null || clipData.itemCount == 0) {
                    android.util.Log.w("ClipboardService", "fetchAndSaveClipboard: clipData is null or empty, aborting insert")
                    if (!isHookActive && isLocked) {
                        pendingClipRead = true
                    }
                    return@launch
                }
                android.util.Log.d("ClipboardService", "fetchAndSaveClipboard: proceeding to processIncomingClip with itemCount=${clipData.itemCount}")
                processIncomingClip(clipData, null, false)
            } catch (e: Exception) {
                android.util.Log.e("ClipboardService", "fetchAndSaveClipboard failed", e)
            }
        }
    }

    private suspend fun processIncomingClip(
        clipData: ClipData,
        explicitSource: ClipSource?,
        explicitSensitive: Boolean
    ) {
        try {
            if (clipData.itemCount == 0) return

            val mimeType = clipData.description.getMimeType(0) ?: "text/plain"
            val isImage = mimeType.startsWith("image/")
            val currentTime = System.currentTimeMillis()

            val source = if (explicitSource != null && explicitSource.packageName != "Unknown") {
                if (!explicitSource.activityName.isNullOrBlank() || !explicitSource.windowLabel.isNullOrBlank() || explicitSource.packageName != "android") {
                    explicitSource
                } else {
                    val enriched = getTopAppInfo(explicitSource.packageName)
                    if (enriched.packageName != "Unknown") {
                        enriched
                    } else {
                        explicitSource
                    }
                }
            } else {
                getTopAppInfo(explicitSource?.packageName?.takeIf { it != "Unknown" })
            }
            val rawPackage = source.packageName
            val packageKey = "${source.packageName}:${source.userId}"

            val lp = loadLogPrefs()

            val excludedPackages = loadExcludedPackages()
            val isExcluded = excludedPackages.any { entry ->
                entry == packageKey || (!entry.contains(':') && entry == rawPackage)
            }
            if (isExcluded) {
                android.util.Log.d("ClipboardService", "Skipping clip from excluded app/profile context: $packageKey")
                return
            }

            val sensitivePackages = loadSensitivePackages()
            val autoSensitive = sensitivePackages.any { entry ->
                entry == packageKey || (!entry.contains(':') && entry == rawPackage)
            }

            val isSystemSensitive = explicitSensitive || (lp.syncSensitiveFromClipboard &&
                    (clipData.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true))

            val isSensitive = autoSensitive || isSystemSensitive

            if (isSystemSensitive) {
                android.util.Log.d("ClipboardService", "Clip flagged sensitive by source app")
            }

            if (isImage) {
                val uri = clipData.getItemAt(0).uri ?: return
                val uriString = uri.toString()

                if (uriString == lastCopiedText && (currentTime - lastTimestamp) < 1500) {
                    if (source.packageName != "Unknown") {
                        val result = saveImageFromUri(uri, mimeType, currentTime)
                        if (result != null) {
                            val existing = repository.findByHash(result.hash)
                            if (existing != null && (existing.packageName == "Unknown" || existing.appName == "Unknown")) {
                                java.io.File(result.filePath).delete()
                                repository.update(existing.copy(
                                    appName = if (lp.logAppName) source.appName else existing.appName,
                                    packageName = if (lp.logPackage) source.packageName else existing.packageName,
                                    windowLabel = if (lp.logWindow) (source.windowLabel ?: existing.windowLabel) else null,
                                    activityName = if (lp.logActivity) (source.activityName ?: existing.activityName) else null,
                                    previousAppName = if (lp.logPrevAppName) (source.prevAppName ?: existing.previousAppName) else null,
                                    previousPackageName = if (lp.logPrevPackage) (source.prevPackageName ?: existing.previousPackageName) else null,
                                    previousWindowLabel = if (lp.logPrevWindow) (source.prevWindowLabel ?: existing.previousWindowLabel) else null,
                                    previousActivityName = if (lp.logPrevActivity) (source.prevActivityName ?: existing.previousActivityName) else null
                                ))
                                android.util.Log.d("ClipboardService", "Enriched existing image ${existing.id} with source ${source.packageName}")
                                return
                            }
                        }
                    }
                    android.util.Log.d("ClipboardService", "Skipped: rapid duplicate image URI")
                    return
                }
                lastCopiedText = uriString
                lastTimestamp = currentTime
                val result = saveImageFromUri(uri, mimeType, currentTime) ?: run {
                    android.util.Log.e("ClipboardService", "Image save failed, aborting insert")
                    return
                }

                val existing = repository.findByHash(result.hash)
                if (existing != null) {
                    java.io.File(result.filePath).delete()
                    if (source.packageName != "Unknown" && (existing.packageName == "Unknown" || existing.appName == "Unknown")) {
                        repository.update(existing.copy(
                            appName = if (lp.logAppName) source.appName else existing.appName,
                            packageName = if (lp.logPackage) source.packageName else existing.packageName,
                            windowLabel = if (lp.logWindow) (source.windowLabel ?: existing.windowLabel) else null,
                            activityName = if (lp.logActivity) (source.activityName ?: existing.activityName) else null,
                            previousAppName = if (lp.logPrevAppName) (source.prevAppName ?: existing.previousAppName) else null,
                            previousPackageName = if (lp.logPrevPackage) (source.prevPackageName ?: existing.previousPackageName) else null,
                            previousWindowLabel = if (lp.logPrevWindow) (source.prevWindowLabel ?: existing.previousWindowLabel) else null,
                            previousActivityName = if (lp.logPrevActivity) (source.prevActivityName ?: existing.previousActivityName) else null,
                            timestamp = currentTime
                        ))
                        android.util.Log.d("ClipboardService", "Enriched existing image ${existing.id} with source ${source.packageName}")
                    } else {
                        repository.refreshExistingClip(id = existing.id, timestamp = currentTime)
                        android.util.Log.d("ClipboardService", "Refreshed duplicate image id=${existing.id}")
                    }
                    sendOutboundBroadcastIntent(result.filePath, isNew = false)
                } else {
                    var imageItem = ClipboardItem(
                        clip = null,
                        filePath = result.filePath,
                        mimeType = mimeType,
                        imageHash = result.hash,
                        appName = if (lp.logAppName) source.appName else null,
                        packageName = if (lp.logPackage) source.packageName else null,
                        windowLabel = if (lp.logWindow) source.windowLabel else null,
                        activityName = if (lp.logActivity) source.activityName else null,
                        previousAppName = if (lp.logPrevAppName) source.prevAppName else null,
                        previousPackageName = if (lp.logPrevPackage) source.prevPackageName else null,
                        previousWindowLabel = if (lp.logPrevWindow) source.prevWindowLabel else null,
                        previousActivityName = if (lp.logPrevActivity) source.prevActivityName else null,
                        isSensitive = isSensitive,
                        timestamp = currentTime
                    )
                    imageItem = applyAutomationRules(imageItem, null, source.packageName, source.appName, source.windowLabel, source.prevAppName, source.prevWindowLabel)
                    repository.insert(imageItem)
                    android.util.Log.d("ClipboardService", "Inserted image from ${source.packageName}")
                    enforcePolicies(repository)
                    sendOutboundBroadcastIntent(result.filePath, isNew = true)
                }
            } else {
                val text = clipData.getItemAt(0)?.text?.toString()
                if (text.isNullOrBlank()) return

                if (text == lastCopiedText && (currentTime - lastTimestamp) < 1500) {
                    if (source.packageName != "Unknown") {
                        val existing = repository.findByContent(text)
                        if (existing != null && (existing.packageName == "Unknown" || existing.appName == "Unknown")) {
                            repository.update(existing.copy(
                                appName = if (lp.logAppName) source.appName else existing.appName,
                                packageName = if (lp.logPackage) source.packageName else existing.packageName,
                                windowLabel = if (lp.logWindow) (source.windowLabel ?: existing.windowLabel) else null,
                                activityName = if (lp.logActivity) (source.activityName ?: existing.activityName) else null,
                                previousAppName = if (lp.logPrevAppName) (source.prevAppName ?: existing.previousAppName) else null,
                                previousPackageName = if (lp.logPrevPackage) (source.prevPackageName ?: existing.previousPackageName) else null,
                                previousWindowLabel = if (lp.logPrevWindow) (source.prevWindowLabel ?: existing.previousWindowLabel) else null,
                                previousActivityName = if (lp.logPrevActivity) (source.prevActivityName ?: existing.previousActivityName) else null
                            ))
                            android.util.Log.d("ClipboardService", "Enriched rapid duplicate clip ${existing.id} from hook: ${source.packageName}")
                            sendOutboundBroadcastIntent(text, isNew = false)
                            return
                        }
                    }
                    android.util.Log.d("ClipboardService", "Skipped: rapid duplicate text")
                    sendOutboundBroadcastIntent(text, isNew = false)
                    return
                }
                lastCopiedText = text
                lastTimestamp = currentTime

                val existing = repository.findByContent(text)
                val isNew = existing == null
                if (existing != null) {
                    if (source.packageName != "Unknown" && (existing.packageName == "Unknown" || existing.appName == "Unknown")) {
                        repository.update(existing.copy(
                            appName = if (lp.logAppName) source.appName else existing.appName,
                            packageName = if (lp.logPackage) source.packageName else existing.packageName,
                            windowLabel = if (lp.logWindow) (source.windowLabel ?: existing.windowLabel) else null,
                            activityName = if (lp.logActivity) (source.activityName ?: existing.activityName) else null,
                            previousAppName = if (lp.logPrevAppName) (source.prevAppName ?: existing.previousAppName) else null,
                            previousPackageName = if (lp.logPrevPackage) (source.prevPackageName ?: existing.previousPackageName) else null,
                            previousWindowLabel = if (lp.logPrevWindow) (source.prevWindowLabel ?: existing.previousWindowLabel) else null,
                            previousActivityName = if (lp.logPrevActivity) (source.prevActivityName ?: existing.previousActivityName) else null,
                            timestamp = currentTime
                        ))
                        android.util.Log.d("ClipboardService", "Enriched existing clip ${existing.id} with source ${source.packageName}")
                    } else {
                        repository.refreshExistingClip(id = existing.id, timestamp = currentTime)
                        android.util.Log.d("ClipboardService", "Refreshed existing clip id=${existing.id}")
                    }
                    sendOutboundBroadcastIntent(text, isNew = false)
                } else {
                    var textItem = ClipboardItem(
                        clip = text,
                        appName = if (lp.logAppName) source.appName else null,
                        packageName = if (lp.logPackage) source.packageName else null,
                        windowLabel = if (lp.logWindow) source.windowLabel else null,
                        activityName = if (lp.logActivity) source.activityName else null,
                        previousAppName = if (lp.logPrevAppName) source.prevAppName else null,
                        previousPackageName = if (lp.logPrevPackage) source.prevPackageName else null,
                        previousWindowLabel = if (lp.logPrevWindow) source.prevWindowLabel else null,
                        previousActivityName = if (lp.logPrevActivity) source.prevActivityName else null,
                        isSensitive = isSensitive,
                        timestamp = currentTime
                    )
                    textItem = applyAutomationRules(textItem, text, source.packageName, source.appName, source.windowLabel, source.prevAppName, source.prevWindowLabel)
                    repository.insert(textItem)
                    android.util.Log.d("ClipboardService", "Inserted text clip from ${source.packageName}")
                    enforcePolicies(repository)
                    sendOutboundBroadcastIntent(text, isNew = true)
                }

                // Intent sender handled uniformly via sendOutboundBroadcastIntent
            }

            updateNotification()
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            android.util.Log.e("ClipboardService", "processIncomingClip failed", t)
        }
    }

    // region 4. Task & App Package Enrichment
    private fun getTaskUserId(task: Any): Int {
        return try {
            // getField (not getDeclaredField) walks up to TaskInfo where userId is actually declared
            task.javaClass.getField("userId").get(task) as Int
        } catch (e: Exception) {
            0
        }
    }
        
    private fun getTopAppInfo(confirmedPackageHint: String? = null): ClipSource {
        var confirmedPackage: String? = confirmedPackageHint
    
        val currentForegroundUserId = try {
            val getCurrentUserMethod = activityManager?.javaClass?.getMethod("getCurrentUser")
            getCurrentUserMethod?.invoke(activityManager) as? Int ?: 0
        } catch (e: Exception) {
            0
        }
        
        if (confirmedPackage.isNullOrBlank() || confirmedPackage == "android") {
            try {
                val sourcePackage = invokeClipboard("getPrimaryClipSource") as? String
                android.util.Log.d("ClipboardService", "getPrimaryClipSource returned: $sourcePackage")
                if (!sourcePackage.isNullOrBlank() && sourcePackage != "android") {
                    confirmedPackage = sourcePackage
                }
            } catch (e: Exception) {
                android.util.Log.w("ClipboardService", "getPrimaryClipSource failed: ${e.message}")
            }
        }
    
        try {
            val tasks = activityManager?.getTasks(10)
    
            // Fix: use getTaskUserId() which correctly searches the superclass TaskInfo
            val activeForegroundUserId = tasks?.firstOrNull()?.let { task ->
                getTaskUserId(task)
            } ?: currentForegroundUserId
    
            val topTask: android.app.ActivityManager.RunningTaskInfo?
            val prevTask: android.app.ActivityManager.RunningTaskInfo?
    
            if (confirmedPackage != null) {
                topTask = tasks?.firstOrNull { task ->
                    val pkg = task.topActivity?.packageName ?: task.baseActivity?.packageName
                    val tUserId = getTaskUserId(task)
                    pkg == confirmedPackage && tUserId == activeForegroundUserId
                } ?: tasks?.firstOrNull { task ->
                    val pkg = task.topActivity?.packageName ?: task.baseActivity?.packageName
                    pkg == confirmedPackage
                }
                
                prevTask = tasks?.firstOrNull { task ->
                    val pkg = task.topActivity?.packageName ?: task.baseActivity?.packageName
                    pkg != null && !isSelfOrSystem(pkg) && pkg != confirmedPackage
                }
            } else {
                topTask = tasks?.firstOrNull { task ->
                    val pkg = task.topActivity?.packageName ?: task.baseActivity?.packageName
                    pkg != null && !isSelfOrSystem(pkg)
                }
                val topPkg = topTask?.topActivity?.packageName ?: topTask?.baseActivity?.packageName
                prevTask = tasks?.firstOrNull { task ->
                    val pkg = task.topActivity?.packageName ?: task.baseActivity?.packageName
                    pkg != null && !isSelfOrSystem(pkg) && pkg != topPkg
                }
            }
    
            if (topTask != null) {
                val topPackage = topTask.topActivity?.packageName
                    ?: topTask.baseActivity?.packageName
                    ?: confirmedPackage ?: ""
            
                // Fix: use getTaskUserId() instead of inline getDeclaredField
                val taskUserId = getTaskUserId(topTask)
            
                val activityName = topTask.topActivity?.className
                    ?.substringAfterLast('.')
                    ?.takeIf { it.isNotBlank() }
            
                val windowLabel: String? = topTask.taskDescription?.label
                    ?.takeIf { it.isNotBlank() }
                    ?: topTask.topActivity?.let { component ->
                        try {
                            packageManager.getActivityInfo(component, 0)
                                .loadLabel(packageManager)
                                .toString()
                                .takeIf { it.isNotBlank() }
                        } catch (e: Exception) { null }
                    }
            
                val appLabel = getSafeAppLabel(topPackage)
            
                var prevAppName: String? = null
                var prevPackageName: String? = null
                var prevWindowLabel: String? = null
                var prevActivityName: String? = null
            
                if (prevTask != null) {
                    val prevPackage = prevTask.topActivity?.packageName
                        ?: prevTask.baseActivity?.packageName ?: ""
                    if (prevPackage.isNotBlank()) {
                        prevPackageName  = prevPackage
                        prevAppName      = getSafeAppLabel(prevPackage)
                        prevActivityName = prevTask.topActivity?.className
                            ?.substringAfterLast('.')
                            ?.takeIf { it.isNotBlank() }
                        prevWindowLabel  = prevTask.taskDescription?.label
                            ?.takeIf { it.isNotBlank() }
                            ?: prevTask.topActivity?.let { component ->
                                try {
                                    packageManager.getActivityInfo(component, 0)
                                        .loadLabel(packageManager)
                                        .toString()
                                        .takeIf { it.isNotBlank() }
                                } catch (e: Exception) { null }
                            }
                    }
                }
            
                android.util.Log.d(
                    "ClipboardService",
                    "Source: $topPackage (user=$taskUserId, $appLabel) | window: $windowLabel | activity: $activityName | prev: $prevPackageName ($prevAppName)"
                )
            
                return ClipSource(
                    appName          = appLabel,
                    packageName      = topPackage,
                    userId           = taskUserId,
                    windowLabel      = windowLabel,
                    activityName     = activityName,
                    prevAppName      = prevAppName,
                    prevPackageName  = prevPackageName,
                    prevWindowLabel  = prevWindowLabel,
                    prevActivityName = prevActivityName
                )
            }
        } catch (e: Exception) {
            android.util.Log.w("ClipboardService", "getTasks failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    
        if (!confirmedPackage.isNullOrBlank() && confirmedPackage != "android") {
            val label = getSafeAppLabel(confirmedPackage)
            android.util.Log.d("ClipboardService", "Enrichment unavailable, using confirmed package: $confirmedPackage")
            return ClipSource(appName = label, packageName = confirmedPackage, userId = currentForegroundUserId)
        }
    
        android.util.Log.d("ClipboardService", "Source unknown, defaulting to Unknown")
        return ClipSource(appName = "Unknown", packageName = "Unknown", userId = currentForegroundUserId)
    }
    /**
    * Returns true if the package belongs to our app, a launcher, or core system,
    * so we never tag a clip with our own service or the homescreen.
    */
    private fun isSelfOrSystem(pkg: String): Boolean {
        return pkg == packageName
            || pkg == "android"
            || pkg.startsWith("com.android.systemui")
            || pkg.startsWith("com.android.launcher")
            || pkg.startsWith("com.google.android.apps.nexuslauncher")
            || pkg.startsWith("com.miui.home")
            || pkg.startsWith("com.sec.android.app.launcher")
            || pkg.contains("launcher3", ignoreCase = true)
    }

    private fun getSafeAppLabel(pkg: String): String {
        val magicFlags = 0x00000400 or 0x00002000 // MATCH_ANY_USER | MATCH_UNINSTALLED_PACKAGES
    
        // Strategy 1: Standard PackageManager (Fastest, works for most user-space apps)
        try {
            val appInfo = packageManager.getApplicationInfo(pkg, magicFlags)
            val label = packageManager.getApplicationLabel(appInfo).toString()
            if (label.isNotBlank()) return label
        } catch (e: Exception) {
            android.util.Log.w("ClipboardService", "Standard PM failed for $pkg: ${e.message}")
        }
    
        // Strategy 2: Shizuku Fallback (Uses Shell UID to bypass cross-user/system restrictions)
        if (isShizukuAvailable()) {
            try {
                val label = getLabelViaShizuku(pkg, magicFlags)
                if (!label.isNullOrBlank()) {
                    android.util.Log.i("ClipboardService", "[SUCCESS] Shizuku retrieved label for $pkg")
                    return label
                }
            } catch (e: Exception) {
                android.util.Log.w("ClipboardService", "Shizuku fallback failed for $pkg: ${e.message}")
            }
        }
    
        // Strategy 3: Final Fallback (String parsing for "com.android.settings" -> "Settings")
        return pkg.substringAfterLast(".")
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    }

    private fun getLabelViaShizuku(pkg: String, flags: Int): String? {
        // If our service's iPackageManager is null/dead, try to restore it
        if (iPackageManager == null || !isBinderAlive()) {
            setupShizukuServices()
        }
    
        val pm = iPackageManager ?: return null
    
        return try {
            /**
            * Find the getApplicationInfo method. We use 'find' which returns a nullable Method?
            */
            val getAppInfoMethod = pm.javaClass.methods.find { it.name == "getApplicationInfo" }
            
            // Use .let to safely handle the nullable 'getAppInfoMethod'
            getAppInfoMethod?.let { method ->
                val appInfo = if (method.parameterTypes.getOrNull(1) == Long::class.javaPrimitiveType) {
                    method.invoke(pm, pkg, flags.toLong(), 0)
                } else {
                    method.invoke(pm, pkg, flags, 0)
                } as? android.content.pm.ApplicationInfo
    
                appInfo?.let { packageManager.getApplicationLabel(it).toString() }
            }
        } catch (e: Exception) {
            android.util.Log.e("ClipboardService", "getLabelViaShizuku reflection failed", e)
            null
        }
    }

    // region 5. Foreground UI & Notifications
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Clipboard Monitor", NotificationManager.IMPORTANCE_LOW)
            val manager = getSystemService(NotificationManager::class.java) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(clipCount: Int = 0): Notification {
    val intent = Intent(this, MainActivity::class.java)
    val pendingIntent = PendingIntent.getActivity(
        this, 0, intent, PendingIntent.FLAG_IMMUTABLE
    )

    val stopIntent = Intent(this, ClipboardService::class.java).apply {
        action = ACTION_STOP_MONITORING
    }
    val stopPendingIntent = PendingIntent.getService(
        this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE
    )

    val contentTitle = when {
        !isMonitoringActive && !isHookActive -> "Monitoring Stopped"
        isHookActive -> "Monitoring Clipboard · Hook Active"
        activeMode.isPrivilegedRoot -> "Monitoring Clipboard · Root"
        activeMode.isAdbShell -> "Monitoring Clipboard · ADB"
        else -> "Monitoring Clipboard"
    }
    val contentText = when {
        !isMonitoringActive && !isHookActive -> "⚠ Service disconnected"
        clipCount == 0 -> "Monitoring system clipboard..."
        else -> "$clipCount clip${if (clipCount == 1) "" else "s"} saved"
    }

    return NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle(contentTitle)
        .setContentText(contentText)
        .setSmallIcon(R.drawable.ic_clipboard)
        .setContentIntent(pendingIntent)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setOngoing(true)
        .setShowWhen(false)
        .addAction(R.drawable.ic_delete, "Turn Off", stopPendingIntent)
        .build()
}
    
    private fun updateNotification() {
        if (!wasPersistentRunning) return
        notificationUpdateJob?.cancel()
        notificationUpdateJob = serviceScope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(500) // coalesce rapid clip saves into one update
            val count = AppDatabase.getDatabase(applicationContext)
                .clipboardDao().getTotalClipCount()
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(1, createNotification(count))
        }
    }

    // region 6. File System, Data Storage & Preferences
    private fun loadAutomationRules(): List<nocom.rian.clipboardmanager.db.AutomationRule> {
        cachedAutomationRules?.let { return it }
        val prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
        return nocom.rian.clipboardmanager.db.loadRules(prefs)
            .also { cachedAutomationRules = it }
    }
    
    private fun loadLogPrefs(): LogPrefs {
        cachedLogPrefs?.let { return it }
        val p = getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
        return LogPrefs(
            logAppName     = p.getBoolean(SettingsActivity.KEY_LOG_FIELD_APP_NAME,      true),
            logPackage     = p.getBoolean(SettingsActivity.KEY_LOG_FIELD_PACKAGE,       true),
            logWindow      = p.getBoolean(SettingsActivity.KEY_LOG_FIELD_WINDOW,        true),
            logActivity    = p.getBoolean(SettingsActivity.KEY_LOG_FIELD_ACTIVITY,      true),
            logPrevAppName = p.getBoolean(SettingsActivity.KEY_LOG_FIELD_PREV_APP_NAME, true),
            logPrevPackage = p.getBoolean(SettingsActivity.KEY_LOG_FIELD_PREV_PACKAGE,  true),
            logPrevWindow  = p.getBoolean(SettingsActivity.KEY_LOG_FIELD_PREV_WINDOW,   true),
            logPrevActivity= p.getBoolean(SettingsActivity.KEY_LOG_FIELD_PREV_ACTIVITY, true),
            syncSensitiveFromClipboard = p.getBoolean(SettingsActivity.KEY_SYNC_SENSITIVE_FROM_CLIPBOARD, false)
        ).also { cachedLogPrefs = it }
    }

    private fun loadExcludedPackages(): Set<String> {
        cachedExcludedPackages?.let { return it }
        val prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(SettingsActivity.KEY_EXCLUDED_PACKAGES, null) ?: return emptySet<String>().also { cachedExcludedPackages = it }
        return try {
            val array = org.json.JSONArray(json)
            buildSet { for (i in 0 until array.length()) add(array.getString(i)) }
        } catch (e: Exception) { emptySet() }.also { cachedExcludedPackages = it }
    }
    
    private fun loadSensitivePackages(): Set<String> {
        cachedSensitivePackages?.let { return it }
        val prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(SettingsActivity.KEY_SENSITIVE_PACKAGES, null) ?: return emptySet<String>().also { cachedSensitivePackages = it }
        return try {
            val array = org.json.JSONArray(json)
            buildSet { for (i in 0 until array.length()) add(array.getString(i)) }
        } catch (e: Exception) { emptySet() }.also { cachedSensitivePackages = it }
    }

        /**
    * Runs each enabled automation rule against the just-captured clip.
    * Rules are evaluated in order; all matching rules are applied so that
    * multiple rules can each contribute a different action.
    *
    * @param item          The ClipboardItem about to be inserted.
    * @param text          The raw text content (null for image clips).
    * @param sourcePackage The source app package name.
    */
    private fun applyAutomationRules(
        item: ClipboardItem,
        text: String?,
        sourcePackage: String?,
        sourceAppName: String?,
        sourceWindowLabel: String?,
        preSourceAppName: String?,
        preSourceWindowLabel: String?
    ): ClipboardItem {
        val rules = loadAutomationRules().filter { it.enabled }
        if (rules.isEmpty()) return item

        var result = item
        val isImage = item.mimeType?.startsWith("image/") == true

        for (rule in rules) {
            // ── Condition: content type ────────────────────────────────────────
            val typeMatch = when (rule.conditionContentType) {
                "text"  -> !isImage
                "image" -> isImage
                else    -> true
            }
            if (!typeMatch) continue

            // ── Condition: app name substring ──────────────────────────────────
            if (rule.conditionAppName.isNotBlank()) {
                if (sourceAppName == null || !sourceAppName.contains(rule.conditionAppName, ignoreCase = true)) continue
            }

            // ── Condition: source package substring ────────────────────────────
            if (rule.conditionSourcePackage.isNotBlank()) {
                if (sourcePackage == null || !sourcePackage.contains(rule.conditionSourcePackage, ignoreCase = true)) continue
            }

            // ── Condition: previous app name substring ──────────────────────────────────
            if (rule.conditionPreAppName.isNotBlank()) {
                if (preSourceAppName == null || !preSourceAppName.contains(rule.conditionPreAppName, ignoreCase = true)) continue
            }

            // ── Condition: source window label substring ────────────────────────────
            if (rule.conditionSourceWindowLabel.isNotBlank()) {
                if (sourceWindowLabel == null || !sourceWindowLabel.contains(rule.conditionSourceWindowLabel, ignoreCase = true)) continue
            }
            
            // ── Condition: previous source window label substring ────────────────────────────
            if (rule.conditionPreSourceWindowLabel.isNotBlank()) {
                if (preSourceWindowLabel == null || !preSourceWindowLabel.contains(rule.conditionPreSourceWindowLabel, ignoreCase = true)) continue
            }
            
            // ── Condition: content regex (text clips only) ─────────────────────
            if (rule.conditionContentPattern.isNotBlank()) {
                if (text == null || !rule.matchPatternSafely(text)) continue
            }

            // ── All conditions passed → apply actions ──────────────────────────
            android.util.Log.d("ClipboardService", "Automation rule matched: '${rule.name}'")
            if (rule.actionLabel.isNotBlank()) result = result.copy(label = rule.actionLabel)
            if (rule.actionSensitive != -1)    result = result.copy(isSensitive = rule.actionSensitive == 1)
            if (rule.actionFavorite != -1)     result = result.copy(isFavorite  = rule.actionFavorite == 1)
            if (rule.actionPinned != -1)       result = result.copy(isPinned    = rule.actionPinned    == 1)
        }
        return result
    }


    private fun saveImageFromUri(uri: android.net.Uri, mimeType: String, timestamp: Long): ImageSaveResult? {
        return try {
            // Resolve extension dynamically using Android's MimeTypeMap, falling back to "png" if unresolved
            var ext = android.webkit.MimeTypeMap.getSingleton()
                .getExtensionFromMimeType(mimeType)
                ?.lowercase() ?: "png"
    
            // Normalize jpeg to standard jpg extension if preferred
            if (ext == "jpeg") ext = "jpg"
    
            val dir = java.io.File(getExternalFilesDir(null), "clipboard_images").also { it.mkdirs() }
            val file   = java.io.File(dir, "img_$timestamp.$ext")
            val digest = java.security.MessageDigest.getInstance("SHA-256")
    
            // Strategy 1: direct ContentResolver — works for MediaStore and other accessible URIs.
            val stream: java.io.InputStream? = try {
                contentResolver.openInputStream(uri)
            } catch (e: SecurityException) {
                android.util.Log.d("ClipboardService", "Direct access denied — falling back to IContentProvider via Shizuku")
                null
            }
    
            // Strategy 2: IContentProvider via ShizukuBinderWrapper (shell identity).
            val input = stream ?: openUriViaIContentProvider(uri) ?: run {
                android.util.Log.e("ClipboardService", "All open strategies failed for URI=$uri")
                return null
            }
    
            input.use { raw ->
                java.security.DigestInputStream(raw, digest).use { hashed ->
                    file.outputStream().use { out -> hashed.copyTo(out) }
                }
            }
    
            if (file.exists() && file.length() > 0) {
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                android.util.Log.d("ClipboardService", "Image saved: hash=$hash path=${file.absolutePath}")
                ImageSaveResult(file.absolutePath, hash)
            } else {
                android.util.Log.e("ClipboardService", "File empty after write — URI=$uri")
                file.delete()
                null
            }
    
        } catch (e: Exception) {
            android.util.Log.e("ClipboardService", "saveImageFromUri failed", e)
            null
        }
    }
    
    private fun saveMediaFromUri(uri: android.net.Uri, mimeType: String, timestamp: Long): ImageSaveResult? {
        return try {
            // 1. Dynamically resolve the extension using the system MimeTypeMap
            var ext = android.webkit.MimeTypeMap.getSingleton()
                .getExtensionFromMimeType(mimeType)
                ?.lowercase()
    
            // 2. Fallback: If MimeTypeMap returns null, try parsing the subtype (e.g., "image/heic" -> "heic")
            if (ext.isNullOrBlank()) {
                ext = mimeType.substringAfter('/', "").substringBefore(';').trim().lowercase()
            }
    
            // 3. Absolute Fallback: If it's still empty or generic, use a default binary/stream extension
            if (ext.isBlank() || ext == "*" || ext == "octet-stream") {
                ext = when {
                    mimeType.startsWith("image/") -> "png"
                    mimeType.startsWith("video/") -> "mp4"
                    mimeType.startsWith("audio/") -> "mp3"
                    else -> "bin"
                }
            }
    
            // Sanitize typical edge cases (convert jpeg back to standard jpg if preferred)
            if (ext == "jpeg") ext = "jpg"
    
            // Changed directory name to 'clipboard_media' since we support more than images now
            val dir = java.io.File(getExternalFilesDir(null), "clipboard_media").also { it.mkdirs() }
            val file   = java.io.File(dir, "file_$timestamp.$ext")
            val digest = java.security.MessageDigest.getInstance("SHA-256")
    
            // Strategy 1: direct ContentResolver — works for MediaStore and other accessible URIs.
            val stream: java.io.InputStream? = try {
                contentResolver.openInputStream(uri)
            } catch (e: SecurityException) {
                android.util.Log.d("ClipboardService", "Direct access denied — falling back to IContentProvider via Shizuku")
                null
            }
    
            // Strategy 2: IContentProvider via ShizukuBinderWrapper (shell identity).
            val input = stream ?: openUriViaIContentProvider(uri) ?: run {
                android.util.Log.e("ClipboardService", "All open strategies failed for URI=$uri")
                return null
            }
    
            input.use { raw ->
                java.security.DigestInputStream(raw, digest).use { hashed ->
                    file.outputStream().use { out -> hashed.copyTo(out) }
                }
            }
    
            if (file.exists() && file.length() > 0) {
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                android.util.Log.d("ClipboardService", "File saved successfully: hash=$hash path=${file.absolutePath}")
                ImageSaveResult(file.absolutePath, hash)
            } else {
                android.util.Log.e("ClipboardService", "File empty after write — URI=$uri")
                file.delete()
                null
            }
    
        } catch (e: Exception) {
            android.util.Log.e("ClipboardService", "saveImageFromUri failed", e)
            null
        }
    }
    
    private fun openUriViaIContentProvider(uri: android.net.Uri): java.io.InputStream? {
        return try {
            val cmd = arrayOf("content", "read", "--uri", uri.toString())
            
            // 1. Reflect into Shizuku to access the "private" newProcess
            val shizukuClass = rikka.shizuku.Shizuku::class.java
            val newProcessMethod = shizukuClass.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }

            val remoteProcess = newProcessMethod.invoke(null, cmd, null, null) as java.lang.Process
            val stdout = remoteProcess.inputStream
    
            // 3. Check for data
            val bis = java.io.BufferedInputStream(stdout)
            bis.mark(10)
            if (bis.read() == -1) {
                android.util.Log.e("ClipboardService", "Shell 'content read' returned no data")
                remoteProcess.destroy()
                return null
            }
            bis.reset()

            // Wrap stream to terminate the remote shell process upon close
            object : java.io.FilterInputStream(bis) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        remoteProcess.destroy()
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("ClipboardService", "Shizuku process stream creation failed", e)
            null
        }
    }

    private fun deleteImageFileIfNeeded(item: ClipboardItem) {
        if (item.mimeType?.startsWith("image/") == true && item.filePath != null) {
            val path = item.filePath
            val count = kotlinx.coroutines.runBlocking { repository.countByFilePath(path) }
            if (count <= 1) {
                val file = java.io.File(path)
                if (file.exists()) {
                    val deleted = file.delete()
                    android.util.Log.d("ClipboardService", "Image file deleted=$deleted: $path")
                }
            } else {
                android.util.Log.d("ClipboardService", "Image file $path kept as it is referenced by other items")
            }
        }
    }
    
    private suspend fun enforcePolicies(repository: ClipboardRepository) {
        val prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val db = AppDatabase.getDatabase(applicationContext)
    
        val cap = prefs.getInt(SettingsActivity.KEY_CLIP_CAP, 0)
        if (cap > 0) {
            repository.enforceClipCapWithImages(
                maxClips = cap,
                onEachDeleted = { item -> deleteImageFileIfNeeded(item) },
                database = db
            )
            android.util.Log.d("ClipboardService", "Clip cap enforced: keeping newest $cap clips (Images purged safely)")
        }
    
        val days = prefs.getInt(SettingsActivity.KEY_AUTO_DELETE_DAYS, 0)
        if (days > 0) {
            val cutoff = System.currentTimeMillis() - (days * 24L * 60 * 60 * 1000)
            repository.deleteOlderThanWithImages(
                cutoffMs = cutoff,
                onEachDeleted = { item -> deleteImageFileIfNeeded(item) },
                database = db
            )
            android.util.Log.d("ClipboardService", "Auto-delete enforced: clips older than $days days removed along with images")
        }
    }
    


    /**
    * Calls IActivityManager.getContentProviderExternal() through the Shizuku-wrapped
    * activityManager binder (shell uid 2000), so the system grants access to
    * non-exported FileProviders that gave their URI grant to shell.
    */
    private fun getIContentProviderBinder(authority: String): IBinder? {
        val amBinder = activityManager?.asBinder() ?: return null
    
        // Resolve the transaction code via reflection (HiddenApiBypass is already enabled)
        val transCode = try {
            Class.forName("android.app.IActivityManager\$Stub")
                .getDeclaredField("TRANSACTION_getContentProviderExternal")
                .apply { isAccessible = true }
                .getInt(null)
        } catch (e: Exception) {
            android.util.Log.e("ClipboardService", "TRANSACTION_getContentProviderExternal not found", e)
            return null
        }
    
        val data  = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("android.app.IActivityManager")
            data.writeString(authority)   // name
            data.writeInt(0)              // userId (0 = primary user)
            data.writeStrongBinder(null)  // token
            data.writeString(authority)   // tag
    
            // This transact routes through ShizukuBinderWrapper → executes as shell uid 2000
            amBinder.transact(transCode, data, reply, 0)
            reply.readException()
    
            if (reply.readInt() == 0) {
                android.util.Log.e("ClipboardService", "getContentProviderExternal: null holder for $authority")
                return null
            }
    
            // Parse ContentProviderHolder from reply Parcel:
            //   Field 1: ProviderInfo          → skip by consuming it
            //   Field 2: IContentProvider binder
            //            API 29-30: writeInt(hasProvider=1) + writeStrongBinder
            //            API 31+:   writeStrongBinder directly (writeStrongInterface)
            //   Field 3: IBinder connection    → not needed
            //   Field 4: int noReleaseNeeded   → not needed
    
            android.content.pm.ProviderInfo.CREATOR.createFromParcel(reply) // consume ProviderInfo
    
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                reply.readStrongBinder()
            } else {
                if (reply.readInt() != 0) reply.readStrongBinder() else null
            }
    
        } catch (e: Exception) {
            android.util.Log.e("ClipboardService", "getIContentProviderBinder failed for $authority", e)
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
    /**
    * Dynamically invokes an IClipboard method, auto-filling standard parameters.
    */
    private fun invokeClipboard(methodName: String, vararg specialArgs: Any?): Any? {
        val service = clipboardService ?: run {
            android.util.Log.w("ClipboardService", "invokeClipboard($methodName): service is null")
            return null
        }

        val method = service.javaClass.methods.find { it.name == methodName } ?: run {
            android.util.Log.w("ClipboardService", "invokeClipboard: method '$methodName' not found")
            return null
        }

        val builtArgs  = mutableListOf<Any?>()
        val specialQueue = ArrayDeque(specialArgs.toList())
        var stringCount = 0

        for (type in method.parameterTypes) {
            when {
                type == String::class.java -> {
                    builtArgs.add(if (stringCount++ == 0) "com.android.shell" else "clipboard")
                }
                type == Int::class.javaPrimitiveType || type == Integer::class.java -> {
                    builtArgs.add(0)
                }
                else -> {
                    val match = specialQueue.firstOrNull { arg ->
                        arg == null || type.isAssignableFrom(arg.javaClass)
                    }
                    specialQueue.remove(match)
                    builtArgs.add(match)
                }
            }
        }

        return try {
            method.invoke(service, *builtArgs.toTypedArray())
        } catch (e: Exception) {
            android.util.Log.e("ClipboardService", "invokeClipboard($methodName) failed", e)
            null
        }
    }

    private fun sendOutboundBroadcastIntent(text: String, isNew: Boolean) {
        try {
            val prefs = getSharedPreferences("clipboard_settings", Context.MODE_PRIVATE)
            val enabled = prefs.getBoolean("intent_sender_enabled", false)
            val allowUpdate = prefs.getBoolean("intent_sender_on_update", false)
            if (!enabled || (!isNew && !allowUpdate)) {
                return
            }
            val action = prefs.getString("intent_sender_action", "")?.trim() ?: ""
            val extraKey = prefs.getString("intent_sender_extra_key", "")?.trim() ?: ""
            val pkg = prefs.getString("intent_sender_package", "")?.trim() ?: ""
            if (action.isEmpty() || extraKey.isEmpty()) {
                return
            }

            val packageList = if (pkg.isNotEmpty()) {
                pkg.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            } else {
                emptyList()
            }

            val baseFlags = Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND
            if (packageList.isNotEmpty()) {
                for (p in packageList) {
                    val intent = Intent(action).apply {
                        putExtra(extraKey, text)
                        setPackage(p)
                        addFlags(baseFlags)
                    }
                    sendBroadcast(intent)
                }
                android.util.Log.d("ClipboardService", "Sent broadcast intents to packages: $packageList with action=$action, extraKey=$extraKey")
            } else {
                val intent = Intent(action).apply {
                    putExtra(extraKey, text)
                    addFlags(baseFlags)
                }
                sendBroadcast(intent)
                android.util.Log.d("ClipboardService", "Sent implicit broadcast intent with action=$action, extraKey=$extraKey")
            }
        } catch (e: Exception) {
            android.util.Log.e("ClipboardService", "Failed to send broadcast intent", e)
        }
    }
}
