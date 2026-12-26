package com.noop.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.noop.data.HrRow
import com.noop.data.StreamBatch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * EXPERIMENTAL, ISOLATED live-BLE source for an Interaxon Muse headband on the classic protocol (Muse 2,
 * Muse S Gen 1). Same contract and isolation as [HuamiHrSource]: own scanner + [BluetoothGatt], never the
 * WHOOP client; shared surfaces are the injected [liveSink], [persist], [log] and [onBattery].
 *
 * What it reads, all from the Muse service 0xFE8D (facts in [MuseProtocol]):
 *   • EEG TP9 / AF7 / AF8 / TP10 → [focus] (beta / alpha share, the same index the Avatar game uses).
 *   • PPG infrared → a best-effort heart rate ([MusePpgHeartRate]) → [liveSink] + persisted HR rows. It
 *     reports nothing when the pulse isn't clear, never a guess.
 *   • Telemetry → battery percent.
 * Gen 2 "Athena" firmware (one multiplexed characteristic) is reported via [needsPairing], not guessed at.
 *
 * Runtime permissions: the caller holds BLUETOOTH_SCAN + BLUETOOTH_CONNECT, as for every other source.
 */
@SuppressLint("MissingPermission")
class MuseSource(
    context: Context,
    /** Datastore device id every HR sample is stamped with (the Muse's registry id). */
    private val deviceId: String,
    /** Live HR (bpm) for the live console. Called on the main looper. */
    private val liveSink: (hr: Int) -> Unit,
    /** Persist a batch under [deviceId] — wired to `repository.insert`. */
    private val persist: (StreamBatch, String) -> Unit = { _, _ -> },
    /** The shared exportable strap log; every line is prefixed "Muse: ". */
    private val log: (String) -> Unit = {},
    private val onBattery: (Int) -> Unit = {},
    private val onLink: (Boolean) -> Unit = {},
    private val onUnsupported: (String) -> Unit = {},
    private val gattConnections: GattConnectQueue? = null,
) : LiveHrSource {
    override val liveSamples = LiveSampleOutlet()


    private val _discovered = MutableStateFlow<List<HuamiHrSource.DiscoveredDevice>>(emptyList())
    /** Muse headbands seen during a scan. Same row shape as the Huami scanner so the wizard's experimental
     *  pick step and register path serve both. */
    val discovered: StateFlow<List<HuamiHrSource.DiscoveredDevice>> = _discovered.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _focus = MutableStateFlow<MuseFocus?>(null)
    /** Latest EEG focus / relaxation, updated four times a second while the headband streams clean EEG. */
    val focus: StateFlow<MuseFocus?> = _focus.asStateFlow()

    private val _needsPairing = MutableStateFlow<String?>(null)
    /** An honest explanation when this headband speaks a protocol NOOP doesn't read. */
    val needsPairing: StateFlow<String?> = _needsPairing.asStateFlow()

    private val appContext = context.applicationContext
    private val adapter: BluetoothAdapter? =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val scanner: BluetoothLeScanner? get() = adapter?.bluetoothLeScanner
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var stopped = false
    private var gatt: BluetoothGatt? = null
    private var retryCount = 0
    private val reconnect = Runnable { if (!stopped) lastDevice?.let(::connectToDevice) }
    private val seen = ConcurrentHashMap<String, BluetoothDevice>()
    private var pendingConnectAddress: String? = null
    private var lastDevice: BluetoothDevice? = null
    private var retried133 = false

    // MARK: - Stream state (touched only from GATT callbacks, which Android serialises per connection)

    /** Android allows one outstanding GATT operation; each op runs when the previous one's callback lands. */
    private val ops = ArrayDeque<(BluetoothGatt) -> Boolean>()
    private val focusEstimator = MuseFocusEstimator()
    private val heartRate = MusePpgHeartRate()
    /** EEG packets wait here, keyed by packet index, until all four electrodes have reported. */
    private val pendingEeg = LinkedHashMap<Int, Array<DoubleArray?>>()
    private var lastEegIndex: Int? = null
    private var eegPackets = 0
    private var usingPpg = false
    private var lastFocusLogMs = 0L

    private val hrBuffer = ArrayList<HrRow>()
    private var lastFlushMs = System.currentTimeMillis()

    // MARK: - LiveHrSource

    override fun scan() {
        stopped = false
        seen.clear()
        _discovered.value = emptyList()
        _needsPairing.value = null
        val sc = scanner
        if (sc == null || adapter?.isEnabled != true) {
            _scanning.value = false
            log("Muse: Bluetooth is off or unavailable — cannot scan")
            return
        }
        _scanning.value = true
        log("Muse: scanning for Muse headbands…")
        sc.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback)
    }

    fun stopScan() {
        _scanning.value = false
        if (adapter?.isEnabled == true) runCatching { scanner?.stopScan(scanCallback) }
    }

    override fun connect(address: String) {
        stopped = false
        stopScan()
        _needsPairing.value = null
        val device = seen[address] ?: runCatching { adapter?.getRemoteDevice(address) }.getOrNull()
        if (device == null) { pendingConnectAddress = address; return }
        connectToDevice(device)
    }

    override fun stop() {
        stopped = true
        gattConnections?.cancelQueued(this)
        stopScan()
        pendingConnectAddress = null
        handler.removeCallbacksAndMessages(null)
        gatt?.let { g ->
            runCatching { g.getService(MuseProtocol.SERVICE)?.getCharacteristic(MuseProtocol.CONTROL)?.let { write(g, it, "h") } }
            runCatching { g.disconnect() }
            runCatching { g.close() }
            gattConnections?.complete(this, g)
        }
        gatt = null
        liveSamples.link(false)
        onLink(false)
        resetStream()
        flush()
    }

    private fun connectToDevice(device: BluetoothDevice) {
        val queue = gattConnections
        if (queue == null) { connectToDeviceNow(device); return }
        queue.submit(this, abort = { link ->
            if (gatt === link) {
                gatt = null
                runCatching { link.disconnect() }
                runCatching { link.close() }
                liveSamples.link(false)
                onLink(false)
                log("Muse: connect timed out")
                scheduleReconnect()
            }
        }) { if (stopped) null else connectToDeviceNow(device) }
    }

    private fun connectToDeviceNow(device: BluetoothDevice): BluetoothGatt? {
        lastDevice = device
        handler.removeCallbacks(reconnect)
        _needsPairing.value = null
        log("Muse: connecting to ${device.address}")
        gatt?.let { runCatching { it.disconnect(); it.close() } }
        gatt = runCatching {
            if (gattConnections != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE,
                    BluetoothDevice.PHY_LE_1M_MASK, handler)
            } else device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }.getOrElse { log("Muse: connectGatt failed (${it.javaClass.simpleName}: ${it.message})"); null }
        if (gatt == null) scheduleReconnect()
        return gatt
    }

    private fun scheduleReconnect() {
        if (gattConnections == null || stopped || needsPairing.value != null) return
        handler.removeCallbacks(reconnect)
        val delayMs = 3_000L shl retryCount.coerceAtMost(4)
        retryCount = (retryCount + 1).coerceAtMost(4)
        handler.postDelayed(reconnect, delayMs)
    }

    private fun resetStream() {
        ops.clear()
        focusEstimator.reset()
        heartRate.reset()
        pendingEeg.clear()
        lastEegIndex = null
        eegPackets = 0
        _focus.value = null
    }

    // MARK: - Scan

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val address = device.address ?: return
            val name = result.scanRecord?.deviceName ?: runCatching { device.name }.getOrNull() ?: ""
            if (ExperimentalBrand.recognise(name) != ExperimentalBrand.MUSE) return
            if (seen.put(address, device) == null) log("Muse: found ${logSafeDeviceName(name)} ($address) rssi ${result.rssi}")
            val dev = HuamiHrSource.DiscoveredDevice(address, name, result.rssi)
            _discovered.value = _discovered.value.filterNot { it.address == address } + dev
            if (pendingConnectAddress == address) {
                pendingConnectAddress = null
                handler.post { connectToDevice(device) }
            }
        }
    }

    // MARK: - GATT

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (gattConnections != null && Looper.myLooper() != handler.looper) {
                handler.post { onConnectionStateChange(g, status, newState) }
                return
            }
            if (gattConnections != null && gatt !== g) return
            handleLinkState(g, status, newState)
        }

        private fun handleLinkState(g: BluetoothGatt, status: Int, newState: Int) = guarded("connection-state") {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    retried133 = false
                    retryCount = 0
                    gattConnections?.connected(this@MuseSource, g)
                    liveSamples.link(true)
                    onLink(true)
                    log("Muse: connected (status=$status) — discovering services")
                    g.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    log("Muse: disconnected (status=$status)")
                    handler.removeCallbacksAndMessages(null)
                    resetStream()
                    flush()
                    if (gatt === g) { runCatching { g.close() }; gatt = null }
                    gattConnections?.complete(this@MuseSource, g)
                    liveSamples.link(false)
                    onLink(false)
                    val device = lastDevice
                    if (status == GATT_ERROR_133 && !retried133 && device != null && needsPairing.value == null) {
                        retried133 = true
                        log("Muse: connect error 133 — retrying once in 1s")
                        handler.postDelayed({ if (!stopped) connectToDevice(device) }, 1000)
                    } else scheduleReconnect()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = guarded("services-discovered") {
            if (gattConnections != null && gatt !== g) return@guarded
            val svc = g.getService(MuseProtocol.SERVICE)
            if (status != BluetoothGatt.GATT_SUCCESS || svc == null) {
                unsupported("This headband doesn't expose the Muse service (status=$status).")
                return@guarded
            }
            val control = svc.getCharacteristic(MuseProtocol.CONTROL)
            val eeg = MuseProtocol.EEG.map { svc.getCharacteristic(it) }
            if (control == null || eeg.any { it == null }) {
                unsupported(
                    if (svc.getCharacteristic(MuseProtocol.ATHENA) != null) {
                        "This is a newer Muse (Muse S Gen 2 / Athena firmware). NOOP reads the classic Muse " +
                            "protocol (Muse 2, Muse S Gen 1) only for now."
                    } else {
                        "This Muse is missing the EEG or control characteristics NOOP needs."
                    },
                )
                return@guarded
            }
            val ppg = svc.getCharacteristic(MuseProtocol.PPG_IR)
            usingPpg = ppg != null
            log("Muse: classic protocol — EEG ${eeg.size} ch, PPG ${if (usingPpg) "yes" else "no (focus only)"}")
            resetStream()
            listOfNotNull(svc.getCharacteristic(MuseProtocol.TELEMETRY), ppg, *eeg.toTypedArray())
                .forEach { ch -> ops.addLast { enableNotify(it, ch) } }
            queueStart(control, usingPpg)
            // Subscribe to optional packets after the required stream startup, so a missing
            // optional characteristic cannot prevent the existing focus/HR stream from starting.
            MuseLiveSamples.optional.mapNotNull(svc::getCharacteristic)
                .forEach { ch -> ops.addLast { enableNotify(it, ch) } }
            runNextOp(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = guarded("descriptor") {
            if (gattConnections != null && gatt !== g) return@guarded
            if (status != BluetoothGatt.GATT_SUCCESS) log("Muse: WARNING subscribe to ${d.characteristic.uuid} failed (status=$status)")
            runNextOp(g)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) = guarded("write") {
            if (gattConnections != null && gatt !== g) return@guarded
            if (status != BluetoothGatt.GATT_SUCCESS) log("Muse: WARNING command write failed (status=$status)")
            runNextOp(g)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) =
            guarded("notify") { if (gattConnections == null || gatt === g) handle(ch.uuid, value) }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) =
            guarded("notify") { if (gattConnections == null || gatt === g) handle(ch.uuid, ch.value ?: return@guarded) }
    }

    /** Queue the start sequence, then check 5 s later that EEG actually flows. If the PPG preset was
     *  refused (no EEG at all), fall back once to the EEG-only preset so focus still works. */
    private fun queueStart(control: BluetoothGattCharacteristic, withPpg: Boolean) {
        MuseProtocol.startSequence(withPpg).forEach { cmd -> ops.addLast { write(it, control, cmd) } }
        handler.postDelayed({
            val g = gatt ?: return@postDelayed
            if (eegPackets > 0) return@postDelayed
            if (withPpg) {
                log("Muse: no EEG 5s after preset ${MuseProtocol.PRESET_EEG_PPG} — retrying without PPG")
                usingPpg = false
                val idle = ops.isEmpty()
                queueStart(control, withPpg = false)
                if (idle) runNextOp(g)
            } else {
                log("Muse: WARNING no EEG after start — is the headband on and awake?")
            }
        }, 5_000)
    }

    private fun runNextOp(g: BluetoothGatt) {
        while (ops.isNotEmpty()) {
            if (ops.removeFirst()(g)) return   // started; its callback runs the next op
        }
    }

    private fun enableNotify(g: BluetoothGatt, ch: BluetoothGattCharacteristic): Boolean {
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(CCCD) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run { cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(cccd) }
        }
    }

    private fun write(g: BluetoothGatt, control: BluetoothGattCharacteristic, cmd: String): Boolean {
        val bytes = MuseProtocol.encodeCommand(cmd)
        val type = if (control.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(control, bytes, type) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run { control.writeType = type; control.value = bytes; g.writeCharacteristic(control) }
        }
    }

    // MARK: - Data

    private fun handle(uuid: UUID, value: ByteArray) {
        val received = System.currentTimeMillis()
        when (uuid) {
            MuseProtocol.TELEMETRY -> MuseProtocol.decodeBatteryPct(value)?.let { pct ->
                liveSamples.point("battery", pct, "%", received)
                handler.post { guarded("battery-sink") { onBattery(pct) } }
            }
            MuseProtocol.PPG_IR -> MuseProtocol.decodePpg(value)?.let { ppg ->
                liveSamples.emit { MuseLiveSamples.ppg(ppg, "IR", received) }
                heartRate.push(ppg)?.let(::ingestHr)
            }
            MuseLiveSamples.ambient, MuseLiveSamples.red -> liveSamples.emitAll {
                val channel = if (uuid == MuseLiveSamples.ambient) "ambient" else "red"
                listOfNotNull(MuseProtocol.decodePpg(value)?.let { MuseLiveSamples.ppg(it, channel, received) })
            }
            MuseLiveSamples.accel, MuseLiveSamples.gyro -> liveSamples.emitAll {
                MuseLiveSamples.motion(value, if (uuid == MuseLiveSamples.accel) "accel" else "gyro", received)
            }
            MuseLiveSamples.aux -> liveSamples.emitAll {
                listOfNotNull(MuseProtocol.decodeEeg(value)?.let { MuseLiveSamples.eeg(it, "AUX", received) })
            }
            else -> {
                val channel = MuseProtocol.EEG.indexOf(uuid)
                if (channel >= 0) MuseProtocol.decodeEeg(value)?.let { packet ->
                    // Raw channels are independent; loss of one notification must not hide the others.
                    liveSamples.emit { MuseLiveSamples.eeg(packet, MuseLiveSamples.electrodeNames[channel], received) }
                    onEeg(channel, packet)
                }
            }
        }
    }

    /** Group the four electrodes' packets by index; a skipped index restarts the focus window. */
    private fun onEeg(channel: Int, packet: MuseProtocol.EegPacket) {
        val last = lastEegIndex
        if (last != null && ((packet.index - last) and 0xFFFF) >= 0x8000) return   // stale or repeated
        val group = pendingEeg.getOrPut(packet.index) {
            if (pendingEeg.size == 8) pendingEeg.remove(pendingEeg.keys.first())
            arrayOfNulls(MuseProtocol.EEG.size)
        }
        group[channel] = packet.microvolts
        if (group.any { it == null }) return
        pendingEeg.remove(packet.index)
        if (eegPackets++ == 0) log("Muse: receiving EEG")
        if (last != null && packet.index != ((last + 1) and 0xFFFF)) focusEstimator.reset()
        lastEegIndex = packet.index
        for (i in 0 until 12) {
            val f = focusEstimator.push(DoubleArray(group.size) { ch -> group[ch]!![i] }) ?: continue
            _focus.value = f
            val now = System.currentTimeMillis()
            liveSamples.point("focus", f.focus, "%", now)
            liveSamples.point("relaxation", f.relaxation, "%", now)
            liveSamples.emitAll {
                listOf(
                    LiveSample("eeg_band_power", now, listOf(f.theta), "µV²", channel = "theta"),
                    LiveSample("eeg_band_power", now, listOf(f.alpha), "µV²", channel = "alpha"),
                    LiveSample("eeg_band_power", now, listOf(f.beta), "µV²", channel = "beta"),
                )
            }
            if (now - lastFocusLogMs >= 30_000) {
                lastFocusLogMs = now
                log("Muse: focus ${f.focus.toInt()} relaxation ${f.relaxation.toInt()}")
            }
        }
    }

    private fun ingestHr(hr: Int) {
        liveSamples.heart(hr)
        handler.post { guarded("live-sink") { liveSink(hr) } }
        val shouldFlush = synchronized(hrBuffer) {
            hrBuffer.add(HrRow(System.currentTimeMillis() / 1000L, hr))
            hrBuffer.size >= 30 || System.currentTimeMillis() - lastFlushMs >= 30_000
        }
        if (shouldFlush) flush()
    }

    private fun flush() {
        val rows = synchronized(hrBuffer) {
            lastFlushMs = System.currentTimeMillis()
            if (hrBuffer.isEmpty()) return
            ArrayList(hrBuffer).also { hrBuffer.clear() }
        }
        persist(StreamBatch(hr = rows, rr = emptyList()), deviceId)
    }

    private fun unsupported(msg: String) {
        onUnsupported(msg)
        _needsPairing.value = msg
        log("Muse: $msg")
    }

    private fun guarded(label: String, block: () -> Unit) {
        runCatching(block).onFailure { log("Muse: $label error (${it.javaClass.simpleName}: ${it.message})") }
    }

    private companion object {
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val GATT_ERROR_133 = 133
    }
}
