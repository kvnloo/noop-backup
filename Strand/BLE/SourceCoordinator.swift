import Foundation
import Combine
import WhoopStore

/// Runs exactly ONE device's live BLE at a time, driven by `DeviceRegistry.activeDeviceId`.
///
/// WHOOP-FIRST, ZERO REGRESSION
/// ----------------------------
/// This coordinator is a deliberate **NO-OP for the single-WHOOP user** (one row, id "my-whoop",
/// `peripheralId` nil, no other device). That is the default state and EVERY state where no second
/// device is paired: WHOOP is active, `setPreferredPeripheral(nil)` keeps "connect to the first WHOOP
/// found", the WHOOP's deviceId stays "my-whoop", and the existing WHOOP flow (`BLEManager` via
/// `AppModel.scan(...)`) runs exactly as it does today. On a plain launch with one WHOOP it issues NO
/// scan, NO disconnect, NO re-point — the only side effect is one `setPreferredPeripheral(nil)`, which
/// is the BLEManager default and a no-op there.
///
/// It only ever *acts* beyond that when the registry has more than the seeded WHOOP:
///
///   • switching TO the Apple Watch → leave the BLE world untouched (HealthKit owns that path).
///   • switching WHOOP → a DIFFERENT WHOOP → tear down the current WHOOP link, set its preferred
///     peripheral + active deviceId to the new WHOOP, and reconnect.
///
/// It never imports or references `BLEManager`: the WHOOP start/stop AND the WHOOP targeting hooks
/// (preferred peripheral, active deviceId) are injected closures from the app model, so the two BLE
/// flows stay fully decoupled. The one input it observes off the BLE engine —
/// `connectedPeripheralUUID` — arrives as a plain publisher, not the manager itself.
@MainActor
final class SourceCoordinator: ObservableObject {

    // MARK: - Dependencies

    private let registry: DeviceRegistry
    private let live: LiveState
    /// Resolves the shared on-device store for the strap persist closure (opened lazily by the app's
    /// `Repository`, matching the existing async store lifecycle — we never force it open early).
    private let storeHandle: () async -> WhoopStore?
    /// Re-trigger WHOOP's EXISTING scan/connect entry point (e.g. `AppModel.scan()` → `BLEManager.connect`).
    private let startWhoop: () -> Void
    /// Pause WHOOP via its EXISTING teardown (e.g. `AppModel.disconnect()` → `BLEManager.disconnect`).
    private let stopWhoop: () -> Void
    /// Pin the WHOOP connection to a specific strap (nil = first WHOOP found = single-WHOOP default).
    /// Wraps `BLEManager.setPreferredPeripheral`. Called only on a WHOOP transition.
    private let setWhoopPreferredPeripheral: (String?) -> Void
    /// Re-point which device id live WHOOP samples store under. Wraps `BLEManager.setActiveDeviceId`.
    /// Called only when the active WHOOP is NOT the seeded "my-whoop" — the legacy path never invokes it.
    private let setWhoopActiveDeviceId: (String) -> Void
    /// The most-recently-connected WHOOP peripheral's uuid, from `BLEManager.$connectedPeripheralUUID`.
    private let connectedPeripheralUUID: AnyPublisher<String?, Never>
    /// Diagnostic sink wired at the composition root (`AppModel`) to the SAME strap log `BLEManager`
    /// writes to (`live.append(log:)`).
    private let straplog: (String) -> Void

    // MARK: - State

    /// The WHOOP device id we're currently pointed at, set the first time WHOOP becomes active and on
    /// every WHOOP→WHOOP re-point. nil until the first WHOOP activation is handled. Lets us tell "same
    /// WHOOP, no change" (no churn) from "a DIFFERENT WHOOP became active" (re-point + reconnect).
    private var activeWhoopId: String?
    /// The uuid of the strap the WHOOP link is CURRENTLY connected to (from `connectedPeripheralUUID`).
    /// Lets a WHOOP→WHOOP make-active adopt IN PLACE when the newly-activated row is the same physical
    /// strap (#74 keep): a stop/start churn there would drop the live link and reconnect via scan. Cleared
    /// on disconnect (nil uuid).
    private var connectedWhoopUuid: String?

    private var cancellables = Set<AnyCancellable>()

    // MARK: - Init

    /// - Parameters:
    ///   - registry: the Phase 1A device registry; `activeDeviceId` drives every transition.
    ///   - live: the shared `LiveState` the Live UI observes (fed by whichever source is running).
    ///   - storeHandle: resolves the shared `WhoopStore` for the strap persist closure.
    ///   - startWhoop: WHOOP's existing scan entry point (injected so we never touch `BLEManager`).
    ///   - stopWhoop: WHOOP's existing disconnect (injected for the same reason).
    ///   - setWhoopPreferredPeripheral: pin the WHOOP scan to one strap (nil = first found).
    ///   - setWhoopActiveDeviceId: re-point which id WHOOP samples store under (multi-WHOOP only).
    ///   - connectedPeripheralUUID: the BLE engine's last-connected WHOOP uuid, for identity adoption.
    ///   - straplog: connect-lifecycle diagnostics for the isolated `StandardHRSource`, wired to the same
    ///     strap log `BLEManager` uses (issue #421). Defaults to no-op so existing call sites compile.
    init(registry: DeviceRegistry,
         live: LiveState,
         storeHandle: @escaping () async -> WhoopStore?,
         startWhoop: @escaping () -> Void,
         stopWhoop: @escaping () -> Void,
         setWhoopPreferredPeripheral: @escaping (String?) -> Void,
         setWhoopActiveDeviceId: @escaping (String) -> Void,
         connectedPeripheralUUID: AnyPublisher<String?, Never>,
         straplog: @escaping (String) -> Void = { _ in }) {
        self.registry = registry
        self.live = live
        self.storeHandle = storeHandle
        self.startWhoop = startWhoop
        self.stopWhoop = stopWhoop
        self.setWhoopPreferredPeripheral = setWhoopPreferredPeripheral
        self.setWhoopActiveDeviceId = setWhoopActiveDeviceId
        self.connectedPeripheralUUID = connectedPeripheralUUID
        self.straplog = straplog
    }

    // MARK: - Wiring

    /// Begin observing `registry.activeDeviceId` AND the BLE engine's connected-peripheral uuid.
    /// `removeDuplicates()` collapses redundant emissions; the first activeDeviceId (WHOOP on a normal
    /// launch) is handled by `activeDeviceChanged` and, for the single WHOOP, does nothing but set the
    /// default preferred peripheral (nil) — no scan/disconnect churn. The connected-uuid sink drives
    /// first-connect identity adoption.
    func start() {
        registry.$activeDeviceId
            .removeDuplicates()
            .sink { [weak self] id in self?.activeDeviceChanged(to: id) }
            .store(in: &cancellables)

        connectedPeripheralUUID
            .removeDuplicates()
            .sink { [weak self] uuid in self?.connectedPeripheralChanged(to: uuid) }
            .store(in: &cancellables)
    }

    // MARK: - Transitions

    /// Resolve the device for `id` and reconcile which live source is running. Idempotent and guarded
    /// against redundant churn:
    ///   • An Apple Watch (`.liveAppleWatch`) → a HealthKit pseudo-device, NOT a BLE peripheral. Hand it
    ///     to the HealthKit-backed path and DO NOTHING to the BLE world (no scan/connect, and crucially
    ///     no `stopWhoop()`: the watch must never tear down a live WHOOP link).
    ///   • A WHOOP, same one we're already on (incl. the single-WHOOP first launch) → DO NOTHING new.
    ///   • A DIFFERENT WHOOP → re-point the WHOOP connection (preferred peripheral + deviceId) + reconnect.
    func activeDeviceChanged(to id: String) {
        // The Apple Watch is a HealthKit source with `peripheralId: nil` (see `AppleWatchDevice`): there is
        // no BLE peripheral to connect, and the M1 live read happens entirely in `HealthKitBridge`'s
        // observers + sync, off this BLE coordinator.
        if sourceKind(for: id) == .liveAppleWatch {
            switchToAppleWatch(id: id)
            return
        }

        switchToWhoop(id: id)
    }

    /// Active device is the Apple Watch (a `.liveAppleWatch` HealthKit pseudo-device). It has no BLE
    /// peripheral, so this coordinator owns NONE of its data path: `HealthKitBridge` already streams it
    /// via HealthKit observers + background delivery and persists under the `apple-health` source. The
    /// one thing we MUST do here is leave the BLE world alone: do NOT `stopWhoop()` (a HealthKit device
    /// can't be allowed to drop a live WHOOP link) and do NOT start any BLE source. The WHOOP, if it was
    /// active, is deliberately untouched.
    private func switchToAppleWatch(id _: String) {
        // No `stopWhoop()`, no BLE scan/connect: the watch lives entirely in HealthKitBridge.
    }

    /// Active device is a WHOOP (`id`). Two sub-cases, both churn-guarded:
    ///   • We were already on this exact WHOOP → pure no-op (the dormant default; the single-WHOOP
    ///     launch lands here and touches nothing but the initial preferred-peripheral).
    ///   • We were on a DIFFERENT WHOOP → drop that WHOOP link and reconnect to this one.
    private func switchToWhoop(id: String) {
        // Already streaming this exact WHOOP → nothing to do.
        if activeWhoopId == id { return }

        let peripheralId = peripheralId(for: id)

        if activeWhoopId == nil {
            // First WHOOP activation of the session (the normal launch path). Set the targeting so the
            // existing WHOOP flow — already kicked off elsewhere on launch — uses it. For the single
            // seeded "my-whoop" (peripheralId nil, id "my-whoop") this is setPreferredPeripheral(nil)
            // and NO setActiveDeviceId / NO scan / NO disconnect: byte-for-byte today's behaviour.
            pointWhoop(at: id, peripheralId: peripheralId)
        } else if let peripheralId, peripheralId.caseInsensitiveCompare(connectedWhoopUuid ?? "") == .orderedSame {
            // WHOOP → the SAME physical strap (make-active on the row we're already connected to): adopt IN
            // PLACE. A stop/start churn here would drop the #74-kept live link and force a scan reconnect.
            // Just re-point the targeting so samples land under this id; the connection is untouched.
            pointWhoop(at: id, peripheralId: peripheralId)
        } else {
            // WHOOP → a DIFFERENT WHOOP: drop the current link, re-point, and reconnect.
            stopWhoop()
            pointWhoop(at: id, peripheralId: peripheralId)
            startWhoop()
        }
    }

    /// Apply the WHOOP targeting for the now-active WHOOP `id`. Always sets the preferred peripheral
    /// (nil for the legacy "my-whoop" → connect to any WHOOP, unchanged). Re-points the sample deviceId
    /// ONLY for a non-legacy WHOOP — the seeded "my-whoop" keeps the bootstrap-set id, so the single-
    /// WHOOP path never calls `setActiveDeviceId`. Records `activeWhoopId` for future change detection.
    private func pointWhoop(at id: String, peripheralId: String?) {
        setWhoopPreferredPeripheral(peripheralId)
        if id != "my-whoop" {
            setWhoopActiveDeviceId(id)
        }
        activeWhoopId = id
    }

    // MARK: - Identity adoption

    /// The BLE engine connected to a WHOOP peripheral (`uuid`). Persist that stable identity onto the
    /// CURRENTLY ACTIVE device when it's a WHOOP and hasn't adopted one yet — so the legacy "my-whoop"
    /// learns its strap's id on first connect, and a freshly-paired WHOOP confirms its identity.
    ///
    /// Guards (so this never corrupts the registry):
    ///   • nil uuid (a disconnect/never-connected republish) → ignore.
    ///   • the active device is NOT a WHOOP (the Apple Watch is active) → ignore; this connection isn't ours.
    ///   • the active WHOOP already has a DIFFERENT non-nil peripheralId → a different strap connected:
    ///     - normally LOG it and do NOT clobber the stored identity (`didConnect` publishes pre-bond, so
    ///       `encryptedBond` is false — could be a transient/other strap; mis-mapping it would be wrong).
    ///     - BUT when this republish lands with `encryptedBond == true`, it's the BLEManager #52 stale-pin
    ///       handoff confirming a genuine bond on the live working strap (the only path that republishes
    ///       `connectedPeripheralUUID` post-bond). The stored pin is dead (it refused the bond N× in a row);
    ///       RE-ADOPT the working strap so we stop looping on the strap that won't bond. See #52.
    ///   • it already matches → nothing to write.
    private func connectedPeripheralChanged(to uuid: String?) {
        // Track the live strap's uuid for the WHOOP->WHOOP adopt-in-place skip (#74). nil is a
        // disconnect/never-connected republish: clear it so a later make-active can't wrongly match a stale
        // link, then fall through to the existing ignore.
        connectedWhoopUuid = uuid
        guard let uuid else { return }

        let activeId = registry.activeDeviceId
        guard isWhoop(activeId),
              let device = registry.devices.first(where: { $0.id == activeId }) else { return }

        switch device.peripheralId {
        case .none:
            // First connect for this WHOOP row → adopt the strap's stable identity.
            registry.setPeripheralId(activeId, peripheralId: uuid)
        case .some(uuid):
            break                               // already adopted this exact strap → nothing to do
        case .some(let existing):
            // A DIFFERENT strap connected under this WHOOP row. Re-adopt ONLY when this is the #52 stale-pin
            // handoff — i.e. the engine is genuinely encrypted-bonded to the strap whose id just arrived.
            // BLEManager only republishes `connectedPeripheralUUID` with `encryptedBond` true as that vetted
            // handoff (after the pinned strap refused the bond N× while this one bonded); an ordinary
            // pre-bond `didConnect` publish always carries `encryptedBond == false`, so the protective
            // "don't clobber" path below is preserved for every normal/transient different-strap connect.
            if live.encryptedBond {
                live.append(log: "Multi-WHOOP (#52): active device \(activeId) was pinned to strap \(existing) which refused to bond — re-adopting the working strap \(uuid).")
                registry.setPeripheralId(activeId, peripheralId: uuid)
            } else {
                live.append(log: "Multi-WHOOP: active device \(activeId) is registered to strap \(existing) but \(uuid) connected — not overwriting.")
            }
        }
    }

    // MARK: - Lookups / classification

    /// The stored `peripheralId` for a device id, if the registry knows it. nil for the legacy
    /// "my-whoop" until it adopts one (→ connect to any WHOOP, unchanged) and for an unknown id.
    private func peripheralId(for id: String) -> String? {
        registry.devices.first(where: { $0.id == id })?.peripheralId
    }

    /// The registered `sourceKind` for a device id, or nil if the registry doesn't know it. Used to
    /// tell the Apple Watch's `.liveAppleWatch` pseudo-device apart from a WHOOP.
    private func sourceKind(for id: String) -> SourceKind? {
        registry.devices.first(where: { $0.id == id })?.sourceKind
    }

    /// Classify a device id as WHOOP vs anything else. WHOOP if the id is the canonical
    /// "my-whoop", or the registry row's `brand` is "WHOOP" (case-insensitive). Unknown ids default
    /// to WHOOP so the coordinator stays dormant rather than ever stealing the WHOOP's BLE.
    private func isWhoop(_ id: String) -> Bool {
        if id == "my-whoop" { return true }
        guard let device = registry.devices.first(where: { $0.id == id }) else { return true }
        return Self.isWhoop(device)
    }

    /// A device is WHOOP when its brand is "WHOOP" (the seeded `my-whoop` row's brand).
    static func isWhoop(_ device: PairedDevice) -> Bool {
        device.id == "my-whoop" || device.brand.caseInsensitiveCompare("WHOOP") == .orderedSame
    }
}
