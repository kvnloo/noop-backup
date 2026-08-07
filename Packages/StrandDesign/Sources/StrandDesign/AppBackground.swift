import SwiftUI

// MARK: - App Background
//
// The single full-screen backdrop behind every screen. Replaces the old day-cycle background
// systems (LiquidSky's twinkling sky, SceneScreenBackground's hour-picked illustrations,
// TimeOfDayBackground's night stars/moon) — all of which read the system clock and repainted
// themselves as the day went on. This is deliberately the opposite: no clock, no TimelineView,
// no per-frame cost, and the same look every time, morning or night.
//
// Light: a soft pink / purple / baby-blue gradient mesh, full-bleed. Dark: unchanged flat
// `surfaceBase`, so dark mode's look is untouched.

public struct AppBackground: View {
    @Environment(\.colorScheme) private var scheme

    public init() {}

    public var body: some View {
        Group {
            if scheme == .light {
                MeshBackgroundLight()
            } else {
                StrandPalette.surfaceBase
            }
        }
        .ignoresSafeArea()
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

/// A static pink/purple/baby-blue gradient mesh: several large, soft-edged colour blobs layered over
/// a pale canvas so they blend into one continuous field rather than a single vignette. Pure geometry —
/// no animation, no time-of-day input, so it never changes between renders.
private struct MeshBackgroundLight: View {
    var body: some View {
        GeometryReader { geo in
            let w = geo.size.width
            let h = geo.size.height
            let span = max(w, h)
            ZStack {
                Color(hex: "#FBFAFC") // pale neutral canvas so the blob seams never show raw white

                blob(hex: "#F7D9EC", at: UnitPoint(x: 0.06, y: 0.04), radius: span * 0.78) // pink — top-left
                blob(hex: "#DCD1F5", at: UnitPoint(x: 0.94, y: 0.08), radius: span * 0.72) // purple — top-right
                blob(hex: "#CDE7F6", at: UnitPoint(x: 0.08, y: 0.98), radius: span * 0.80) // baby blue — bottom-left
                blob(hex: "#E7D6F2", at: UnitPoint(x: 0.92, y: 0.94), radius: span * 0.74) // lilac — bottom-right
                blob(hex: "#F0E3F4", at: UnitPoint(x: 0.50, y: 0.46), radius: span * 0.55) // soft centre wash
            }
            .frame(width: w, height: h)
        }
    }

    @ViewBuilder
    private func blob(hex: String, at point: UnitPoint, radius: CGFloat) -> some View {
        RadialGradient(
            colors: [Color(hex: hex).opacity(0.85), Color(hex: hex).opacity(0)],
            center: point, startRadius: 0, endRadius: radius
        )
    }
}

#if DEBUG
#Preview("App Background — light") {
    ZStack {
        AppBackground()
        Text("88")
            .font(.system(size: 60, weight: .bold, design: .rounded))
            .foregroundStyle(StrandPalette.textPrimary)
    }
    .frame(width: 380, height: 760)
    .preferredColorScheme(.light)
}

#Preview("App Background — dark") {
    ZStack {
        AppBackground()
        Text("88")
            .font(.system(size: 60, weight: .bold, design: .rounded))
            .foregroundStyle(StrandPalette.textPrimary)
    }
    .frame(width: 380, height: 760)
    .preferredColorScheme(.dark)
}
#endif
