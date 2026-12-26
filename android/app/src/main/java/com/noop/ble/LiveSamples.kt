package com.noop.ble

/** An already-decoded observation; history sync never publishes here. For a uniform series, t is
 * its first sample and channel identifies the electrode/axis. For R-R, values are in beat order. */
data class LiveSample(
    val kind: String,
    val t: Long,
    val values: List<Double>,
    val unit: String,
    val rate: Double? = null,
    val quality: Double? = null,
    val channel: String? = null,
)

/** One non-blocking observation tap on a source, not a StateFlow of conflated display values.
 * Factories avoid copying waveform arrays or constructing samples when export is off. */
class LiveSampleOutlet {
    internal fun interface Listener { fun accept(make: () -> List<LiveSample>) }
    @Volatile private var listener: Listener? = null

    @Synchronized internal fun bind(value: Listener) { listener = value }
    @Synchronized internal fun unbind(value: Listener) { if (listener === value) listener = null }

    internal fun emit(make: () -> LiveSample) = emitAll { listOf(make()) }

    internal fun emitAll(make: () -> List<LiveSample>) {
        val sink = listener ?: return
        // An optional observer must not prevent the caller's normal BLE/UI/storage processing.
        runCatching { sink.accept(make) }
    }

    internal fun contact(contact: com.noop.protocol.StandardHrContact, t: Long = System.currentTimeMillis()) {
        val value = when (contact) {
            com.noop.protocol.StandardHrContact.UNSUPPORTED -> null
            com.noop.protocol.StandardHrContact.SUPPORTED_NOT_DETECTED -> 0
            com.noop.protocol.StandardHrContact.SUPPORTED_DETECTED -> 1
        }
        point("contact", value, "bool", t)
    }

    internal fun point(kind: String, value: Number?, unit: String, t: Long = System.currentTimeMillis()) {
        if (value != null) emit { LiveSample(kind, t, listOf(value.toDouble()), unit) }
    }

    internal fun heart(hr: Int?, rr: List<Int> = emptyList(), t: Long = System.currentTimeMillis()) {
        point("hr", hr?.takeIf { it in 30..220 }, "bpm", t)
        if (rr.isNotEmpty()) emit { LiveSample("rr", t, rr.map(Int::toDouble), "ms") }
    }

    internal fun link(connected: Boolean) = point("status", if (connected) 1 else 0, "connected")
}

internal data class LiveDevice(val id: String, val name: String)
internal data class DeviceObservation(val device: LiveDevice, val sample: LiveSample)

/** Single brand-agnostic fan-in. A coordinator binds each owned source before starting it.
 * The service enables exactly one consumer for a user-authorized stream session. */
class LiveSampleBus {
    @Volatile internal var sink: ((DeviceObservation) -> Unit)? = null

    internal fun attach(outlet: LiveSampleOutlet, device: LiveDevice): Binding = Binding(outlet, device)

    internal inner class Binding(private val outlet: LiveSampleOutlet, @Volatile var device: LiveDevice) {
        @Volatile private var closed = false
        private val listener = LiveSampleOutlet.Listener { make ->
            val consumer = sink
            if (!closed && consumer != null) {
                val identity = device
                for (sample in make()) if (!closed) consumer(DeviceObservation(identity, sample))
            }
        }
        init { outlet.bind(listener) }
        fun close() {
            closed = true
            outlet.unbind(listener)
        }
    }
}
