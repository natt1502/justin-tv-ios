import SwiftUI

struct SearchView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var settings: AppSettings
    @State private var query = ""
    @State private var filterType = "all"
    @State private var movies: [MetaCard] = []
    @State private var series: [MetaCard] = []
    @State private var isSearching = false
    @State private var hasSearched = false
    @State private var errorMessage: String?
    @State private var searchTask: Task<Void, Never>?
    @FocusState private var isSearchFocused: Bool

    private var columns: [GridItem] {
        Array(repeating: GridItem(.flexible(), spacing: 10), count: settings.posterSize.gridColumns)
    }

    private var trendingSuggestions: [MetaCard] {
        if let spot = appState.home?.spotlight, !spot.isEmpty {
            return Array(spot.prefix(12))
        }
        if let first = appState.home?.catalogs.first?.items, !first.isEmpty {
            return Array(first.prefix(12))
        }
        return []
    }

    var body: some View {
        let palette = settings.palette
        let bottomPad: CGFloat = settings.navBarStyle == .floating ? 104 : 24

        VStack(spacing: 0) {
            // Custom always-visible Search Bar (reliable inside floatingRoot ZStack)
            HStack(spacing: 10) {
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass")
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundColor(isSearchFocused ? palette.accent : palette.textSecondary)

                    TextField("Tên phim, series, diễn viên, IMDb...", text: $query)
                        .font(.subheadline)
                        .foregroundColor(.white)
                        .accentColor(palette.accent)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                        .submitLabel(.search)
                        .focused($isSearchFocused)
                        .onSubmit {
                            searchTask?.cancel()
                            searchTask = Task { await performSearch(saveHistory: true) }
                        }

                    if !query.isEmpty {
                        Button {
                            resetSearch()
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .font(.system(size: 16))
                                .foregroundColor(palette.textSecondary)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 10)
                .background(palette.surface)
                .overlay(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .stroke(isSearchFocused ? palette.accent.opacity(0.7) : palette.borderSubtle, lineWidth: 1)
                )
                .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))

                if !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    Button("Tìm") {
                        isSearchFocused = false
                        searchTask?.cancel()
                        searchTask = Task { await performSearch(saveHistory: true) }
                    }
                    .font(.subheadline.weight(.semibold))
                    .foregroundColor(palette.accent)
                }
            }
            .padding(.horizontal, 16)
            .padding(.top, 8)
            .padding(.bottom, 10)

            ScrollView(showsIndicators: false) {
                VStack(alignment: .leading, spacing: 18) {
                    if !movies.isEmpty || !series.isEmpty {
                        Picker("Lọc", selection: $filterType) {
                            Text("Tất cả").tag("all")
                            Text("Phim lẻ").tag("movie")
                            Text("Phim bộ").tag("series")
                        }
                        .pickerStyle(.segmented)
                    }

                    if isSearching {
                        VStack(spacing: 12) {
                            ProgressView().tint(palette.accent)
                            Text("Đang tìm \"\(query.trimmingCharacters(in: .whitespacesAndNewlines))\"...")
                                .font(.caption)
                                .foregroundColor(palette.textSecondary)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.top, 60)
                    } else if let err = errorMessage {
                        VStack(spacing: 12) {
                            Image(systemName: "wifi.exclamationmark")
                                .font(.largeTitle)
                                .foregroundColor(.orange)
                            Text("Không thể tìm kiếm: \(err)")
                                .font(.callout)
                                .foregroundColor(palette.textSecondary)
                                .multilineTextAlignment(.center)
                            Button("Thử lại") {
                                searchTask?.cancel()
                                searchTask = Task { await performSearch(saveHistory: true) }
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(palette.accent)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.top, 60)
                    } else if movies.isEmpty && series.isEmpty {
                        if !hasSearched && !settings.recentSearches.isEmpty {
                            recentSearchesSection(palette: palette)
                        }

                        if !hasSearched && !trendingSuggestions.isEmpty {
                            sectionGrid(title: "Gợi ý thịnh hành", items: trendingSuggestions, palette: palette)
                        } else {
                            VStack(spacing: 10) {
                                Image(systemName: hasSearched ? "magnifyingglass" : "film")
                                    .font(.largeTitle)
                                    .foregroundColor(palette.textSecondary.opacity(0.6))
                                Text(
                                    hasSearched
                                        ? "Không tìm thấy kết quả cho \"\(query.trimmingCharacters(in: .whitespacesAndNewlines))\""
                                        : "Nhập tên phim hoặc series để tìm kiếm"
                                )
                                .font(.callout)
                                .foregroundColor(palette.textSecondary)
                                .multilineTextAlignment(.center)
                            }
                            .frame(maxWidth: .infinity)
                            .padding(.top, 56)
                        }
                    } else {
                        let showMovies = (filterType == "all" || filterType == "movie") && !movies.isEmpty
                        let showSeries = (filterType == "all" || filterType == "series") && !series.isEmpty

                        if showMovies {
                            sectionGrid(title: "Phim lẻ (\(movies.count))", items: movies, palette: palette)
                        }
                        if showSeries {
                            sectionGrid(title: "Phim bộ (\(series.count))", items: series, palette: palette)
                        }
                        if !showMovies && !showSeries {
                            Text(filterType == "movie" ? "Không có phim lẻ phù hợp." : "Không có phim bộ phù hợp.")
                                .font(.callout)
                                .foregroundColor(palette.textSecondary)
                                .frame(maxWidth: .infinity)
                                .padding(.top, 48)
                        }
                    }
                }
                .padding(.horizontal, 16)
                .padding(.top, 4)
                .padding(.bottom, bottomPad)
            }
        }
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Tìm kiếm")
        .navigationBarTitleDisplayMode(.large)
        .navigationDestination(for: MetaCard.self) { card in
            DetailView(card: card)
        }
        .onChange(of: query) { newVal in
            searchTask?.cancel()
            let trimmed = newVal.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty {
                hasSearched = false
                errorMessage = nil
                movies = []
                series = []
                isSearching = false
                return
            }
            guard trimmed.count >= 2 else { return }
            searchTask = Task {
                try? await Task.sleep(nanoseconds: 450_000_000)
                if Task.isCancelled { return }
                await performSearch(saveHistory: false)
            }
        }
    }

    private func recentSearchesSection(palette: NuvioPalette) -> some View {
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
                                isSearchFocused = false
                                searchTask?.cancel()
                                searchTask = Task { await performSearch(saveHistory: true) }
                            } label: {
                                Text(term)
                                    .font(.caption.weight(.medium))
                                    .foregroundColor(.white)
                                    .lineLimit(1)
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
                        PosterCardView(card: card, fillWidth: true)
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
        }
    }

    private func resetSearch() {
        searchTask?.cancel()
        query = ""
        hasSearched = false
        errorMessage = nil
        movies = []
        series = []
        isSearching = false
    }

    private func performSearch(saveHistory: Bool) async {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return }
        if saveHistory {
            settings.addRecentSearch(q)
        }
        isSearching = true
        hasSearched = true
        errorMessage = nil
        defer { isSearching = false }
        do {
            let res = try await JustinCoreBridge.shared.call(
                "search_query",
                payload: ["query": q],
                as: SearchResponse.self
            )
            if Task.isCancelled { return }
            movies = res.movies
            series = res.series
            if filterType == "movie" && movies.isEmpty && !series.isEmpty {
                filterType = "all"
            } else if filterType == "series" && series.isEmpty && !movies.isEmpty {
                filterType = "all"
            }
        } catch {
            if Task.isCancelled { return }
            movies = []
            series = []
            errorMessage = error.localizedDescription
        }
    }
}
