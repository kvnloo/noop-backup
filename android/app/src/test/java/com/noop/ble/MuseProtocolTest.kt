package com.noop.ble

import com.noop.data.SourceKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * Pins the pure Muse pieces [MuseSource] stands on: command framing, the EEG / PPG / telemetry byte
 * layouts, the focus index and the PPG heart-rate estimate. The BLE I/O needs a real headband, so it is
 * not covered here.
 */
class MuseProtocolTest {

    private fun bytes(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun commandFramingIsLengthPrefixedAndNewlineTerminated() {
        assertArrayEquals(bytes(0x02, 'h'.code, '\n'.code), MuseProtocol.encodeCommand("h"))
        assertArrayEquals(bytes(0x04, 'p'.code, '5'.code, '0'.code, '\n'.code), MuseProtocol.encodeCommand("p50"))
    }

    @Test
    fun startSequenceHaltsPresetsAndResumes() {
        assertEquals(listOf("h", "p50", "s", "d"), MuseProtocol.startSequence(withPpg = true))
        assertEquals(listOf("h", "p21", "s", "d"), MuseProtocol.startSequence(withPpg = false))
    }

    /** Same 20 bytes through kvnloo/AvatarCastingAbilitiesThreeJS `decodeClassicEeg` (PR #10, node) gave
     *  index 300 and exactly these microvolt values. */
    @Test
    fun eegMatchesTheAvatarJsDecoder() {
        val packet = bytes(
            0x01, 0x2c, 0x80, 0x08, 0x00, 0xff, 0xf0, 0x00, 0x12, 0x34,
            0x56, 0x78, 0x9a, 0xbc, 0xde, 0xf0, 0x12, 0x80, 0x07, 0xff,
        )
        val decoded = requireNotNull(MuseProtocol.decodeEeg(packet))
        assertEquals(300, decoded.index)
        val js = doubleArrayOf(
            0.0, 0.0, 999.51171875, -1000.0, -857.91015625, -458.0078125,
            -58.10546875, 341.796875, 741.69921875, -991.2109375, 0.0, -0.48828125,
        )
        assertArrayEquals(js, decoded.microvolts, 1e-9)
    }

    @Test
    fun wrongLengthPacketsAreRejected() {
        assertNull(MuseProtocol.decodeEeg(ByteArray(19)))
        assertNull(MuseProtocol.decodePpg(ByteArray(21)))
        assertNull(MuseProtocol.decodeBatteryPct(ByteArray(3)))
    }

    @Test
    fun ppgSamplesAre24BitBigEndian() {
        val packet = bytes(
            0x00, 0x07,
            0x00, 0x00, 0x01, 0xff, 0xff, 0xff, 0x12, 0x34, 0x56,
            0x00, 0x00, 0x00, 0x80, 0x00, 0x00, 0x01, 0x02, 0x03,
        )
        assertArrayEquals(intArrayOf(1, 0xffffff, 0x123456, 0, 0x800000, 0x010203), MuseProtocol.decodePpg(packet))
    }

    @Test
    fun telemetryBatteryIsDividedBy512AndClamped() {
        assertEquals(87, MuseProtocol.decodeBatteryPct(bytes(0, 1, (87 * 512) shr 8, (87 * 512) and 0xff, 0, 0)))
        assertEquals(100, MuseProtocol.decodeBatteryPct(bytes(0, 1, 0xff, 0xff)))
    }

    // MARK: - Focus

    /** Four channels of a pure tone at [hz] plus a little noise, fed one row at a time. */
    private fun feed(estimator: MuseFocusEstimator, hz: Double, seconds: Int, amplitude: Double = 20.0): MuseFocus? {
        val rnd = Random(7)
        var last: MuseFocus? = null
        for (i in 0 until seconds * MuseProtocol.EEG_HZ) {
            val t = i.toDouble() / MuseProtocol.EEG_HZ
            val row = DoubleArray(4) { amplitude * sin(2 * PI * hz * t + it) + rnd.nextDouble(-1.0, 1.0) }
            estimator.push(row)?.let { last = it }
        }
        return last
    }

    @Test
    fun betaRhythmReadsAsFocused() {
        val f = requireNotNull(feed(MuseFocusEstimator(), hz = 20.0, seconds = 3))
        assertTrue("focus ${f.focus}", f.focus > 80)
        assertTrue("relaxation ${f.relaxation}", f.relaxation < 10)
    }

    @Test
    fun alphaRhythmReadsAsRelaxed() {
        val f = requireNotNull(feed(MuseFocusEstimator(), hz = 10.0, seconds = 3))
        assertTrue("relaxation ${f.relaxation}", f.relaxation > 80)
        assertTrue("focus ${f.focus}", f.focus < 10)
    }

    @Test
    fun clippedOrFlatSignalGivesNoFocus() {
        assertNull(feed(MuseFocusEstimator(), hz = 10.0, seconds = 3, amplitude = 800.0))
        assertNull(feed(MuseFocusEstimator(), hz = 10.0, seconds = 3, amplitude = 0.0))
    }

    @Test
    fun focusNeedsOneSecondThenUpdatesEveryQuarterSecond() {
        val e = MuseFocusEstimator()
        val row = { i: Int -> DoubleArray(4) { 20 * sin(2 * PI * 20.0 * i / 256) } }
        val emitted = (0 until 256 + 64).filter { e.push(row(it)) != null }
        assertEquals(listOf(255, 255 + 64), emitted)
    }

    // MARK: - PPG heart rate

    /** A pulse-shaped PPG at [bpm] on a large DC level with slow drift, in 6-sample packets. */
    private fun heartRate(bpm: Double, seconds: Int = 12, noise: Double = 50.0, seed: Int = 1): Int? {
        val hr = MusePpgHeartRate()
        val rnd = Random(seed)
        var last: Int? = null
        val n = seconds * MuseProtocol.PPG_HZ
        val samples = IntArray(n) { i ->
            val t = i.toDouble() / MuseProtocol.PPG_HZ
            val phase = (t * bpm / 60) % 1.0
            val pulse = if (phase < 0.3) sin(PI * phase / 0.3) else 0.2 * sin(PI * (phase - 0.3) / 0.7)
            (200_000 + 3_000 * sin(2 * PI * 0.1 * t) + 2_000 * pulse + rnd.nextDouble(-noise, noise)).toInt()
        }
        for (start in 0 until n step 6) {
            hr.push(samples.copyOfRange(start, minOf(start + 6, n)))?.let { last = it }
        }
        return last
    }

    @Test
    fun ppgHeartRateTracksTheTrueRate() {
        for (bpm in listOf(48.0, 62.0, 72.0, 95.0, 130.0, 170.0)) {
            val est = assertNotNullAnd(heartRate(bpm), "bpm $bpm")
            assertTrue("true $bpm, estimated $est", abs(est - bpm) <= 2)
        }
    }

    @Test
    fun ppgNoiseOnlyGivesNoHeartRate() {
        val hr = MusePpgHeartRate()
        val rnd = Random(3)
        var last: Int? = null
        repeat(12 * MuseProtocol.PPG_HZ / 6) {
            hr.push(IntArray(6) { 200_000 + rnd.nextInt(-2_000, 2_000) })?.let { last = it }
        }
        assertNull(last)
    }

    @Test
    fun ppgNeedsEightSecondsBeforeTheFirstEstimate() {
        assertNull(heartRate(72.0, seconds = 7))
        assertNotNull(heartRate(72.0, seconds = 9))
    }

    // MARK: - Brand routing

    @Test
    fun museHeadbandsRouteToTheMuseSource() {
        for (name in listOf("Muse-1A2B", "MuseS-4C1F", "Muse S")) {
            assertEquals(name, ExperimentalBrand.MUSE, ExperimentalBrand.recognise(name))
        }
        assertEquals(SourceKind.muse, ExperimentalBrand.MUSE.sourceKind)
        assertEquals("muse", ExperimentalBrand.MUSE.idPrefix)
        assertTrue(ExperimentalBrand.MUSE.canStreamLiveHR)
    }

    private fun assertNotNullAnd(v: Int?, label: String): Int {
        assertNotNull(label, v)
        return v!!
    }
}
