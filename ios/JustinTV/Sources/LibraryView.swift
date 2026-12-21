import SwiftUI

struct LibraryView: View {
    @EnvironmentObject private var appState: AppState
    @State private var filterType = ""
    @State private var isLoading = false

    private let columns = [
        GridItem(.adaptive(minimum: 108, maximum: 140), spacing: 12)
    ]

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Picker("Loại", selection: $filterType) {
                    Text("Tất cả").tag("")
                    Text("Phim lẻ").tag("movie")
                    Text("Phim bộ").tag("series")
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, 16)
                .onChange(of: filterType) { newVal in
                    Task { await reload(newVal) }
                }

                if isLoading && appState.libraryItems.isEmpty {
                    HStack {
                        Spacer()
                        ProgressView().tint(JTTheme.accent)
                        Spacer()
                    }
                    .padding(.top, 60)
                } else if appState.libraryItems.isEmpty {
                    VStack(spacing: 10) {
                        Image(systemName: "bookmark")
                            .font(.largeTitle)
                            .foregroundColor(.gray)
                        Text(appState.authStatus.loggedIn ? "Thư viện đang trống." : "Đăng nhập Stremio ở mục Cài đặt để đồng bộ thư viện.")
                            .font(.callout)
                            .foregroundColor(JTTheme.textSecondary)
                            .multilineTextAlignment(.center)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.top, 80)
                    .padding(.horizontal, 24)
                } else {
                    LazyVGrid(columns: columns, spacing: 14) {
                        ForEach(appState.libraryItems) { item in
                            let card = item.toMetaCard()
                            NavigationLink(value: card) {
                                PosterCardView(card: card, width: 108, height: 162, showProgress: true)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 16)
                }
            }
            .padding(.vertical, 12)
        }
        .background(JTTheme.background.ignoresSafeArea())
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
