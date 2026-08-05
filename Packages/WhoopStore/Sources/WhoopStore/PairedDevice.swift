import Foundation

/// A device the user has paired. `id` is the same string used as `deviceId` in every sample table's
/// `(deviceId, ts)` key — so a device's raw samples are already isolated by id, with no per-row source
/// column needed. The existing WHOOP keeps id "my-whoop" (no sample migration).
public struct PairedDevice: Equatable, Sendable, Identifiable {
    public let id: String                 // == deviceId in sample tables; e.g. "my-whoop"
    public var brand: String              // "WHOOP", "Apple"
    public var model: String              // "WHOOP 4.0", "Apple Watch"
    public var nickname: String?          // user-renamable; nil → show brand+model
    public var peripheralId: String?      // CBPeripheral.identifier.uuidString (iOS/Mac); nil until adopted
    public var sourceKind: SourceKind
    public var capabilities: Set<Metric>
    public var status: DeviceStatus
    public var addedAt: Int               // unix seconds
    public var lastSeenAt: Int

    public init(id: String, brand: String, model: String, nickname: String? = nil,
                peripheralId: String? = nil,
                sourceKind: SourceKind, capabilities: Set<Metric>, status: DeviceStatus,
                addedAt: Int, lastSeenAt: Int) {
        self.id = id; self.brand = brand; self.model = model; self.nickname = nickname
        self.peripheralId = peripheralId
        self.sourceKind = sourceKind; self.capabilities = capabilities; self.status = status
        self.addedAt = addedAt; self.lastSeenAt = lastSeenAt
    }

    /// A user nickname wins; otherwise "Brand Model" — but collapse to just the model when it already
    /// carries the brand (so a WHOOP whose model is also "WHOOP" reads "WHOOP", not "WHOOP WHOOP", and a
    /// future "WHOOP 4.0" model reads "WHOOP 4.0").
    public var displayName: String {
        if let nickname { return nickname }
        if model.isEmpty || model == brand { return brand }
        if model.localizedCaseInsensitiveContains(brand) { return model }
        return "\(brand) \(model)"
    }
}

public enum DeviceStatus: String, Sendable, CaseIterable { case active, paired, archived }

public enum SourceKind: String, Sendable, CaseIterable {
    case liveBLE, historyBLE, cloudImport, fileImport
    /// Apple Watch streamed via HealthKit (live HealthKit observer + background delivery). Additive:
    /// only the Apple Watch device registration writes it.
    case liveAppleWatch
}

/// Canonical metric a source can provide. Drives capability-aware UI + the day-owner resolver.
public enum Metric: String, Sendable, CaseIterable, Codable {
    case hr, hrv, spo2, skinTemp, steps, sleep, strainLoad
}
