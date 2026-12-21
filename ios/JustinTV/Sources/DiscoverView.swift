import SwiftUI

struct DiscoverView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var settings: AppSettings
    @State private var catalogs: [DiscoverCatalogMeta] = []
    @State private var selectedCatalogIdx = 0
    @State private var selectedGenre = ""
    @State private var items: [MetaCard] = []
    @State private var isLoading = false
    @State private var errorMessage: String?
    @State private var hasMore = true

    private var columns: [GridItem] {
        Array(repeating: GridItem(.flexible(), spacing: 10), count: settings.posterSize.gridColumns)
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
                                .lineLimit(1)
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
                } else if let err = errorMessage, items.isEmpty {
                    VStack(spacing: 12) {
                        Image(systemName: "wifi.exclamationmark")
                            .font(.largeTitle)
                            .foregroundColor(.orange)
                        Text(err)
                            .font(.callout)
                            .foregroundColor(palette.textSecondary)
                            .multilineTextAlignment(.center)
                        Button("Thử lại") {
                            Task { await load(skip: 0, append: false) }
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(palette.accent)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.top, 80)
                    .padding(.horizontal, 24)
                } else if items.isEmpty {
                    VStack(spacing: 10) {
                        Image(systemName: "sparkles.tv")
                            .font(.largeTitle)
                            .foregroundColor(palette.textSecondary.opacity(0.6))
                        Text("Không có phim trong danh mục này.")
                            .font(.callout)
                            .foregroundColor(palette.textSecondary)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.top, 80)
                } else {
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
                    .padding(.horizontal, 16)

                    if hasMore {
                        Button {
                            Task { await load(skip: items.count, append: true) }
                        } label: {
                            HStack(spacing: 8) {
                                if isLoading { ProgressView().tint(.white) }
                                Text(isLoading ? "Đang tải..." : "Tải thêm phim")
                                    .font(.subheadline.weight(.semibold))
                            }
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 12)
                            .background(palette.surface)
                            .overlay(RoundedRectangle(cornerRadius: 12).stroke(palette.borderSubtle, lineWidth: 0.8))
                            .clipShape(RoundedRectangle(cornerRadius: 12))
                        }
                        .disabled(isLoading)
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
        .refreshable {
            await load(skip: 0, append: false)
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
        .lineLimit(1)
        .padding(.horizontal, 11)
        .padding(.vertical, 6)
        .background(active ? palette.accent.opacity(0.24) : palette.surface)
        .overlay(Capsule().stroke(active ? palette.accent.opacity(0.6) : palette.borderSubtle, lineWidth: 0.7))
        .foregroundColor(active ? palette.accent : .white.opacity(0.86))
        .clipShape(Capsule())
    }

    private func load(skip: Int, append: Bool) async {
        isLoading = true
        errorMessage = nil
        defer { isLoading = false }
        var payload: [String: Any] = [
            "catalogIdx": selectedCatalogIdx,
            "skip": skip
        ]
        if !selectedGenre.isEmpty { payload["genre"] = selectedGenre }
        do {
            let res = try await JustinCoreBridge.shared.call("discover_load", payload: payload, as: DiscoverResponse.self)
            catalogs = res.catalogs
            if append {
                let existing = Set(items.map { $0.id })
                let newOnes = res.items.filter { !existing.contains($0.id) }
                items.append(contentsOf: newOnes)
                hasMore = !newOnes.isEmpty
            } else {
                items = res.items
                hasMore = !res.items.isEmpty
            }
        } catch {
            errorMessage = error.localizedDescription
        }
    }
}
