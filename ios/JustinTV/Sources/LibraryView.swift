import SwiftUI

struct LibraryView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var settings: AppSettings
    @State private var filterType = ""
    @State private var searchQuery = ""
    @State private var sortMode: LibrarySortMode = .recent
    @State private var isLoading = false

    private enum LibrarySortMode: String, CaseIterable {
        case recent = "Gần đây nhất"
        case name = "Tên A–Z"
        case watching = "Đang xem"
    }

    private var columns: [GridItem] {
        Array(repeating: GridItem(.flexible(), spacing: 10), count: settings.posterSize.gridColumns)
    }

    private var displayedItems: [LibraryItem] {
        var list = appState.libraryItems
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if !q.isEmpty {
            list = list.filter { $0.name.lowercased().contains(q) }
        }
        switch sortMode {
        case .recent:
            return list
        case .name:
            return list.sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
        case .watching:
            return list.filter { $0.toMetaCard().progressRatio ?? 0 > 0 }
        }
    }

    var body: some View {
        let palette = settings.palette
        let bottomPad: CGFloat = settings.navBarStyle == .floating ? 104 : 24

        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 16) {
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass")
                        .font(.caption.weight(.semibold))
                        .foregroundColor(palette.textSecondary)
                    TextField("Lọc phim trong thư viện...", text: $searchQuery)
                        .font(.subheadline)
                        .foregroundColor(.white)
                        .autocorrectionDisabled()
                    if !searchQuery.isEmpty {
                        Button {
                            searchQuery = ""
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .foregroundColor(palette.textSecondary)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 9)
                .background(palette.surface)
                .overlay(RoundedRectangle(cornerRadius: 11).stroke(palette.borderSubtle, lineWidth: 0.7))
                .clipShape(RoundedRectangle(cornerRadius: 11))
                .padding(.horizontal, 16)

                HStack(spacing: 10) {
                    Picker("Loại", selection: $filterType) {
                        Text("Tất cả").tag("")
                        Text("Phim lẻ").tag("movie")
                        Text("Phim bộ").tag("series")
                    }
                    .pickerStyle(.segmented)
                    .onChange(of: filterType) { newVal in
                        Task { await reload(newVal) }
                    }

                    Menu {
                        ForEach(LibrarySortMode.allCases, id: \.self) { mode in
                            Button {
                                sortMode = mode
                            } label: {
                                HStack {
                                    Text(mode.rawValue)
                                    if sortMode == mode { Image(systemName: "checkmark") }
                                }
                            }
                        }
                    } label: {
                        Image(systemName: "arrow.up.arrow.down")
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(.white)
                            .frame(width: 34, height: 32)
                            .background(palette.surface)
                            .overlay(RoundedRectangle(cornerRadius: 8).stroke(palette.borderSubtle, lineWidth: 0.7))
                            .clipShape(RoundedRectangle(cornerRadius: 8))
                    }
                }
                .padding(.horizontal, 16)

                if isLoading && displayedItems.isEmpty {
                    HStack {
                        Spacer()
                        ProgressView().tint(palette.accent)
                        Spacer()
                    }
                    .padding(.top, 60)
                } else if displayedItems.isEmpty {
                    VStack(spacing: 10) {
                        Image(systemName: "bookmark")
                            .font(.largeTitle)
                            .foregroundColor(palette.textSecondary.opacity(0.6))
                        Text(appState.authStatus.loggedIn ? "Thư viện đang trống." : "Đăng nhập Stremio ở mục Cài đặt để đồng bộ thư viện.")
                            .font(.callout)
                            .foregroundColor(palette.textSecondary)
                            .multilineTextAlignment(.center)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.top, 80)
                    .padding(.horizontal, 24)
                } else {
                    Text("\(displayedItems.count) phim trong thư viện")
                        .font(.caption.weight(.medium))
                        .foregroundColor(palette.textSecondary)
                        .padding(.horizontal, 16)

                    LazyVGrid(columns: columns, spacing: 14) {
                        ForEach(displayedItems) { item in
                            let card = item.toMetaCard()
                            NavigationLink(value: card) {
                                PosterCardView(card: card, fillWidth: true, showProgress: true)
                            }
                            .buttonStyle(.plain)
                            .contextMenu {
                                Button {
                                    Task { await appState.markWatched(card: card) }
                                } label: {
                                    Label("Đánh dấu đã xem", systemImage: "checkmark.circle")
                                }
                                Button(role: .destructive) {
                                    Task { _ = try? await appState.toggleLibrary(card: card) }
                                } label: {
                                    Label("Xóa khỏi thư viện", systemImage: "trash")
                                }
                            }
                        }
                    }
                    .padding(.horizontal, 16)
                }
            }
            .padding(.top, 12)
            .padding(.bottom, bottomPad)
        }
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Thư viện")
        .navigationDestination(for: MetaCard.self) { card in
            DetailView(card: card)
        }
        .refreshable {
            await reload(filterType)
        }
        .task {
            await reload(filterType)
        }
        .onChange(of: appState.playbackRevision) { _ in
            Task { await reload(filterType) }
        }
    }

    private func reload(_ filter: String) async {
        isLoading = true
        await appState.loadLibrary(typeFilter: filter)
        isLoading = false
    }
}
