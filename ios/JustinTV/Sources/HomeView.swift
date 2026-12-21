import SwiftUI

struct HomeView: View {
    @EnvironmentObject private var appState: AppState

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 24) {
                if let home = appState.home {
                    if let hero = home.spotlight.first {
                        NavigationLink(value: hero) {
                            SpotlightHeroCard(card: hero)
                        }
                        .buttonStyle(.plain)
                    }

                    if !home.continueWatching.isEmpty {
                        VStack(alignment: .leading, spacing: 10) {
                            sectionHeader("Tiếp tục xem")
                            ScrollView(.horizontal, showsIndicators: false) {
                                LazyHStack(spacing: 12) {
                                    ForEach(home.continueWatching) { card in
                                        NavigationLink(value: card) {
                                            PosterCardView(card: card, width: 132, height: 190, showProgress: true)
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
                        cardRow(title: "Danh sách của tôi", items: myList)
                    }

                    if !home.top10Movies.isEmpty {
                        cardRow(title: "Top 10 Phim lẻ", items: home.top10Movies)
                    }

                    if !home.top10Series.isEmpty {
                        cardRow(title: "Top 10 Phim bộ", items: home.top10Series)
                    }

                    ForEach(home.rows) { row in
                        if !row.items.isEmpty {
                            cardRow(title: row.title, items: row.items)
                        }
                    }
                } else if appState.isLoadingHome {
                    VStack(spacing: 14) {
                        ProgressView()
                            .tint(JTTheme.accent)
                            .scaleEffect(1.2)
                        Text("Đang tải kho phim Justin TV...")
                            .font(.subheadline)
                            .foregroundColor(JTTheme.textSecondary)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.top, 120)
                } else if let err = appState.homeError {
                    VStack(spacing: 12) {
                        Image(systemName: "wifi.exclamationmark")
                            .font(.largeTitle)
                            .foregroundColor(.orange)
                        Text(err)
                            .font(.callout)
                            .multilineTextAlignment(.center)
                            .foregroundColor(JTTheme.textSecondary)
                        Button("Thử lại") {
                            Task { await appState.refreshHome() }
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(JTTheme.accent)
                    }
                    .padding()
                    .frame(maxWidth: .infinity)
                    .padding(.top, 80)
                }
            }
            .padding(.bottom, 24)
        }
        .background(JTTheme.background.ignoresSafeArea())
        .navigationTitle("Justin TV")
        .navigationBarTitleDisplayMode(.large)
        .refreshable {
            await appState.refreshHome()
        }
        .navigationDestination(for: MetaCard.self) { card in
            DetailView(card: card)
        }
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    Task { await appState.refreshHome() }
                } label: {
                    Image(systemName: "arrow.clockwise")
                }
            }
        }
    }

    private func sectionHeader(_ title: String) -> some View {
        Text(title)
            .font(.headline.weight(.semibold))
            .foregroundColor(.white)
            .padding(.horizontal, 16)
    }

    private func cardRow(title: String, items: [MetaCard]) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            sectionHeader(title)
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

private struct SpotlightHeroCard: View {
    let card: MetaCard

    var body: some View {
        ZStack(alignment: .bottomLeading) {
            if let url = card.backdropURL {
                AsyncImage(url: url) { phase in
                    switch phase {
                    case .success(let image):
                        image
                            .resizable()
                            .scaledToFill()
                    default:
                        JTTheme.surface
                    }
                }
                .frame(height: 240)
                .frame(maxWidth: .infinity)
                .clipped()
            } else {
                JTTheme.surface
                    .frame(height: 240)
                    .frame(maxWidth: .infinity)
            }

            LinearGradient(
                colors: [.clear, Color.black.opacity(0.45), JTTheme.background],
                startPoint: .top,
                endPoint: .bottom
            )

            VStack(alignment: .leading, spacing: 6) {
                HStack(spacing: 8) {
                    Text("NỔI BẬT")
                        .font(.caption2.weight(.bold))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 3)
                        .background(JTTheme.accent)
                        .clipShape(Capsule())

                    if let rating = card.imdbRating, !rating.isEmpty {
                        Label(rating, systemImage: "star.fill")
                            .font(.caption.weight(.semibold))
                            .foregroundColor(.yellow)
                    }
                    if let year = card.releaseInfo, !year.isEmpty {
                        Text(year)
                            .font(.caption)
                            .foregroundColor(.white.opacity(0.85))
                    }
                }

                Text(card.name)
                    .font(.title2.weight(.bold))
                    .foregroundColor(.white)
                    .lineLimit(2)

                if let desc = card.description, !desc.isEmpty {
                    Text(desc)
                        .font(.caption)
                        .foregroundColor(.white.opacity(0.78))
                        .lineLimit(2)
                }
            }
            .padding(16)
        }
        .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
        .padding(.horizontal, 16)
    }
}
