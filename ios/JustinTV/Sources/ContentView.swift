import SwiftUI
import UIKit

enum MainTabItem: Int, CaseIterable, Identifiable {
    case home = 0
    case discover = 1
    case search = 2
    case library = 3
    case settings = 4

    var id: Int { rawValue }

    var title: String {
        switch self {
        case .home: return "Trang chủ"
        case .discover: return "Khám phá"
        case .search: return "Tìm kiếm"
        case .library: return "Thư viện"
        case .settings: return "Cài đặt"
        }
    }

    var shortTitle: String {
        switch self {
        case .home: return "Chính"
        case .discover: return "Khám phá"
        case .search: return "Tìm"
        case .library: return "Thư viện"
        case .settings: return "Cài đặt"
        }
    }

    var icon: String {
        switch self {
        case .home: return "house.fill"
        case .discover: return "safari.fill"
        case .search: return "magnifyingglass"
        case .library: return "bookmark.fill"
        case .settings: return "gearshape.fill"
        }
    }
}

struct ContentView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var settings: AppSettings

    @State private var selectedTab: MainTabItem = .home
    @State private var mountedTabs: Set<MainTabItem> = [.home]
    @State private var homePath = NavigationPath()
    @State private var discoverPath = NavigationPath()
    @State private var searchPath = NavigationPath()
    @State private var libraryPath = NavigationPath()
    @State private var settingsPath = NavigationPath()

    private var activePathIsEmpty: Bool {
        switch selectedTab {
        case .home: return homePath.isEmpty
        case .discover: return discoverPath.isEmpty
        case .search: return searchPath.isEmpty
        case .library: return libraryPath.isEmpty
        case .settings: return settingsPath.isEmpty
        }
    }

    var body: some View {
        let palette = settings.palette

        Group {
            if settings.navBarStyle == .floating {
                floatingRoot(palette: palette)
            } else {
                classicRoot(palette: palette)
            }
        }
        .tint(palette.accent)
        .fullScreenCover(
            item: $appState.activePlayer,
            onDismiss: {
                appState.notifyPlaybackOrLibraryChanged()
            }
        ) { req in
            PlayerView(request: req)
                .environmentObject(appState)
                .environmentObject(settings)
        }
        .sheet(item: $appState.availableUpdate) { info in
            UpdateSheetView(info: info) {
                appState.availableUpdate = nil
            }
            .environmentObject(settings)
        }
    }

    private func floatingRoot(palette: NuvioPalette) -> some View {
        ZStack(alignment: .bottom) {
            palette.background.ignoresSafeArea()

            ZStack {
                NavigationStack(path: $homePath) {
                    HomeView()
                }
                .opacity(selectedTab == .home ? 1 : 0)
                .allowsHitTesting(selectedTab == .home)

                NavigationStack(path: $discoverPath) {
                    if mountedTabs.contains(.discover) {
                        DiscoverView()
                    }
                }
                .opacity(selectedTab == .discover ? 1 : 0)
                .allowsHitTesting(selectedTab == .discover)

                NavigationStack(path: $searchPath) {
                    if mountedTabs.contains(.search) {
                        SearchView()
                    }
                }
                .opacity(selectedTab == .search ? 1 : 0)
                .allowsHitTesting(selectedTab == .search)

                NavigationStack(path: $libraryPath) {
                    if mountedTabs.contains(.library) {
                        LibraryView()
                    }
                }
                .opacity(selectedTab == .library ? 1 : 0)
                .allowsHitTesting(selectedTab == .library)

                NavigationStack(path: $settingsPath) {
                    if mountedTabs.contains(.settings) {
                        SettingsView()
                    }
                }
                .opacity(selectedTab == .settings ? 1 : 0)
                .allowsHitTesting(selectedTab == .settings)
            }

            if activePathIsEmpty {
                VStack {
                    Spacer()
                    NuvioFloatingTabBar(selectedTab: $selectedTab, palette: palette)
                        .padding(.horizontal, 14)
                        .padding(.bottom, 8)
                }
                .ignoresSafeArea(.keyboard, edges: .bottom)
                .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
        .animation(.spring(response: 0.34, dampingFraction: 0.84), value: activePathIsEmpty)
        .onChange(of: selectedTab) { tab in
            mountedTabs.insert(tab)
        }
    }

    private func classicRoot(palette: NuvioPalette) -> some View {
        TabView(selection: $selectedTab) {
            NavigationStack(path: $homePath) {
                HomeView()
            }
            .tabItem { Label(MainTabItem.home.title, systemImage: MainTabItem.home.icon) }
            .tag(MainTabItem.home)

            NavigationStack(path: $discoverPath) {
                DiscoverView()
            }
            .tabItem { Label(MainTabItem.discover.title, systemImage: MainTabItem.discover.icon) }
            .tag(MainTabItem.discover)

            NavigationStack(path: $searchPath) {
                SearchView()
            }
            .tabItem { Label(MainTabItem.search.title, systemImage: MainTabItem.search.icon) }
            .tag(MainTabItem.search)

            NavigationStack(path: $libraryPath) {
                LibraryView()
            }
            .tabItem { Label(MainTabItem.library.title, systemImage: MainTabItem.library.icon) }
            .tag(MainTabItem.library)

            NavigationStack(path: $settingsPath) {
                SettingsView()
            }
            .tabItem { Label(MainTabItem.settings.title, systemImage: MainTabItem.settings.icon) }
            .tag(MainTabItem.settings)
        }
        .tint(palette.accent)
    }
}

private struct NuvioFloatingTabBar: View {
    @Binding var selectedTab: MainTabItem
    let palette: NuvioPalette
    @Namespace private var tabHighlight

    var body: some View {
        HStack(spacing: 4) {
            ForEach(MainTabItem.allCases) { tab in
                let isSelected = selectedTab == tab
                Button {
                    if selectedTab != tab {
                        UIImpactFeedbackGenerator(style: .light).impactOccurred()
                        withAnimation(.spring(response: 0.32, dampingFraction: 0.78)) {
                            selectedTab = tab
                        }
                    }
                } label: {
                    VStack(spacing: 3) {
                        Image(systemName: tab.icon)
                            .font(.system(size: 16, weight: isSelected ? .bold : .medium))
                            .scaleEffect(isSelected ? 1.06 : 1.0)
                        Text(tab.shortTitle)
                            .font(.system(size: 10, weight: isSelected ? .semibold : .medium))
                            .lineLimit(1)
                    }
                    .foregroundColor(isSelected ? palette.accent : Color.white.opacity(0.68))
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 8)
                    .background {
                        if isSelected {
                            Capsule()
                                .fill(palette.accent.opacity(0.20))
                                .overlay(
                                    Capsule()
                                        .stroke(palette.accent.opacity(0.32), lineWidth: 0.6)
                                )
                                .matchedGeometryEffect(id: "nuvioTabPill", in: tabHighlight)
                        }
                    }
                }
                .buttonStyle(.plain)
            }
        }
        .padding(.horizontal, 5)
        .padding(.vertical, 5)
        .background(
            ZStack {
                Capsule().fill(.ultraThinMaterial)
                Capsule().fill(palette.surface.opacity(0.76))
            }
        )
        .overlay(
            Capsule()
                .stroke(Color.white.opacity(0.14), lineWidth: 0.8)
        )
        .shadow(color: .black.opacity(0.6), radius: 18, x: 0, y: 10)
    }
}

struct PosterCardView: View {
    @EnvironmentObject private var settings: AppSettings

    let card: MetaCard
    var width: CGFloat? = nil
    var height: CGFloat? = nil
    var fillWidth: Bool = false
    var showProgress: Bool = false

    var body: some View {
        let palette = settings.palette
        let cardW = width ?? settings.posterSize.width
        let cardH = height ?? settings.posterSize.height
        let radius = CGFloat(settings.posterCornerRadius)

        VStack(alignment: .leading, spacing: 6) {
            Group {
                if fillWidth {
                    posterArt(palette: palette, maxPixel: 420)
                        .frame(maxWidth: .infinity)
                        .aspectRatio(2.0 / 3.0, contentMode: .fit)
                } else {
                    posterArt(palette: palette, maxPixel: Int(max(cardW, cardH) * 2.5))
                        .frame(width: cardW, height: cardH)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: radius, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: radius, style: .continuous)
                    .stroke(palette.borderSubtle, lineWidth: 0.7)
            )

            if settings.showPosterTitles {
                if fillWidth {
                    Text(card.name)
                        .font(.caption.weight(.medium))
                        .foregroundColor(.white)
                        .lineLimit(1)
                        .frame(maxWidth: .infinity, alignment: .leading)

                    if let ep = card.episodeLabel, !ep.isEmpty {
                        Text(ep)
                            .font(.caption2)
                            .foregroundColor(palette.textSecondary)
                            .lineLimit(1)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                } else {
                    Text(card.name)
                        .font(.caption.weight(.medium))
                        .foregroundColor(.white)
                        .lineLimit(1)
                        .frame(width: cardW, alignment: .leading)

                    if let ep = card.episodeLabel, !ep.isEmpty {
                        Text(ep)
                            .font(.caption2)
                            .foregroundColor(palette.textSecondary)
                            .lineLimit(1)
                            .frame(width: cardW, alignment: .leading)
                    }
                }
            }
        }
    }

    private func posterArt(palette: NuvioPalette, maxPixel: Int) -> some View {
        ZStack(alignment: .bottomLeading) {
            palette.surface

            CachedAsyncImage(
                url: card.imageURL,
                maxPixelSize: maxPixel,
                isBackdrop: false,
                showErrorIcon: true
            )

            // Subtle top-right IMDb rating badge
            if settings.showRatingBadges, let rating = card.imdbRating, !rating.isEmpty {
                VStack {
                    HStack {
                        Spacer()
                        HStack(spacing: 3) {
                            Image(systemName: "star.fill")
                                .font(.system(size: 8.5, weight: .bold))
                                .foregroundColor(Color(hex: "#FFD45C"))
                            Text(rating)
                                .font(.system(size: 9.5, weight: .bold))
                                .foregroundColor(.white)
                        }
                        .padding(.horizontal, 6)
                        .padding(.vertical, 3)
                        .background(Color.black.opacity(0.68))
                        .clipShape(Capsule())
                    }
                    .padding(6)
                    Spacer()
                }
            }

            if showProgress, let ratio = card.progressRatio, ratio > 0 {
                VStack(spacing: 0) {
                    Spacer()
                    GeometryReader { geo in
                        ZStack(alignment: .leading) {
                            Rectangle().fill(Color.white.opacity(0.24))
                            Rectangle()
                                .fill(palette.accentGradient)
                                .frame(width: geo.size.width * min(max(ratio, 0), 1))
                        }
                    }
                    .frame(height: 3.5)
                }
            }
        }
    }
}

struct Top10PosterCardView: View {
    @EnvironmentObject private var settings: AppSettings
    let card: MetaCard
    let rank: Int

    var body: some View {
        let palette = settings.palette
        let cardW = settings.posterSize.width
        let cardH = settings.posterSize.height
        let radius = CGFloat(settings.posterCornerRadius)
        let rankFontSize: CGFloat = rank >= 10 ? 58 : 74

        ZStack(alignment: .bottomLeading) {
            ZStack(alignment: .bottomLeading) {
                palette.surface

                CachedAsyncImage(
                    url: card.imageURL,
                    maxPixelSize: Int(max(cardW, cardH) * 2.5),
                    isBackdrop: false,
                    showErrorIcon: true
                )

                if settings.showRatingBadges, let rating = card.imdbRating, !rating.isEmpty {
                    VStack {
                        HStack {
                            Spacer()
                            HStack(spacing: 2.5) {
                                Image(systemName: "star.fill")
                                    .font(.system(size: 8, weight: .bold))
                                    .foregroundColor(Color(hex: "#FFD45C"))
                                Text(rating)
                                    .font(.system(size: 9, weight: .bold))
                                    .foregroundColor(.white)
                            }
                            .padding(.horizontal, 5.5)
                            .padding(.vertical, 2.5)
                            .background(Color.black.opacity(0.7))
                            .clipShape(Capsule())
                        }
                        .padding(6)
                        Spacer()
                    }
                }
            }
            .frame(width: cardW, height: cardH)
            .clipShape(RoundedRectangle(cornerRadius: radius, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: radius, style: .continuous)
                    .stroke(palette.borderSubtle, lineWidth: 0.7)
            )
            .padding(.leading, rank >= 10 ? 28 : 22)

            // Netflix-inspired bold rank numeral anchored bottom-left
            Text("\(rank)")
                .font(.system(size: rankFontSize, weight: .black, design: .rounded))
                .foregroundColor(palette.background)
                .shadow(color: .white.opacity(0.92), radius: 0, x: 1.5, y: 0)
                .shadow(color: .white.opacity(0.92), radius: 0, x: -1.5, y: 0)
                .shadow(color: .white.opacity(0.92), radius: 0, x: 0, y: 1.5)
                .shadow(color: .white.opacity(0.92), radius: 0, x: 0, y: -1.5)
                .shadow(color: .black.opacity(0.9), radius: 8, x: 2, y: 2)
                .offset(x: -2, y: 10)
        }
        .padding(.leading, 4)
        .padding(.bottom, 14)
    }
}

struct LandscapeContinueCardView: View {
    @EnvironmentObject private var settings: AppSettings
    let card: MetaCard
    var width: CGFloat = 232
    var height: CGFloat = 132

    var body: some View {
        let palette = settings.palette
        let radius = CGFloat(min(settings.posterCornerRadius + 2, 18))

        ZStack(alignment: .bottomLeading) {
            RoundedRectangle(cornerRadius: radius, style: .continuous)
                .fill(palette.surface)
                .frame(width: width, height: height)

            CachedAsyncImage(
                url: card.backdropURL ?? card.imageURL,
                maxPixelSize: 640,
                isBackdrop: true,
                showErrorIcon: true
            )
            .frame(width: width, height: height)
            .clipped()

            LinearGradient(
                colors: [.black.opacity(0.18), .clear, .black.opacity(0.84)],
                startPoint: .top,
                endPoint: .bottom
            )
            .frame(width: width, height: height)

            VStack(alignment: .leading, spacing: 0) {
                HStack(alignment: .top) {
                    if let ep = card.episodeLabel, !ep.isEmpty {
                        Text(ep)
                            .font(.system(size: 10, weight: .bold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 7)
                            .padding(.vertical, 3.5)
                            .background(Color.black.opacity(0.65))
                            .clipShape(Capsule())
                    }
                    Spacer()
                    Image(systemName: "play.fill")
                        .font(.system(size: 10, weight: .bold))
                        .foregroundColor(.white)
                        .frame(width: 26, height: 26)
                        .background(.ultraThinMaterial)
                        .background(Color.black.opacity(0.4))
                        .clipShape(Circle())
                        .overlay(Circle().stroke(Color.white.opacity(0.25), lineWidth: 0.7))
                }
                .padding(8)

                Spacer()

                Text(card.name)
                    .font(.caption.weight(.semibold))
                    .foregroundColor(.white)
                    .lineLimit(1)
                    .padding(.horizontal, 10)
                    .padding(.bottom, 7)

                if let ratio = card.progressRatio, ratio > 0 {
                    GeometryReader { geo in
                        ZStack(alignment: .leading) {
                            Rectangle().fill(Color.white.opacity(0.24))
                            Rectangle()
                                .fill(palette.accentGradient)
                                .frame(width: geo.size.width * min(max(ratio, 0), 1))
                        }
                    }
                    .frame(height: 3.5)
                }
            }
            .frame(width: width, height: height)
        }
        .clipShape(RoundedRectangle(cornerRadius: radius, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: radius, style: .continuous)
                .stroke(palette.borderSubtle, lineWidth: 0.8)
        )
    }
}

struct UpdateSheetView: View {
    @EnvironmentObject private var settings: AppSettings
    let info: AppUpdateInfo
    let onDismiss: () -> Void
    @Environment(\.openURL) private var openURL

    var body: some View {
        let palette = settings.palette

        NavigationStack {
            VStack(alignment: .leading, spacing: 16) {
                HStack(spacing: 12) {
                    Image(systemName: "arrow.down.circle.fill")
                        .font(.system(size: 40))
                        .foregroundColor(palette.accent)
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Có bản cập nhật mới")
                            .font(.headline)
                        Text("Justin TV v\(info.version) · \(AppUpdateChecker.formattedSize(info.sizeBytes))")
                            .font(.subheadline)
                            .foregroundColor(palette.textSecondary)
                    }
                }

                ScrollView {
                    Text(info.notes.isEmpty ? "Cải thiện độ ổn định và tính năng mới." : info.notes)
                        .font(.callout)
                        .foregroundColor(.white.opacity(0.9))
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .padding()
                .background(palette.surface)
                .clipShape(RoundedRectangle(cornerRadius: 12))

                Button {
                    openURL(info.downloadURL)
                } label: {
                    Label("Tải IPA v\(info.version)", systemImage: "arrow.down.to.line")
                        .font(.headline)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                        .foregroundColor(palette.onAccent)
                        .background(palette.accentGradient)
                        .clipShape(RoundedRectangle(cornerRadius: 14))
                }

                Button {
                    AppUpdateChecker.markSkipped(info.version)
                    onDismiss()
                } label: {
                    Text("Bỏ qua phiên bản này")
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 8)
                }
                .foregroundColor(palette.textSecondary)
            }
            .padding()
            .background(palette.background.ignoresSafeArea())
            .navigationTitle("Cập nhật Justin TV")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Đóng") { onDismiss() }
                }
            }
        }
        .presentationDetents([.medium])
    }
}
