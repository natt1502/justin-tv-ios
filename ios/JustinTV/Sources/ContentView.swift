import SwiftUI

enum JTTheme {
    static let background = Color(red: 0.039, green: 0.043, blue: 0.059)
    static let surface = Color(red: 0.09, green: 0.10, blue: 0.13)
    static let surfaceElevated = Color(red: 0.14, green: 0.15, blue: 0.19)
    static let accent = Color(red: 0.898, green: 0.035, blue: 0.078)
    static let textSecondary = Color(white: 0.68)
}

struct ContentView: View {
    @EnvironmentObject private var appState: AppState
    @State private var selectedTab = 0

    var body: some View {
        TabView(selection: $selectedTab) {
            NavigationStack {
                HomeView()
            }
            .tabItem { Label("Trang chủ", systemImage: "house.fill") }
            .tag(0)

            NavigationStack {
                DiscoverView()
            }
            .tabItem { Label("Khám phá", systemImage: "safari.fill") }
            .tag(1)

            NavigationStack {
                SearchView()
            }
            .tabItem { Label("Tìm kiếm", systemImage: "magnifyingglass") }
            .tag(2)

            NavigationStack {
                LibraryView()
            }
            .tabItem { Label("Thư viện", systemImage: "bookmark.fill") }
            .tag(3)

            NavigationStack {
                SettingsView()
            }
            .tabItem { Label("Cài đặt", systemImage: "gearshape.fill") }
            .tag(4)
        }
        .tint(JTTheme.accent)
        .fullScreenCover(item: $appState.activePlayer) { req in
            PlayerView(request: req)
                .environmentObject(appState)
        }
        .sheet(item: $appState.availableUpdate) { info in
            UpdateSheetView(info: info) {
                appState.availableUpdate = nil
            }
        }
    }
}

struct PosterCardView: View {
    let card: MetaCard
    var width: CGFloat = 118
    var height: CGFloat = 176
    var showProgress: Bool = false

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            ZStack(alignment: .bottomLeading) {
                RoundedRectangle(cornerRadius: 10, style: .continuous)
                    .fill(JTTheme.surface)
                    .frame(width: width, height: height)

                if let url = card.imageURL {
                    AsyncImage(url: url) { phase in
                        switch phase {
                        case .success(let image):
                            image
                                .resizable()
                                .scaledToFill()
                                .frame(width: width, height: height)
                                .clipped()
                        default:
                            Image(systemName: "film")
                                .font(.title2)
                                .foregroundColor(.gray.opacity(0.6))
                                .frame(width: width, height: height)
                        }
                    }
                } else {
                    Image(systemName: "film")
                        .font(.title2)
                        .foregroundColor(.gray.opacity(0.6))
                        .frame(width: width, height: height)
                }

                if let rank = card.rank {
                    Text("\(rank)")
                        .font(.system(size: 32, weight: .black, design: .rounded))
                        .foregroundColor(.white)
                        .shadow(color: .black.opacity(0.9), radius: 4, x: 0, y: 2)
                        .padding(.leading, 6)
                        .padding(.bottom, 6)
                }

                if showProgress, let ratio = card.progressRatio, ratio > 0 {
                    VStack(spacing: 0) {
                        Spacer()
                        GeometryReader { geo in
                            ZStack(alignment: .leading) {
                                Rectangle().fill(Color.white.opacity(0.25))
                                Rectangle()
                                    .fill(JTTheme.accent)
                                    .frame(width: geo.size.width * min(max(ratio, 0), 1))
                            }
                        }
                        .frame(height: 3.5)
                    }
                    .frame(width: width, height: height)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 10, style: .continuous)
                    .stroke(Color.white.opacity(0.08), lineWidth: 0.6)
            )

            Text(card.name)
                .font(.caption.weight(.medium))
                .foregroundColor(.white)
                .lineLimit(1)
                .frame(width: width, alignment: .leading)

            if let ep = card.episodeLabel, !ep.isEmpty {
                Text(ep)
                    .font(.caption2)
                    .foregroundColor(JTTheme.textSecondary)
                    .lineLimit(1)
                    .frame(width: width, alignment: .leading)
            }
        }
    }
}

struct UpdateSheetView: View {
    let info: AppUpdateInfo
    let onDismiss: () -> Void
    @Environment(\.openURL) private var openURL

    var body: some View {
        NavigationStack {
            VStack(alignment: .leading, spacing: 16) {
                HStack(spacing: 12) {
                    Image(systemName: "arrow.down.circle.fill")
                        .font(.system(size: 40))
                        .foregroundColor(JTTheme.accent)
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Có bản cập nhật mới")
                            .font(.headline)
                        Text("Justin TV v\(info.version) · \(AppUpdateChecker.formattedSize(info.sizeBytes))")
                            .font(.subheadline)
                            .foregroundColor(JTTheme.textSecondary)
                    }
                }

                ScrollView {
                    Text(info.notes.isEmpty ? "Cải thiện độ ổn định và tính năng mới." : info.notes)
                        .font(.callout)
                        .foregroundColor(.white.opacity(0.9))
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .padding()
                .background(JTTheme.surface)
                .clipShape(RoundedRectangle(cornerRadius: 12))

                Button {
                    openURL(info.downloadURL)
                } label: {
                    Label("Tải IPA v\(info.version)", systemImage: "arrow.down.to.line")
                        .font(.headline)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                }
                .buttonStyle(.borderedProminent)
                .tint(JTTheme.accent)

                Button {
                    AppUpdateChecker.markSkipped(info.version)
                    onDismiss()
                } label: {
                    Text("Bỏ qua phiên bản này")
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 8)
                }
                .foregroundColor(JTTheme.textSecondary)
            }
            .padding()
            .background(JTTheme.background.ignoresSafeArea())
            .navigationTitle("Cập nhật Justin TV")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Đóng") { onDismiss() }
                }
            }
        }
        .presentationDetents([.medium])
    }
}
