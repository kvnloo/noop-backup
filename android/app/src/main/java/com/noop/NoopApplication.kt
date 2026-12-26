package com.noop

import android.app.Application
import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import android.util.Log
import com.noop.ble.GattConnectQueue
import com.noop.ble.SourceCoordinator
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopModel
import com.noop.data.DeviceRegistry
import com.noop.data.WhoopDatabase
import com.noop.data.WhoopRepository
import com.noop.ui.NoopPrefs
import com.noop.ui.AppLanguagePrefs
import com.noop.push.SelfHostedPushScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking

/**
 * Application entry point.
 *
 * NOOP is a fully on-device WHOOP companion: it connects to the strap over BLE and persists
 * everything locally via Room. Network access is opt-in: the AI Coach and the experimental,
 * one-way self-hosted push are both disabled by default.
 *
 * The data layer ([WhoopRepository]) and the BLE client ([WhoopBleClient]) are owned **here**, at the
 * process level, rather than by the Activity-scoped AppViewModel. That is what lets a connection keep
 * streaming when the app is backgrounded or closed: [com.noop.ble.WhoopConnectionService] holds the
 * process up with a foreground notification, and both it and the UI share this one BLE client. The
 * macOS app gets the same outcome for free — its `AppModel` is an app-level `@StateObject` kept alive
 * by the menu-bar extra.
 */
class NoopApplication : Application() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(AppLanguagePrefs.wrap(base))
        // UI resource lookup is intentionally available before onCreate: data-driven presentation
        // helpers (release notes, metric catalogs) can resolve a resource without becoming
        // @Composable or retaining an Activity. The Application is process-scoped, so this does not
        // leak a screen/context; configuration changes replace its Resources in place.
        instance = this
    }

    override fun onCreate() {
        super.onCreate()
        // Install before any app-owned startup work so even an early failure is preserved for the
        // recovery screen on the next launch.
        CrashCapture.install(this)
        // #1008: pin the pre-change Overnight-only default for existing installs before anything
        // reads it. Idempotent; a no-op on fresh installs and on every launch after the first.
        com.noop.ui.NoopPrefs.migrateContinuousHrvOvernightDefault(this)
        // #2185: a stress widget placed by an older version fired its `onEnabled` long before the
        // scheduler existed, so the receiver hook alone would never reach it. Enqueued with KEEP, so
        // this is a no-op once a schedule exists, and the worker retires itself when no widget is
        // placed — which is what stops this costing anything for an install that has never had one.
        com.noop.widget.StressWidgetRefresh.ensureScheduled(this)
        // #2556: the stale-battery warning needs a wake that does NOT depend on the BLE link, because the
        // case it exists for is a strap that stopped talking. Scheduled here rather than beside a widget
        // so it does not inherit that widget's lifecycle. KEEP, so this is a no-op once scheduled.
        com.noop.notif.StaleBatteryWorker.ensureScheduled(this)
    }

    /** Process-wide Room-backed store. One instance shared by the UI and the background service. */
    val repository: WhoopRepository by lazy {
        WhoopRepository(WhoopDatabase.get(this))
    }

    /** Process-wide device registry over the same Room DB — the single source of the active device id. */
    val deviceRegistry: DeviceRegistry by lazy { DeviceRegistry(WhoopDatabase.get(this)) }

    /**
     * Active device id, resolved once at startup from the registry and falling back to the legacy
     * "my-whoop" if the registry has none yet. Read with a guarded blocking call — a one-off indexed
     * `LIMIT 1` query at composition time. Any failure (e.g. an early read before migration) is swallowed
     * and falls back, so startup can never be broken by this.
     *
     * #1303: NOT a `by lazy`. Serial adoption re-points the ACTIVE device mid-process, and a lazy is
     * frozen for the life of the process — so every consumer below kept the pre-adoption id until the next
     * cold start, and the engine went on deriving days under it. Field-confirmed on a 5/MG: the registry
     * read `whoop-<serial>` while the diagnostics export, and the scoring pass, still used the old
     * address-based id, splitting the computed history across both until the phone was restarted. Adoption
     * now calls [onActiveDeviceAdopted] and the handle follows within the process.
     */
    @Volatile
    var activeDeviceId: String = ""
        get() {
            if (field.isEmpty()) {
                field = runCatching { runBlocking { deviceRegistry.activeDeviceId() } }
                    .onFailure { Log.w("NoopApplication", "activeDeviceId resolve failed; using fallback", it) }
                    .getOrNull() ?: WhoopBleClient.DEFAULT_DEVICE_ID
            }
            return field
        }
        private set

    /**
     * Point this process at the id a strap just adopted (#1303).
     *
     * Only the handle moves: the registry write and the row migration have already happened inside
     * `adoptSerialIdentity`, and the BLE client is re-pointed by its own caller. Kept narrow and
     * idempotent so a reconnect that re-adopts the same id costs nothing.
     */
    fun onActiveDeviceAdopted(newId: String) {
        if (newId.isNotEmpty() && newId != activeDeviceId) activeDeviceId = newId
    }

    private val gattConnections by lazy { GattConnectQueue() }
    private val liveSampleBus = com.noop.ble.LiveSampleBus()
    internal val sessionHub by lazy { com.noop.sessionhub.SessionHubController(this, liveSampleBus) }

    internal suspend fun hrOwnerForWindow(day: String, from: Long, to: Long): String {
        val owners = com.noop.analytics.RegistryDayOwnerSource(deviceRegistry)
        return com.noop.analytics.IntelligenceEngine.resolveDayOwner(
            repository, owners, owners.candidatePriorities(), day, from, to,
            WhoopBleClient.DEFAULT_DEVICE_ID,
        )
    }

    private data class WidgetOwner(val zone: java.time.ZoneId, val day: java.time.LocalDate,
        val checkedAt: Long, val id: String)
    @Volatile private var widgetOwner: WidgetOwner? = null

    internal suspend fun widgetHrOwner(now: Long = System.currentTimeMillis() / 1000): String {
        val zone = java.time.ZoneId.systemDefault()
        val day = java.time.Instant.ofEpochSecond(now).atZone(zone).toLocalDate()
        widgetOwner?.takeIf { it.zone == zone && it.day == day && now - it.checkedAt in 0L..9L }
            ?.let { return it.id }
        return hrOwnerForWindow(day.toString(), day.atStartOfDay(zone).toEpochSecond(), now).also {
            widgetOwner = WidgetOwner(zone, day, now, it)
        }
    }

    /** The single legacy WHOOP transport is pinned independently of Live focus. */
    private fun resolveWhoopStartup(): Triple<String, Boolean, Boolean> {
        val id = activeDeviceId
        val rows = runCatching { runBlocking { deviceRegistry.all() } }.getOrNull()
            ?: return Triple(id, true, true)
        val savedAddress = NoopPrefs.lastDevice(applicationContext)?.first
        val whoop = rows.firstOrNull { savedAddress != null && it.peripheralId.equals(savedAddress, true) &&
            SourceCoordinator.isWhoopTransport(it) && SourceCoordinator.enabled(it) }
            ?: SourceCoordinator.preferredWhoopRow(rows)
        return Triple(whoop?.id ?: WhoopBleClient.DEFAULT_DEVICE_ID, whoop != null, whoop?.id == id)
    }

    private val whoopStartup by lazy { resolveWhoopStartup() }

    /** Process-wide BLE client. Owns the GATT connection and outlives any single Activity/ViewModel. */
    val ble: WhoopBleClient by lazy {
        val (startupId, allowWhoop, focusWhoop) = whoopStartup
        WhoopBleClient(
            applicationContext,
            repository = repository,
            deviceId = startupId,
            gattConnections = gattConnections,
            successfulOffloadSink = {
                SelfHostedPushScheduler.enqueueAfterSuccessfulOffload(applicationContext)
            },
        ).apply {
            // #1881: the same fact seeds the connect gate, closing the launch race where the radio can
            // reach the WHOOP flow before SourceCoordinator has wired up and asserted it.
            if (!allowWhoop) setWhoopIsActiveDevice(false)
            setWhoopFocused(focusWhoop)
            if (allowWhoop) preferredAddress = runCatching {
                runBlocking { deviceRegistry.all().firstOrNull { it.id == startupId }?.peripheralId }
            }.getOrNull()
            // Apply the persisted "Debug logging" preference at the composition root so the low-level
            // client never has to read the UI/prefs layer. Default OFF — see WhoopBleClient.debugLogcat.
            debugLogcat = NoopPrefs.debugLogging(applicationContext)
        }
    }

    /** Reconciles all registered BLE devices, sharing one app-level dial queue. */
    val sourceCoordinator: SourceCoordinator by lazy {
        SourceCoordinator(
            context = applicationContext,
            registry = deviceRegistry,
            repository = repository,
            // #74: reconnect on the PERSISTED family, not the WhoopModel.WHOOP4 default - otherwise a
            // 5/MG WHOOP->WHOOP switch rescans the wrong service and misses the 5/MG direct-bond fast
            // path (status=133 on an OS-bonded strap). Mirrors macOS AppModel.scan() reading the persisted
            // "selectedWhoopModel". Same-strap switches now adopt in place (no reconnect) via the
            // coordinator, so this only fires for a genuinely different WHOOP.
            // #1881: the flag rides the SAME two closures, so it inherits the coordinator's semantics
            // exactly. `stopWhoop` alone was edge-triggered: it dropped the link once and nothing stopped
            // `onBluetoothRadioOn` bringing it straight back — every Bluetooth toggle reached it, and it
            // clears `intentionalDisconnect` before reconnecting. Swift twin: AppModel.wireSourceCoordinator.
            startWhoop = { ble.setWhoopIsActiveDevice(true); ble.connect(persistedWhoopModel()) },
            startRegisteredWhoop = { row ->
                ble.setWhoopIsActiveDevice(true)
                val model = com.noop.protocol.DeviceFamily.forRegistryDevice(row.model, row.brand)
                    ?.let { com.noop.ble.establishedWhoopModel(true, it) } ?: persistedWhoopModel()
                val saved = NoopPrefs.lastDevice(applicationContext)
                if (saved != null && row.peripheralId.equals(saved.first, true)) ble.reconnectToAddress(saved.first, saved.second)
                else ble.connectFromSystem(model)
            },
            stopWhoop = { ble.setWhoopIsActiveDevice(false); ble.disconnect() },
            // Multi-WHOOP (MW-2/MW-3): pin the connection to the active WHOOP's persisted address and
            // re-attribute live samples to it on a WHOOP→WHOOP switch. Both inert on the single-WHOOP
            // path — the coordinator only invokes them for a non-legacy WHOOP / a non-null peripheralId.
            setWhoopPreferredAddress = { addr -> ble.preferredAddress = addr },
            setWhoopActiveDeviceId = { id -> ble.setActiveDeviceId(id) },
            // Generic-HR connect lifecycle → the SAME in-app strap log the user exports, so a
            // "connected but no data" report (issue #421) is no longer blind to the Polar/Wahoo/etc path.
            straplog = { ble.externalLog(it) },
            initialActiveDeviceId = activeDeviceId,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            gattConnections = gattConnections,
            setWhoopFocused = { ble.setWhoopFocused(it) },
            initialWhoopId = whoopStartup.first.takeIf { whoopStartup.second },
            whoopQueueOwner = ble,
            whoopState = ble.state,
            whoopLiveSamples = ble.liveSamples,
            liveSampleBus = liveSampleBus,
            releaseWhoop = { ble.setWhoopIsActiveDevice(false); ble.releaseStrap() },
        )
    }

    /** The WHOOP family last seen advertising, persisted by [WhoopBleClient.persistSelectedModel] under
     *  "noop.selectedWhoopModel" in the shared noop_prefs store. Defaults to [WhoopModel.WHOOP4] when
     *  unset or unparseable (the historical connect() default), so a fresh install is unchanged. Used to
     *  reconnect on the right service after a WHOOP->WHOOP switch (#74). */
    private fun persistedWhoopModel(): WhoopModel = persistedWhoopModelOrNull() ?: WhoopModel.WHOOP4

    /**
     * The persisted family, or null when nothing has been recorded yet.
     *
     * Split from [persistedWhoopModel] because the default it applies, WHOOP4, is indistinguishable
     * from a genuine recorded WHOOP4, and a caller choosing between this and some other source needs to
     * know which it got. `AppViewModel` needs exactly that: a recorded family should beat the remembered
     * pair, while an install that predates this pref must keep falling back to it rather than being
     * silently reset to WHOOP4.
     */
    internal fun persistedWhoopModelOrNull(): WhoopModel? =
        NoopPrefs.of(this).getString("noop.selectedWhoopModel", null)
            ?.let { runCatching { WhoopModel.valueOf(it) }.getOrNull() }

    companion object {
        @Volatile private var instance: NoopApplication? = null

        /** Resolve app-owned UI copy from composable and non-composable presentation helpers alike. */
        fun localizedString(@StringRes id: Int, vararg formatArgs: Any): String {
            val app = checkNotNull(instance) { "NoopApplication is not attached" }
            return if (formatArgs.isEmpty()) app.getString(id) else app.getString(id, *formatArgs)
        }

        /** Quantity-aware twin of [localizedString]: resolves a `<plurals>` for [count] under the active
         *  locale's own plural rules. Same Application-resources path, so it stays locale-aware off the
         *  composition. */
        fun localizedPlural(@PluralsRes id: Int, count: Int, vararg formatArgs: Any): String {
            val app = checkNotNull(instance) { "NoopApplication is not attached" }
            return app.resources.getQuantityString(id, count, *formatArgs)
        }
    }
}
