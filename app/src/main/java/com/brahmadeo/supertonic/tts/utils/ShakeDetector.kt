package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 2.00: shaking the phone for the sleep timer — 2–3 sharp movements within a second (a jolt of the bed is
 * one peak and does not count). The accelerometer listens only while it is wanted ([enable]).
 * [onShake] runs on the main thread.
 */
class ShakeDetector(private val context: Context, private val onShake: () -> Unit) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val main = Handler(Looper.getMainLooper())
    private var on = false
    private val peaks = ArrayDeque<Long>()
    private var lastShake = 0L

    fun enable(want: Boolean) {
        if (want == on) return
        val m = sm ?: return
        val s = m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        on = want
        peaks.clear()
        try {
            if (want) m.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME) else m.unregisterListener(this)
        } catch (_: Exception) { on = false }
    }

    /** m/s² above gravity that counts as a sharp movement: light, medium, strong shaking. */
    private fun threshold() = when (SleepTimer.shakeSens(context)) { 0 -> 9f; 2 -> 19f; else -> 13f }

    override fun onSensorChanged(e: SensorEvent) {
        val x = e.values[0]; val y = e.values[1]; val z = e.values[2]
        val a = abs(sqrt(x * x + y * y + z * z) - SensorManager.GRAVITY_EARTH)
        if (a < threshold()) return
        val t = e.timestamp / 1_000_000L
        if (peaks.isEmpty() || t - peaks.last() > 120L) peaks.addLast(t)
        while (peaks.isNotEmpty() && peaks.first() < t - 1_000L) peaks.removeFirst()
        if (peaks.size >= 3) {
            peaks.clear()
            if (t - lastShake > 1_500L) {
                lastShake = t
                main.post(onShake)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /** A short buzz: the shake was taken. */
    @Suppress("DEPRECATION")
    fun buzz() {
        if (!SleepTimer.shakeVibrate(context)) return
        try {
            val v: android.os.Vibrator = if (android.os.Build.VERSION.SDK_INT >= 31)
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager).defaultVibrator
            else context.getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator
            if (android.os.Build.VERSION.SDK_INT >= 26) v.vibrate(android.os.VibrationEffect.createOneShot(70L, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            else v.vibrate(70L)
        } catch (_: Exception) { }
    }
}
