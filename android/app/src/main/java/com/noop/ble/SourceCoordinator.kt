package com.noop.ble

import android.content.Context
import android.util.Log
import com.noop.data.DeviceRegistry
import com.noop.data.DeviceStatus
import com.noop.data.PairedDeviceRow
import com.noop.data.SourceKind
import com.noop.data.StreamBatch
import com.noop.data.WhoopRepository
import com.noop.oura.OuraRingGen
import com.noop.oura.OuraWearState
import com.noop.ui.NoopPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Registry membership owns links; focus only selects a readout. */
class SourceCoordinator(
    /** Android [Context] for the strap source's own scanner/GATT. Non-null in production (set at the
     *  composition root); nullable ONLY so the registry-driven paths (e.g. identity adoption) are
     *  exercisable on the plain JVM without Android — required at the single strap-path use site. */
    private val context: Context?,
    private val registry: DeviceRegistry,
    /** The store the strap source persists into. Non-null in production; nullable for the same JVM-test
     *  reason as [context] — required at the single strap-path use site, untouched by the WHOOP/adoption
     *  paths. */
    private val repository: WhoopRepository?,
    @Suppress("UNUSED_PARAMETER") liveSink: (hr: Int, rr: List<Int>) -> Unit = { _, _ -> },
    /** Re-trigger WHOOP's EXISTING scan/connect entry point (e.g. `AppViewModel.connect`). */
    private val startWhoop: () -> Unit,
    /** Pause WHOOP via its EXISTING teardown (e.g. `AppViewModel.disconnect` → `ble.disconnect`). */
    private val stopWhoop: () -> Unit,
    /**
     * Pin the WHOOP connection to ONE strap by its persisted `peripheralId` (the MAC address), or null to
     * clear the pin back to "connect to the first WHOOP found". Wraps [WhoopBleClient.preferredAddress].
     * Called only on a WHOOP transition; nil on the legacy "my-whoop" path (unchanged). Default no-op keeps
     * the existing `SourceCoordinator(...)` call sites compiling unchanged. (MW-2/MW-3)
     */
    private val setWhoopPreferredAddress: (String?) -> Unit = {},
    /**
     * Re-point which device id live WHOOP samples store under. Wraps [WhoopBleClient.setActiveDeviceId].
     * Called ONLY when the active WHOOP is NOT the seeded "my-whoop" — the single-WHOOP path never invokes
     * it, so the id stays "my-whoop". Default no-op keeps existing call sites compiling unchanged. (MW-3)
     */
    private val setWhoopActiveDeviceId: (String) -> Unit = {},
    /** Background scope for the suspend registry reads + persist. SupervisorJob keeps one failure from
     *  cancelling the others; IO keeps DB work off the main thread. */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Diagnostic sink for the multi-WHOOP identity-adoption "different strap connected" notice — the
     *  Android analogue of Swift's `live.append(log:)`. Defaults to logcat; tests inject a capturing
     *  closure to assert the wording. Inert on the single-WHOOP path (the message only fires on a
     *  registered-but-mismatched strap). */
    private val log: (String) -> Unit = { Log.i("SourceCoordinator", it) },
    /** Diagnostic sink for the ISOLATED generic-HR source's connect lifecycle. Wired at the composition
     *  root to [WhoopBleClient.externalLog] so generic-HR lines land in the SAME in-app strap log the user
     *  exports (issue #421 — the Polar/Wahoo/Coospo/Garmin-HRM path was previously invisible). Passed into
     *  [StandardHrSource] as its `log`; kept SEPARATE from [log] above (which defaults to logcat and only
     *  carries the multi-WHOOP adoption notice). Default no-op keeps existing call sites compiling. */
    private val straplog: (String) -> Unit = {},
    /** Push a strap's battery percent into the live state (e.g. `ble::publishExternalBattery`), so a
     *  generic strap / FTMS machine surfaces its charge where the WHOOP strap battery does. Default no-op
     *  keeps existing call sites + JVM tests compiling unchanged. */
    @Suppress("UNUSED_PARAMETER") batterySink: (Int) -> Unit = {},
    /** Push the latest instantaneous speed/cadence/power from a connected standard fitness sensor
     *  (RSC/CSC/CPS), read ADDITIVELY alongside HR by [StandardHrSource], into the live state the in-workout
     *  UI observes (wired at the composition root to `ble::publishExternalSensorMetrics`). PURE ADDITIVE — it
     *  never touches HR/R-R/persistence/scoring, only the additive sensor readout. Forwarded only on the
     *  generic-HR strap path (a footpod / bike sensor / power meter rides StandardHrSource). Default no-op
     *  keeps existing call sites + JVM tests compiling unchanged. */
    private val sensorSink: (StandardHrSource.SensorMetrics) -> Unit = {},
    /** Initial registry id for process composition. Nullable keeps plain JVM harnesses honest until their
     * first successful reconcile; production injects its already-resolved startup id. */
    initialActiveDeviceId: String? = null,
    /** Move Oura's install key alongside serial-identity adoption. Plain JVM tests inject a no-op;
     * production retains the encrypted-store behavior through this default. */
    private val migrateOuraInstallKey: (fromId: String, toId: String) -> Unit = { fromId, toId ->
        context?.let { ctx ->
            OuraInstallKeyStore.load(ctx, fromId)?.let { key ->
                OuraInstallKeyStore.save(ctx, toId, key)
                OuraInstallKeyStore.clear(ctx, fromId)
            }
        }
    },
    private val gattConnections: GattConnectQueue? = null,
    private val setWhoopFocused: (Boolean) -> Unit = {},
    private val whoopQueueOwner: Any? = null,
    private val whoopState: StateFlow<LiveState> = MutableStateFlow(LiveState()),
    private val releaseWhoop: () -> Unit = stopWhoop,
    initialWhoopId: String? = null,
    private val startRegisteredWhoop: ((PairedDeviceRow) -> Unit)? = null,
    private val liveSampleBus: LiveSampleBus = LiveSampleBus(),
    private val whoopLiveSamples: LiveSampleOutlet = LiveSampleOutlet(),
    private val sourceOverride: ((String, PairedDeviceRow?, (Boolean) -> Unit) -> LiveHrSource)? = null,
) {

    /** The single success-only active-id publication for UI and internal identity-adoption consumers. */
    private val _activeDeviceId = MutableStateFlow(initialActiveDeviceId)
    val activeDeviceId: StateFlow<String?> = _activeDeviceId.asStateFlow()

    /** Latest instantaneous speed/cadence/power from the active standard fitness sensor (RSC/CSC/CPS),
     *  read ADDITIVELY alongside HR by [StandardHrSource]. The in-workout UI observes this to surface the
     *  values beside heart rate. PURE ADDITIVE — fed only by the generic-HR strap path; reset to empty when
     *  no strap source is live, so a stale readout can't outlive the link. Never carries HR / scoring. */
    private val _sensorMetrics = MutableStateFlow(StandardHrSource.SensorMetrics())
    val sensorMetrics: StateFlow<StandardHrSource.SensorMetrics> = _sensorMetrics.asStateFlow()

    /** The active Oura source's live adopt outcome, mirrored so the Add-Oura wizard can leave its Adopting
     *  step (success -> close, failed -> the honest Failed step). [AdoptPhase.Idle] whenever no Oura source
     *  is live, so a stale outcome never drives a wizard transition. Mirrors Swift `AppModel.ouraAdoptPhase`. */
    private val _ouraAdoptPhase = MutableStateFlow(OuraLiveSource.AdoptPhase.Idle)
    val ouraAdoptPhase: StateFlow<OuraLiveSource.AdoptPhase> = _ouraAdoptPhase.asStateFlow()

    /** The active Oura source's honest needs-pairing message (null when none). The wizard treats a non-null
     *  value during Adopting as an honest failure too (covers no-ack / ack!=OK paths). null whenever no Oura
     *  source is live. Mirrors Swift `AppModel.ouraNeedsPairing`. */
    private val _ouraNeedsPairing = MutableStateFlow<String?>(null)
    val ouraNeedsPairing: StateFlow<String?> = _ouraNeedsPairing.asStateFlow()

    /** The active Oura source's live wear/charge state (worn / charging / off), or null when no Oura source
     *  is live. Drives the Live screen's On-wrist / Off-wrist read (#628). Mirrors iOS `LiveState.ouraWearState`. */
    private val _ouraWearState = MutableStateFlow<OuraWearState?>(null)
    val ouraWearState: StateFlow<OuraWearState?> = _ouraWearState.asStateFlow()

    /** The RING's own charge while a live Oura source is up, for the Live Console's battery read (#2075).
     *  Separate from `LiveState.batteryPct`, which is the WHOOP's: one shared LiveState means a bonded
     *  strap leaves its charge sitting there, and a console that read it while a ring was active
     *  reported the wrong band's battery under the right band's name. Mirrors [ouraWearState]. */
    private val _ouraBatteryPct = MutableStateFlow<Int?>(null)
    val ouraBatteryPct: StateFlow<Int?> = _ouraBatteryPct.asStateFlow()

    /** The live ring's link phase for the Live console's ring status + reconnect affordance (#2305).
     *  [OuraLiveSource.LinkPhase.DISCONNECTED] when no ring source is live. Mirrors [ouraBatteryPct]. */
    private val _ouraLinkPhase = MutableStateFlow(OuraLiveSource.LinkPhase.DISCONNECTED)
    val ouraLinkPhase: StateFlow<OuraLiveSource.LinkPhase> = _ouraLinkPhase.asStateFlow()

    private data class Wearable(val row: PairedDeviceRow, val driver: LiveHrSource,
        val route: DeviceSampleRoute, val samples: LiveSampleBus.Binding)

    private fun PairedDeviceRow.liveIdentity() = LiveDevice(id,
        nickname?.takeIf { it.isNotBlank() } ?: listOf(brand, model).filter { it.isNotBlank() }
            .let { if (model.startsWith(brand, ignoreCase = true)) model else it.joinToString(" ") }.ifBlank { id })
    private val wearables = mutableMapOf<String, Wearable>()
    private val queueOwners = MutableStateFlow<Map<String, Any>>(emptyMap())
    private data class RingReadout(
        val phase: OuraLiveSource.LinkPhase = OuraLiveSource.LinkPhase.DISCONNECTED,
        val adopt: OuraLiveSource.AdoptPhase = OuraLiveSource.AdoptPhase.Idle,
        val pairing: String? = null,
        val wear: OuraWearState? = null,
        val battery: Int? = null,
    )
    private val rings = mutableMapOf<String, RingReadout>()
    private val ringJobs = mutableMapOf<String, kotlinx.coroutines.Job>()
    private val metrics = mutableMapOf<String, StandardHrSource.SensorMetrics>()
    private data class WearableReadout(val session: Any, val state: LiveState = LiveState())
    private val wearableReadouts = MutableStateFlow<Map<String, WearableReadout>>(emptyMap())

    fun liveForDevice(id: String): LiveState = when (id) {
        activeWhoopId -> whoopState.value
        else -> wearableReadouts.value[id]?.state ?: LiveState()
    }

    data class DeviceLink(val connected: Boolean = false, val note: String? = null,
        val batteryPct: Double? = null, val ownsWhoop: Boolean = false)
    private val queueStates = gattConnections?.states ?: MutableStateFlow(emptyMap())
    data class FocusedLive(val state: LiveState = LiveState(), val ownsWhoop: Boolean = false)
    val focusedLive = kotlinx.coroutines.flow.combine(activeDeviceId, wearableReadouts, queueOwners,
        queueStates, whoopState) { id, readouts, owners, queue, whoop ->
        val owner = owners[id]
        val isWhoop = owner != null && owner === whoopQueueOwner
        val state = if (isWhoop) whoop else readouts[id]?.state ?: LiveState()
        FocusedLive(state.copy(statusNote = queue[owner]?.label ?: state.statusNote), isWhoop)
    }
    val deviceLinks = kotlinx.coroutines.flow.combine(wearableReadouts, queueOwners,
        queueStates, whoopState) { readouts, owners, queue, whoop ->
        readouts.mapValues { (_, value) -> DeviceLink(value.state.connected, value.state.statusNote) } +
            owners.mapValues { (id, owner) ->
                val state = if (owner === whoopQueueOwner) whoop else readouts[id]?.state
                DeviceLink(state?.connected == true, queue[owner]?.label ?: state?.statusNote,
                    state?.batteryPct, owner === whoopQueueOwner)
            }
    }

    private val _hrSamples = kotlinx.coroutines.flow.MutableSharedFlow<Pair<String, Int>>(extraBufferCapacity = 64)
    internal val hrSamples = _hrSamples.asSharedFlow()

    fun workoutDeviceId(): String {
        val readouts = wearableReadouts.value
        val candidates = wearables.values.sortedWith(compareBy({ it.row.addedAt }, { it.row.id }))
        return activeWhoopId?.takeIf { whoopState.value.connected }
            ?: candidates.firstOrNull { readouts[it.row.id]?.state?.heartRate != null }?.row?.id
            ?: activeWhoopId
            ?: candidates.firstOrNull()?.row?.id
            ?: WhoopBleClient.DEFAULT_DEVICE_ID
    }

    internal fun hasWhoopOwner(): Boolean = activeWhoopId != null

    private fun updateReadout(id: String, session: Any, change: (LiveState) -> LiveState) {
        wearableReadouts.update { values ->
            val current = values[id]
            if (current == null || current.session !== session) values
            else values + (id to current.copy(state = change(current.state)))
        }
    }

    // The legacy WHOOP engine is one physical transport. Its owner stays sticky across focus changes.
    @Volatile private var activeWhoopId: String? = initialWhoopId
    private val initialWhoopIdIsRegistered = initialWhoopId != null
    private var hasReconciledWhoop = initialWhoopIdIsRegistered
    private var initialReconcile = true
    // Late history writes/ACKs still belong to this physical WHOOP after its link closes.
    private var retiredWhoop: Pair<String, String>? = null
    /** The address of the strap the WHOOP link is CURRENTLY connected to, learned from
     *  [connectedPeripheralChanged]. Lets a WHOOP→WHOOP make-active adopt IN PLACE when the newly-activated
     *  row is the same physical strap (#74 keep): a stop/start churn there would drop the live link and
     *  reconnect through the scan path. Cleared on disconnect (null address). */
    @Volatile private var connectedWhoopAddress: String? = null

    /** Prevents focus changes and startup/registry events from interleaving across suspending reads.
     *  Each device's sample route has its own lock, independent of reconciling link lifecycles. */
    private val reconcileLock = Mutex()

    /**
     * Reconcile once against the CURRENT active id (launch). For a single-WHOOP install this resolves to
     * the WHOOP and is a pure no-op, so the existing WHOOP startup is untouched.
     */
    fun start() {
        scope.launch { reconcileRegistry() }
    }

    /** Re-read membership even if the focused id did not change (archive/forget). */
    suspend fun reconcileRegistry(): Boolean = reconcileLock.withLock {
        try {
            val id = registry.activeDeviceId() ?: run {
                val rows = registry.all()
                rows.firstOrNull { it.id == activeWhoopId && enabled(it) }?.id
                    ?: preferredWhoopRow(rows)?.id ?: rows.firstOrNull(::enabled)?.id ?: WhoopBleClient.DEFAULT_DEVICE_ID
            }
            reconcileAndPublish(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            straplog("SourceCoordinator: could not read device registry (${e.javaClass.simpleName})")
            false
        }
    }

    /** Rebuild just this source after an explicit pairing wizard supplies new credentials/consent. */
    suspend fun refreshPairing(id: String) = reconcileLock.withLock {
        stopWearable(id)
    }

    /** Reconcile links after a focus change. Existing members stay connected. */
    fun onActiveDeviceChanged(id: String) {
        scope.launch { reconcileActiveDevice(id) }
    }

    /**
     * Await the serialized source switch and report its completed outcome. Callers which publish active
     * source state must use this API so they never advertise an id whose activation later failed.
     * Re-selecting the already reconciled id is a successful, idempotent completion.
     */
    suspend fun reconcileActiveDevice(id: String): Boolean =
        reconcileLock.withLock { reconcileAndPublish(id) }

    private suspend fun reconcileAndPublish(id: String): Boolean = reconcile(id).also { success ->
        if (success) {
            _activeDeviceId.value = id
            publishFocusedRing()
            _sensorMetrics.value = metrics[id] ?: StandardHrSource.SensorMetrics()
            setWhoopFocused(id == activeWhoopId)
        }
    }

    /** Stamp the row belonging to the strap that just DISCONNECTED, resolved by the identity it adopted
     *  rather than by whatever is active now. On a multi-WHOOP install those are not the same row: make
     *  another strap active while this one is live, and stamping "the active row" would record a sighting of
     *  a strap that was never connected — the same mis-mapping the peripheralId guard below exists to
     *  prevent. An address no row has adopted stamps nothing.
     *
     *  Matched the way the connect path below matches — `ignoreCase` — and NOT through
     *  [DeviceRegistry.deviceForPeripheralId], whose `WHERE peripheralId = ?` is case-SENSITIVE in SQLite.
     *  A stored address differing only in case is the same strap to the guard below, so resolving it more
     *  strictly here would adopt on connect and then silently stamp nothing on disconnect — the same
     *  quiet staleness this whole change exists to remove. The Swift twin keeps its exact lookup because
     *  its connect path compares exactly too; each side matches ITS OWN adopt rule. (#1527) */
    private suspend fun touchLastSeenForStrap(address: String) {
        val row = registry.all().firstOrNull { it.peripheralId.equals(address, ignoreCase = true) } ?: return
        registry.touchLastSeen(row.id)
    }

    /**
     * The BLE engine connected to a WHOOP strap at [address] (null on disconnect). Persist that stable
     * identity onto the CURRENTLY ACTIVE device when it's a WHOOP and hasn't adopted one yet — so the
     * legacy "my-whoop" learns its strap's address on first connect, and a freshly-paired WHOOP confirms
     * its identity. Faithful twin of macOS `SourceCoordinator.connectedPeripheralChanged(to:)` (the sink
     * fed by `BLEManager.connectedPeripheralUUID`), INCLUDING the different-strap guard.
     *
     * Guards (so this never corrupts the registry):
     *   • null address (a disconnect/never-connected republish) → ignore.
     *   • the active device is NOT a WHOOP (a generic strap is active) → ignore; this connection isn't ours.
     *   • the active WHOOP already has a DIFFERENT non-null peripheralId → a different strap connected; LOG
     *     it and do NOT clobber the stored identity (would mis-map another strap's samples onto this row).
     *   • it already matches → nothing to write.
     */
    fun connectedPeripheralChanged(address: String?) {
        // Track the live strap's address for the WHOOP->WHOOP adopt-in-place skip (#74). A null address is a
        // disconnect/never-connected republish: clear it so a later make-active can't wrongly match a stale
        // link, then fall through to the existing ignore.
        val previouslyConnectedTo = connectedWhoopAddress
        connectedWhoopAddress = address
        if (address == null) {
            // Disconnect edge. The strap was in hand right up to this instant, so stamp it NOW rather than
            // leaving the connect-time value: after a ten-hour overnight session that would have the card
            // reading "Last seen 10 h ago" the moment the link dropped. Only when we were actually
            // connected — a null republish with no prior link is not a sighting. (#1527)
            if (previouslyConnectedTo != null) {
                scope.launch { runCatching { touchLastSeenForStrap(previouslyConnectedTo) } }
            }
            return
        }
        scope.launch {
            val devices = registry.all()
            val activeId = activeWhoopId ?: registry.activeDeviceId() ?: return@launch
            val row = devices.firstOrNull { it.id == activeId && enabled(it) && isWhoop(it) } ?: return@launch

            val existing = row.peripheralId
            when {
                existing == null -> {
                    // First connect for this WHOOP row → adopt the strap's stable identity (its address).
                    registry.setPeripheralId(activeId, address)
                    registry.touchLastSeen(activeId)
                }
                existing.equals(address, ignoreCase = true) -> {
                    // Already adopted this exact strap → only the sighting is new. (#1527)
                    registry.touchLastSeen(activeId)
                }
                else ->
                    // A DIFFERENT strap connected under this WHOOP row. Never silently overwrite — that would
                    // mis-map another physical strap's samples onto this device. Log and leave the stored id.
                    log(
                        "Multi-WHOOP: active device $activeId is registered to strap $existing but " +
                            "$address connected — not overwriting.",
                    )
            }
        }
    }

    private suspend fun reconcile(id: String): Boolean = try {
        val devices = registry.all()
        val whoops = devices.filter { enabled(it) && isWhoopTransport(it) }
        val registered = devices.firstOrNull { it.id == activeWhoopId }
        if (registered == null || !enabled(registered)) {
            val prior = wearables[activeWhoopId]?.row
            val address = connectedWhoopAddress ?: registered?.peripheralId ?: prior?.peripheralId
            if (prior != null && !address.isNullOrBlank()) retiredWhoop = prior.id to address
        }
        val eligible = whoops.filter { row ->
            retiredWhoop?.let { (ownerId, address) ->
                row.peripheralId.equals(address, true) || (row.id == ownerId && row.peripheralId.isNullOrBlank())
            } ?: true
        }
        val previous = activeWhoopId
        val previousRow = eligible.firstOrNull { it.id == previous }
        val owner = previousRow?.takeIf { !it.peripheralId.isNullOrBlank() || connectedWhoopAddress != null ||
            eligible.none { other -> !other.peripheralId.isNullOrBlank() } }
            ?: eligible.firstOrNull { connectedWhoopAddress != null && it.peripheralId.equals(connectedWhoopAddress, true) }
            ?: eligible.firstOrNull { !hasReconciledWhoop && it.id == id }
            ?: preferredWhoopRow(eligible)
        val inPlace = previous != null && owner != null && previous != owner.id &&
            connectedWhoopAddress != null && owner.peripheralId.equals(connectedWhoopAddress, true)
        if (inPlace) wearables.remove(previous)?.samples?.close()
        val wanted = devices.filter { enabled(it) && isLive(it) &&
            (!isWhoop(it) || it.id == owner?.id) }
        val wantedIds = wanted.mapTo(mutableSetOf()) { it.id }
        wearables.keys.filterNot { it in wantedIds }.forEach(::stopWearable)
        activeWhoopId = owner?.id
        for (row in whoops) {
            if (row.id == owner?.id) continue
            val note = if (owner == null && retiredWhoop != null) "Waiting: restart NOOP to use this WHOOP"
                else "Waiting: NOOP currently supports one WHOOP link"
            wearableReadouts.update { it + (row.id to WearableReadout(Any(), LiveState(statusNote = note))) }
        }
        var focusedSucceeded = true
        for (row in wanted) {
            val existing = wearables[row.id]
            if (existing != null && existing.row.sourceKind == row.sourceKind &&
                (isWhoop(row) || row.sourceKind == SourceKind.oura.name || existing.row.peripheralId.equals(row.peripheralId, true))) {
                existing.samples.device = row.liveIdentity()
                continue
            }
            if (existing != null) stopWearable(row.id)
            val session = Any()
            val route = DeviceSampleRoute(row.id)
            val isWhoop = isWhoop(row)
            if (!isWhoop) wearableReadouts.update { it + (row.id to WearableReadout(session)) }
            else wearableReadouts.update { it - row.id }
            try {
                val source = if (isWhoop) whoopSource(row,
                    attachOnly = (initialReconcile && (previous == null || previous == row.id)) || inPlace, initial = initialReconcile) else makeSource(row.id, row, session, route)
                wearables[row.id] = Wearable(row, source, route, liveSampleBus.attach(source.liveSamples, row.liveIdentity()))
                if (!isWhoop && row.peripheralId.isNullOrBlank()) {
                    updateReadout(row.id, session) { LiveState(statusNote = "Pair again: device address is missing") }
                } else startSource(source, row.peripheralId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                stopWearable(row.id)
                wearableReadouts.update { it + (row.id to WearableReadout(session,
                    LiveState(statusNote = "Could not start this device"))) }
                straplog("${row.sourceKind}: could not start (${e.javaClass.simpleName})")
                if (row.id == id) focusedSucceeded = false
            }
        }
        initialReconcile = false
        hasReconciledWhoop = hasReconciledWhoop || owner != null
        queueOwners.value = wearables.mapValues { (_, member) ->
            if (isWhoop(member.row)) whoopQueueOwner ?: member.driver else member.driver
        }
        wearableReadouts.update { values -> values.filterKeys { it in wantedIds || whoops.any { row -> row.id == it } } }
        focusedSucceeded
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        straplog("SourceCoordinator: reconciliation failed (${e.javaClass.simpleName})")
        false
    }

    private fun whoopSource(row: PairedDeviceRow, attachOnly: Boolean, initial: Boolean): LiveHrSource =
        object : LiveHrSource {
            override val liveSamples = whoopLiveSamples
            override fun scan() = attach(null)
            override fun connect(address: String) = attach(address)
            private fun attach(address: String?) {
                setWhoopPreferredAddress(address)
                if (row.id != WhoopBleClient.DEFAULT_DEVICE_ID || !initial) setWhoopActiveDeviceId(row.id)
                if (!attachOnly || (initial && initialWhoopIdIsRegistered && !address.isNullOrBlank())) {
                    startRegisteredWhoop?.invoke(row) ?: startWhoop()
                }
            }
            override fun stop() = releaseWhoop()
        }

    private fun startSource(source: LiveHrSource, address: String?) {
        if (!address.isNullOrBlank()) source.connect(address) else source.scan()
    }

    private fun stopWearable(id: String) {
        val wearable = wearables.remove(id) ?: return
        wearable.samples.close()
        wearableReadouts.update { it - id }
        ringJobs.remove(id)?.cancel()
        rings.remove(id)
        metrics.remove(id)
        runCatching { wearable.driver.stop() }.onFailure {
            straplog("${wearable.row.sourceKind}: could not stop (${it.javaClass.simpleName})")
        }
    }

    /** Driver registration: lifecycle does not depend on the driver kind. */
    private fun makeSource(id: String, row: PairedDeviceRow?, session: Any = Any(),
        route: DeviceSampleRoute = DeviceSampleRoute(id)): LiveHrSource {
        sourceOverride?.let { return it(id, row) { linked -> setLink(id, session, linked) } }
        // Non-null in production (set at the composition root); only the JVM-test paths that never reach a
        // strap switch leave it null. Fail loudly rather than silently no-op if that invariant breaks.
        val ctx = requireNotNull(context) { "SourceCoordinator.context is required to run a strap source" }
        return when (row?.sourceKind) {
            SourceKind.ftms.name -> FtmsSource(
                context = ctx,
                liveSink = { hr ->
                    publishWearableHr(id, session, hr, emptyList())
                    val batch = StreamBatch(hr = listOf(com.noop.data.HrRow(System.currentTimeMillis() / 1000, hr)), rr = emptyList())
                    scope.launch { route.write { repository?.insert(batch, it) } }
                },
                readingSink = { r -> setMetrics(id, session, StandardHrSource.SensorMetrics(r.speedKmh, r.cadence, r.powerWatts)) },
                onBattery = { pct -> updateReadout(id, session) { it.copy(batteryPct = pct.toDouble()) } },
                onLink = { linked -> setLink(id, session, linked) },
                gattConnections = gattConnections,
                log = straplog,
            )
            SourceKind.huami.name -> {
                val repo = requireNotNull(repository) { "SourceCoordinator.repository is required to persist Huami samples" }
                HuamiHrSource(
                    context = ctx,
                    deviceId = id,
                    liveSink = { hr -> publishWearableHr(id, session, hr, emptyList()) },
                    persist = { batch: StreamBatch, deviceId: String ->
                        scope.launch { runCatching { repo.insert(batch, deviceId) } }
                    },
                    log = straplog,
                    onBattery = { pct -> updateReadout(id, session) { it.copy(batteryPct = pct.toDouble()) } },
                    onLink = { linked -> setLink(id, session, linked) },
                    gattConnections = gattConnections,
                )
            }
            SourceKind.oura.name -> makeOuraSource(id, ctx, row, session, route)
            SourceKind.muse.name -> {
                val repo = requireNotNull(repository) { "SourceCoordinator.repository is required to persist Muse samples" }
                MuseSource(
                    context = ctx,
                    deviceId = id,
                    liveSink = { hr -> publishWearableHr(id, session, hr, emptyList()) },
                    persist = { batch, _ -> scope.launch { route.write { runCatching { repo.insert(batch, it) } } } },
                    log = straplog,
                    onBattery = { pct -> updateReadout(id, session) { it.copy(batteryPct = pct.toDouble()) } },
                    onLink = { linked -> updateReadout(id, session) { LiveState(connected = linked) } },
                    onUnsupported = { reason -> updateReadout(id, session) { it.copy(statusNote = reason) } },
                    gattConnections = gattConnections,
                )
            }
            else -> {
                val repo = requireNotNull(repository) { "SourceCoordinator.repository is required to persist strap samples" }
                StandardHrSource(
                    context = ctx,
                    deviceId = id,
                    liveSink = { hr, rr -> publishWearableHr(id, session, hr, rr) },
                    // Hand the OUTCOME back. This was `runCatching { ... }` with no onFailure while the
                    // source had already cleared its buffer, so a rejected batch vanished with the
                    // surrounding log still reading like a healthy stream.
                    persist = { batch: StreamBatch, deviceId: String, done ->
                        scope.launch { done(runCatching { repo.insert(batch, deviceId) }) }
                    },
                    log = straplog,   // generic-HR lifecycle → the SAME exported strap log (issue #421)
                    onBattery = { pct -> updateReadout(id, session) { it.copy(batteryPct = pct.toDouble()) } },
                    onLink = { linked -> setLink(id, session, linked) },
                    gattConnections = gattConnections,  // strap battery → the same live state the WHOOP strap battery uses
                    sensorSink = { metrics ->
                        // Additive speed/cadence/power → the coordinator's own flow the in-workout UI observes,
                        // AND the optionally-injected sink (default no-op). Never HR / R-R / scoring.
                        setMetrics(id, session, metrics)
                    },
                    // #polar-debug: read the toggle live at connect so a Polar strap logs its identified
                    // model (default off; the Test Centre only exposes the toggle when a Polar strap is paired).
                    polarDebug = { NoopPrefs.polarDebugLogging(ctx) },
                    // The per-sample host-received readout belongs to the modes that exist for it; without one,
                    // the log carries the summary instead (twin of BLEManager's wiring).
                    hostReceivedDetail = {
                        val tc = com.noop.testcentre.TestCentre.from(ctx)
                        tc.active(com.noop.testcentre.TestDomain.HRV) ||
                            tc.active(com.noop.testcentre.TestDomain.CONNECTION)
                    },
                )
            }
        }
    }

    /**
     * One duplicate-candidate's shape for the `dup-gen(#1284)` line: the window, its duration, and the two
     * measures that actually decide WHICH row is fuller — the stage-segment count and the decoded JSON
     * length. Duration cannot decide it on its own: the mode-1 re-anchor mints rows of IDENTICAL length at
     * two `0x49` onsets (measured 2026-08-14/15: three 390 min / 1333 B rows, and four 26 min / 266 B
     * fragments), so a duration-derived "code count" prints the same value for both members of the pair and
     * the corpus cannot adjudicate. Segments + JSON length are also the fields the issue's own analysis is
     * written in, so the log lines drop straight into it.
     *
     * Both terms are plain substring/length counts over the ASCII segments JSON — no parser, no locale, and
     * identical arithmetic in the Swift twin (`SourceCoordinator.dupGenShape`), so the two platforms' lines
     * compare directly.
     */
    private fun dupGenShape(startTs: Long, endTs: Long, stagesJSON: String?): String {
        val json = stagesJSON ?: ""
        val segments = json.split("\"stage\"").size - 1
        return "[$startTs -> $endTs] min=${(endTs - startTs) / 60} segs=$segments json=${json.length}"
    }

    /**
     * Build the EXPERIMENTAL Oura ring source (gen3 / gen4 / gen5) for [id]. Also wires the adopt-outcome
     * mirror and consumes the one-shot adopt consent — side effects the coordinator owns,
     * so they live here rather than in the plain FTMS / Huami / Standard arms of [makeSource]. Mirrors the
     * Oura branch of macOS `makeOuraSource`.
     */
    private fun setLink(id: String, token: Any, linked: Boolean) {
        val pairing = rings[id]?.pairing
        updateReadout(id, token) {
            if (linked) it.copy(connected = true, statusNote = pairing)
            else LiveState(statusNote = pairing ?: "Disconnected · retrying")
        }
    }

    private fun setMetrics(id: String, token: Any, reading: StandardHrSource.SensorMetrics) {
        if (wearableReadouts.value[id]?.session !== token) return
        metrics[id] = reading
        if (id == activeDeviceId.value) {
            _sensorMetrics.value = reading
            sensorSink(reading)
        }
    }

    private fun publishWearableHr(id: String, session: Any, hr: Int, rr: List<Int>) {
        if (hr in 30..220 && wearableReadouts.value[id]?.session === session) _hrSamples.tryEmit(id to hr)
        updateReadout(id, session) { state ->
            val next = if (rr.isEmpty()) state else state.withRRIntervals(rr)
            if (hr in 30..220) next.copy(heartRate = hr, connected = true, streamingLiveHR = true)
            else next
        }
    }

    private fun makeOuraSource(id: String, ctx: Context, row: PairedDeviceRow?, token: Any, route: DeviceSampleRoute): OuraLiveSource {
        val repo = requireNotNull(repository) { "SourceCoordinator.repository is required to persist Oura samples" }
        // The ring generation is carried on the row's model ("Oura Ring 3/4/5"); recover it so the transport
        // clamps the MTU + picks the gen-appropriate live-HR enable command set. Defaults to gen3 if the
        // model is missing/unrecognised (OuraRingGen.from).
        val ringGen = OuraRingGen.from(row?.model ?: "")
        val source = OuraLiveSource(
            context = ctx,
            deviceId = id,
            ringGen = ringGen,
            liveSink = { hr, rr -> publishWearableHr(id, token, hr, rr) },
            // The 16-byte application install key, read from the at-rest-encrypted key store keyed by this
            // ring's device id. INJECTED, never hardcoded; null drives OuraLiveSource's honest needs-pairing
            // path (no faked data). Read fresh on each connect so a key provisioned mid-session (the adopt
            // install) is picked up on the post-install re-auth.
            authKey = { OuraInstallKeyStore.load(ctx, id) },
            persist = { batch: StreamBatch, _: String ->
                scope.launch { route.write { runCatching { repo.insert(batch, it) } } }
            },
            persistSleepSession = { s: com.noop.oura.OuraSleepSession, _: String ->
                // The ring-PROVIDED hypnogram night, upserted under the ring's OWN id (imported/measured
                // side, NOT the "-noop" computed sibling) so mergeSleepRichness surfaces Oura's SleepNet
                // staging over NOOP's sparse-motion computed night (#325).
                scope.launch {
                    route.write { deviceId ->
                        runCatching {
                            val session = com.noop.data.SleepSession(
                                deviceId = deviceId, startTs = s.startTs, endTs = s.endTs,
                                efficiency = s.efficiency, stagesJSON = s.stagesJson)
                            // #1284 duplicate-generation diagnostic (LOG-ONLY). The in-source
                            // duplicate-gen(#1284) line compares a PER-CONNECTION memory list, so it is blind to
                            // the common case: an overnight with link drops mints the duplicate across DIFFERENT
                            // connections. Read the day's stored sessions here (cross-connection, survives an app
                            // restart) and log — using the SAME SleepSessionDedup.isDuplicate rule the heal uses —
                            // when this persist duplicates one. startDelta is END-ANCHOR DRIFT, NOT 0x49 onset
                            // jitter: startTs is `end - laidCodes*30 s`, and the 0x49 onset is applied only as a
                            // one-way PRE-onset clip (OuraLiveSource sleepStart), which does not bind when the
                            // backward lay never reaches it — so every row can be tagged [0x49-onset] yet none
                            // start AT the onset (08-16: 4,206 s startDelta over 21 s of real onset jitter). The
                            // two shapes say WHICH row is fuller. One compact line per duplicate, to survive the
                            // log head-clip; this is the corpus the generation-side 0x49-onset keying targets.
                            //
                            // ISOLATED in its own runCatching: log-only means log-only. The read below is a DB
                            // round-trip on the BLE persist path and CAN throw (locked DB, disk I/O, a store
                            // closed under a background teardown); sharing the outer runCatching would let a
                            // failed DIAGNOSTIC skip the upsert underneath it and silently lose the night. The
                            // Swift twin contains its read the same way (`(try? ...) ?? []`).
                            runCatching {
                                val from = s.startTs - 16 * 3600 - 3600
                                val to = s.endTs + 3600
                                repo.sleepSessionsForDevice(deviceId, from, to, 64)
                                    .filter { it.startTs != s.startTs && com.noop.analytics.SleepSessionDedup.isDuplicate(session, it) }
                                    .forEach { e ->
                                        straplog("Oura: dup-gen(#1284) persist ${dupGenShape(s.startTs, s.endTs, s.stagesJson)} duplicates stored ${dupGenShape(e.startTs, e.endTs, e.stagesJSON)} startDelta=${s.startTs - e.startTs}s (end-anchor drift) - cross-connection DB read")
                                    }
                            }
                            if (NoopPrefs.ouraOnsetKeying(ctx)) {
                                // #1284 residual 3 (EXPERIMENTAL): completeness-guarded onset keying — suppress or
                                // replace a duplicate re-serve BEFORE banking. UNFILTERED read so a fuller row at the
                                // candidate's keyed PK suppresses it; a read failure falls back to empty → bank the
                                // candidate (safe default). Mirrors the Swift twin's structure + FAILED log.
                                val from = s.startTs - 16 * 3600 - 3600
                                val to = s.endTs + 3600
                                val nearby = runCatching { repo.sleepSessionsForDevice(deviceId, from, to, 64) }.getOrDefault(emptyList())
                                val plan = com.noop.analytics.SleepSessionDedup.planBank(session, nearby)
                                if (plan.bank) {
                                    // Bank the survivor FIRST, retire what it supersedes only after it lands — so a
                                    // failed upsert never leaves the night with neither the candidate nor its deleted
                                    // duplicates; on failure the stored rows are kept and the heal reconciles next pass.
                                    runCatching {
                                        repo.upsertSleepSessions(listOf(session))
                                        nearby.filter { it.startTs in plan.supersededStarts }.forEach { row -> runCatching { repo.deleteSleepSessionRowOnly(row) } }
                                        straplog("Oura: onset-key(#1284) banked ${dupGenShape(s.startTs, s.endTs, s.stagesJson)} superseded ${plan.supersededStarts.size} stored row(s) - generation keying")
                                    }.onFailure { straplog("Oura: onset-key(#1284) bank FAILED (${it.message}) - kept ${nearby.size} stored row(s); heal will reconcile") }
                                } else {
                                    straplog("Oura: onset-key(#1284) suppressed ${dupGenShape(s.startTs, s.endTs, s.stagesJson)} - a stored same-night row is at least as complete")
                                }
                            } else {
                                repo.upsertSleepSessions(listOf(session))
                            }
                        }
                    }
                }
            },
            onsetKeying = { NoopPrefs.ouraOnsetKeying(ctx) },  // #1284 residual 3
            notifyMaskFull = { NoopPrefs.ouraNotifyMaskFull(ctx) },  // packed-notification A/B
            log = straplog,           // Oura connect/auth/stream lifecycle → the SAME exported strap log (#421)
            gattConnections = gattConnections,
            onBattery = { pct -> updateReadout(id, token) { it.copy(batteryPct = pct.toDouble()) } },
            onModel = { model -> scope.launch { runCatching { registry.setModel(id, model) } } },  // #772: correct a name-guessed gen
            onSerial = { serial -> adoptOuraSerial(currentId = id, serial = serial) },  // #771
            onIdentityAddress = { identityAddress ->
                scope.launch {
                    runCatching { registry.setPeripheralId(id, identityAddress) }
                }
            },  // persist stable identity address (fixes stale RPA root cause)
        )
        // CONSUME the one-shot adopt-intent the wizard armed after its irreversible-consent gate AND its
        // second "Take over" confirm (and ONLY then). True permits the DANGEROUS post-factory-reset key
        // install for THIS session; the Advanced-key path and every later read-only reconnect read false, so
        // they NEVER provision a key (OURA_PROTOCOL.md s3.2). One-shot by design: a single consent provisions
        // ONE install. setAdoptIntent must run BEFORE connect (the driver is built per connect with
        // allowKeyInstall wired from it) — the caller connects only after this returns, so the order holds.
        if (OuraInstallKeyStore.consumePendingAdopt(ctx, id)) {
            source.setAdoptIntent(true)
            straplog("Oura: adopt consent granted - this session may install NOOP's key")
        }
        ringJobs[id] = scope.launch {
            fun update(change: (RingReadout) -> RingReadout) {
                if (wearableReadouts.value[id]?.session !== token) return
                rings[id] = change(rings[id] ?: RingReadout())
                if (activeDeviceId.value == id) publishFocusedRing()
            }
            launch { source.adoptPhase.collect { value -> update { it.copy(adopt = value) } } }
            launch { source.needsPairing.collect { value ->
                update { it.copy(pairing = value) }
                if (value != null) updateReadout(id, token) { it.copy(statusNote = value) }
            } }
            launch { source.ouraWearState.collect { value -> update { it.copy(wear = value) } } }
            launch { source.batteryPct.collect { value -> update { it.copy(battery = value) } } }
            launch { source.linkPhase.collect { phase ->
                update { it.copy(phase = phase) }
                setLink(id, token, phase != OuraLiveSource.LinkPhase.DISCONNECTED && phase != OuraLiveSource.LinkPhase.CONNECTING)
            } }
        }
        return source
    }

    /**
     * The user asked the Live console to reconnect the active ring (#2305). Forwarded to the live Oura
     * source's own [OuraLiveSource.reconnect]; a no-op when no ring is the live source, so the console can
     * only ever reconnect the device it is showing — never a WHOOP, never a ring that is not active.
     * Twin of the Swift `reconnectActiveRing`.
     */
    fun reconnectActiveRing() {
        scope.launch {
            reconcileLock.withLock {
                val id = registry.activeDeviceId() ?: return@withLock
                val source = wearables[id]?.driver as? OuraLiveSource
                if (source != null) {
                    runCatching { source.reconnect() }.onFailure { straplog("Oura: reconnect failed (${it.javaClass.simpleName})") }
                } else if (registry.all().any { it.id == id && it.sourceKind == SourceKind.oura.name }) {
                    reconcileAndPublish(id)
                }
            }
        }
    }

    fun reconnectActiveMuse() {
        scope.launch {
            reconcileLock.withLock {
                val id = registry.activeDeviceId() ?: return@withLock
                if (registry.all().none { it.id == id && it.sourceKind == SourceKind.muse.name }) return@withLock
                stopWearable(id)
                reconcileAndPublish(id)
            }
        }
    }

    /**
     * #771 (twin of Swift's `SourceCoordinator.adoptOuraSerial`): the live Oura source read the ring's stable
     * SERIAL on connect. Re-point this device from its transient address-based id ([currentId]) onto its
     * `oura-<serial>` id (prefix from the brand catalog, never a literal), so a re-pair never orphans history.
     * Folds ONLY the active row (other past `oura-*` rows are left untouched — the store method enforces that),
     * migrates the install key (else the re-pointed session can't authenticate), then `setActive` +
     * `onActiveDeviceChanged` re-point the running source onto the serial id. Runs on [scope] so it's already
     * off the BLE callback thread; re-checks it is still the active device before acting.
     */
    private fun adoptOuraSerial(currentId: String, serial: String) {
        val serialId = "${ExperimentalBrand.OURA.idPrefix}-$serial"
        if (currentId == serialId) return
        scope.launch {
            reconcileLock.withLock {
                val focus = registry.activeDeviceId()
                if (focus != currentId && currentId !in wearables) return@withLock
                val route = wearables[currentId]?.route
                val migrate = suspend { registry.adoptSerialIdentity(currentId, serialId) }
                if ((route?.adopt(serialId, migrate) ?: migrate())) {
                    migrateOuraInstallKey(currentId, serialId)
                    straplog("Oura: adopted stable serial identity (#771)")
                    if (focus == currentId) registry.setActive(serialId)
                    reconcileAndPublish(if (focus == currentId) serialId else focus ?: serialId)
                }
            }
        }
    }

    private fun publishFocusedRing() {
        val state = rings[activeDeviceId.value] ?: RingReadout()
        _ouraAdoptPhase.value = state.adopt
        _ouraNeedsPairing.value = state.pairing
        _ouraWearState.value = state.wear
        _ouraBatteryPct.value = state.battery
        _ouraLinkPhase.value = state.phase
    }

    companion object {
        internal fun enabled(row: PairedDeviceRow): Boolean =
            row.status != DeviceStatus.archived.name && row.status != DeviceStatus.disabled.name
        private val liveKinds = setOf(SourceKind.liveBLE, SourceKind.historyBLE, SourceKind.ftms,
            SourceKind.huami, SourceKind.oura, SourceKind.muse).map { it.name }.toSet()
        internal fun isLive(row: PairedDeviceRow): Boolean = row.sourceKind in liveKinds

        internal fun isWhoopTransport(row: PairedDeviceRow): Boolean = isWhoop(row) && isLive(row)

        internal fun preferredWhoopRow(devices: List<PairedDeviceRow>): PairedDeviceRow? =
            devices.filter { isWhoopTransport(it) && enabled(it) }
                .maxWithOrNull(compareBy<PairedDeviceRow> { it.peripheralId != null }.thenBy { it.lastSeenAt })

        /**
         * Classify a device id as WHOOP vs a generic strap. WHOOP if the id is the canonical "my-whoop",
         * the registry row's `brand` is "WHOOP" (case-insensitive), OR the id is unknown — unknown ids
         * default to WHOOP so the coordinator stays dormant rather than ever stealing the WHOOP's BLE.
         * Mirrors Swift `SourceCoordinator.isWhoop`.
         */
        fun isWhoop(id: String, devices: List<PairedDeviceRow>): Boolean {
            if (id == WhoopBleClient.DEFAULT_DEVICE_ID) return true
            val device = devices.firstOrNull { it.id == id } ?: return true
            return isWhoop(device)
        }

        /**
         * A device is WHOOP when its id is "my-whoop" or its brand is "WHOOP" (the seeded row's brand).
         *
         * #1881 gave the BLE client the same question to answer, so the rule now lives in ONE place
         * ([SourceIdentity]) and this delegates. Two spellings of "is this a WHOOP" that could disagree is
         * precisely how a strap's samples end up filed under a ring.
         */
        fun isWhoop(device: PairedDeviceRow): Boolean = SourceIdentity.isWhoop(device)
    }
}
