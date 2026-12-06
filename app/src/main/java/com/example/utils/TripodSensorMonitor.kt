package com.example.utils

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

data class SensorTelemetry(
    val rollDegrees: Float = 0f,
    val pitchDegrees: Float = 0f,
    val isLevel: Boolean = true,
    val rmsJitter: Float = 0f,
    val isTripodStable: Boolean = false,
    val accumulatedYawDegrees: Float = 0f
)

/**
 * Monitors accelerometer & gyroscope sensors for:
 * 1) Level indicator (horizon angle)
 * 2) Tripod / stability detection for Moon Mode & Night Mode long-stacking
 * 3) Panorama horizontal sweep angle integration
 */
class TripodSensorMonitor(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accelerometer: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyroscope: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val _telemetry = MutableStateFlow(SensorTelemetry())
    val telemetry: StateFlow<SensorTelemetry> = _telemetry.asStateFlow()

    private val accelHistory = ArrayDeque<Float>(20)
    private var lastGyroTimestampNs = 0L
    private var yawAccumulatorDeg = 0f
    private var isRegistered = false

    fun start() {
        if (isRegistered) return
        accelerometer?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        gyroscope?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        isRegistered = true
    }

    fun stop() {
        if (!isRegistered) return
        sensorManager.unregisterListener(this)
        isRegistered = false
    }

    fun resetPanoramaYaw() {
        yawAccumulatorDeg = 0f
        lastGyroTimestampNs = 0L
        _telemetry.value = _telemetry.value.copy(accumulatedYawDegrees = 0f)
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]

                val roll = (atan2(ax.toDouble(), ay.toDouble()) * 180.0 / PI).toFloat()
                val pitch = (atan2(
                    az.toDouble(),
                    sqrt((ax * ax + ay * ay).toDouble())
                ) * 180.0 / PI).toFloat()

                val mag = sqrt(ax * ax + ay * ay + az * az)
                if (accelHistory.size >= 20) accelHistory.removeFirst()
                accelHistory.addLast(mag)

                val mean = accelHistory.average().toFloat()
                var variance = 0f
                for (v in accelHistory) {
                    val d = v - mean
                    variance += d * d
                }
                val rms = sqrt(variance / accelHistory.size.coerceAtLeast(1))
                // Tripod threshold: RMS acceleration jitter < 0.065 m/s^2 over ~1s window
                val tripodStable = accelHistory.size >= 10 && rms < 0.065f
                val level = abs(roll) < 1.5f || abs(abs(roll) - 90f) < 1.5f

                _telemetry.value = _telemetry.value.copy(
                    rollDegrees = roll,
                    pitchDegrees = pitch,
                    isLevel = level,
                    rmsJitter = rms,
                    isTripodStable = tripodStable
                )
            }

            Sensor.TYPE_GYROSCOPE -> {
                val ts = event.timestamp
                if (lastGyroTimestampNs != 0L) {
                    val dt = (ts - lastGyroTimestampNs) / 1_000_000_000f
                    if (dt in 0f..0.25f) {
                        val yawRateDegPerSec = (event.values[1] * 180.0 / PI).toFloat()
                        if (abs(yawRateDegPerSec) > 0.6f) {
                            yawAccumulatorDeg += yawRateDegPerSec * dt
                            _telemetry.value = _telemetry.value.copy(
                                accumulatedYawDegrees = yawAccumulatorDeg
                            )
                        }
                    }
                }
                lastGyroTimestampNs = ts
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
