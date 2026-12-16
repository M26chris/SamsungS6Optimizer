package com.northmendo.Appzuku

import android.content.Context
import android.media.AudioManager
import android.util.Log

/**
 * Detects whether audio is currently playing on the device.
 * Used to protect music apps from being killed while they are
 * actively streaming or playing, even deep in the background.
 */
object AudioDetector {

    private const val TAG = "AudioDetector"

    /**
     * Returns true if any audio is currently playing on the device.
     * Works on Android 7 (API 24) without any special permissions.
     */
    fun isAudioPlaying(context: Context): Boolean {
        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.isMusicActive
        } catch (e: Exception) {
            Log.w(TAG, "Could not check audio state: ${e.message}")
            false
        }
    }

    /**
     * Returns true if the given package is a music app AND
     * audio is currently playing — meaning it must be protected.
     */
    fun isMusicAppPlaying(context: Context, packageName: String): Boolean {
        if (!S6KillList.isMusicApp(packageName)) return false
        return isAudioPlaying(context)
    }

    /**
     * Scans all known music apps and returns the ones that
     * are likely playing right now (audio is active + app is music app).
     * Since we can't tell WHICH app is playing on Android 7,
     * we protect ALL music apps when any audio is active.
     */
    fun getActiveMusicApps(context: Context): Set<String> {
        val playing = isAudioPlaying(context)
        Log.d(TAG, "Audio state checked — playing: $playing")
        return if (playing) S6KillList.MUSIC_APPS else emptySet()
    }
}