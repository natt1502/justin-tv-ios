import SwiftUI

struct HomeView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var settings: AppSettings
    @State private var heroIndex: Int = 0

    var body: some View {
        let palette = settings.palette
        let bottomPad: CGFloat = settings.navBarStyle == .floating ? 104 : 28

        ZStack(alignment: .top) {
            palette.background.ignoresSafeArea()

            ScrollView(showsIndicators: false) {
                LazyVStack(alignment: .leading, spacing: 24) {
                    if let home = appState.home {
                        let heroItems = Array(home.spotlight.prefix(6))
                        if settings.showHeroCarousel && !heroItems.isEmpty {
                            heroCarousel(items: heroItems, palette: palette)
                        } else {
                            Spacer().frame(height: 58)
                        }

                        if !home.continueWatching.isEmpty {
                            VStack(alignment: .leading, spacing: 12) {
                                sectionHeader("Tiếp tục xem", palette: palette)
                                ScrollView(.horizontal, showsIndicators: false) {
                                    LazyHStack(spacing: 12) {
                                        ForEach(home.continueWatching) { card in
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

                        if let myList = home.myList, !myList.isEmpty {
                            cardRow(title: "Danh sách của tôi", items: myList, palette: palette)
                        }

                        if !home.top10Movies.isEmpty {
                            cardRow(title: "Top 10 Phim lẻ", items: home.top10Movies, palette: palette)
                        }

                        if !home.top10Series.isEmpty {
                            cardRow(title: "Top 10 Phim bộ", items: home.top10Series, palette: palette)
                        }

                        ForEach(home.rows) { row in
                            if !row.items.isEmpty {
                                cardRow(title: row.title, items: row.items, palette: palette)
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
                .padding(.bottom, bottomPad)
            }
            .ignoresSafeArea(edges: settings.showHeroCarousel ? .top : [])
            .refreshable {
                await appState.refreshHome()
            }

            // Minimal floating Nuvio top bar
            HStack(spacing: 10) {
                HStack(spacing: 6) {
                    Text("Justin TV")
                        .font(.system(size: 20, weight: .black, design: .rounded))
                        .foregroundColor(.white)
                    Circle()
                        .fill(palette.accentGradient)
                        .frame(width: 7, height: 7)
                }
                .shadow(color: .black.opacity(0.65), radius: 6, x: 0, y: 2)

                Spacer()

                Button {
                    Task { await appState.refreshHome() }
                } label: {
                    Image(systemName: appState.isLoadingHome ? "hourglass" : "arrow.clockwise")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundColor(.white)
                        .frame(width: 36, height: 36)
                        .background(.ultraThinMaterial)
                        .background(Color.black.opacity(0.35))
                        .clipShape(Circle())
                        .overlay(Circle().stroke(Color.white.opacity(0.16), lineWidth: 0.7))
                }
            }
            .padding(.horizontal, 16)
            .padding(.top, 6)
        }
        .toolbar(.hidden, for: .navigationBar)
        .navigationDestination(for: MetaCard.self) { card in
            DetailView(card: card)
        }
    }

    private func heroCarousel(items: [MetaCard], palette: NuvioPalette) -> some View {
        VStack(spacing: 10) {
            TabView(selection: $heroIndex) {
                ForEach(Array(items.enumerated()), id: \.element.id) { idx, card in
                    NuvioHeroSlide(card: card, palette: palette)
                        .tag(idx)
                }
            }
            .tabViewStyle(.page(indexDisplayMode: .never))
            .frame(height: 430)

            if items.count > 1 {
                HStack(spacing: 6) {
                    ForEach(0..<items.count, id: \.self) { idx in
                        Capsule()
                            .fill(idx == heroIndex ? palette.accent : Color.white.opacity(0.28))
                            .frame(width: idx == heroIndex ? 20 : 6, height: 5)
                            .animation(.spring(response: 0.28, dampingFraction: 0.8), value: heroIndex)
                    }
                }
                .padding(.top, -22)
            }
        }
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

    private func cardRow(title: String, items: [MetaCard], palette: NuvioPalette) -> some View {
        VStack(alignment: .leading, spacing: 11) {
            sectionHeader(title, palette: palette)
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(spacing: 12) {
                    ForEach(items) { card in
                        NavigationLink(value: card) {
                            PosterCardView(card: card)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 16)
            }
        }
    }
}

private struct NuvioHeroSlide: View {
    let card: MetaCard
    let palette: NuvioPalette

    var body: some View {
        ZStack(alignment: .bottom) {
            CachedAsyncImage(
                url: card.backdropURL ?? card.imageURL,
                maxPixelSize: 1080,
                isBackdrop: true,
                showErrorIcon: false
            )
            .frame(maxWidth: .infinity)
            .frame(height: 430)
            .clipped()

            // Top & bottom atmospheric cinema gradients
            LinearGradient(
                colors: [
                    Color.black.opacity(0.55),
                    .clear,
                    palette.background.opacity(0.45),
                    palette.background.opacity(0.92),
                    palette.background
                ],
                startPoint: .top,
                endPoint: .bottom
            )

            VStack(alignment: .leading, spacing: 10) {
                if let logoStr = card.logo, !logoStr.isEmpty, let logoURL = URL(string: logoStr) {
                    CachedAsyncImage(
                        url: logoURL,
                        maxPixelSize: 640,
                        isBackdrop: true,
                        showErrorIcon: false
                    )
                    .scaledToFit()
                    .frame(maxWidth: 230, maxHeight: 74, alignment: .leading)
                } else {
                    Text(card.name)
                        .font(.system(size: 28, weight: .black, design: .rounded))
                        .foregroundColor(.white)
                        .lineLimit(2)
                        .shadow(color: .black.opacity(0.8), radius: 8, x: 0, y: 2)
                }

                HStack(spacing: 8) {
                    Text("NỔI BẬT")
                        .font(.system(size: 10, weight: .heavy))
                        .foregroundColor(palette.onAccent)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 3.5)
                        .background(palette.accentGradient)
                        .clipShape(Capsule())

                    if let rating = card.imdbRating, !rating.isEmpty {
                        HStack(spacing: 3) {
                            Image(systemName: "star.fill")
                                .font(.system(size: 10, weight: .bold))
                                .foregroundColor(Color(hex: "#FFD45C"))
                            Text(rating)
                                .font(.caption.weight(.bold))
                                .foregroundColor(.white)
                        }
                        .padding(.horizontal, 7)
                        .padding(.vertical, 3)
                        .background(Color.black.opacity(0.52))
                        .clipShape(Capsule())
                    }

                    if let year = card.releaseInfo, !year.isEmpty {
                        Text(year)
                            .font(.caption.weight(.medium))
                            .foregroundColor(.white.opacity(0.88))
                    }

                    if let g = card.genres?.first, !g.isEmpty {
                        Text("· \(g)")
                            .font(.caption)
                            .foregroundColor(.white.opacity(0.75))
                            .lineLimit(1)
                    }
                }

                if let desc = card.description, !desc.isEmpty {
                    Text(desc)
                        .font(.caption)
                        .foregroundColor(.white.opacity(0.78))
                        .lineLimit(2)
                }

                HStack(spacing: 10) {
                    NavigationLink(value: card) {
                        HStack(spacing: 7) {
                            Image(systemName: "play.fill")
                                .font(.caption.weight(.bold))
                            Text("Xem chi tiết")
                                .font(.subheadline.weight(.bold))
                        }
                        .foregroundColor(palette.onAccent)
                        .padding(.horizontal, 20)
                        .padding(.vertical, 11)
                        .background(palette.accentGradient)
                        .clipShape(Capsule())
                        .shadow(color: palette.accent.opacity(0.45), radius: 10, x: 0, y: 4)
                    }
                    .buttonStyle(.plain)

                    NavigationLink(value: card) {
                        Image(systemName: "info.circle")
                            .font(.system(size: 18, weight: .semibold))
                            .foregroundColor(.white)
                            .frame(width: 42, height: 42)
                            .background(.ultraThinMaterial)
                            .background(Color.black.opacity(0.35))
                            .clipShape(Circle())
                            .overlay(Circle().stroke(Color.white.opacity(0.22), lineWidth: 0.8))
                    }
                    .buttonStyle(.plain)
                }
                .padding(.top, 2)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 16)
            .padding(.bottom, 34)
        }
        .frame(height: 430)
        .clipped()
    }
}
