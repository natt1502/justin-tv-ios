import SwiftUI

enum SettingsRoute: String, Hashable, Identifiable, CaseIterable {
    case account
    case appearance
    case player
    case videoAudio
    case subtitles
    case streamsAddons
    case system

    var id: String { rawValue }

    var title: String {
        switch self {
        case .account: return "Tài khoản & Đồng bộ"
        case .appearance: return "Giao diện & Chủ đề"
        case .player: return "Trình phát & Cử chỉ"
        case .videoAudio: return "Video, HDR & Âm thanh"
        case .subtitles: return "Phụ đề & Song ngữ"
        case .streamsAddons: return "Nguồn phát & Add-ons"
        case .system: return "Hệ thống, Cache & Cập nhật"
        }
    }

    var subtitle: String {
        switch self {
        case .account: return "Stremio Auth, đồng bộ thư viện & tiến độ"
        case .appearance: return "8 chủ đề Justin, OLED, thanh nổi, cỡ poster"
        case .player: return "Bước tua, giữ 2x, vuốt sáng/âm lượng, tự bỏ qua"
        case .videoAudio: return "VideoToolbox, HDR Tone Map, EQ, tăng âm lượng"
        case .subtitles: return "Auto Dual Sub, dịch AI ngữ cảnh, cỡ chữ, độ trễ sync"
        case .streamsAddons: return "Auto Best Match, chất lượng ưu tiên, Add-ons"
        case .system: return "Ngôn ngữ app, xóa cache, phiên bản, AltStore"
        }
    }

    var icon: String {
        switch self {
        case .account: return "person.crop.circle.fill"
        case .appearance: return "paintpalette.fill"
        case .player: return "play.circle.fill"
        case .videoAudio: return "sparkles.tv.fill"
        case .subtitles: return "captions.bubble.fill"
        case .streamsAddons: return "puzzlepiece.extension.fill"
        case .system: return "gearshape.2.fill"
        }
    }

    var badgeColor: Color {
        switch self {
        case .account: return Color(hex: "#3185F5")
        case .appearance: return Color(hex: "#EC70A9")
        case .player: return Color(hex: "#E53935")
        case .videoAudio: return Color(hex: "#8E24AA")
        case .subtitles: return Color(hex: "#E8A91C")
        case .streamsAddons: return Color(hex: "#22D37C")
        case .system: return Color(hex: "#78909C")
        }
    }

    var keywords: String {
        switch self {
        case .account: return "tài khoản stremio đăng nhập đồng bộ auth email mật khẩu"
        case .appearance: return "giao diện màu theme chủ đề oled thanh nổi tabbar poster hero bo góc"
        case .player: return "trình phát player cử chỉ tua skip intro outro tập tiếp theo tốc độ 2x xoay ngang"
        case .videoAudio: return "video hdr videotoolbox deband eq sáng tương phản âm thanh volume delay"
        case .subtitles: return "phụ đề subtitle song ngữ dual sub ai dịch màu cỡ chữ vị trí delay sync"
        case .streamsAddons: return "nguồn stream direct hls torrent seed infuse vlc outplayer addon manifest"
        case .system: return "hệ thống ngôn ngữ cache bộ nhớ xóa reset phiên bản cập nhật update altstore sidestore"
        }
    }
}

struct SettingsView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var settings: AppSettings
    @State private var searchText = ""

    private var bottomPad: CGFloat {
        settings.navBarStyle == .floating ? 104 : 28
    }

    private func matches(_ route: SettingsRoute) -> Bool {
        let q = searchText.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if q.isEmpty { return true }
        return route.title.lowercased().contains(q)
            || route.subtitle.lowercased().contains(q)
            || route.keywords.lowercased().contains(q)
    }

    var body: some View {
        let palette = settings.palette

        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 18) {
                // Custom always-visible filter bar (reliable inside floatingRoot ZStack)
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass")
                        .font(.caption.weight(.semibold))
                        .foregroundColor(palette.textSecondary)
                    TextField("Tìm cài đặt (màu sắc, HDR, phụ đề...)", text: $searchText)
                        .font(.subheadline)
                        .foregroundColor(.white)
                        .autocorrectionDisabled()
                    if !searchText.isEmpty {
                        Button {
                            searchText = ""
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .foregroundColor(palette.textSecondary)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 9)
                .background(palette.surface)
                .overlay(RoundedRectangle(cornerRadius: 12).stroke(palette.borderSubtle, lineWidth: 0.7))
                .clipShape(RoundedRectangle(cornerRadius: 12))

                let hasMatches = SettingsRoute.allCases.contains { matches($0) }
                if !hasMatches {
                    VStack(spacing: 10) {
                        Image(systemName: "magnifyingglass")
                            .font(.largeTitle)
                            .foregroundColor(palette.textSecondary.opacity(0.6))
                        Text("Không tìm thấy mục cài đặt cho \"\(searchText)\"")
                            .font(.callout)
                            .foregroundColor(palette.textSecondary)
                            .multilineTextAlignment(.center)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 48)
                } else {
                    // Top account card (Justin profile header)
                    NavigationLink(value: SettingsRoute.account) {
                        accountHeaderCard(palette: palette)
                    }
                    .buttonStyle(.plain)

                    // Group 1: Personalize
                    settingsGroup(title: "CÁ NHÂN HÓA", routes: [.appearance], palette: palette)

                    // Group 2: Playback
                    settingsGroup(title: "PHÁT PHIM & HÌNH ẢNH", routes: [.player, .videoAudio, .subtitles], palette: palette)

                    // Group 3: Content & Add-ons
                    settingsGroup(title: "NGUỒN PHÁT & HỆ THỐNG", routes: [.streamsAddons, .system], palette: palette)
                }

                // Footer version stamp
                HStack {
                    Spacer()
                    Text("Justin TV iOS v\(AppUpdateChecker.currentVersion) · Rust Core + MPVKit (MoltenVK)")
                        .font(.caption2)
                        .foregroundColor(palette.textSecondary.opacity(0.7))
                    Spacer()
                }
                .padding(.top, 4)
            }
            .padding(.horizontal, 16)
            .padding(.top, 8)
            .padding(.bottom, bottomPad)
        }
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Cài đặt")
        .navigationDestination(for: SettingsRoute.self) { route in
            switch route {
            case .account: AccountSettingsPage()
            case .appearance: AppearanceSettingsPage()
            case .player: PlayerSettingsPage()
            case .videoAudio: VideoAudioSettingsPage()
            case .subtitles: SubtitleAppearancePage()
            case .streamsAddons: StreamsAddonsSettingsPage()
            case .system: SystemStorageSettingsPage()
            }
        }
    }

    private func accountHeaderCard(palette: NuvioPalette) -> some View {
        HStack(spacing: 14) {
            ZStack {
                Circle()
                    .fill(palette.accentGradient)
                    .frame(width: 50, height: 50)
                Image(systemName: appState.authStatus.loggedIn ? "person.fill.checkmark" : "person.fill")
                    .font(.title3.weight(.bold))
                    .foregroundColor(palette.onAccent)
            }

            VStack(alignment: .leading, spacing: 3) {
                Text(appState.authStatus.loggedIn ? (appState.authStatus.email ?? "Đã đăng nhập Stremio") : "Chưa đăng nhập Stremio")
                    .font(.subheadline.weight(.bold))
                    .foregroundColor(.white)
                    .lineLimit(1)
                Text(appState.authStatus.loggedIn ? "Đang đồng bộ \(appState.addons.count) add-ons & tiến độ xem" : "Chạm để đăng nhập và đồng bộ thư viện")
                    .font(.caption)
                    .foregroundColor(palette.textSecondary)
                    .lineLimit(1)
            }

            Spacer()

            Image(systemName: "chevron.right")
                .font(.caption.weight(.bold))
                .foregroundColor(palette.textSecondary)
        }
        .padding(14)
        .background(palette.surface)
        .overlay(
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .stroke(palette.borderSubtle, lineWidth: 0.8)
        )
        .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
    }

    @ViewBuilder
    private func settingsGroup(title: String, routes: [SettingsRoute], palette: NuvioPalette) -> some View {
        let filtered = routes.filter { matches($0) }
        if !filtered.isEmpty {
            VStack(alignment: .leading, spacing: 8) {
                Text(title)
                    .font(.caption2.weight(.bold))
                    .foregroundColor(palette.textSecondary)
                    .padding(.leading, 8)

                VStack(spacing: 0) {
                    ForEach(Array(filtered.enumerated()), id: \.element.id) { idx, route in
                        NavigationLink(value: route) {
                            HStack(spacing: 12) {
                                Image(systemName: route.icon)
                                    .font(.system(size: 16, weight: .semibold))
                                    .foregroundColor(.white)
                                    .frame(width: 34, height: 34)
                                    .background(route.badgeColor.opacity(0.88))
                                    .clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous))

                                VStack(alignment: .leading, spacing: 2) {
                                    Text(route.title)
                                        .font(.subheadline.weight(.semibold))
                                        .foregroundColor(.white)
                                    Text(route.subtitle)
                                        .font(.caption2)
                                        .foregroundColor(palette.textSecondary)
                                        .lineLimit(1)
                                }

                                Spacer()

                                if route == .appearance {
                                    Circle()
                                        .fill(palette.accentGradient)
                                        .frame(width: 14, height: 14)
                                }

                                Image(systemName: "chevron.right")
                                    .font(.caption.weight(.bold))
                                    .foregroundColor(palette.textSecondary.opacity(0.75))
                            }
                            .padding(.horizontal, 12)
                            .padding(.vertical, 12)
                        }
                        .buttonStyle(.plain)

                        if idx < filtered.count - 1 {
                            Divider()
                                .background(Color.white.opacity(0.08))
                                .padding(.leading, 58)
                        }
                    }
                }
                .background(palette.surface)
                .overlay(
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .stroke(palette.borderSubtle, lineWidth: 0.7)
                )
                .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
            }
        }
    }
}
