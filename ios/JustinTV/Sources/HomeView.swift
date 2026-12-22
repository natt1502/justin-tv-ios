import SwiftUI

private enum HomeContentFilter: String, CaseIterable, Identifiable {
    case all = "Tất cả"
    case movie = "Phim lẻ"
    case series = "Phim bộ"

    var id: String { rawValue }

    func matches(_ card: MetaCard) -> Bool {
        switch self {
        case .all: return true
        case .movie: return card.type == "movie"
        case .series: return card.type == "series"
        }
    }
}

struct HomeView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var settings: AppSettings
    @State private var heroIndex: Int = 0
    @State private var contentFilter: HomeContentFilter = .all
    @State private var isQuickPlayingHero = false
    @State private var dismissedHomeError = false

    var body: some View {
        let palette = settings.palette
        let bottomPad: CGFloat = settings.navBarStyle == .floating ? 104 : 28

        GeometryReader { geo in
            let screenWidth = geo.size.width

            ZStack(alignment: .top) {
                palette.background.ignoresSafeArea()

                ScrollView(showsIndicators: false) {
                    LazyVStack(alignment: .leading, spacing: 24) {
                        if let home = appState.home {
                            let filteredSpotlight = filterCards(home.spotlight)
                            let heroItems = Array((filteredSpotlight.isEmpty ? home.spotlight : filteredSpotlight).prefix(6))

                            if settings.showHeroCarousel && !heroItems.isEmpty {
                                heroCarousel(items: heroItems, width: screenWidth, palette: palette)
                            } else {
                                Spacer().frame(height: 98)
                            }

                            if let err = appState.homeError, !dismissedHomeError {
                                HStack(spacing: 8) {
                                    Image(systemName: "wifi.exclamationmark")
                                        .font(.caption.weight(.bold))
                                        .foregroundColor(.orange)
                                    Text(err)
                                        .font(.caption)
                                        .foregroundColor(.white.opacity(0.9))
                                        .lineLimit(2)
                                    Spacer()
                                    Button {
                                        dismissedHomeError = true
                                    } label: {
                                        Image(systemName: "xmark")
                                            .font(.caption2.weight(.bold))
                                            .foregroundColor(palette.textSecondary)
                                    }
                                }
                                .padding(.horizontal, 12)
                                .padding(.vertical, 8)
                                .background(palette.surface)
                                .overlay(RoundedRectangle(cornerRadius: 10).stroke(Color.orange.opacity(0.45), lineWidth: 0.8))
                                .clipShape(RoundedRectangle(cornerRadius: 10))
                                .padding(.horizontal, 16)
                            }

                            let continueItems = filterCards(home.continueWatching)
                            if !continueItems.isEmpty {
                                VStack(alignment: .leading, spacing: 12) {
                                    sectionHeader("Tiếp tục xem", palette: palette)
                                    ScrollView(.horizontal, showsIndicators: false) {
                                        LazyHStack(alignment: .top, spacing: 12) {
                                            ForEach(continueItems) { card in
                                                NavigationLink(value: card) {
                                                    if settings.useLandscapeContinueWatching {
                                                        LandscapeContinueCardView(card: card)
                                                    } else {
                                                        PosterCardView(card: card, showProgress: true)
                                                    }
                                                }
                                                .buttonStyle(.plain)
                                                .contextMenu {
                                                    Button {
                                                        Task { await appState.markWatched(card: card) }
                                                    } label: {
                                                        Label("Đánh dấu đã xem", systemImage: "checkmark.circle")
                                                    }
                                                    Button(role: .destructive) {
                                                        Task { await appState.dismissContinueWatching(itemId: card.id) }
                                                    } label: {
                                                        Label("Xóa khỏi Tiếp tục xem", systemImage: "trash")
                                                    }
                                                }
                                            }
                                        }
                                        .padding(.horizontal, 16)
                                    }
                                }
                            }

                            if let myList = home.myList {
                                let filteredList = filterCards(myList)
                                if !filteredList.isEmpty {
                                    cardRow(title: "Danh sách của tôi", items: filteredList, palette: palette)
                                }
                            }

                            if contentFilter != .series && !home.top10Movies.isEmpty {
                                top10Row(title: "Top 10 Phim lẻ", items: home.top10Movies, palette: palette)
                            }

                            if contentFilter != .movie && !home.top10Series.isEmpty {
                                top10Row(title: "Top 10 Phim bộ", items: home.top10Series, palette: palette)
                            }

                            ForEach(home.rows) { row in
                                let rowItems = filterCards(row.items)
                                if !rowItems.isEmpty {
                                    cardRow(title: row.title, items: rowItems, palette: palette)
                                }
                            }
                        } else if appState.isLoadingHome {
                            VStack(spacing: 14) {
                                ProgressView()
                                    .tint(palette.accent)
                                    .scaleEffect(1.25)
                                Text("Đang tải kho phim Justin TV...")
                                    .font(.subheadline)
                                    .foregroundColor(palette.textSecondary)
                            }
                            .frame(maxWidth: .infinity)
                            .padding(.top, 180)
                        } else if let err = appState.homeError {
                            VStack(spacing: 12) {
                                Image(systemName: "wifi.exclamationmark")
                                    .font(.largeTitle)
                                    .foregroundColor(.orange)
                                Text(err)
                                    .font(.callout)
                                    .multilineTextAlignment(.center)
                                    .foregroundColor(palette.textSecondary)
                                Button("Thử lại") {
                                    Task { await appState.refreshHome() }
                                }
                                .buttonStyle(.borderedProminent)
                                .tint(palette.accent)
                            }
                            .padding()
                            .frame(maxWidth: .infinity)
                            .padding(.top, 140)
                        }
                    }
                    .frame(width: screenWidth, alignment: .leading)
                    .padding(.bottom, bottomPad)
                }
                .ignoresSafeArea(edges: settings.showHeroCarousel ? .top : [])
                .refreshable {
                    await appState.refreshHome()
                }

                // Subtle top scrim for floating wordmark + pills legibility
                LinearGradient(
                    colors: [
                        Color.black.opacity(0.72),
                        Color.black.opacity(0.35),
                        .clear
                    ],
                    startPoint: .top,
                    endPoint: .bottom
                )
                .frame(height: 118)
                .allowsHitTesting(false)
                .ignoresSafeArea(edges: .top)

                // Netflix x Nuvio floating top bar
                VStack(alignment: .leading, spacing: 10) {
                    HStack(spacing: 10) {
                        HStack(spacing: 4) {
                            Text("JUSTIN")
                                .font(.system(size: 21, weight: .black, design: .rounded))
                                .foregroundColor(palette.accent)
                            Text("TV")
                                .font(.system(size: 21, weight: .black, design: .rounded))
                                .foregroundColor(.white)
                        }
                        .shadow(color: .black.opacity(0.7), radius: 6, x: 0, y: 2)

                        Spacer()

                        Button {
                            Task { await appState.refreshHome() }
                        } label: {
                            Image(systemName: appState.isLoadingHome ? "hourglass" : "arrow.clockwise")
                                .font(.system(size: 14, weight: .semibold))
                                .foregroundColor(.white)
                                .frame(width: 34, height: 34)
                                .background(.ultraThinMaterial)
                                .background(Color.black.opacity(0.38))
                                .clipShape(Circle())
                                .overlay(Circle().stroke(Color.white.opacity(0.18), lineWidth: 0.7))
                        }
                    }

                    HStack(spacing: 8) {
                        ForEach(HomeContentFilter.allCases) { f in
                            let selected = contentFilter == f
                            Button {
                                UIImpactFeedbackGenerator(style: .light).impactOccurred()
                                withAnimation(.easeInOut(duration: 0.2)) {
                                    contentFilter = f
                                    heroIndex = 0
                                }
                            } label: {
                                Text(f.rawValue)
                                    .font(.system(size: 12, weight: selected ? .bold : .semibold))
                                    .foregroundColor(selected ? .black : .white.opacity(0.92))
                                    .padding(.horizontal, 13)
                                    .padding(.vertical, 6)
                                    .background {
                                        if selected {
                                            Capsule().fill(Color.white)
                                        } else {
                                            Capsule()
                                                .fill(.ultraThinMaterial)
                                                .background(Capsule().fill(Color.black.opacity(0.32)))
                                        }
                                    }
                                    .overlay(
                                        Capsule().stroke(selected ? Color.clear : Color.white.opacity(0.24), lineWidth: 0.7)
                                    )
                            }
                            .buttonStyle(.plain)
                        }
                        Spacer()
                    }
                }
                .padding(.horizontal, 16)
                .padding(.top, 6)
            }
        }
        .toolbar(.hidden, for: .navigationBar)
        .navigationDestination(for: MetaCard.self) { card in
            DetailView(card: card)
        }
        .onChange(of: appState.home?.spotlight.first?.id) { _ in
            guard let topCards = appState.home?.spotlight.prefix(3) else { return }
            let cards = Array(topCards)
            Task.detached(priority: .utility) {
                for c in cards {
                    _ = try? await JustinCoreBridge.shared.call(
                        "detail_prefetch",
                        payload: ["type": c.type, "id": c.id],
                        as: EmptyPayload.self
                    )
                }
            }
        }
    }

    private func filterCards(_ items: [MetaCard]) -> [MetaCard] {
        guard contentFilter != .all else { return items }
        return items.filter { contentFilter.matches($0) }
    }

    private func heroCarousel(items: [MetaCard], width: CGFloat, palette: NuvioPalette) -> some View {
        let heroHeight: CGFloat = min(500, max(380, UIScreen.main.bounds.height * 0.56))
        return ZStack(alignment: .bottom) {
            TabView(selection: $heroIndex) {
                ForEach(Array(items.enumerated()), id: \.element.id) { idx, card in
                    NuvioHeroSlide(
                        card: card,
                        width: width,
                        height: heroHeight,
                        palette: palette,
                        isQuickPlaying: isQuickPlayingHero,
                        isInLibrary: appState.libraryItems.contains(where: { $0.id == card.id }),
                        onPlay: { quickPlayHero(card) },
                        onToggleLibrary: { Task { _ = try? await appState.toggleLibrary(card: card) } }
                    )
                    .tag(idx)
                }
            }
            .tabViewStyle(.page(indexDisplayMode: .never))
            .frame(width: width, height: heroHeight)
            .onChange(of: items.count) { count in
                if heroIndex >= count {
                    heroIndex = max(0, count - 1)
                }
            }

            if items.count > 1 {
                HStack(spacing: 6) {
                    ForEach(0..<items.count, id: \.self) { idx in
                        Capsule()
                            .fill(idx == heroIndex ? palette.accent : Color.white.opacity(0.32))
                            .frame(width: idx == heroIndex ? 22 : 6, height: 5)
                            .animation(.spring(response: 0.28, dampingFraction: 0.8), value: heroIndex)
                    }
                }
                .padding(.bottom, 10)
            }
        }
        .frame(width: width, height: heroHeight)
        .clipped()
    }

    private func sectionHeader(_ title: String, palette: NuvioPalette) -> some View {
        HStack(spacing: 8) {
            RoundedRectangle(cornerRadius: 2)
                .fill(palette.accentGradient)
                .frame(width: 3.5, height: 16)
            Text(title)
                .font(.headline.weight(.bold))
                .foregroundColor(.white)
            Spacer()
        }
        .padding(.horizontal, 16)
    }

    private func quickPlayHero(_ card: MetaCard) {
        guard !isQuickPlayingHero else { return }
        isQuickPlayingHero = true
        Task {
            defer { isQuickPlayingHero = false }
            guard let detail = try? await JustinCoreBridge.shared.call(
                "detail_load",
                payload: ["type": card.type, "id": card.id, "force": false],
                as: MetaDetail.self
            ) else { return }
            let vid: String
            let title: String
            if let r = detail.resume, !r.videoId.isEmpty {
                vid = r.videoId
                title = detail.name
            } else if let first = detail.episodes.first {
                vid = first.id
                title = "\(detail.name) • S\(first.season)E\(first.episode)"
            } else {
                vid = detail.id
                title = detail.name
            }
            var payload: [String: Any] = [
                "type": detail.type,
                "id": detail.id,
                "videoId": vid,
                "title": detail.name
            ]
            if let tmdb = detail.tmdbId { payload["tmdbId"] = tmdb }
            if let imdb = detail.imdbId { payload["imdbId"] = imdb }
            if let res = try? await JustinCoreBridge.shared.call("streams_load", payload: payload, as: StreamsResult.self),
               let best = StreamBestMatch.pickBest(
                   res.streams,
                   preferredQuality: settings.preferredMaxQuality,
                   preferDirect: settings.preferDirectStreams,
                   hideLowSeed: settings.hideLowSeedTorrents
               ) {
                let resumeSec: Double = {
                    if let r = detail.resume, r.videoId == vid, r.timeOffset > 5_000 {
                        return Double(r.timeOffset) / 1000.0
                    }
                    return 0
                }()
                appState.activePlayer = PlayerLaunchRequest(
                    meta: detail,
                    videoId: vid,
                    title: title,
                    stream: best,
                    startPositionSec: resumeSec
                )
            }
        }
    }

    private func top10Row(title: String, items: [MetaCard], palette: NuvioPalette) -> some View {
        VStack(alignment: .leading, spacing: 11) {
            sectionHeader(title, palette: palette)
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: 14) {
                    ForEach(Array(items.prefix(10).enumerated()), id: \.element.id) { idx, card in
                        NavigationLink(value: card) {
                            Top10PosterCardView(card: card, rank: card.rank ?? (idx + 1))
                        }
                        .buttonStyle(.plain)
                        .contextMenu {
                            Button {
                                Task { _ = try? await appState.toggleLibrary(card: card) }
                            } label: {
                                Label("Lưu / Bỏ lưu thư viện", systemImage: "bookmark")
                            }
                            Button {
                                Task { await appState.markWatched(card: card) }
                            } label: {
                                Label("Đánh dấu đã xem", systemImage: "checkmark.circle")
                            }
                        }
                    }
                }
                .padding(.horizontal, 16)
            }
        }
    }

    private func cardRow(title: String, items: [MetaCard], palette: NuvioPalette) -> some View {
        VStack(alignment: .leading, spacing: 11) {
            sectionHeader(title, palette: palette)
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: 12) {
                    ForEach(items) { card in
                        NavigationLink(value: card) {
                            PosterCardView(card: card)
                        }
                        .buttonStyle(.plain)
                        .contextMenu {
                            Button {
                                Task { _ = try? await appState.toggleLibrary(card: card) }
                            } label: {
                                Label("Lưu / Bỏ lưu thư viện", systemImage: "bookmark")
                            }
                            Button {
                                Task { await appState.markWatched(card: card) }
                            } label: {
                                Label("Đánh dấu đã xem", systemImage: "checkmark.circle")
                            }
                        }
                    }
                }
                .padding(.horizontal, 16)
            }
        }
    }
}

private struct NuvioHeroSlide: View {
    let card: MetaCard
    let width: CGFloat
    let height: CGFloat
    let palette: NuvioPalette
    let isQuickPlaying: Bool
    let isInLibrary: Bool
    let onPlay: () -> Void
    let onToggleLibrary: () -> Void

    var body: some View {
        ZStack(alignment: .bottom) {
            CachedAsyncImage(
                url: card.backdropURL ?? card.imageURL,
                maxPixelSize: 1080,
                isBackdrop: true,
                showErrorIcon: false
            )
            .frame(width: width, height: height)
            .clipped()

            // Smooth atmospheric cinema vignette melting into background
            LinearGradient(
                stops: [
                    .init(color: Color.black.opacity(0.45), location: 0.0),
                    .init(color: .clear, location: 0.30),
                    .init(color: palette.background.opacity(0.32), location: 0.58),
                    .init(color: palette.background.opacity(0.88), location: 0.84),
                    .init(color: palette.background, location: 1.0)
                ],
                startPoint: .top,
                endPoint: .bottom
            )
            .frame(width: width, height: height)

            VStack(spacing: 11) {
                TitleLogoView(
                    logoURLString: card.logo,
                    fallbackTitle: card.name,
                    maxWidth: min(width - 64, 260),
                    maxHeight: 78,
                    alignment: .center,
                    fontSize: 28
                )

                // Netflix-style dot-separated metadata row
                HStack(spacing: 7) {
                    if let rating = card.imdbRating, !rating.isEmpty {
                        HStack(spacing: 3) {
                            Image(systemName: "star.fill")
                                .font(.system(size: 10, weight: .bold))
                                .foregroundColor(Color(hex: "#FFD45C"))
                            Text(rating)
                                .font(.caption.weight(.bold))
                                .foregroundColor(.white)
                        }
                    }

                    if let year = card.releaseInfo, !year.isEmpty {
                        if card.imdbRating != nil { dotSeparator }
                        Text(year)
                            .font(.caption.weight(.medium))
                            .foregroundColor(.white.opacity(0.88))
                    }

                    if let genres = card.genres?.prefix(2), !genres.isEmpty {
                        ForEach(Array(genres), id: \.self) { g in
                            dotSeparator
                            Text(g)
                                .font(.caption)
                                .foregroundColor(.white.opacity(0.82))
                                .lineLimit(1)
                        }
                    }
                }
                .lineLimit(1)

                // Balanced Dual CTA Row (Netflix white play + bookmark + info)
                HStack(spacing: 10) {
                    Button(action: onPlay) {
                        HStack(spacing: 7) {
                            if isQuickPlaying {
                                ProgressView().tint(.black).scaleEffect(0.8)
                            } else {
                                Image(systemName: "play.fill")
                                    .font(.subheadline.weight(.bold))
                            }
                            Text("Xem ngay")
                                .font(.subheadline.weight(.bold))
                        }
                        .foregroundColor(.black)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 12)
                        .background(Color.white)
                        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                    }
                    .buttonStyle(.plain)
                    .disabled(isQuickPlaying)

                    Button(action: onToggleLibrary) {
                        HStack(spacing: 5) {
                            Image(systemName: isInLibrary ? "checkmark" : "plus")
                                .font(.subheadline.weight(.bold))
                            Text(isInLibrary ? "Đã lưu" : "Lưu")
                                .font(.subheadline.weight(.semibold))
                        }
                        .foregroundColor(isInLibrary ? palette.accent : .white)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 12)
                        .background(.ultraThinMaterial)
                        .background(Color.black.opacity(0.4))
                        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                        .overlay(
                            RoundedRectangle(cornerRadius: 10, style: .continuous)
                                .stroke(isInLibrary ? palette.accent.opacity(0.6) : Color.white.opacity(0.22), lineWidth: 0.8)
                        )
                    }
                    .buttonStyle(.plain)

                    NavigationLink(value: card) {
                        Image(systemName: "info.circle")
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(.white)
                            .frame(width: 44, height: 44)
                            .background(.ultraThinMaterial)
                            .background(Color.black.opacity(0.4))
                            .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                            .overlay(
                                RoundedRectangle(cornerRadius: 10, style: .continuous)
                                    .stroke(Color.white.opacity(0.22), lineWidth: 0.8)
                            )
                    }
                    .buttonStyle(.plain)
                }
                .padding(.top, 2)
            }
            .padding(.horizontal, 20)
            .padding(.bottom, 30)
            .frame(width: width)
        }
        .frame(width: width, height: height)
        .clipped()
    }

    private var dotSeparator: some View {
        Circle()
            .fill(palette.accent)
            .frame(width: 3.5, height: 3.5)
    }
}
