package com.northmendo.Appzuku

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.Executors

class AppWatcher : AccessibilityService() {

    companion object {
        private const val TAG = "AppWatcher"

        var isRunning = false
            private set

        var currentApp = ""
            private set
        var previousApp = ""
            private set

        var currentProfileId = ProfileEngine.PROFILE_NORMAL
            private set

        const val ACTION_PROFILE_CHANGED = "com.northmendo.Appzuku.PROFILE_CHANGED"
        const val EXTRA_PROFILE_ID = "profile_id"
        const val EXTRA_PACKAGE_NAME = "package_name"
        const val EXTRA_TEMP_CELSIUS = "temp_celsius"

        fun getProtectedByUsage(): Set<String> {
            return setOf(currentApp, previousApp).filter { it.isNotEmpty() }.toSet()
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var backgroundAppManager: BackgroundAppManager
    private lateinit var shellManager: ShellManager
    private lateinit var thermalMonitor: ThermalMonitor

    // Exact package names to ignore — do NOT use contains() here
    // contains("android") would wrongly match com.android.chrome, com.android.vending etc.
    private val systemNoise = setOf(
        "android",
        "com.android.systemui",
        "com.samsung.systemui",
        "com.android.launcher",
        "com.android.launcher3",
        "com.sec.android.app.launcher",
        "com.samsung.android.keyboard",
        "com.sec.samsung.inputmethod",
        "com.swiftkey.swiftkeyapp",
        "com.google.android.inputmethod.latin",
        "com.quickcursor",
        "com.android.settings.intelligence",
        "com.samsung.android.app.cocktailbarservice",
        "com.samsung.android.game.gametools",
        "com.samsung.android.game.gamehome"
    )

    override fun onServiceConnected() {
        super.onServiceConnected()

        // Guard against double-init on Samsung devices
        if (isRunning) {
            Log.d(TAG, "AppWatcher already connected — skipping reinit")
            return
        }

        val info = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                         AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            notificationTimeout = 100
        }
        serviceInfo = info

        shellManager = ShellManager(this, handler, executor)
        backgroundAppManager = BackgroundAppManager(this, handler, executor, shellManager)
        thermalMonitor = ThermalMonitor(this, handler)

        thermalMonitor.startMonitoring { tempCelsius, state ->
            onThermalStateChanged(tempCelsius, state)
        }

        isRunning = true
        Log.d(TAG, "AppWatcher connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val packageName = event.packageName?.toString() ?: return
        if (packageName.isEmpty()) return
        if (packageName == currentApp) return

        // Exact match only — no contains() to avoid catching real user apps
        if (packageName in systemNoise) {
            Log.d(TAG, "Ignoring system noise: $packageName")
            return
        }

        if (!ProfileEngine.shouldTriggerProfile(packageName, applicationContext.packageName)) return

        previousApp = currentApp
        currentApp = packageName

        Log.d(TAG, "App switch: $previousApp → $currentApp")
        Log.d(TAG, "Protected by usage: ${getProtectedByUsage()}")

        val category = SmartAppClassifier.getCategory(applicationContext, packageName)
        Log.d(TAG, "Category detected: $category")
        triggerSmartKill(packageName, 0) // profileId no longer needed
        broadcastProfileChange(packageName, 0)

    }

    override fun onInterrupt() {
        Log.d(TAG, "AppWatcher interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        thermalMonitor.stopMonitoring()
        executor.shutdown()
        Log.d(TAG, "AppWatcher destroyed")
    }

    private fun triggerSmartKill(packageName: String, profileId: Int) {
        executor.execute {
            val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(memInfo)
            val availableMb = memInfo.availMem / (1024 * 1024)

            val isGame = SmartAppClassifier.isGame(applicationContext, packageName)
            val isHeavyApp = backgroundAppManager.heavyApps.contains(packageName)
            
            val prefs = getSharedPreferences(PreferenceKeys.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val isAggressiveModeEnabled = prefs.getBoolean(PreferenceKeys.KEY_AGGRESSIVE_MODE_ENABLED, false)

            if (isAggressiveModeEnabled && (isGame || isHeavyApp)) {
                Log.d(TAG, "Aggressive trigger for heavy app / game: $packageName")
                val protectedSet = mutableSetOf<String>()
                protectedSet.addAll(getProtectedByUsage())
                
                handler.post {
                    backgroundAppManager.performAggressiveKill(protectedSet) {
                        Log.d(TAG, "Aggressive kill complete — freed maximum RAM for $packageName")
                    }
                }
                return@execute
            }

            val targetMb = if (isGame) 900 else 600

            Log.d(TAG, "App: $packageName | Game: $isGame | RAM: ${availableMb}MB | Target: ${targetMb}MB")

            if (availableMb >= targetMb) {
                Log.d(TAG, "RAM OK — no kill needed")
                return@execute
            }

            Log.d(TAG, "RAM low — starting smart kill")

            // Build full protection set
            val protectedSet = mutableSetOf<String>()
            protectedSet.addAll(getProtectedByUsage())
            protectedSet.addAll(S6KillList.NEVER_KILL)
            protectedSet.add(applicationContext.packageName)

            if (SmartAppClassifier.isAudioPlaying(applicationContext)) {
                protectedSet.addAll(S6KillList.MUSIC_APPS)
                Log.d(TAG, "Audio active — protecting music apps")
            }

            Log.d(TAG, "Protected: $protectedSet")

            // Use BackgroundAppManager which reads processes via Shizuku shell
            // This works on Android 7 Samsung where ActivityManager is restricted
            handler.post {
                backgroundAppManager.performAutoKillWithProtection(protectedSet) {
                    Log.d(TAG, "Smart kill complete — freed RAM for $packageName")
                }
            }
        }
    }

    private fun onThermalStateChanged(tempCelsius: Int, state: Int) {
        Log.d(TAG, "Thermal: ${thermalMonitor.getStateLabel(state)} at ${tempCelsius}°C")
        broadcastProfileChange(currentApp, currentProfileId, tempCelsius)
    }

    private fun broadcastProfileChange(
        packageName: String,
        profileId: Int,
        tempCelsius: Int = thermalMonitor.getCurrentTemp()
    ) {
        val intent = Intent(ACTION_PROFILE_CHANGED).apply {
            putExtra(EXTRA_PROFILE_ID, profileId)
            putExtra(EXTRA_PACKAGE_NAME, packageName)
            putExtra(EXTRA_TEMP_CELSIUS, tempCelsius)
            setPackage(applicationContext.packageName)
        }
        sendBroadcast(intent)
    }
}