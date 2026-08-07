import SwiftUI

// MARK: - Hex Color Helper

public extension Color {
    /// Parse a hex string ("#0B0D12" / "0B0D12" RGB, or "#AARRGGBB"/"RRGGBBAA" RGBA) to sRGB
    /// components in 0...1. Shared by `Color(hex:)` and the dynamic `Color(light:dark:)` provider.
    static func sRGBComponents(hex: String) -> (r: Double, g: Double, b: Double, a: Double) {
        let raw = hex.trimmingCharacters(in: CharacterSet.alphanumerics.inverted)
        var int: UInt64 = 0
        Scanner(string: raw).scanHexInt64(&int)
        switch raw.count {
        case 8: // RRGGBBAA
            return (Double((int >> 24) & 0xFF) / 255.0, Double((int >> 16) & 0xFF) / 255.0,
                    Double((int >> 8) & 0xFF) / 255.0, Double(int & 0xFF) / 255.0)
        default: // RRGGBB (6) and any fallback
            return (Double((int >> 16) & 0xFF) / 255.0, Double((int >> 8) & 0xFF) / 255.0,
                    Double(int & 0xFF) / 255.0, 1.0)
        }
    }

    /// Create a Color from a hex string like "#0B0D12" or "0B0D12" (RGB) or "#AARRGGBB" / "RRGGBBAA".
    /// Supported lengths: 6 (RGB), 8 (RGBA).
    init(hex: String) {
        let c = Color.sRGBComponents(hex: hex)
        self.init(.sRGB, red: c.r, green: c.g, blue: c.b, opacity: c.a)
    }

    /// A colour that resolves to `light` or `dark` (both hex strings) per the active appearance.
    /// Backed by a `UIColor`/`NSColor` dynamic provider, so a single token automatically re-resolves
    /// at every one of its call sites when the colour scheme flips — no per-view environment plumbing.
    /// This is the whole light-theme strategy: only the token definitions change, never the call sites.
    init(light: String, dark: String) {
        #if os(watchOS)
        // watchOS has no UITraitCollection / dynamic-provider UIColor, and our watch app is effectively
        // always dark, so a token resolves straight to its dark hex. No per-scheme plumbing on the wrist.
        self.init(hex: dark)
        #elseif canImport(UIKit)
        self.init(UIColor { trait in
            let c = Color.sRGBComponents(hex: trait.userInterfaceStyle == .dark ? dark : light)
            return UIColor(red: CGFloat(c.r), green: CGFloat(c.g), blue: CGFloat(c.b), alpha: CGFloat(c.a))
        })
        #elseif canImport(AppKit)
        self.init(nsColor: NSColor(name: nil) { appearance in
            let isDark = appearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua
            let c = Color.sRGBComponents(hex: isDark ? dark : light)
            return NSColor(srgbRed: CGFloat(c.r), green: CGFloat(c.g), blue: CGFloat(c.b), alpha: CGFloat(c.a))
        })
        #else
        self.init(hex: dark)
        #endif
    }
}

// MARK: - Strand Palette
//
// The "Ink & Bloom" re-skin: a strictly black/white/gray structural base (surfaces, text, the
// titanium ramp) carrying a single violet → purple → fuchsia → pink accent system for every
// domain (Charge, Effort, Rest, Stress, HR zones, status). Hue walks one continuous path —
// cooler/violet reads calm or "good", warmer/pink reads hot or urgent — and every ramp shifts
// lightness in step with hue, since pink/purple/violet sit close together for red-green
// colorblind viewers and hue alone isn't a reliable signal at this end of the wheel.
//
// PUBLIC API IS FROZEN: every property name below is depended on by screens across
// macOS / iOS, so the names never change — only the VALUES were re-themed (still called "gold"
// and "titanium" in code for that reason). New Titanium & Gold tokens (gold ramp, titanium ramp,
// gradients) are ADDED at the end of the type; nothing existing was removed or renamed.

public enum StrandPalette {

    // MARK: Surfaces — black canvas, tinted frosted cards
    // Background is a near-black (NOT pure black); cards float just above it. A whisper of cool
    // violet in the undertone keeps the neutral feeling chosen rather than default.
    public static let surfaceBase    = Color(light: "#FAF9FB", dark: "#0E0C11")
    public static let surfaceRaised  = Color(light: "#FFFFFF", dark: "#1B171F") // card & list-row fill
    public static let surfaceOverlay = Color(light: "#FFFFFF", dark: "#221D27") // popovers / sheets / tooltips
    public static let surfaceInset   = Color(light: "#F0EEF3", dark: "#191520") // wells / chart insets / segmented track
    public static let hairline       = Color(light: "#E4E0EA", dark: "#2C2733") // soft 1px border (stronger on light for card edges)
    public static let hairlineStrong = Color(light: "#D3CCDC", dark: "#3B3444") // hover / emphasis border

    // MARK: Text — near-black ink on paper / near-white on black
    public static let textPrimary    = Color(light: "#14111A", dark: "#F7F5F9")
    public static let textSecondary  = Color(light: "#4A4553", dark: "#C9C3D1")
    public static let textTertiary   = Color(light: "#85808D", dark: "#8B8594")

    // MARK: Glow — ambient bloom behind heroes / charts (additive on dark; faint wash on light)
    public static let glowAmbient    = Color(light: "#F3E4F0", dark: "#2C1230")

    // MARK: Accent — chrome anchor (links, selection, focus, generic accent). A vivid fuchsia on
    // both schemes, the boldest statement in the system — deeper on light for contrast against
    // white, brighter on dark for contrast against near-black.
    public static let accent         = Color(light: "#A21CAF", dark: "#E879F9")
    public static let accentHover    = Color(light: "#86198F", dark: "#F0ABFC")
    public static let accentMuted    = Color(light: "#FAE8FF", dark: "#3B0764") // selected-row tint
    /// Focus ring color.
    public static let focusRing      = Color(light: "#C026D3", dark: "#E879F9")
    /// Opacity for dimmed/disabled sections (shared so screens don't invent their own value).
    public static let disabledOpacity: Double = 0.45

    // MARK: - Chart style (data-viz colour mode) — Titanium or Classic
    //
    // Set from `@AppStorage(ChartStyle.storageKey)` at the app root. The DATA-RAMP accessors below
    // (recoveryStops, strainStops, hrZones, sleepStageColor, stress gradient, status, metric, and the
    // DomainTheme worlds) branch on this. Classic now mirrors Titanium's pink/purple values 1:1 — the
    // old red→green throwback scale can't exist inside a pink/purple-only system — but the switch and
    // its plumbing are kept as-is since ChartStyle is still a public, persisted setting call sites read.
    // Chrome (surfaces, text, accent) is never touched.
    public static var chartStyle: ChartStyle = .titanium
    @inline(__always) static var isClassic: Bool { chartStyle == .classic }

    // MARK: Classic ramps — mirrors the Titanium values below 1:1 (see chartStyle note above).
    static let cRecovery000 = Color(light: "#BE185D", dark: "#EC4899")
    static let cRecovery030 = Color(light: "#DB2777", dark: "#F472B6")
    static let cRecovery055 = Color(light: "#C026D3", dark: "#E879F9")
    static let cRecovery078 = Color(light: "#9333EA", dark: "#C084FC")
    static let cRecovery100 = Color(light: "#7C3AED", dark: "#A78BFA")
    static let cRecoveryStops: [Gradient.Stop] = [
        .init(color: cRecovery000, location: 0.00), .init(color: cRecovery030, location: 0.30),
        .init(color: cRecovery055, location: 0.55), .init(color: cRecovery078, location: 0.78),
        .init(color: cRecovery100, location: 1.00),
    ]
    static let cStrain000 = Color(light: "#4C1D95", dark: "#6D28D9")
    static let cStrain033 = Color(light: "#6D28D9", dark: "#8B5CF6")
    static let cStrain066 = Color(light: "#9333EA", dark: "#C084FC")
    static let cStrain100 = Color(light: "#C026D3", dark: "#F0ABFC")
    static let cStrainStops: [Gradient.Stop] = [
        .init(color: cStrain000, location: 0.00), .init(color: cStrain033, location: 0.33),
        .init(color: cStrain066, location: 0.66), .init(color: cStrain100, location: 1.00),
    ]
    static let cSleepAwake = Color(light: "#B4A8C4", dark: "#D6CBE3")
    static let cSleepLight = Color(light: "#A855F7", dark: "#D8B4FE")
    static let cSleepDeep  = Color(light: "#5B21B6", dark: "#7C3AED")
    static let cSleepREM   = Color(light: "#C026D3", dark: "#E879F9")
    static let cZone1 = Color(light: "#A78BFA", dark: "#C4B5FD")
    static let cZone2 = Color(light: "#A855F7", dark: "#C084FC")
    static let cZone3 = Color(light: "#C026D3", dark: "#E879F9")
    static let cZone4 = Color(light: "#DB2777", dark: "#F472B6")
    static let cZone5 = Color(light: "#9D174D", dark: "#EC4899")
    static let cStressStops: [Gradient.Stop] = [
        .init(color: Color(light: "#8B5CF6", dark: "#C4B5FD"), location: 0.0),
        .init(color: Color(light: "#C026D3", dark: "#E879F9"), location: 0.5),
        .init(color: Color(light: "#BE185D", dark: "#EC4899"), location: 1.0),
    ]

    // MARK: Recovery / Charge gradient — the fuchsia "Charge" colour world.
    // Pink at depleted sweeping through fuchsia and purple to a calm violet peak — hue AND
    // lightness both shift stop to stop, so the ramp stays legible even where hue alone is hard
    // to tell apart.
    // 0.00 pink → 0.30 rose → 0.55 fuchsia → 0.78 purple → 1.00 violet.
    public static let recovery000 = Color(light: "#BE185D", dark: "#EC4899") // depleted
    public static let recovery030 = Color(light: "#DB2777", dark: "#F472B6") // low
    public static let recovery055 = Color(light: "#C026D3", dark: "#E879F9") // moderate
    public static let recovery078 = Color(light: "#9333EA", dark: "#C084FC") // primed
    public static let recovery100 = Color(light: "#7C3AED", dark: "#A78BFA") // peak

    /// Ordered gradient stops for the recovery scale (Titanium pink→violet ramp, or Classic, which mirrors it).
    public static var recoveryStops: [Gradient.Stop] {
        isClassic ? cRecoveryStops : [
            .init(color: recovery000, location: 0.00),
            .init(color: recovery030, location: 0.30),
            .init(color: recovery055, location: 0.55),
            .init(color: recovery078, location: 0.78),
            .init(color: recovery100, location: 1.00),
        ]
    }

    /// The signature recovery gradient (pink → violet, or Classic, which mirrors it).
    public static var recoveryGradient: Gradient { Gradient(stops: recoveryStops) }

    // MARK: Strain / Effort ramp — the violet "Effort" colour world.
    // Deep violet → mid violet/purple → bright purple → fuchsia peak: kept off pink entirely so
    // Effort never reads as the same domain as Charge at a glance.
    public static let strain000 = Color(light: "#4C1D95", dark: "#6D28D9") // deep
    public static let strain033 = Color(light: "#6D28D9", dark: "#8B5CF6") // low-mid
    public static let strain066 = Color(light: "#9333EA", dark: "#C084FC") // high-mid
    public static let strain100 = Color(light: "#C026D3", dark: "#F0ABFC") // peak

    public static var strainStops: [Gradient.Stop] {
        isClassic ? cStrainStops : [
            .init(color: strain000, location: 0.00),
            .init(color: strain033, location: 0.33),
            .init(color: strain066, location: 0.66),
            .init(color: strain100, location: 1.00),
        ]
    }

    /// The strain gradient (violet → fuchsia, or Classic, which mirrors it).
    public static var strainGradient: Gradient { Gradient(stops: strainStops) }

    // MARK: Sleep stages — muted lavender awake, deepening through violet; REM the vivid outlier.
    public static var sleepAwake: Color { isClassic ? cSleepAwake : Color(light: "#B4A8C4", dark: "#D6CBE3") }
    public static var sleepLight: Color { isClassic ? cSleepLight : Color(light: "#A855F7", dark: "#D8B4FE") }
    public static var sleepDeep:  Color { isClassic ? cSleepDeep  : Color(light: "#5B21B6", dark: "#7C3AED") }
    public static var sleepREM:   Color { isClassic ? cSleepREM   : Color(light: "#C026D3", dark: "#E879F9") }

    // MARK: HR zones — cool violet (resting) climbing to warm pink (max), or the Classic mirror.
    public static var zone1: Color { isClassic ? cZone1 : Color(light: "#A78BFA", dark: "#C4B5FD") }
    public static var zone2: Color { isClassic ? cZone2 : Color(light: "#A855F7", dark: "#C084FC") }
    public static var zone3: Color { isClassic ? cZone3 : Color(light: "#C026D3", dark: "#E879F9") }
    public static var zone4: Color { isClassic ? cZone4 : Color(light: "#DB2777", dark: "#F472B6") }
    public static var zone5: Color { isClassic ? cZone5 : Color(light: "#9D174D", dark: "#EC4899") }

    /// HR zones indexed 1...5; index 0 mirrors zone1 for convenience.
    public static var hrZones: [Color] { [zone1, zone1, zone2, zone3, zone4, zone5] }

    // MARK: Status — violet = good, fuchsia = caution, hot pink = critical. No red/green shorthand
    // survives inside a pink/purple-only system; this hierarchy is real but learned, not instant.
    public static var statusPositive: Color { isClassic ? Color(light: "#6D28D9", dark: "#A78BFA") : Color(light: "#6D28D9", dark: "#A78BFA") }
    public static var statusWarning:  Color { isClassic ? Color(light: "#A21CAF", dark: "#E879F9") : Color(light: "#A21CAF", dark: "#E879F9") }
    public static var statusCritical: Color { isClassic ? Color(light: "#BE185D", dark: "#EC4899") : Color(light: "#BE185D", dark: "#EC4899") }

    // MARK: Per-metric accents — HRV / SpO₂ / energy / risk, each a distinct pink/purple hue so
    // they stay individually identifiable. Classic mirrors Titanium (see chartStyle note above).
    public static var metricCyan:   Color { isClassic ? Color(light: "#8B5CF6", dark: "#C4B5FD") : Color(light: "#8B5CF6", dark: "#C4B5FD") }
    public static var metricPurple: Color { isClassic ? Color(light: "#9333EA", dark: "#D8B4FE") : Color(light: "#9333EA", dark: "#D8B4FE") }
    public static var metricAmber:  Color { isClassic ? Color(light: "#DB2777", dark: "#F9A8D4") : Color(light: "#DB2777", dark: "#F9A8D4") }
    public static var metricRose:   Color { isClassic ? Color(light: "#BE185D", dark: "#EC4899") : Color(light: "#BE185D", dark: "#EC4899") }

    // MARK: - Titanium & Gold domain "colour worlds" (NEW)
    //
    // Each daily score owns a two-stop accent gradient (deep → bright) plus a glow. These drive
    // the layered gauges, frosted-card tints and scenic heroes. Charge owns fuchsia; Effort stays
    // violet-only; Rest is deliberately the most desaturated, grayed-lavender domain; Stress arcs
    // calm-violet → fuchsia → alarmed-pink.

    // Classic mirrors Titanium 1:1 for every domain below (see chartStyle note above), so the
    // ternaries stay purely structural now. The gauge ARC itself samples the recovery/strain/stress
    // STOPS above, unaffected by these.

    /// Charge (recovery) — fuchsia world.
    public static var chargeColor: Color  { isClassic ? Color(light: "#C026D3", dark: "#E879F9") : Color(light: "#C026D3", dark: "#E879F9") }
    public static var chargeDeep: Color    { isClassic ? Color(light: "#86198F", dark: "#C026D3") : Color(light: "#86198F", dark: "#C026D3") }
    public static var chargeBright: Color  { isClassic ? Color(light: "#F472B6", dark: "#F9A8D4") : Color(light: "#F472B6", dark: "#F9A8D4") }
    public static var chargeGlow: Color    { isClassic ? Color(light: "#C026D3", dark: "#E879F9") : Color(light: "#C026D3", dark: "#E879F9") }
    /// Diagonal accent pair for the Charge card wash + gauge stroke (deep → bright).
    public static var chargeGradient: Gradient { Gradient(colors: [chargeDeep, chargeBright]) }

    /// Effort (strain) — violet world.
    public static var effortColor: Color   { isClassic ? Color(light: "#7C3AED", dark: "#A78BFA") : Color(light: "#7C3AED", dark: "#A78BFA") }
    public static var effortDeep: Color    { isClassic ? Color(light: "#5B21B6", dark: "#7C3AED") : Color(light: "#5B21B6", dark: "#7C3AED") }
    public static var effortBright: Color  { isClassic ? Color(light: "#C084FC", dark: "#D8B4FE") : Color(light: "#C084FC", dark: "#D8B4FE") }
    public static var effortGlow: Color    { isClassic ? Color(light: "#7C3AED", dark: "#A78BFA") : Color(light: "#7C3AED", dark: "#A78BFA") }
    public static var effortGradient: Gradient { Gradient(colors: [effortDeep, effortBright]) }

    /// Rest (sleep) — the quietest domain: muted, grayed lavender.
    public static var restColor: Color     { isClassic ? Color(light: "#7C6E94", dark: "#A79BC0") : Color(light: "#7C6E94", dark: "#A79BC0") }
    public static var restDeep: Color      { isClassic ? Color(light: "#5B21B6", dark: "#7C3AED") : Color(light: "#5B21B6", dark: "#7C3AED") }
    public static var restBright: Color    { isClassic ? Color(light: "#C084FC", dark: "#D8B4FE") : Color(light: "#C084FC", dark: "#D8B4FE") }
    public static var restGlow: Color      { isClassic ? Color(light: "#A855F7", dark: "#C084FC") : Color(light: "#A855F7", dark: "#C084FC") }
    public static var restGradient: Gradient { Gradient(colors: [restDeep, restBright]) }

    /// Stress — calm violet → fuchsia → alarmed pink.
    public static var stressColor: Color   { isClassic ? Color(light: "#C026D3", dark: "#E879F9") : Color(light: "#C026D3", dark: "#E879F9") }
    public static var stressDeep: Color    { isClassic ? Color(light: "#8B5CF6", dark: "#C4B5FD") : Color(light: "#8B5CF6", dark: "#C4B5FD") }
    public static var stressBright: Color  { isClassic ? Color(light: "#BE185D", dark: "#EC4899") : Color(light: "#BE185D", dark: "#EC4899") }
    public static var stressGlow: Color    { isClassic ? Color(light: "#C026D3", dark: "#E879F9") : Color(light: "#C026D3", dark: "#E879F9") }
    /// 3-stop gauge ramp: calm → balanced → high.
    public static var stressGradient: Gradient { Gradient(colors: [stressDeep, stressColor, stressBright]) }

    // MARK: Scenic background (NEW) — detail-screen hero gradient + starfield. Soft plum atmosphere.
    /// Radial canvas: lit center → deep edge. Used by `ScenicHeroBackground`.
    public static let scenicCenter     = Color(light: "#FBF0FA", dark: "#1D1626")
    public static let scenicEdge       = Color(light: "#F0DFF0", dark: "#100C16")
    /// Star tint for the scenic starfield (very faint on light; the hero suppresses stars there).
    public static let scenicStar       = Color(light: "#DCC6E0", dark: "#C9C3D1")

    /// Frosted-card tint endpoints (white→blush on light; the accent wash sits over them).
    public static let cardFillTop      = Color(light: "#FFFFFF", dark: "#241A30")
    public static let cardFillBottom   = Color(light: "#FBF3FA", dark: "#140D1C")

    // MARK: - Titanium & Gold core tokens (NEW)
    //
    // The signature fuchsia ramp (buttons, ring fills, FAB, active chrome) and the neutral
    // titanium ramp (tiles, avatars, icon plates). Same names + hexes on Android so
    // Apple and Android match byte-for-byte.

    /// Brand accent — primary. FILLS stay bright (dark text on them is legible in both schemes);
    /// only a hair deeper on light so the fill doesn't wash out against white.
    public static let gold          = Color(light: "#A21CAF", dark: "#E879F9")
    /// Accent highlight / hover.
    public static let goldLight     = Color(light: "#E879F9", dark: "#F0ABFC")
    /// Accent low stop.
    public static let goldDeep      = Color(light: "#86198F", dark: "#C026D3")
    /// White — text / icons placed ON accent surfaces (scheme-invariant; accent fills stay accent).
    public static let goldDeepText  = Color(hex: "#FFFFFF")
    /// The bright core dot at a gauge arc tip / sparkline head. White reads as a highlight on the dark
    /// canvas; on light it would vanish into the white card, so it flips to a deep ink that reads as a
    /// crisp centre on the (deepened) coloured tip bead.
    public static let tipCore       = Color(light: "#1A1420", dark: "#FFFFFF")
    /// High-vis signal — sparing emphasis (badges / alerts); the most saturated pink in the system.
    public static let signalYellow  = Color(light: "#DB2777", dark: "#F9A8D4")
    /// 135–155° accent ramp for buttons, ring fills, FAB (light → mid → deep).
    public static let goldGradient  = Gradient(colors: [goldLight, gold, goldDeep])

    /// Brushed-titanium ramp (top highlight → mid body → low → deep) for tiles, avatars and icon plates.
    /// Shifted to a MID-grey ramp on light so brushed-metal tiles stay visible against white cards.
    public static let titaniumTop   = Color(light: "#EDEAF0", dark: "#F1EEF5")
    public static let titaniumMid   = Color(light: "#C9C2D1", dark: "#D2CBDA")
    public static let titaniumLow   = Color(light: "#A79FB0", dark: "#A39AAD")
    public static let titaniumDeep  = Color(hex: "#5C5566")
    /// 150° titanium ramp for tiles / avatars / icon plates.
    public static let titaniumGradient = Gradient(colors: [titaniumTop, titaniumMid, titaniumLow, titaniumDeep])

    // MARK: - Sampling helpers

    /// Sample the recovery gradient (pink → violet) at a recovery score 0...100.
    /// Returns the exact interpolated color used everywhere recovery is tinted.
    public static func recoveryColor(_ score: Double) -> Color {
        sample(stops: recoveryStops, at: score / 100.0)
    }

    /// Sample the strain ("Effort") gradient at a value on NOOP's 0...100 Effort scale.
    public static func strainColor(_ strain: Double) -> Color {
        sample(stops: strainStops, at: strain / 100.0)
    }

    /// Effort tint sampled by a 0...1 fraction (e.g. value/scaleMax), spreading the full violet→fuchsia
    /// ramp. Prefer this for gauge tips / value-tinted accents so a high Effort reads as bright fuchsia
    /// rather than deep violet. `strainColor(_:)` stays for callers holding a 0...100 value.
    public static func effortTint(fraction: Double) -> Color {
        sample(stops: strainStops, at: min(max(fraction, 0), 1))
    }

    /// The state word for a recovery score, per spec §9.3.
    /// DEPLETED · LOW · MODERATE · PRIMED · PEAK
    public static func recoveryState(_ score: Double) -> String {
        switch score {
        case ..<25:  return String(localized: "DEPLETED", bundle: .module)
        case ..<50:  return String(localized: "LOW", bundle: .module)
        case ..<70:  return String(localized: "MODERATE", bundle: .module)
        case ..<88:  return String(localized: "PRIMED", bundle: .module)
        default:     return String(localized: "PEAK", bundle: .module)
        }
    }

    /// HR-zone color for a 0...5 zone index (clamped).
    public static func hrZoneColor(_ zone: Int) -> Color {
        let z = max(1, min(5, zone))
        return hrZones[z]
    }

    /// Color for a sleep stage by canonical name (awake/light/deep/rem).
    public static func sleepStageColor(_ stage: SleepStage) -> Color {
        switch stage {
        case .awake: return sleepAwake
        case .light: return sleepLight
        case .deep:  return sleepDeep
        case .rem:   return sleepREM
        }
    }

    // MARK: - Linear gradient stop interpolation

    /// Interpolate a set of gradient stops at a normalized position 0...1.
    /// Clamps out-of-range positions to the end stops.
    public static func sample(stops: [Gradient.Stop], at position: Double) -> Color {
        guard let first = stops.first else { return .clear }
        guard stops.count > 1 else { return first.color }
        let t = min(max(position, 0.0), 1.0)

        // Find the bracketing pair.
        var lower = stops[0]
        var upper = stops[stops.count - 1]
        for i in 0..<(stops.count - 1) {
            let a = stops[i]
            let b = stops[i + 1]
            if t >= a.location && t <= b.location {
                lower = a
                upper = b
                break
            }
        }
        let span = upper.location - lower.location
        let localT = span > 0 ? (t - lower.location) / span : 0
        return interpolate(lower.color, upper.color, localT)
    }

    /// Linear-interpolate two colors in sRGB space.
    static func interpolate(_ a: Color, _ b: Color, _ t: Double) -> Color {
        let ca = ColorComponentCache.components(of: a)
        let cb = ColorComponentCache.components(of: b)
        let tt = min(max(t, 0.0), 1.0)
        return Color(
            .sRGB,
            red:   ca.r + (cb.r - ca.r) * tt,
            green: ca.g + (cb.g - ca.g) * tt,
            blue:  ca.b + (cb.b - ca.b) * tt,
            opacity: ca.a + (cb.a - ca.a) * tt
        )
    }
}

// MARK: - Resolved-component memo cache
//
// PERF: `interpolate(_:_:_:)` is the leaf of ALL gradient sampling — every sparkline point, every pip
// segment, every gauge tip, every heat-strip cell calls `sample(stops:at:)` → `interpolate`, which used
// to build a fresh UIColor/NSColor and run `getRed()` on BOTH endpoints on every single call. The stop
// colours are a tiny fixed set of static `let`s, so resolving them over and over dominated the draw.
//
// This memoizes the resolved sRGB components per Color. Crucially the cache is keyed on the CURRENT
// resolved appearance as well as the Color, because the palette tokens are dynamic `Color(light:dark:)`
// providers that resolve to DIFFERENT components per light/dark — so a bare Color key would return a
// stale, wrong-scheme value after an appearance flip. Including the appearance token in the key makes
// the cache miss (and re-resolve) exactly when the scheme changes, so the output stays byte-identical to
// calling `rgbaComponents` directly. Bounded so a pathological caller can't grow it without limit.
enum ColorComponentCache {
    private static var store: [Key: (r: Double, g: Double, b: Double, a: Double)] = [:]
    private static let lock = NSLock()

    private struct Key: Hashable {
        let color: Color
        let appearance: Int
    }

    /// A small integer identifying the current resolved appearance (light vs dark), matching the trait
    /// that `UIColor(color)` / `NSColor(color)` resolves against at this call site.
    private static var appearanceToken: Int {
        #if os(watchOS)
        // No UITraitCollection on watchOS; the watch app is always dark, so the cache key is constant.
        return 1
        #elseif canImport(UIKit)
        return UITraitCollection.current.userInterfaceStyle == .dark ? 1 : 0
        #elseif canImport(AppKit)
        let match = NSAppearance.currentDrawing().bestMatch(from: [.aqua, .darkAqua])
        return match == .darkAqua ? 1 : 0
        #else
        return 0
        #endif
    }

    static func components(of color: Color) -> (r: Double, g: Double, b: Double, a: Double) {
        let key = Key(color: color, appearance: appearanceToken)
        lock.lock()
        if let hit = store[key] {
            lock.unlock()
            return hit
        }
        lock.unlock()
        let resolved = color.rgbaComponents
        lock.lock()
        // Cap the cache so an adversarial stream of unique colours can't grow it unboundedly; the real
        // working set is the handful of static palette stops, so this ceiling is never hit in practice.
        if store.count > 512 { store.removeAll(keepingCapacity: true) }
        store[key] = resolved
        lock.unlock()
        return resolved
    }
}

// MARK: - Sleep stage enum (shared with Hypnogram)

public enum SleepStage: String, CaseIterable, Sendable {
    case awake
    case light
    case deep
    case rem

    /// Display label.
    public var label: String {
        switch self {
        case .awake: return String(localized: "Awake", bundle: .module)
        case .light: return String(localized: "Light", bundle: .module)
        case .deep:  return String(localized: "Deep", bundle: .module)
        case .rem:   return "REM"
        }
    }

    /// Vertical band order (top = awake, bottom = deep) for hypnogram layout.
    public var bandRank: Int {
        switch self {
        case .awake: return 0
        case .rem:   return 1
        case .light: return 2
        case .deep:  return 3
        }
    }
}

// MARK: - Color component extraction

extension Color {
    /// Resolve to sRGB RGBA components in 0...1. Works on macOS 13+ via platform color bridge.
    var rgbaComponents: (r: Double, g: Double, b: Double, a: Double) {
        #if canImport(AppKit)
        let ns = NSColor(self).usingColorSpace(.sRGB) ?? NSColor(self)
        var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
        ns.getRed(&r, green: &g, blue: &b, alpha: &a)
        return (Double(r), Double(g), Double(b), Double(a))
        #elseif canImport(UIKit)
        let ui = UIColor(self)
        var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
        ui.getRed(&r, green: &g, blue: &b, alpha: &a)
        return (Double(r), Double(g), Double(b), Double(a))
        #else
        return (0, 0, 0, 1)
        #endif
    }
}

#if DEBUG
#Preview("Palette") {
    ScrollView {
        VStack(alignment: .leading, spacing: 24) {
            swatchRow("Surfaces", [
                ("base", StrandPalette.surfaceBase),
                ("raised", StrandPalette.surfaceRaised),
                ("overlay", StrandPalette.surfaceOverlay),
                ("inset", StrandPalette.surfaceInset),
                ("hairline", StrandPalette.hairline),
                ("hairline.strong", StrandPalette.hairlineStrong),
            ])
            swatchRow("Text", [
                ("primary", StrandPalette.textPrimary),
                ("secondary", StrandPalette.textSecondary),
                ("tertiary", StrandPalette.textTertiary),
            ])
            swatchRow("Accent", [
                ("accent", StrandPalette.accent),
                ("hover", StrandPalette.accentHover),
                ("muted", StrandPalette.accentMuted),
            ])
            swatchRow("Gold", [
                ("gold", StrandPalette.gold),
                ("light", StrandPalette.goldLight),
                ("deep", StrandPalette.goldDeep),
                ("deepText", StrandPalette.goldDeepText),
                ("signal", StrandPalette.signalYellow),
            ])
            swatchRow("Titanium", [
                ("top", StrandPalette.titaniumTop),
                ("mid", StrandPalette.titaniumMid),
                ("low", StrandPalette.titaniumLow),
                ("deep", StrandPalette.titaniumDeep),
            ])
            VStack(alignment: .leading, spacing: 8) {
                Text("RECOVERY GRADIENT").font(.caption).foregroundStyle(StrandPalette.textTertiary)
                LinearGradient(gradient: StrandPalette.recoveryGradient, startPoint: .leading, endPoint: .trailing)
                    .frame(height: 36).clipShape(RoundedRectangle(cornerRadius: 8))
            }
            VStack(alignment: .leading, spacing: 8) {
                Text("STRAIN RAMP").font(.caption).foregroundStyle(StrandPalette.textTertiary)
                LinearGradient(gradient: StrandPalette.strainGradient, startPoint: .leading, endPoint: .trailing)
                    .frame(height: 36).clipShape(RoundedRectangle(cornerRadius: 8))
            }
            swatchRow("Sleep stages", [
                ("awake", StrandPalette.sleepAwake),
                ("light", StrandPalette.sleepLight),
                ("deep", StrandPalette.sleepDeep),
                ("REM", StrandPalette.sleepREM),
            ])
            swatchRow("HR zones", [
                ("Z1", StrandPalette.zone1), ("Z2", StrandPalette.zone2),
                ("Z3", StrandPalette.zone3), ("Z4", StrandPalette.zone4),
                ("Z5", StrandPalette.zone5),
            ])
        }
        .padding(24)
    }
    .frame(width: 520, height: 760)
    .background(StrandPalette.surfaceBase)
    .preferredColorScheme(.dark)
}

@ViewBuilder
private func swatchRow(_ title: String, _ items: [(String, Color)]) -> some View {
    VStack(alignment: .leading, spacing: 8) {
        Text(title.uppercased())
            .font(.caption)
            .foregroundStyle(StrandPalette.textTertiary)
        HStack(spacing: 10) {
            ForEach(items, id: \.0) { name, color in
                VStack(spacing: 6) {
                    RoundedRectangle(cornerRadius: 8)
                        .fill(color)
                        .frame(width: 64, height: 48)
                        .overlay(RoundedRectangle(cornerRadius: 8).stroke(StrandPalette.hairline, lineWidth: 1))
                    Text(name).font(.system(size: 9)).foregroundStyle(StrandPalette.textSecondary)
                }
            }
        }
    }
}
#endif
