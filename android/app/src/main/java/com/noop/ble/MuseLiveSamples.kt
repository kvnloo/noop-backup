package com.noop.ble

import java.util.UUID
import kotlin.math.roundToLong

/** Classic notification facts: https://docs.rs/muse-rs/latest/muse_rs/types/struct.ImuData.html
 * Independent decoder for additional optional channels. No new presets or device commands. */
internal object MuseLiveSamples {
    private fun uuid(short: String) = UUID.fromString("273e$short-4c4d-454d-96be-f03bac821358")
    val aux = uuid("0007")
    val gyro = uuid("0009")
    val accel = uuid("000a")
    val ambient = uuid("000f")
    val red = uuid("0011")
    val electrodeNames = listOf("TP9", "AF7", "AF8", "TP10")
    val optional = listOf(aux, gyro, accel, ambient, red)
    private const val imuHz = 52.0 // nominal; exact clock varies by firmware

    private fun first(received: Long, size: Int, rate: Double) = received - ((size - 1) * 1000.0 / rate).roundToLong()

    fun eeg(packet: MuseProtocol.EegPacket, channel: String, received: Long): LiveSample {
        val values = packet.microvolts.toList()
        val rate = MuseProtocol.EEG_HZ.toDouble()
        return LiveSample("eeg", first(received, values.size, rate), values, "µV", rate, channel = channel)
    }

    fun ppg(values: IntArray, channel: String, received: Long): LiveSample {
        val rate = MuseProtocol.PPG_HZ.toDouble()
        return LiveSample("ppg", first(received, values.size, rate), values.map(Int::toDouble), "count", rate, channel = channel)
    }

    fun motion(packet: ByteArray, kind: String, received: Long): List<LiveSample> {
        if (packet.size != 20) return emptyList()
        val accel = kind == "accel"
        val scale = if (accel) 1.0 / 16384.0 else 0.0074768
        return listOf("x", "y", "z").mapIndexed { axis, channel ->
            val values = List(3) { sample ->
                val i = 2 + sample * 6 + axis * 2
                ((packet[i].toInt() shl 8) or (packet[i + 1].toInt() and 255)).toShort() * scale
            }
            LiveSample(kind, first(received, 3, imuHz), values, if (accel) "g" else "deg/s", imuHz, channel = channel)
        }
    }
}
