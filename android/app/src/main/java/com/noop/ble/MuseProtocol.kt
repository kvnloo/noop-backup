package com.noop.ble

import java.util.UUID
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * CLEAN-ROOM wire facts + decoders for the Interaxon Muse classic BLE protocol (Muse 2, Muse S Gen 1).
 * Pure (no android.bluetooth) so every byte layout is JVM-unit-tested. The protocol facts are the public
 * ones documented by muse-js / muse-lsl and already used by kvnloo/AvatarCastingAbilitiesThreeJS
 * (src/force/sources/MuseEeg.js + MuseImuSource.js); this is our own Kotlin, no code copied.
 *
 * The Muse S Gen 2 "Athena" firmware multiplexes everything on one characteristic and is NOT handled here:
 * [MuseSource] reports it honestly instead of guessing.
 */
object MuseProtocol {
    private fun museUuid(short: String): UUID = UUID.fromString("273e$short-4c4d-454d-96be-f03bac821358")

    val SERVICE: UUID = UUID.fromString("0000fe8d-0000-1000-8000-00805f9b34fb")
    val CONTROL: UUID = museUuid("0001")
    val TELEMETRY: UUID = museUuid("000b")
    /** The four classic EEG electrodes, in channel order TP9, AF7, AF8, TP10. */
    val EEG: List<UUID> = listOf("0003", "0004", "0005", "0006").map(::museUuid)
    /** PPG infrared channel (PPG2). The strongest pulse signal on the forehead sensor. */
    val PPG_IR: UUID = museUuid("0010")
    /** Gen 2 Athena firmware's single multiplexed characteristic; its presence means "not classic". */
    val ATHENA: UUID = museUuid("0013")

    const val EEG_HZ = 256
    const val PPG_HZ = 64

    /** Preset 21: four EEG channels, no AUX. Preset 50 adds PPG (Muse 2 / Muse S). */
    const val PRESET_EEG = "p21"
    const val PRESET_EEG_PPG = "p50"

    /** Control-characteristic framing: one length byte, the ASCII command, then '\n'. The length counts the
     *  command plus the newline. `encodeCommand("h")` = [0x02, 'h', '\n']. */
    fun encodeCommand(cmd: String): ByteArray {
        val body = (cmd + "\n").toByteArray(Charsets.US_ASCII)
        return byteArrayOf(body.size.toByte()) + body
    }

    /** Start-streaming sequence: halt, choose the preset, ask status, resume. */
    fun startSequence(withPpg: Boolean): List<String> =
        listOf("h", if (withPpg) PRESET_EEG_PPG else PRESET_EEG, "s", "d")

    /** One classic EEG notification: a packet index and 12 samples in microvolts. */
    class EegPacket(val index: Int, val microvolts: DoubleArray)

    /** 20 bytes: uint16 BE index, then 12 samples packed as 12-bit BE unsigned, centred on 2048, scaled by
     *  0.48828125 µV per count. null for any other length. */
    fun decodeEeg(packet: ByteArray): EegPacket? {
        if (packet.size != 20) return null
        val samples = DoubleArray(12)
        var bit = 16
        for (i in 0 until 12) {
            samples[i] = (readBits(packet, bit, 12) - 2048) * 0.48828125
            bit += 12
        }
        return EegPacket(u16(packet, 0), samples)
    }

    /** 20 bytes: uint16 BE index, then 6 samples as 24-bit BE unsigned. null for any other length. */
    fun decodePpg(packet: ByteArray): IntArray? {
        if (packet.size != 20) return null
        return IntArray(6) { i -> readBits(packet, 16 + i * 24, 24) }
    }

    /** Telemetry: uint16 BE index, battery (uint16 / 512 = percent), fuel gauge, ADC volts, temperature.
     *  Returns the battery percent clamped to 0..100, or null for a short packet. */
    fun decodeBatteryPct(packet: ByteArray): Int? {
        if (packet.size < 4) return null
        return (u16(packet, 2) / 512.0).roundToInt().coerceIn(0, 100)
    }

    private fun u16(b: ByteArray, at: Int): Int = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

    private fun readBits(b: ByteArray, startBit: Int, width: Int): Int {
        var v = 0
        for (i in 0 until width) {
            val bit = startBit + i
            v = (v shl 1) or ((b[bit / 8].toInt() shr (7 - bit % 8)) and 1)
        }
        return v
    }
}

/** EEG band powers in µV² and the two derived 0..100 indices. focus = beta share, relaxation = alpha
 *  share of (theta + alpha + beta) — the same definition the Avatar game uses. */
data class MuseFocus(val focus: Double, val relaxation: Double, val theta: Double, val alpha: Double, val beta: Double)

/**
 * Turns aligned 4-channel EEG rows into [MuseFocus] once a second's worth arrives, then every quarter
 * second (256-sample Hann window, 64-sample hop). Per channel it rejects flat (<0.5 µV RMS), noisy
 * (>150 µV RMS) or clipped (≥720 µV) windows; it needs two good channels and takes the median band power
 * across them. Not thread-safe: feed it from one thread.
 */
class MuseFocusEstimator {
    private val rows = ArrayDeque<DoubleArray>()

    fun reset() = rows.clear()

    fun push(row: DoubleArray): MuseFocus? {
        rows.addLast(row)
        if (rows.size < N) return null
        val frame = rows.toList()
        repeat(HOP) { rows.removeFirst() }
        val powers = (0 until frame[0].size).mapNotNull { ch -> bandPowers(DoubleArray(N) { frame[it][ch] }) }
        if (powers.size < 2) return null
        val theta = median(powers.map { it[0] })
        val alpha = median(powers.map { it[1] })
        val beta = median(powers.map { it[2] })
        val total = theta + alpha + beta
        if (total < 0.25) return null
        return MuseFocus(100 * beta / total, 100 * alpha / total, theta, alpha, beta)
    }

    /** theta, alpha, beta power for one channel window, or null when the window is unusable. */
    private fun bandPowers(x: DoubleArray): DoubleArray? {
        val mean = x.average()
        var variance = 0.0
        for (v in x) { val d = v - mean; variance += d * d; if (kotlin.math.abs(v) >= 720) return null }
        val rms = sqrt(variance / N)
        if (rms < 0.5 || rms > 150) return null
        val tapered = DoubleArray(N) { (x[it] - mean) * WINDOW[it] }
        return BANDS.map { (low, high) -> (low until high).sumOf { hz -> goertzel(tapered, hz) } * SCALE }
            .map { max(0.0, it) }.toDoubleArray()
    }

    private fun goertzel(x: DoubleArray, hz: Int): Double {
        val c = 2 * cos(2 * PI * hz / N)
        var a = 0.0
        var b = 0.0
        for (v in x) { val next = v + c * a - b; b = a; a = next }
        return a * a + b * b - c * a * b
    }

    private fun median(v: List<Double>): Double {
        val s = v.sorted()
        return (s[(s.size - 1) / 2] + s[s.size / 2]) / 2
    }

    private companion object {
        const val N = MuseProtocol.EEG_HZ
        const val HOP = N / 4
        val WINDOW = DoubleArray(N) { 0.5 - 0.5 * cos(2 * PI * it / N) }
        val SCALE = 2 / (N * WINDOW.sumOf { it * it })
        /** theta 4–8 Hz, alpha 8–13 Hz, beta 13–30 Hz (1 Hz bins, upper bound exclusive). */
        val BANDS = listOf(4 to 8, 8 to 13, 13 to 30)
    }
}

/**
 * Best-effort heart rate from the Muse forehead PPG (64 Hz). Every 2 s it takes the last 8 s, removes the
 * slow baseline with a 1 s moving average, and picks the autocorrelation peak between 40 and 200 bpm.
 * It reports nothing (null) unless the peak's normalised correlation clears [MIN_CORRELATION], so motion
 * or a loose band yields "—" instead of a made-up number.
 */
class MusePpgHeartRate {
    private val samples = ArrayDeque<Double>()
    private var sinceLast = 0

    fun reset() { samples.clear(); sinceLast = 0 }

    fun push(values: IntArray): Int? {
        for (v in values) {
            samples.addLast(v.toDouble())
            if (samples.size > WINDOW) samples.removeFirst()
        }
        sinceLast += values.size
        if (samples.size < WINDOW || sinceLast < STEP) return null
        sinceLast = 0
        return estimate(samples.toDoubleArray())
    }

    private fun estimate(raw: DoubleArray): Int? {
        val half = HZ / 2
        val x = DoubleArray(raw.size - HZ) { i ->
            val c = i + half
            raw[c] - (c - half until c + half).sumOf { raw[it] } / HZ
        }
        val energy = x.sumOf { it * it }
        if (energy <= 0.0) return null
        val r = DoubleArray(MAX_LAG + 2)
        for (lag in MIN_LAG - 1..MAX_LAG + 1) {
            var s = 0.0
            for (i in 0 until x.size - lag) s += x[i] * x[i + lag]
            r[lag] = s / energy * x.size / (x.size - lag)
        }
        val peaks = (MIN_LAG..MAX_LAG).filter { r[it] >= r[it - 1] && r[it] >= r[it + 1] }
        val best = peaks.maxOfOrNull { r[it] } ?: return null
        if (best < MIN_CORRELATION) return null
        // The shortest peak lag close to the best wins, so a beat two periods apart can't halve the rate.
        val lag = peaks.first { r[it] >= 0.9 * best }
        // Parabolic interpolation around the peak: whole-sample lags alone are ±3 bpm coarse at 150 bpm.
        val denom = r[lag - 1] - 2 * r[lag] + r[lag + 1]
        val offset = if (denom < 0) 0.5 * (r[lag - 1] - r[lag + 1]) / denom else 0.0
        val bpm = (60.0 * HZ / (lag + offset)).roundToInt()
        return bpm.takeIf { it in 40..200 }
    }

    private companion object {
        const val HZ = MuseProtocol.PPG_HZ
        const val WINDOW = 8 * HZ
        const val STEP = 2 * HZ
        const val MIN_LAG = HZ * 60 / 200   // 200 bpm
        const val MAX_LAG = HZ * 60 / 40    // 40 bpm
        const val MIN_CORRELATION = 0.5
    }
}
