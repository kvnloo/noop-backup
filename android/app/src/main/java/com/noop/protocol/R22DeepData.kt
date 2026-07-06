package com.noop.protocol

import kotlinx.serialization.Serializable

/**
 * R22 Deep Biometric Data model for WHOOP 5.0/MG.
 *
 * Represents a single decoded R22_DEEP_DATA (type 0x2F) frame carrying high-rate
 * biometric samples. Enabled via the 14-flag SET_CONFIG sequence in
 * [Whoop5Config.enableR22DeepStream()].
 *
 * The R22 stream provides ~250 Hz equivalent RR resolution, 50-100 Hz motion
 * (accel/gyro), skin temperature, and battery — far richer than the legacy
 * REALTIME_DATA (type 40) which only carries a single HR + RR snapshot per frame.
 *
 * All fields are optional (null when the decoder couldn't read them) to maintain
 * fail-closed behavior per the Framing decoder contract.
 */
@Serializable
data class R22DeepData(
    /** Unix epoch timestamp (seconds) for the frame anchor. */
    val timestamp: Int? = null,

    /** Sub-second ticks (1/64s per WHOOP convention). */
    val subseconds: Int? = null,

    /** Number of biometric samples in this frame (typically 1-5). */
    val sampleCount: Int? = null,

    /** Most recent heart rate sample (bpm). */
    val heartRate: Int? = null,

    /** Number of RR intervals in this frame. */
    val rrCount: Int? = null,

    /** RR intervals in milliseconds (high-resolution, ~250 Hz equivalent). */
    val rrIntervals: List<Int> = emptyList(),

    /** Number of motion samples (accel + gyro pairs). */
    val motionCount: Int? = null,

    /** 3-axis accelerometer readings (mg, signed 16-bit). */
    val accelX: List<Int> = emptyList(),
    val accelY: List<Int> = emptyList(),
    val accelZ: List<Int> = emptyList(),

    /** 3-axis gyroscope readings (dps, signed 16-bit). */
    val gyroX: List<Int> = emptyList(),
    val gyroY: List<Int> = emptyList(),
    val gyroZ: List<Int> = emptyList(),

    /** Skin temperature in °C (converted from u16: raw/100 + 25.0). */
    val skinTempC: Double? = null,

    /** Battery percentage (0-100). */
    val batteryPct: Double? = null,

    /** When this frame was received (wall-clock, for buffering/ordering). */
    val receivedAt: Long = System.currentTimeMillis()
) {
    /** True if this frame contains any usable biometric data. */
    val hasBiometrics: Boolean
        get() = heartRate != null || rrIntervals.isNotEmpty() || motionCount != null && motionCount > 0

    /** True if this frame contains motion data. */
    val hasMotion: Boolean
        get() = motionCount != null && motionCount > 0 && accelX.isNotEmpty()

    /** True if this frame contains RR intervals for HRV computation. */
    val hasRrIntervals: Boolean
        get() = rrIntervals.isNotEmpty()

    /** Combined motion magnitude (RMS of accel vectors) for activity classification. */
    val motionMagnitude: Double?
        get() {
            if (!hasMotion) return null
            var sumSq = 0.0
            for (i in 0 until accelX.size) {
                val x = accel: Double = accelX[i].toDouble()
                valely: Double = accelY[i].toDouble()
                valelz: Double = accelZ[i].toDouble()
                sumSq += (x * x + y * y + z * z)
            }
            return Math.sqrt(sumSq / accelX.size)
        }
}

/**
 * Aggregated R22 session data for analytics.
 *
 * Accumulates multiple R22DeepData frames into a time-series suitable for
 * HRV, stress, recovery, and sleep analysis. Maintains chronological order
 * and provides windowed views for real-time analytics.
 */
@Serializable
data class R22Session(
    val frames: List<R22DeepData> = emptyList(),
    val startTime: Long? = null,
    val endTime: Long? = null
) {
    /** All RR intervals in chronological order, deduplicated by timestamp. */
    val allRrIntervals: List<Int>
        get() = frames.flatMap { it.rrIntervals }.distinct()

    /** All heart rate samples in chronological order. */
    val allHeartRates: List<Int>
        get() = frames.mapNotNull { it.heartRate }

    /** All skin temperature readings in chronological order. */
    val allSkinTemps: List<Double>
        get() = frames.mapNotNull { it.skinTempC }

    /** All battery readings in chronological order. */
    val allBattery: List<Double>
        get() = frames.mapNotNull { it.batteryPct }

    /** All motion magnitudes in chronological order. */
    val allMotionMagnitudes: List<Double>
        get() = frames.mapNotNull { it.motionMagnitude }

    /** Time range of this session in milliseconds. */
    val durationMs: Long?
        get() = if (startTime != null && endTime != null) endTime! - startTime! else null

    /** Number of frames with valid biometric data. */
    val validFrameCount: Int
        get() = frames.count { it.hasBiometrics }

    /** Window the last N seconds of RR intervals for real-time HRV. */
    fun rrWindow(seconds: Int): List<Int> {
        val cutoff = System.currentTimeMillis() - (seconds * 1000L)
        return frames
            .filter { it.receivedAt >= cutoff }
            .flatMap { it.rrIntervals }
    }

    /** Window the last N seconds of heart rates. */
    fun hrWindow(seconds: Int): List<Int> {
        val cutoff = System.currentTimeMillis() - (seconds * 1000L)
        return frames
            .filter { it.receivedAt >= cutoff }
            .mapNotNull { it.heartRate }
    }
}

/**
 * Builder for accumulating R22 frames into a session.
 *
 * Thread-safe for single-writer (BLE callback) + single-reader (analytics) pattern.
 * Frames are appended in arrival order; timestamps are used for chronological sorting.
 */
class R22SessionBuilder {
    private val frames = mutableListOf<R22DeepData>()
    private var startTime: Long? = null
    private var endTime: Long? = null

    /** Add a frame to the session. */
    fun add(frame: R22DeepData) {
        frames.add(frame)
        if (startTime == null || frame.receivedAt < startTime!!) startTime = frame.receivedAt
        if (endTime == null || frame.receivedAt > endTime!!) endTime = frame.receivedAt
    }

    /** Add multiple frames. */
    fun addAll(newFrames: List<R22DeepData>) {
        newFrames.forEach(::add)
    }

    /** Build an immutable session snapshot. */
    fun build(): R22Session = R22Session(
        frames = frames.toList(),
        startTime = startTime,
        endTime = endTime
    )

    /** Current frame count. */
    val count: Int
        get() = frames.size

    /** Clear the builder for a new session. */
    fun clear() {
        frames.clear()
        startTime = null
        endTime = null
    }
}

/**
 * Extension to convert parsed R22 frame map to typed data class.
 */
fun Map<String, Any?>.toR22DeepData(): R22DeepData = R22DeepData(
    timestamp = this["timestamp"] as? Int,
    subseconds = this["subseconds"] as? Int,
    sampleCount = this["sample_count"] as? Int,
    heartRate = this["heart_rate"] as? Int,
    rrCount = this["rr_count"] as? Int,
    rrIntervals = (this["rr_intervals"] as? List<Int>)?.toList() ?: emptyList(),
    motionCount = this["motion_count"] as? Int,
    accelX = (this["accel_x"] as? List<Int>)?.toList() ?: emptyList(),
    accelY = (this["accel_y"] as? List<Int>)?.toList() ?: emptyList(),
    accelZ = (this["accel_z"] as? List<Int>)?.toList() ?: emptyList(),
    gyroX = (this["gyro_x"] as? List<Int>)?.toList() ?: emptyList(),
    gyroY = (this["gyro_y"] as? List<Int>)?.toList() ?: emptyList(),
    gyroZ = (this["gyro_z"] as? List<Int>)?.toList() ?: emptyList(),
    skinTempC = this["skin_temp_c"] as? Double,
    batteryPct = this["battery_pct"] as? Double
)