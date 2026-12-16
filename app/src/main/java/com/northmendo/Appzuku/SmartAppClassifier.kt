package com.northmendo.Appzuku

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.util.Log

/**
 * Dynamically classifies apps without hardcoded package lists.
 * Uses Android system APIs to detect games, music apps, and RAM hogs.
 */
object SmartAppClassifier {

    private const val TAG = "SmartAppClassifier"

    // Categories
    const val CATEGORY_GAME    = "GAME"
    const val CATEGORY_MUSIC   = "MUSIC"
    const val CATEGORY_NORMAL  = "NORMAL"

    // RAM target per category in MB
    const val RAM_TARGET_GAME   = 900
    const val RAM_TARGET_MUSIC  = 600
    const val RAM_TARGET_NORMAL = 600

    /**
     * Returns true if the package is a game.
     * Uses Android's built-in FLAG_IS_GAME which is set by the Play Store.
     * Works on API 24 (Android 7).
     */
    fun isGame(context: Context, packageName: String): Boolean {
        return try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            @Suppress("DEPRECATION")
            val flagged = (appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0
            if (flagged) Log.d(TAG, "Detected game: $packageName")
            flagged
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }

    /**
     * Returns true if audio is currently playing on the device.
     * Used to detect active music playback without knowing the package name.
     */
    fun isAudioPlaying(context: Context): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.isMusicActive
    }

    /**
     * Returns the category of the current foreground app.
     */
    fun getCategory(context: Context, packageName: String): String {
        if (isGame(context, packageName)) return CATEGORY_GAME
        return CATEGORY_NORMAL
    }

    /**
     * Returns the RAM target in MB for a given category.
     * Kill engine will free RAM until this much is available.
     */
    fun getRamTarget(category: String): Int {
        return when (category) {
            CATEGORY_GAME  -> RAM_TARGET_GAME
            CATEGORY_MUSIC -> RAM_TARGET_MUSIC
            else           -> RAM_TARGET_NORMAL
        }
    }

    /**
     * Returns all background processes sorted by RAM usage (highest first).
     * Excludes system processes and protected packages.
     * This replaces all hardcoded kill lists.
     */
    fun getKillCandidates(
        context: Context,
        protectedPackages: Set<String>
    ): List<Pair<String, Long>> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val pm = context.packageManager

        val processes = am.runningAppProcesses ?: return emptyList()

        val candidates = mutableListOf<Pair<String, Long>>()

        for (process in processes) {
            // Only kill background and cached processes
            if (process.importance < ActivityManager.RunningAppProcessInfo.IMPORTANCE_BACKGROUND) {
                continue
            }

            val packageName = process.processName.split(":")[0]

            // Skip protected packages
            if (packageName in protectedPackages) continue
            if (S6KillList.isProtected(packageName)) continue

            // Skip system apps
            try {
                val appInfo = pm.getApplicationInfo(packageName, 0)
                if ((appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0) continue
            } catch (e: PackageManager.NameNotFoundException) {
                continue
            }

            // Get RAM usage for this process
            val pids = intArrayOf(process.pid)
            val memInfo = am.getProcessMemoryInfo(pids)
            val ramKb = if (memInfo.isNotEmpty()) memInfo[0].totalPss.toLong() else 0L

            candidates.add(Pair(packageName, ramKb))
            Log.d(TAG, "Kill candidate: $packageName — ${ramKb / 1024}MB")
        }

        // Sort by RAM usage — kill biggest hogs first
        return candidates.sortedByDescending { it.second }
    }
}