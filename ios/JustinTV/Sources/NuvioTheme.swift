import SwiftUI

enum NuvioThemePreset: String, CaseIterable, Identifiable {
    case crimson
    case arcticBlue
    case gold
    case jade
    case roseGold
    case violet
    case amber
    case graphite

    var id: String { rawValue }

    var displayName: String {
        switch self {
        case .crimson: return "Đỏ Điện Ảnh"
        case .arcticBlue: return "Xanh Bắc Cực"
        case .gold: return "Vàng Hoàng Kim"
        case .jade: return "Ngọc Lục Bảo"
        case .roseGold: return "Hồng Vàng"
        case .violet: return "Tím Huyền Ảo"
        case .amber: return "Hổ Phách"
        case .graphite: return "Than Chì"
        }
    }

    var basePalette: NuvioPalette {
        switch self {
        case .crimson:
            return NuvioPalette(
                accent: Color(hex: "#E53935"),
                accentSecondary: Color(hex: "#FF5252"),
                gradientColors: [Color(hex: "#FF5252"), Color(hex: "#E53935"), Color(hex: "#B71C1C")],
                onAccent: .white,
                background: Color(hex: "#0D0D0D"),
                surface: Color(hex: "#1A1A1A"),
                surfaceElevated: Color(hex: "#241A1A")
            )
        case .arcticBlue:
            return NuvioPalette(
                accent: Color(hex: "#3185F5"),
                accentSecondary: Color(hex: "#4DE3FF"),
                gradientColors: [Color(hex: "#4DE3FF"), Color(hex: "#3185F5"), Color(hex: "#4D55E8")],
                onAccent: .white,
                background: Color(hex: "#0B0E14"),
                surface: Color(hex: "#141A24"),
                surfaceElevated: Color(hex: "#161E2A")
            )
        case .gold:
            return NuvioPalette(
                accent: Color(hex: "#E8A91C"),
                accentSecondary: Color(hex: "#FFD45C"),
                gradientColors: [Color(hex: "#FFD45C"), Color(hex: "#E8A91C"), Color(hex: "#9A6200")],
                onAccent: Color(hex: "#111111"),
                background: Color(hex: "#0F0E0B"),
                surface: Color(hex: "#1D1A14"),
                surfaceElevated: Color(hex: "#262116")
            )
        case .jade:
            return NuvioPalette(
                accent: Color(hex: "#22D37C"),
                accentSecondary: Color(hex: "#7BF08D"),
                gradientColors: [Color(hex: "#7BF08D"), Color(hex: "#22D37C"), Color(hex: "#0BBF9A")],
                onAccent: Color(hex: "#111111"),
                background: Color(hex: "#0B0F0D"),
                surface: Color(hex: "#141D18"),
                surfaceElevated: Color(hex: "#16251D")
            )
        case .roseGold:
            return NuvioPalette(
                accent: Color(hex: "#EC70A9"),
                accentSecondary: Color(hex: "#FFB37A"),
                gradientColors: [Color(hex: "#B75AFF"), Color(hex: "#EC70A9"), Color(hex: "#FFB37A")],
                onAccent: Color(hex: "#111111"),
                background: Color(hex: "#100C0F"),
                surface: Color(hex: "#1F161D"),
                surfaceElevated: Color(hex: "#281A24")
            )
        case .violet:
            return NuvioPalette(
                accent: Color(hex: "#8E24AA"),
                accentSecondary: Color(hex: "#AB47BC"),
                gradientColors: [Color(hex: "#AB47BC"), Color(hex: "#8E24AA"), Color(hex: "#6A1B9A")],
                onAccent: .white,
                background: Color(hex: "#0D0D0F"),
                surface: Color(hex: "#1A1A1E"),
                surfaceElevated: Color(hex: "#1F1A24")
            )
        case .amber:
            return NuvioPalette(
                accent: Color(hex: "#FB8C00"),
                accentSecondary: Color(hex: "#FFA726"),
                gradientColors: [Color(hex: "#FFA726"), Color(hex: "#FB8C00"), Color(hex: "#EF6C00")],
                onAccent: Color(hex: "#111111"),
                background: Color(hex: "#0D0D0D"),
                surface: Color(hex: "#1A1A1A"),
                surfaceElevated: Color(hex: "#241E16")
            )
        case .graphite:
            return NuvioPalette(
                accent: Color(hex: "#AAB2BE"),
                accentSecondary: Color(hex: "#F3F5F7"),
                gradientColors: [Color(hex: "#F3F5F7"), Color(hex: "#AAB2BE"), Color(hex: "#687381")],
                onAccent: Color(hex: "#111111"),
                background: Color(hex: "#0C0D0F"),
                surface: Color(hex: "#17191D"),
                surfaceElevated: Color(hex: "#20242A")
            )
        }
    }

    func palette(pureBlack: Bool) -> NuvioPalette {
        var p = basePalette
        if pureBlack {
            p.background = .black
        }
        return p
    }
}

struct NuvioPalette {
    let accent: Color
    let accentSecondary: Color
    let gradientColors: [Color]
    let onAccent: Color
    var background: Color
    let surface: Color
    let surfaceElevated: Color
    let borderSubtle: Color = Color.white.opacity(0.09)
    let textSecondary: Color = Color(white: 0.68)

    var accentGradient: LinearGradient {
        LinearGradient(
            colors: gradientColors,
            startPoint: .leading,
            endPoint: .trailing
        )
    }
}

extension Color {
    init(hex: String) {
        let cleaned = hex
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "#", with: "")
        var value: UInt64 = 0
        Scanner(string: cleaned).scanHexInt64(&value)
        let r, g, b: Double
        if cleaned.count == 6 {
            r = Double((value >> 16) & 0xFF) / 255.0
            g = Double((value >> 8) & 0xFF) / 255.0
            b = Double(value & 0xFF) / 255.0
        } else {
            r = 1
            g = 1
            b = 1
        }
        self.init(red: r, green: g, blue: b)
    }
}

// Compatibility facade for existing views that reference JTTheme statically.
enum JTTheme {
    @MainActor static var palette: NuvioPalette { AppSettings.shared.palette }
    static var background: Color { Color(hex: "#0D0D0D") }
    static var surface: Color { Color(hex: "#1A1A1A") }
    static var surfaceElevated: Color { Color(hex: "#241A1A") }
    static var accent: Color { Color(hex: "#E53935") }
    static var textSecondary: Color { Color(white: 0.68) }
}
