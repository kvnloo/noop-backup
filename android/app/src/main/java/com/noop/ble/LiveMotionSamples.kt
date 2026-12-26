package com.noop.ble

import com.noop.protocol.Whoop5RawImu

/** Only called for verified realtime packets. Never enables the WHOOP raw producer or replays sync. */
internal fun LiveSampleOutlet.whoopMotion(frame: ByteArray) = emitAll {
    val decoded = Whoop5RawImu.decode(frame) ?: return@emitAll emptyList()
    val at = decoded.baseTs * 1000L
    val rate = decoded.sampleRateHz.toDouble()
    fun axis(kind: String, unit: String, channel: String, get: (com.noop.protocol.RawImuSample) -> Double) =
        LiveSample(kind, at, decoded.samples.map(get), unit, rate, channel = channel)
    listOf(
        axis("accel", "g", "x") { it.ax }, axis("accel", "g", "y") { it.ay }, axis("accel", "g", "z") { it.az },
        axis("gyro", "deg/s", "x") { it.gx }, axis("gyro", "deg/s", "y") { it.gy }, axis("gyro", "deg/s", "z") { it.gz },
    )
}
