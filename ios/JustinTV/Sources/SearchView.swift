import SwiftUI

struct SearchView: View {
    @State private var query = ""
    @State private var movies: [MetaCard] = []
    @State private var series: [MetaCard] = []
    @State private var isSearching = false
    @State private var hasSearched = false

    private let columns = [
        GridItem(.adaptive(minimum: 108, maximum: 140), spacing: 12)
    ]

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                if isSearching {
                    HStack {
                        Spacer()
                        ProgressView().tint(JTTheme.accent)
                        Spacer()
                    }
                    .padding(.top, 60)
                } else if movies.isEmpty && series.isEmpty {
                    VStack(spacing: 10) {
                        Image(systemName: hasSearched ? "magnifyingglass" : "film")
                            .font(.largeTitle)
                            .foregroundColor(.gray)
                        Text(hasSearched ? "Không tìm thấy kết quả cho \"\(query)\"" : "Nhập tên phim hoặc series để tìm kiếm")
                            .font(.callout)
                            .foregroundColor(JTTheme.textSecondary)
                            .multilineTextAlignment(.center)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.top, 80)
                } else {
                    if !movies.isEmpty {
                        sectionGrid(title: "Phim lẻ (\(movies.count))", items: movies)
                    }
                    if !series.isEmpty {
                        sectionGrid(title: "Phim bộ (\(series.count))", items: series)
                    }
                }
            }
            .padding(16)
        }
        .background(JTTheme.background.ignoresSafeArea())
        .navigationTitle("Tìm kiếm")
        .searchable(text: $query, prompt: "Tên phim, diễn viên, IMDb...")
        .onSubmit(of: .search) {
            Task { await performSearch() }
        }
        .navigationDestination(for: MetaCard.self) { card in
            DetailView(card: card)
        }
    }

    private func sectionGrid(title: String, items: [MetaCard]) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(title)
                .font(.headline.weight(.semibold))
                .foregroundColor(.white)
            LazyVGrid(columns: columns, spacing: 14) {
                ForEach(items) { card in
                    NavigationLink(value: card) {
                        PosterCardView(card: card, width: 108, height: 162)
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }

    private func performSearch() async {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return }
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
