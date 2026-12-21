import SwiftUI

struct SearchView: View {
    @EnvironmentObject private var settings: AppSettings
    @State private var query = ""
    @State private var filterType = "all"
    @State private var movies: [MetaCard] = []
    @State private var series: [MetaCard] = []
    @State private var isSearching = false
    @State private var hasSearched = false

    private var columns: [GridItem] {
        [GridItem(.adaptive(minimum: settings.posterSize.width - 8, maximum: settings.posterSize.width + 24), spacing: 12)]
    }

    var body: some View {
        let palette = settings.palette
        let bottomPad: CGFloat = settings.navBarStyle == .floating ? 104 : 24

        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 18) {
                if !movies.isEmpty || !series.isEmpty {
                    Picker("Lọc", selection: $filterType) {
                        Text("Tất cả (\(movies.count + series.count))").tag("all")
                        Text("Phim lẻ (\(movies.count))").tag("movie")
                        Text("Phim bộ (\(series.count))").tag("series")
                    }
                    .pickerStyle(.segmented)
                }

                if isSearching {
                    HStack {
                        Spacer()
                        ProgressView().tint(palette.accent)
                        Spacer()
                    }
                    .padding(.top, 60)
                } else if movies.isEmpty && series.isEmpty {
                    if !hasSearched && !settings.recentSearches.isEmpty {
                        VStack(alignment: .leading, spacing: 10) {
                            HStack {
                                Text("Tìm kiếm gần đây")
                                    .font(.subheadline.weight(.bold))
                                    .foregroundColor(.white)
                                Spacer()
                                Button("Xóa tất cả") {
                                    settings.clearRecentSearches()
                                }
                                .font(.caption.weight(.semibold))
                                .foregroundColor(palette.accent)
                            }
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach(settings.recentSearches, id: \.self) { term in
                                        HStack(spacing: 6) {
                                            Button {
                                                query = term
                                                Task { await performSearch() }
                                            } label: {
                                                Text(term)
                                                    .font(.caption.weight(.medium))
                                                    .foregroundColor(.white)
                                            }
                                            Button {
                                                settings.removeRecentSearch(term)
                                            } label: {
                                                Image(systemName: "xmark")
                                                    .font(.system(size: 9, weight: .bold))
                                                    .foregroundColor(palette.textSecondary)
                                            }
                                        }
                                        .padding(.horizontal, 12)
                                        .padding(.vertical, 7)
                                        .background(palette.surface)
                                        .overlay(Capsule().stroke(palette.borderSubtle, lineWidth: 0.7))
                                        .clipShape(Capsule())
                                    }
                                }
                            }
                        }
                    }

                    VStack(spacing: 10) {
                        Image(systemName: hasSearched ? "magnifyingglass" : "film")
                            .font(.largeTitle)
                            .foregroundColor(palette.textSecondary.opacity(0.6))
                        Text(hasSearched ? "Không tìm thấy kết quả cho \"\(query)\"" : "Nhập tên phim hoặc series để tìm kiếm")
                            .font(.callout)
                            .foregroundColor(palette.textSecondary)
                            .multilineTextAlignment(.center)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.top, 70)
                } else {
                    if (filterType == "all" || filterType == "movie") && !movies.isEmpty {
                        sectionGrid(title: "Phim lẻ (\(movies.count))", items: movies, palette: palette)
                    }
                    if (filterType == "all" || filterType == "series") && !series.isEmpty {
                        sectionGrid(title: "Phim bộ (\(series.count))", items: series, palette: palette)
                    }
                }
            }
            .padding(.horizontal, 16)
            .padding(.top, 12)
            .padding(.bottom, bottomPad)
        }
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Tìm kiếm")
        .searchable(text: $query, prompt: "Tên phim, diễn viên, IMDb...")
        .onSubmit(of: .search) {
            Task { await performSearch() }
        }
        .navigationDestination(for: MetaCard.self) { card in
            DetailView(card: card)
        }
    }

    private func sectionGrid(title: String, items: [MetaCard], palette: NuvioPalette) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                RoundedRectangle(cornerRadius: 2)
                    .fill(palette.accentGradient)
                    .frame(width: 3.5, height: 15)
                Text(title)
                    .font(.headline.weight(.bold))
                    .foregroundColor(.white)
            }
            LazyVGrid(columns: columns, spacing: 14) {
                ForEach(items) { card in
                    NavigationLink(value: card) {
                        PosterCardView(card: card)
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }

    private func performSearch() async {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return }
        settings.addRecentSearch(q)
        isSearching = true
        hasSearched = true
        defer { isSearching = false }
        do {
            let res = try await JustinCoreBridge.shared.call(
                "search_query",
                payload: ["query": q],
                as: SearchResponse.self
            )
            movies = res.movies
            series = res.series
        } catch {
            movies = []
            series = []
        }
    }
}
