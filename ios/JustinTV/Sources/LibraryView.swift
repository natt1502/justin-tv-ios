import SwiftUI

struct LibraryView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var settings: AppSettings
    @State private var filterType = ""
    @State private var sortByName = false
    @State private var isLoading = false

    private var columns: [GridItem] {
        [GridItem(.adaptive(minimum: settings.posterSize.width - 8, maximum: settings.posterSize.width + 24), spacing: 12)]
    }

    private var displayedItems: [LibraryItem] {
        if sortByName {
            return appState.libraryItems.sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
        }
        return appState.libraryItems
    }

    var body: some View {
        let palette = settings.palette
        let bottomPad: CGFloat = settings.navBarStyle == .floating ? 104 : 24

        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 16) {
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
                        Button {
                            sortByName = false
                        } label: {
                            HStack {
                                Text("Gần đây nhất")
                                if !sortByName { Image(systemName: "checkmark") }
                            }
                        }
                        Button {
                            sortByName = true
                        } label: {
                            HStack {
                                Text("Tên A–Z")
                                if sortByName { Image(systemName: "checkmark") }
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
                                PosterCardView(card: card, showProgress: true)
                            }
                            .buttonStyle(.plain)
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
    }

    private func reload(_ filter: String) async {
        isLoading = true
        await appState.loadLibrary(typeFilter: filter)
        isLoading = false
    }
}
