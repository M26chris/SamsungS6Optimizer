package com.northmendo.Appzuku

import android.content.Context
import android.os.Handler
import android.util.Log
import java.io.File

/**
 * Monitors CPU temperature on Samsung Galaxy S6 (Exynos 7420).
 * Reads directly from kernel thermal zones.
 * No root required — these files are world-readable on Android 7.
 */
class ThermalMonitor(
    private val context: Context,
    private val handler: Handler
) {

    companion object {
        private const val TAG = "ThermalMonitor"

        // Exynos 7420 thermal zone paths on S6
        private val THERMAL_ZONE_PATHS = listOf(
            "/sys/class/thermal/thermal_zone0/temp",
            "/sys/class/thermal/thermal_zone1/temp",
            "/sys/class/thermal/thermal_zone2/temp"
        )

        // Temperature thresholds in Celsius
        const val TEMP_NORMAL    = 35  // Below this — all good
        const val TEMP_WARM      = 38  // Slightly warm — monitor closely
        const val TEMP_WARNING   = 42  // Warning — reduce load
        const val TEMP_CRITICAL  = 48  // Critical — emergency cool mode

        // States
        const val STATE_NORMAL   = 0
        const val STATE_WARM     = 1
        const val STATE_WARNING  = 2
        const val STATE_CRITICAL = 3
    }

    private var isMonitoring = false
    private var currentTempCelsius = 0
    private var currentState = STATE_NORMAL
    private var onThermalStateChanged: ((Int, Int) -> Unit)? = null
    private val monitorRunnable = object : Runnable {
        override fun run() {
            if (!isMonitoring) return
            checkTemperature()
            // Check every 30 seconds — enough for thermal changes
            handler.postDelayed(this, 30_000L)
        }
    }

    /**
     * Start monitoring CPU temperature.
     * Callback receives (temperatureCelsius, thermalState).
     */
    fun startMonitoring(onStateChanged: (tempCelsius: Int, state: Int) -> Unit) {
        this.onThermalStateChanged = onStateChanged
        isMonitoring = true
        handler.post(monitorRunnable)
        Log.d(TAG, "Thermal monitoring started")
    }

    /**
     * Stop monitoring.
     */
    fun stopMonitoring() {
        isMonitoring = false
        handler.removeCallbacks(monitorRunnable)
        Log.d(TAG, "Thermal monitoring stopped")
    }

    /**
     * Read current CPU temperature from kernel.
     * Returns temperature in Celsius, or -1 if unreadable.
     */
    fun readTemperatureCelsius(): Int {
        for (path in THERMAL_ZONE_PATHS) {
            try {
                val file = File(path)
                if (!file.exists() || !file.canRead()) continue

                val raw = file.readText().trim().toIntOrNull() ?: continue

                // Kernel reports in milliCelsius on most devices
                // but some report directly in Celsius
                val celsius = if (raw > 1000) raw / 1000 else raw

                if (celsius in 1..120) {
                    Log.d(TAG, "Temperature read from $path: ${celsius}°C")
                    return celsius
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read $path: ${e.message}")
            }
        }
        return -1
    }

    /**
     * Get thermal state label for UI display.
     */
    fun getStateLabel(state: Int): String {
        return when (state) {
            STATE_WARM     -> "Warm"
            STATE_WARNING  -> "Hot — Reduce Load"
            STATE_CRITICAL -> "Critical — Cool Down!"
            else           -> "Normal"
        }
    }

    /**
     * Get thermal state color for UI.
     * Returns color as hex string.
     */
    fun getStateColor(state: Int): String {
        return when (state) {
            STATE_WARM     -> "#FFA500"  // Orange
            STATE_WARNING  -> "#FF6600"  // Dark orange
            STATE_CRITICAL -> "#FF0000"  // Red
            else           -> "#00C853"  // Green
        }
    }

    /**
     * Returns true if device is too hot for gaming.
     */
    fun isTooHotForGaming(): Boolean {
        return currentTempCelsius >= TEMP_WARNING
    }

    /**
     * Returns true if emergency cool mode should activate.
     */
    fun isEmergencyCoolMode(): Boolean {
        return currentTempCelsius >= TEMP_CRITICAL
    }

    /**
     * Get current temperature.
     */
    fun getCurrentTemp(): Int = currentTempCelsius

    /**
     * Get current thermal state.
     */
    fun getCurrentState(): Int = currentState

    // Internal — check temp and fire callback if state changed
    private fun checkTemperature() {
        val temp = readTemperatureCelsius()
        if (temp == -1) {
            Log.w(TAG, "Could not read temperature")
            return
        }

        val newState = when {
            temp >= TEMP_CRITICAL -> STATE_CRITICAL
            temp >= TEMP_WARNING  -> STATE_WARNING
            temp >= TEMP_WARM     -> STATE_WARM
            else                  -> STATE_NORMAL
        }

        val stateChanged = newState != currentState
        currentTempCelsius = temp
        currentState = newState

        if (stateChanged) {
            Log.d(TAG, "Thermal state changed: ${getStateLabel(newState)} at ${temp}°C")
            handler.post {
                onThermalStateChanged?.invoke(temp, newState)
            }
        }
    }
}