import SwiftUI

struct DiscoverView: View {
    @State private var catalogs: [DiscoverCatalogMeta] = []
    @State private var selectedCatalogIdx = 0
    @State private var selectedGenre = ""
    @State private var items: [MetaCard] = []
    @State private var isLoading = false

    private let columns = [
        GridItem(.adaptive(minimum: 108, maximum: 140), spacing: 12)
    ]

    private var currentCatalog: DiscoverCatalogMeta? {
        catalogs.first { $0.index == selectedCatalogIdx } ?? catalogs.first
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                if !catalogs.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(catalogs) { cat in
                                Button(cat.title) {
                                    selectedCatalogIdx = cat.index
                                    selectedGenre = ""
                                    Task { await load(skip: 0, append: false) }
                                }
                                .font(.caption.weight(.semibold))
                                .padding(.horizontal, 12)
                                .padding(.vertical, 7)
                                .background(selectedCatalogIdx == cat.index ? JTTheme.accent : JTTheme.surfaceElevated)
                                .foregroundColor(.white)
                                .clipShape(Capsule())
                            }
                        }
                        .padding(.horizontal, 16)
                    }
                }

                if let cat = currentCatalog, !cat.genres.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            genreChip(raw: "", label: "Tất cả")
                            ForEach(Array(cat.genres.enumerated()), id: \.offset) { idx, g in
                                let lbl = idx < cat.genreLabels.count ? cat.genreLabels[idx] : g
                                genreChip(raw: g, label: lbl)
                            }
                        }
                        .padding(.horizontal, 16)
                    }
                }

                if isLoading && items.isEmpty {
                    HStack {
                        Spacer()
                        ProgressView().tint(JTTheme.accent)
                        Spacer()
                    }
                    .padding(.top, 60)
                } else {
                    LazyVGrid(columns: columns, spacing: 14) {
                        ForEach(items) { card in
                            NavigationLink(value: card) {
                                PosterCardView(card: card, width: 108, height: 162)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 16)

                    if !items.isEmpty {
                        Button {
                            Task { await load(skip: items.count, append: true) }
                        } label: {
                            HStack {
                                if isLoading { ProgressView().tint(.white) }
                                Text("Tải thêm")
                            }
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 10)
                        }
                        .buttonStyle(.bordered)
                        .tint(.white)
                        .padding(.horizontal, 16)
                    }
                }
            }
            .padding(.vertical, 12)
        }
        .background(JTTheme.background.ignoresSafeArea())
        .navigationTitle("Khám phá")
        .navigationDestination(for: MetaCard.self) { card in
            DetailView(card: card)
        }
        .task {
            if items.isEmpty {
                await load(skip: 0, append: false)
            }
        }
    }

    private func genreChip(raw: String, label: String) -> some View {
        Button(label) {
            selectedGenre = raw
            Task { await load(skip: 0, append: false) }
        }
        .font(.caption2.weight(.medium))
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(selectedGenre == raw ? Color.white.opacity(0.24) : JTTheme.surface)
        .foregroundColor(.white)
        .clipShape(Capsule())
    }

    private func load(skip: Int, append: Bool) async {
        isLoading = true
        defer { isLoading = false }
        var payload: [String: Any] = [
            "catalogIdx": selectedCatalogIdx,
            "skip": skip
        ]
        if !selectedGenre.isEmpty { payload["genre"] = selectedGenre }
        if let res = try? await JustinCoreBridge.shared.call("discover_load", payload: payload, as: DiscoverResponse.self) {
            catalogs = res.catalogs
            if append {
                let existing = Set(items.map { $0.id })
                items.append(contentsOf: res.items.filter { !existing.contains($0.id) })
            } else {
                items = res.items
            }
        }
    }
}
