import SwiftUI

struct DiscoverView: View {
    @EnvironmentObject private var settings: AppSettings
    @State private var catalogs: [DiscoverCatalogMeta] = []
    @State private var selectedCatalogIdx = 0
    @State private var selectedGenre = ""
    @State private var items: [MetaCard] = []
    @State private var isLoading = false

    private var columns: [GridItem] {
        [GridItem(.adaptive(minimum: settings.posterSize.width - 8, maximum: settings.posterSize.width + 24), spacing: 12)]
    }

    private var currentCatalog: DiscoverCatalogMeta? {
        catalogs.first { $0.index == selectedCatalogIdx } ?? catalogs.first
    }

    var body: some View {
        let palette = settings.palette
        let bottomPad: CGFloat = settings.navBarStyle == .floating ? 104 : 24

        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 14) {
                if !catalogs.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(catalogs) { cat in
                                let active = selectedCatalogIdx == cat.index
                                Button(cat.title) {
                                    selectedCatalogIdx = cat.index
                                    selectedGenre = ""
                                    Task { await load(skip: 0, append: false) }
                                }
                                .font(.caption.weight(.bold))
                                .padding(.horizontal, 14)
                                .padding(.vertical, 8)
                                .foregroundColor(active ? palette.onAccent : .white.opacity(0.88))
                                .background {
                                    if active {
                                        Capsule().fill(palette.accentGradient)
                                    } else {
                                        Capsule().fill(palette.surface)
                                    }
                                }
                                .overlay(
                                    Capsule().stroke(active ? Color.clear : palette.borderSubtle, lineWidth: 0.7)
                                )
                            }
                        }
                        .padding(.horizontal, 16)
                    }
                }

                if let cat = currentCatalog, !cat.genres.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            genreChip(raw: "", label: "Tất cả", palette: palette)
                            ForEach(Array(cat.genres.enumerated()), id: \.offset) { idx, g in
                                let lbl = idx < cat.genreLabels.count ? cat.genreLabels[idx] : g
                                genreChip(raw: g, label: lbl, palette: palette)
                            }
                        }
                        .padding(.horizontal, 16)
                    }
                }

                if isLoading && items.isEmpty {
                    HStack {
                        Spacer()
                        ProgressView().tint(palette.accent)
                        Spacer()
                    }
                    .padding(.top, 80)
                } else {
                    LazyVGrid(columns: columns, spacing: 14) {
                        ForEach(items) { card in
                            NavigationLink(value: card) {
                                PosterCardView(card: card)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 16)

                    if !items.isEmpty {
                        Button {
                            Task { await load(skip: items.count, append: true) }
                        } label: {
                            HStack(spacing: 8) {
                                if isLoading { ProgressView().tint(.white) }
                                Text("Tải thêm phim")
                                    .font(.subheadline.weight(.semibold))
                            }
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 12)
                            .background(palette.surface)
                            .overlay(RoundedRectangle(cornerRadius: 12).stroke(palette.borderSubtle, lineWidth: 0.8))
                            .clipShape(RoundedRectangle(cornerRadius: 12))
                        }
                        .foregroundColor(.white)
                        .padding(.horizontal, 16)
                        .padding(.top, 4)
                    }
                }
            }
            .padding(.top, 8)
            .padding(.bottom, bottomPad)
        }
        .background(palette.background.ignoresSafeArea())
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

    private func genreChip(raw: String, label: String, palette: NuvioPalette) -> some View {
        let active = selectedGenre == raw
        return Button(label) {
            selectedGenre = raw
            Task { await load(skip: 0, append: false) }
        }
        .font(.caption2.weight(.semibold))
        .padding(.horizontal, 11)
        .padding(.vertical, 6)
        .background(active ? palette.accent.opacity(0.24) : palette.surface)
        .overlay(Capsule().stroke(active ? palette.accent.opacity(0.6) : palette.borderSubtle, lineWidth: 0.7))
        .foregroundColor(active ? palette.accent : .white.opacity(0.86))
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
