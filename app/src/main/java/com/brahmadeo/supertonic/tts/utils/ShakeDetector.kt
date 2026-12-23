package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper

/**
 * 2.00: shaking the phone for the sleep timer — 2–3 movements within a second (a jolt of the bed is
 * one peak and does not count; see [ShakeMeter]). The accelerometer listens only while it is wanted ([enable]).
 * [onShake] runs on the main thread.
 */
class ShakeDetector(private val context: Context, private val onShake: () -> Unit) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val main = Handler(Looper.getMainLooper())
    private var on = false
    private var meter = ShakeMeter(ShakeMeter.MEDIUM)
    private var lastShake = 0L

    fun enable(want: Boolean) {
        if (want == on) return
        val m = sm ?: return
        val s = m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        on = want
        if (want) meter = ShakeMeter(ShakeMeter.level(SleepTimer.shakeSens(context)))
        try {
            if (want) m.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME) else m.unregisterListener(this)
        } catch (_: Exception) { on = false }
    }

    override fun onSensorChanged(e: SensorEvent) {
        val t = e.timestamp / 1_000_000L
        // (the choice may be changed while listening)
        meter.threshold = ShakeMeter.level(SleepTimer.shakeSens(context))
        if (!meter.feed(t, e.values[0], e.values[1], e.values[2])) return
        if (t - lastShake > 1_500L) {
            lastShake = t
            main.post(onShake)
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
