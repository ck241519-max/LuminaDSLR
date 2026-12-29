package com.lumina.dslr.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Monitors accelerometer & gyroscope to drive:
 * 1. Dual-axis DSLR horizon level (roll & pitch angles)
 * 2. Real-time shake/stability score (0 = shaking, 1 = tripod-steady)
 * 3. Anti-shake Auto-Steady shutter wait before firing exposure
 */
class StabilitySensor(context: Context) : SensorEventListener {

    interface Listener {
        fun onSensorUpdate(rollDeg: Float, pitchDeg: Float, stability: Float, isLevel: Boolean)
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var smoothRoll = 0f
    private var smoothPitch = 0f
    private var gyroMagnitude = 0f
    private var accelVariance = 0f
    private var lastAccelNorm = 9.81f
    private var stabilityScore = 1f

    @Volatile
    var currentStability: Float = 1f
        private set

    var listener: Listener? = null

    private var pendingSteadyCallback: (() -> Unit)? = null
    private var pendingTimeoutRunnable: Runnable? = null

    fun start() {
        accel?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        gyro?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        cancelPendingShutter()
    }

    /**
     * Waits briefly (up to [maxWaitMs]) until hand shake drops below threshold
     * so normal handheld shots come out crisp & blur-free.
     */
    fun awaitSteadyMoment(maxWaitMs: Long = 900L, targetStability: Float = 0.72f, onReady: () -> Unit) {
        cancelPendingShutter()
        if (currentStability >= targetStability || (gyro == null && accel == null)) {
            onReady()
            return
        }
        pendingSteadyCallback = onReady
        val runnable = Runnable {
            val cb = pendingSteadyCallback
            pendingSteadyCallback = null
            pendingTimeoutRunnable = null
            cb?.invoke()
        }
        pendingTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, maxWaitMs)
    }

    fun cancelPendingShutter() {
        pendingTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingTimeoutRunnable = null
        pendingSteadyCallback = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]

                val norm = sqrt(ax * ax + ay * ay + az * az)
                val delta = abs(norm - lastAccelNorm)
                lastAccelNorm = norm
                accelVariance = accelVariance * 0.8f + delta * 0.2f

                // Portrait phone: upright means ay ~ 9.8, ax ~ 0
                val roll = Math.toDegrees(atan2(ax.toDouble(), ay.toDouble())).toFloat()
                val pitch = Math.toDegrees(atan2(az.toDouble(), sqrt((ax * ax + ay * ay).toDouble()))).toFloat()

                smoothRoll = smoothRoll * 0.78f + roll * 0.22f
                smoothPitch = smoothPitch * 0.78f + pitch * 0.22f

                val combinedShake = if (gyro != null) {
                    gyroMagnitude * 1.4f + accelVariance * 0.35f
                } else {
                    accelVariance * 0.9f
                }
                val rawStability = (1f - (combinedShake / 1.15f)).coerceIn(0f, 1f)
                stabilityScore = stabilityScore * 0.7f + rawStability * 0.3f
                currentStability = stabilityScore

                val isLevel = abs(smoothRoll) <= 1.6f
                listener?.onSensorUpdate(smoothRoll, smoothPitch, stabilityScore, isLevel)

                if (pendingSteadyCallback != null && stabilityScore >= 0.72f) {
                    val cb = pendingSteadyCallback
                    cancelPendingShutter()
                    mainHandler.post { cb?.invoke() }
                }
            }
            Sensor.TYPE_GYROSCOPE -> {
                val wx = event.values[0]
                val wy = event.values[1]
                val wz = event.values[2]
                val mag = sqrt(wx * wx + wy * wy + wz * wz)
                gyroMagnitude = gyroMagnitude * 0.65f + mag * 0.35f
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
