import SwiftUI

struct DetailView: View {
    let card: MetaCard
    @EnvironmentObject private var appState: AppState

    @State private var detail: MetaDetail?
    @State private var similar: [MetaCard] = []
    @State private var isLoading = true
    @State private var errorMessage: String?
    @State private var inLibrary = false
    @State private var selectedSeason: Int = 1

    @State private var pickerTarget: StreamPickerTarget?

    private var seasons: [Int] {
        guard let eps = detail?.episodes, !eps.isEmpty else { return [] }
        return Array(Set(eps.map { $0.season })).sorted()
    }

    private var filteredEpisodes: [EpisodeInfo] {
        guard let eps = detail?.episodes else { return [] }
        return eps.filter { $0.season == selectedSeason }.sorted { $0.episode < $1.episode }
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                headerBanner

                if let d = detail {
                    VStack(alignment: .leading, spacing: 12) {
                        metaBadges(d)

                        HStack(spacing: 12) {
                            Button {
                                launchPrimaryPlay(d)
                            } label: {
                                Label(playButtonTitle(d), systemImage: "play.fill")
                                    .font(.headline)
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 12)
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(JTTheme.accent)

                            Button {
                                Task { await toggleLibrary(d) }
                            } label: {
                                Image(systemName: inLibrary ? "bookmark.fill" : "bookmark")
                                    .font(.title3)
                                    .frame(width: 48, height: 48)
                                    .background(JTTheme.surfaceElevated)
                                    .clipShape(RoundedRectangle(cornerRadius: 12))
                            }
                            .foregroundColor(inLibrary ? JTTheme.accent : .white)
                        }

                        if !d.description.isEmpty {
                            Text(d.description)
                                .font(.callout)
                                .foregroundColor(.white.opacity(0.86))
                                .lineSpacing(3)
                        }

                        if !d.genres.isEmpty {
                            Text(d.genres.joined(separator: " • "))
                                .font(.caption)
                                .foregroundColor(JTTheme.textSecondary)
                        }

                        if !d.cast.isEmpty {
                            Text("Diễn viên: \(d.cast.prefix(6).joined(separator: ", "))")
                                .font(.caption)
                                .foregroundColor(JTTheme.textSecondary)
                        }
                    }
                    .padding(.horizontal, 16)

                    if !seasons.isEmpty {
                        episodesSection(d)
                    }

                    if !similar.isEmpty {
                        VStack(alignment: .leading, spacing: 10) {
                            Text("Phim tương tự")
                                .font(.headline.weight(.semibold))
                                .padding(.horizontal, 16)
                            ScrollView(.horizontal, showsIndicators: false) {
                                LazyHStack(spacing: 12) {
                                    ForEach(similar) { item in
                                        NavigationLink(value: item) {
                                            PosterCardView(card: item)
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                                .padding(.horizontal, 16)
                            }
                        }
                    }
                } else if isLoading {
                    HStack {
                        Spacer()
                        ProgressView().tint(JTTheme.accent)
                        Spacer()
                    }
                    .padding(.top, 40)
                } else if let err = errorMessage {
                    VStack(spacing: 10) {
                        Text(err)
                            .font(.callout)
                            .foregroundColor(.orange)
                        Button("Thử lại") { Task { await load() } }
                            .buttonStyle(.borderedProminent)
                            .tint(JTTheme.accent)
                    }
                    .frame(maxWidth: .infinity)
                    .padding()
                }
            }
            .padding(.bottom, 28)
        }
        .background(JTTheme.background.ignoresSafeArea())
        .navigationTitle(card.name)
        .navigationBarTitleDisplayMode(.inline)
        .task(id: card.id) {
            await load()
        }
        .sheet(item: $pickerTarget) { target in
            StreamPickerSheet(target: target) { stream in
                pickerTarget = nil
                let resumeSec: Double = {
                    if let r = target.detail.resume, r.videoId == target.videoId, r.timeOffset > 5_000 {
                        return Double(r.timeOffset) / 1000.0
                    }
                    return 0
                }()
                appState.activePlayer = PlayerLaunchRequest(
                    meta: target.detail,
                    videoId: target.videoId,
                    title: target.title,
                    stream: stream,
                    startPositionSec: resumeSec
                )
            }
        }
    }

    private var headerBanner: some View {
        ZStack(alignment: .bottomLeading) {
            if let url = URL(string: detail?.background ?? detail?.poster ?? card.background ?? card.poster ?? "") {
                AsyncImage(url: url) { phase in
                    switch phase {
                    case .success(let image):
                        image.resizable().scaledToFill()
                    default:
                        JTTheme.surface
                    }
                }
                .frame(height: 250)
                .frame(maxWidth: .infinity)
                .clipped()
            } else {
                JTTheme.surface.frame(height: 220)
            }

            LinearGradient(
                colors: [.clear, JTTheme.background.opacity(0.6), JTTheme.background],
                startPoint: .top,
                endPoint: .bottom
            )

            Text(detail?.name ?? card.name)
                .font(.title2.weight(.bold))
                .foregroundColor(.white)
                .padding(.horizontal, 16)
                .padding(.bottom, 12)
        }
    }

    private func metaBadges(_ d: MetaDetail) -> some View {
        HStack(spacing: 10) {
            if let rating = d.imdbRating, !rating.isEmpty {
                Label(rating, systemImage: "star.fill")
                    .font(.caption.weight(.semibold))
                    .foregroundColor(.yellow)
            }
            if let year = d.releaseInfo, !year.isEmpty {
                Text(year)
                    .font(.caption)
                    .foregroundColor(JTTheme.textSecondary)
            }
            if let rt = d.runtime, !rt.isEmpty {
                Text(rt)
                    .font(.caption)
                    .foregroundColor(JTTheme.textSecondary)
            }
            Text(d.type == "series" ? "Phim bộ" : "Phim lẻ")
                .font(.caption2.weight(.semibold))
                .padding(.horizontal, 8)
                .padding(.vertical, 3)
                .background(JTTheme.surfaceElevated)
                .clipShape(Capsule())
        }
    }

    private func episodesSection(_ d: MetaDetail) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("Danh sách tập")
                    .font(.headline.weight(.semibold))
                Spacer()
                if seasons.count > 1 {
                    Picker("Phần", selection: $selectedSeason) {
                        ForEach(seasons, id: \.self) { s in
                            Text("Phần \(s)").tag(s)
                        }
                    }
                    .pickerStyle(.menu)
                    .tint(JTTheme.accent)
                }
            }
            .padding(.horizontal, 16)

            LazyVStack(spacing: 8) {
                ForEach(filteredEpisodes) { ep in
                    Button {
                        pickerTarget = StreamPickerTarget(
                            detail: d,
                            videoId: ep.id,
                            title: "\(d.name) • S\(ep.season)E\(ep.episode)"
                        )
                    } label: {
                        HStack(spacing: 12) {
                            Text("E\(ep.episode)")
                                .font(.caption.weight(.bold))
                                .frame(width: 36, height: 36)
                                .background(JTTheme.surfaceElevated)
                                .clipShape(RoundedRectangle(cornerRadius: 8))
                            VStack(alignment: .leading, spacing: 3) {
                                Text(ep.title.isEmpty ? "Tập \(ep.episode)" : ep.title)
                                    .font(.subheadline.weight(.medium))
                                    .foregroundColor(.white)
                                    .lineLimit(1)
                                if let ov = ep.overview, !ov.isEmpty {
                                    Text(ov)
                                        .font(.caption2)
                                        .foregroundColor(JTTheme.textSecondary)
                                        .lineLimit(2)
                                }
                            }
                            Spacer()
                            if ep.watched == true {
                                Image(systemName: "checkmark.circle.fill")
                                    .foregroundColor(.green)
                            } else {
                                Image(systemName: "play.circle")
                                    .foregroundColor(JTTheme.textSecondary)
                            }
                        }
                        .padding(10)
                        .background(JTTheme.surface)
                        .clipShape(RoundedRectangle(cornerRadius: 10))
                    }
                    .buttonStyle(.plain)
                    .padding(.horizontal, 16)
                }
            }
        }
    }

    private func playButtonTitle(_ d: MetaDetail) -> String {
        if d.resume != nil { return "Tiếp tục xem" }
        return "Chọn nguồn & phát"
    }

    private func launchPrimaryPlay(_ d: MetaDetail) {
        let vid: String
        if let r = d.resume, !r.videoId.isEmpty {
            vid = r.videoId
        } else if let first = d.episodes.first {
            vid = first.id
        } else {
            vid = d.id
        }
        pickerTarget = StreamPickerTarget(detail: d, videoId: vid, title: d.name)
    }

    private func toggleLibrary(_ d: MetaDetail) async {
        do {
            let res = try await JustinCoreBridge.shared.call(
                "library_toggle",
                payload: [
                    "itemId": d.id,
                    "type": d.type,
                    "name": d.name,
                    "poster": d.poster ?? "",
                    "year": d.releaseInfo ?? ""
                ],
                as: LibraryToggleResponse.self
            )
            inLibrary = res.inLibrary
        } catch {}
    }

    private func load() async {
        isLoading = true
        errorMessage = nil
        defer { isLoading = false }
        do {
            let d = try await JustinCoreBridge.shared.call(
                "detail_load",
                payload: ["type": card.type, "id": card.id, "force": false],
                as: MetaDetail.self
            )
            detail = d
            inLibrary = d.inLibrary
            if let firstSeason = d.episodes.map({ $0.season }).min() {
                selectedSeason = firstSeason
            }
            if let sim = try? await JustinCoreBridge.shared.call(
                "similar_load",
                payload: ["type": d.type, "excludeId": d.id, "genres": d.genres],
                as: SimilarResponse.self
            ) {
                similar = sim.items
            }
        } catch {
            errorMessage = error.localizedDescription
        }
    }
}

struct StreamPickerTarget: Identifiable {
    let id = UUID()
    let detail: MetaDetail
    let videoId: String
    let title: String
}

private struct StreamPickerSheet: View {
    let target: StreamPickerTarget
    let onPlayDirect: (StreamItem) -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL

    @State private var streams: [StreamItem] = []
    @State private var isLoading = true
    @State private var errorMessage: String?
    @State private var copiedHint = false

    var body: some View {
        NavigationStack {
            Group {
                if isLoading {
                    VStack(spacing: 12) {
                        ProgressView().tint(JTTheme.accent)
                        Text("Đang tìm nguồn (KKPhim, Add-on, Torrentio, TorrentsDB, Peerflix)...")
                            .font(.caption)
                            .foregroundColor(JTTheme.textSecondary)
                            .multilineTextAlignment(.center)
                    }
                    .padding()
                } else if streams.isEmpty {
                    VStack(spacing: 12) {
                        Image(systemName: "film.stack")
                            .font(.largeTitle)
                            .foregroundColor(.gray)
                        Text(errorMessage ?? "Không tìm thấy nguồn phát phù hợp.")
                            .font(.callout)
                            .foregroundColor(JTTheme.textSecondary)
                    }
                    .padding()
                } else {
                    List {
                        Section {
                            Text("Nguồn Direct/HLS/Debrid phát trực tiếp trong Justin TV iOS. Nguồn Torrent P2P có thể sao chép Magnet hoặc mở bằng app ngoài (VLC/Infuse/Debrid).")
                                .font(.caption2)
                                .foregroundColor(JTTheme.textSecondary)
                        }

                        ForEach(streams) { stream in
                            StreamRowView(
                                stream: stream,
                                onPlay: {
                                    if stream.isDirectPlayable {
                                        onPlayDirect(stream)
                                    } else if let mag = stream.magnetURI, let url = URL(string: mag) {
                                        openURL(url)
                                    }
                                },
                                onCopyMagnet: {
                                    if let mag = stream.magnetURI {
                                        UIPasteboard.general.string = mag
                                        copiedHint = true
                                    }
                                }
                            )
                            .listRowBackground(JTTheme.surface)
                        }
                    }
                    .scrollContentBackground(.hidden)
                }
            }
            .background(JTTheme.background.ignoresSafeArea())
            .navigationTitle("Chọn nguồn phát")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Đóng") { dismiss() }
                }
            }
            .overlay(alignment: .bottom) {
                if copiedHint {
                    Text("Đã sao chép liên kết Magnet")
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 14)
                        .padding(.vertical, 8)
                        .background(Color.green.opacity(0.9))
                        .clipShape(Capsule())
                        .padding(.bottom, 12)
                }
            }
        }
        .task {
            await loadStreams()
        }
    }

    private func loadStreams() async {
        isLoading = true
        defer { isLoading = false }
        var payload: [String: Any] = [
            "type": target.detail.type,
            "id": target.detail.id,
            "videoId": target.videoId,
            "title": target.detail.name
        ]
        if let tmdb = target.detail.tmdbId { payload["tmdbId"] = tmdb }
        if let imdb = target.detail.imdbId { payload["imdbId"] = imdb }
        do {
            let res = try await JustinCoreBridge.shared.call(
                "streams_load",
                payload: payload,
                as: StreamsResult.self
            )
            streams = res.streams
        } catch {
            errorMessage = error.localizedDescription
        }
    }
}

private struct StreamRowView: View {
    let stream: StreamItem
    let onPlay: () -> Void
    let onCopyMagnet: () -> Void

    var body: some View {
        Button(action: onPlay) {
            VStack(alignment: .leading, spacing: 6) {
                HStack(spacing: 8) {
                    Text(stream.quality.isEmpty ? "HD" : stream.quality)
                        .font(.caption2.weight(.bold))
                        .padding(.horizontal, 7)
                        .padding(.vertical, 2)
                        .background(stream.isDirectPlayable ? JTTheme.accent : Color.orange.opacity(0.85))
                        .foregroundColor(.white)
                        .clipShape(Capsule())

                    Text(stream.provider)
                        .font(.caption.weight(.semibold))
                        .foregroundColor(.white)

                    if let sz = stream.sizeLabel, !sz.isEmpty {
                        Text(sz)
                            .font(.caption2)
                            .foregroundColor(JTTheme.textSecondary)
                    }

                    Spacer()

                    if stream.isDirectPlayable {
                        Label("Phát ngay", systemImage: "play.fill")
                            .font(.caption2.weight(.semibold))
                            .foregroundColor(.green)
                    } else if stream.seeds > 0 {
                        Label("\(stream.seeds)", systemImage: "person.2.fill")
                            .font(.caption2)
                            .foregroundColor(.orange)
                    }
                }

                Text(stream.detailLine ?? stream.title)
                    .font(.caption)
                    .foregroundColor(.white.opacity(0.88))
                    .lineLimit(2)

                if !stream.isDirectPlayable, stream.magnetURI != nil {
                    HStack {
                        Text("Torrent P2P · Chạm để mở Magnet")
                            .font(.caption2)
                            .foregroundColor(JTTheme.textSecondary)
                        Spacer()
                        Button("Sao chép") { onCopyMagnet() }
                            .font(.caption2.weight(.semibold))
                            .buttonStyle(.borderless)
                            .tint(.orange)
                    }
                }
            }
            .padding(.vertical, 4)
        }
        .buttonStyle(.plain)
    }
}
