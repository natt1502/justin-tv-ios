import SwiftUI
import UIKit

struct DetailView: View {
    let card: MetaCard
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var settings: AppSettings
    @EnvironmentObject private var downloads: OfflineDownloadManager
    @Environment(\.openURL) private var openURL

    @State private var detail: MetaDetail?
    @State private var similar: [MetaCard] = []
    @State private var isLoading = true
    @State private var isAutoPlaying = false
    @State private var errorMessage: String?
    @State private var inLibrary = false
    @State private var selectedSeason: Int = 1
    @State private var newestEpisodesFirst = false
    @State private var expandDescription = false
    @State private var libraryErrorMessage: String?
    @State private var isVisible = false

    @State private var pickerTarget: StreamPickerTarget?

    private var seasons: [Int] {
        guard let eps = detail?.episodes, !eps.isEmpty else { return [] }
        return Array(Set(eps.map { $0.season })).sorted()
    }

    private var filteredEpisodes: [EpisodeInfo] {
        guard let eps = detail?.episodes else { return [] }
        return eps
            .filter { $0.season == selectedSeason }
            .sorted { newestEpisodesFirst ? $0.episode > $1.episode : $0.episode < $1.episode }
    }

    var body: some View {
        let palette = settings.palette

        GeometryReader { geo in
            let screenWidth = geo.size.width

            ScrollView(showsIndicators: false) {
                VStack(alignment: .leading, spacing: 18) {
                    headerBanner(width: screenWidth, palette: palette)

                    if let d = detail {
                        VStack(alignment: .leading, spacing: 14) {
                            metaBadges(d, palette: palette)

                            actionBlock(d, palette: palette)

                            if !d.genres.isEmpty {
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack(spacing: 8) {
                                        ForEach(d.genres, id: \.self) { g in
                                            Text(g)
                                                .font(.caption2.weight(.medium))
                                                .foregroundColor(.white.opacity(0.9))
                                                .padding(.horizontal, 10)
                                                .padding(.vertical, 5)
                                                .background(palette.surface)
                                                .overlay(Capsule().stroke(palette.borderSubtle, lineWidth: 0.7))
                                                .clipShape(Capsule())
                                        }
                                    }
                                }
                            }

                            if !d.description.isEmpty {
                                VStack(alignment: .leading, spacing: 6) {
                                    Text(d.description)
                                        .font(.callout)
                                        .foregroundColor(.white.opacity(0.88))
                                        .lineSpacing(3)
                                        .lineLimit(expandDescription ? nil : 3)
                                        .fixedSize(horizontal: false, vertical: true)
                                    if d.description.count > 140 {
                                        Button(expandDescription ? "Thu gọn" : "Xem thêm") {
                                            withAnimation(.easeInOut(duration: 0.2)) {
                                                expandDescription.toggle()
                                            }
                                        }
                                        .font(.caption.weight(.semibold))
                                        .foregroundColor(palette.accent)
                                    }
                                }
                            }

                            if !d.cast.isEmpty {
                                Text("Diễn viên: \(d.cast.prefix(8).joined(separator: ", "))")
                                    .font(.caption)
                                    .foregroundColor(palette.textSecondary)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                        }
                        .padding(.horizontal, 16)
                        .frame(width: screenWidth, alignment: .leading)

                        if !seasons.isEmpty {
                            episodesSection(d, palette: palette)
                                .frame(width: screenWidth, alignment: .leading)
                        }

                        if !similar.isEmpty {
                            VStack(alignment: .leading, spacing: 12) {
                                HStack(spacing: 8) {
                                    RoundedRectangle(cornerRadius: 2)
                                        .fill(palette.accentGradient)
                                        .frame(width: 3.5, height: 16)
                                    Text("Phim tương tự")
                                        .font(.headline.weight(.bold))
                                        .foregroundColor(.white)
                                }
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
                            .frame(width: screenWidth, alignment: .leading)
                        }
                    } else if isLoading {
                        HStack {
                            Spacer()
                            ProgressView().tint(palette.accent)
                            Spacer()
                        }
                        .padding(.top, 50)
                    } else if let err = errorMessage {
                        VStack(spacing: 10) {
                            Text(err)
                                .font(.callout)
                                .foregroundColor(.orange)
                            Button("Thử lại") { Task { await load() } }
                                .buttonStyle(.borderedProminent)
                                .tint(palette.accent)
                        }
                        .frame(maxWidth: .infinity)
                        .padding()
                    }
                }
                .frame(width: screenWidth, alignment: .leading)
                .padding(.bottom, 40)
            }
            .ignoresSafeArea(edges: .top)
        }
        .background(palette.background.ignoresSafeArea())
        .navigationBarTitleDisplayMode(.inline)
        .toolbarBackground(.hidden, for: .navigationBar)
        .task(id: card.id) {
            await load()
        }
        .onAppear { isVisible = true }
        .onDisappear { isVisible = false }
        .onChange(of: appState.playbackRevision) { _ in
            if isVisible {
                Task { await load() }
            }
        }
        .alert("Không thể cập nhật thư viện", isPresented: Binding(
            get: { libraryErrorMessage != nil },
            set: { if !$0 { libraryErrorMessage = nil } }
        )) {
            Button("Đóng", role: .cancel) { libraryErrorMessage = nil }
        } message: {
            Text(libraryErrorMessage ?? "")
        }
        .sheet(item: $pickerTarget) { target in
            StreamPickerSheet(
                target: target,
                onPlayDirect: { stream in
                    pickerTarget = nil
                    launchPlayer(target: target, stream: stream, isManualSelection: true)
                },
                onDownloadStream: { stream in
                    let epLabel: String? = {
                        if let ep = target.detail.episodes.first(where: { $0.id == target.videoId }) {
                            return "S\(ep.season)E\(ep.episode)"
                        }
                        return nil
                    }()
                    downloads.startDownload(
                        detail: target.detail,
                        videoId: target.videoId,
                        episodeLabel: epLabel,
                        stream: stream
                    )
                    pickerTarget = nil
                }
            )
            .environmentObject(settings)
        }
    }

    private func headerBanner(width: CGFloat, palette: NuvioPalette) -> some View {
        let bannerHeight: CGFloat = 360
        return ZStack(alignment: .bottomLeading) {
            CachedAsyncImage(
                url: URL(string: detail?.background ?? detail?.poster ?? card.background ?? card.poster ?? ""),
                maxPixelSize: 1080,
                isBackdrop: true,
                showErrorIcon: false
            )
            .frame(width: width, height: bannerHeight)
            .clipped()

            LinearGradient(
                stops: [
                    .init(color: Color.black.opacity(0.62), location: 0.0),
                    .init(color: .clear, location: 0.34),
                    .init(color: palette.background.opacity(0.55), location: 0.72),
                    .init(color: palette.background, location: 1.0)
                ],
                startPoint: .top,
                endPoint: .bottom
            )
            .frame(width: width, height: bannerHeight)

            TitleLogoView(
                logoURLString: detail?.logo ?? card.logo,
                fallbackTitle: detail?.name ?? card.name,
                maxWidth: min(width - 48, 250),
                maxHeight: 76,
                alignment: .leading,
                fontSize: 26
            )
            .padding(.horizontal, 16)
            .padding(.bottom, 14)
        }
        .frame(width: width, height: bannerHeight)
        .clipped()
    }

    private func metaBadges(_ d: MetaDetail, palette: NuvioPalette) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 10) {
            if let rating = d.imdbRating, !rating.isEmpty {
                HStack(spacing: 4) {
                    Image(systemName: "star.fill")
                        .font(.caption2.weight(.bold))
                        .foregroundColor(Color(hex: "#FFD45C"))
                    Text(rating)
                        .font(.caption.weight(.bold))
                        .foregroundColor(.white)
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(palette.surfaceElevated)
                .clipShape(Capsule())
            }
            if let year = d.releaseInfo, !year.isEmpty {
                Text(year)
                    .font(.caption.weight(.medium))
                    .foregroundColor(palette.textSecondary)
            }
            if let rt = d.runtime, !rt.isEmpty {
                Text(rt)
                    .font(.caption.weight(.medium))
                    .foregroundColor(palette.textSecondary)
            }
            Text(d.type == "series" ? "Phim bộ" : "Phim lẻ")
                .font(.caption2.weight(.bold))
                .foregroundColor(.white)
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(palette.surfaceElevated)
                .overlay(Capsule().stroke(palette.borderSubtle, lineWidth: 0.7))
                .clipShape(Capsule())
            }
        }
    }

    private func actionBlock(_ d: MetaDetail, palette: NuvioPalette) -> some View {
        VStack(spacing: 10) {
            // Netflix-style full-width primary button
            Button {
                launchPrimaryPlay(d)
            } label: {
                HStack(spacing: 8) {
                    if isAutoPlaying {
                        ProgressView().tint(palette.onAccent).scaleEffect(0.85)
                    } else {
                        Image(systemName: "play.fill")
                    }
                    Text(playButtonTitle(d))
                        .font(.subheadline.weight(.bold))
                }
                .foregroundColor(palette.onAccent)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 13)
                .background(palette.accentGradient)
                .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                .shadow(color: palette.accent.opacity(0.32), radius: 8, x: 0, y: 4)
            }
            .buttonStyle(.plain)
            .disabled(isAutoPlaying)

            // Secondary glass pills row
            HStack(spacing: 8) {
                Button {
                    UIImpactFeedbackGenerator(style: .light).impactOccurred()
                    Task { await toggleLibrary(d) }
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: inLibrary ? "checkmark" : "plus")
                            .font(.caption.weight(.bold))
                        Text(inLibrary ? "Đã lưu" : "Lưu")
                            .font(.caption.weight(.semibold))
                            .lineLimit(1)
                            .minimumScaleFactor(0.75)
                    }
                    .foregroundColor(inLibrary ? palette.accent : .white)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 10)
                    .padding(.horizontal, 4)
                    .background(palette.surfaceElevated)
                    .overlay(
                        RoundedRectangle(cornerRadius: 10, style: .continuous)
                            .stroke(inLibrary ? palette.accent.opacity(0.55) : palette.borderSubtle, lineWidth: 0.8)
                    )
                    .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                }
                .buttonStyle(.plain)

                if let yt = d.trailerYtId, !yt.isEmpty, let url = URL(string: "https://www.youtube.com/watch?v=\(yt)") {
                    Button {
                        openURL(url)
                    } label: {
                        HStack(spacing: 4) {
                            Image(systemName: "play.rectangle.fill")
                                .font(.caption.weight(.semibold))
                            Text("Trailer")
                                .font(.caption.weight(.semibold))
                                .lineLimit(1)
                                .minimumScaleFactor(0.75)
                        }
                        .foregroundColor(.white)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .padding(.horizontal, 4)
                        .background(palette.surfaceElevated)
                        .overlay(
                            RoundedRectangle(cornerRadius: 10, style: .continuous)
                                .stroke(palette.borderSubtle, lineWidth: 0.8)
                        )
                        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                    }
                    .buttonStyle(.plain)
                }

                Button {
                    let (vid, title) = primaryVideoId(d)
                    if let dl = downloads.item(forVideoId: vid) {
                        if dl.status == .completed, let req = downloads.makePlayerRequest(for: dl) {
                            appState.activePlayer = req
                            return
                        }
                        if dl.status == .downloading {
                            downloads.cancelOrDelete(id: dl.id)
                            return
                        }
                    }
                    pickerTarget = StreamPickerTarget(detail: d, videoId: vid, title: title, isDownloadMode: true)
                } label: {
                    let (vid, _) = primaryVideoId(d)
                    let dl = downloads.item(forVideoId: vid)
                    HStack(spacing: 4) {
                        if dl?.status == .downloading {
                            ProgressView()
                                .tint(palette.accent)
                                .scaleEffect(0.65)
                            Text("\(Int((dl?.progress ?? 0) * 100))%")
                                .font(.caption.weight(.semibold))
                                .lineLimit(1)
                                .minimumScaleFactor(0.75)
                        } else if dl?.status == .completed {
                            Image(systemName: "checkmark.circle.fill")
                                .font(.caption.weight(.bold))
                            Text("Offline")
                                .font(.caption.weight(.semibold))
                                .lineLimit(1)
                                .minimumScaleFactor(0.75)
                        } else {
                            Image(systemName: "arrow.down.circle")
                                .font(.caption.weight(.semibold))
                            Text("Tải về")
                                .font(.caption.weight(.semibold))
                                .lineLimit(1)
                                .minimumScaleFactor(0.75)
                        }
                    }
                    .foregroundColor(dl?.status == .completed ? .green : (dl?.status == .downloading ? palette.accent : .white))
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 10)
                    .padding(.horizontal, 4)
                    .background(palette.surfaceElevated)
                    .overlay(
                        RoundedRectangle(cornerRadius: 10, style: .continuous)
                            .stroke(dl?.status == .completed ? Color.green.opacity(0.55) : palette.borderSubtle, lineWidth: 0.8)
                    )
                    .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                }
                .buttonStyle(.plain)

                Button {
                    openStreamPicker(d)
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: "list.bullet")
                            .font(.caption.weight(.semibold))
                        Text("Nguồn")
                            .font(.caption.weight(.semibold))
                            .lineLimit(1)
                            .minimumScaleFactor(0.75)
                    }
                    .foregroundColor(.white)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 10)
                    .padding(.horizontal, 4)
                    .background(palette.surfaceElevated)
                    .overlay(
                        RoundedRectangle(cornerRadius: 10, style: .continuous)
                            .stroke(palette.borderSubtle, lineWidth: 0.8)
                    )
                    .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                }
                .buttonStyle(.plain)

                ShareLink(item: shareText(for: d)) {
                    HStack(spacing: 4) {
                        Image(systemName: "square.and.arrow.up")
                            .font(.caption.weight(.semibold))
                        Text("Chia sẻ")
                            .font(.caption.weight(.semibold))
                            .lineLimit(1)
                            .minimumScaleFactor(0.75)
                    }
                    .foregroundColor(.white)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 10)
                    .padding(.horizontal, 4)
                    .background(palette.surfaceElevated)
                    .overlay(
                        RoundedRectangle(cornerRadius: 10, style: .continuous)
                            .stroke(palette.borderSubtle, lineWidth: 0.8)
                    )
                    .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                }
                .buttonStyle(.plain)
            }
        }
    }

    private func episodesSection(_ d: MetaDetail, palette: NuvioPalette) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                RoundedRectangle(cornerRadius: 2)
                    .fill(palette.accentGradient)
                    .frame(width: 3.5, height: 16)
                Text("Danh sách tập (\(filteredEpisodes.count))")
                    .font(.headline.weight(.bold))
                    .foregroundColor(.white)
                Spacer()
                Button {
                    withAnimation(.easeInOut(duration: 0.18)) {
                        newestEpisodesFirst.toggle()
                    }
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: "arrow.up.arrow.down")
                            .font(.caption2.weight(.bold))
                        Text(newestEpisodesFirst ? "Mới nhất" : "Cũ nhất")
                            .font(.caption2.weight(.semibold))
                    }
                    .foregroundColor(palette.textSecondary)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(palette.surface)
                    .overlay(Capsule().stroke(palette.borderSubtle, lineWidth: 0.7))
                    .clipShape(Capsule())
                }
                .buttonStyle(.plain)
            }
            .padding(.horizontal, 16)

            if seasons.count > 1 {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(seasons, id: \.self) { s in
                            let selected = s == selectedSeason
                            Button {
                                withAnimation(.easeInOut(duration: 0.18)) {
                                    selectedSeason = s
                                }
                            } label: {
                                Text("Phần \(s)")
                                    .font(.caption.weight(.bold))
                                    .foregroundColor(selected ? palette.onAccent : .white.opacity(0.82))
                                    .padding(.horizontal, 14)
                                    .padding(.vertical, 7)
                                    .background {
                                        if selected {
                                            Capsule().fill(palette.accentGradient)
                                        } else {
                                            Capsule().fill(palette.surface)
                                        }
                                    }
                                    .overlay(
                                        Capsule().stroke(selected ? Color.clear : palette.borderSubtle, lineWidth: 0.7)
                                    )
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 16)
                }
            }

            LazyVStack(spacing: 10) {
                ForEach(filteredEpisodes) { ep in
                    let epDl = downloads.item(forVideoId: ep.id)
                    HStack(spacing: 8) {
                        Button {
                            if let epDl, epDl.status == .completed, let req = downloads.makePlayerRequest(for: epDl) {
                                appState.activePlayer = req
                            } else {
                                launchEpisodePlay(d, ep: ep)
                            }
                        } label: {
                            HStack(spacing: 12) {
                                ZStack {
                                    CachedAsyncImage(
                                        url: URL(string: ep.thumbnail ?? d.background ?? d.poster ?? ""),
                                        maxPixelSize: 320,
                                        isBackdrop: true,
                                        showErrorIcon: false
                                    )
                                    .frame(width: 124, height: 70)
                                    .clipped()

                                    Color.black.opacity(0.26)

                                    Image(systemName: "play.fill")
                                        .font(.system(size: 13, weight: .bold))
                                        .foregroundColor(.white)
                                        .frame(width: 30, height: 30)
                                        .background(.ultraThinMaterial)
                                        .background(Color.black.opacity(0.35))
                                        .clipShape(Circle())
                                        .overlay(Circle().stroke(Color.white.opacity(0.28), lineWidth: 0.7))

                                    VStack(spacing: 0) {
                                        HStack {
                                            Text("E\(ep.episode)")
                                                .font(.system(size: 9.5, weight: .black))
                                                .foregroundColor(.white)
                                                .padding(.horizontal, 6)
                                                .padding(.vertical, 2)
                                                .background(Color.black.opacity(0.68))
                                                .clipShape(Capsule())
                                                .padding(5)
                                            Spacer()
                                        }
                                        Spacer()
                                        if let ratio = ep.progressRatio, ratio > 0 {
                                            GeometryReader { barGeo in
                                                ZStack(alignment: .leading) {
                                                    Rectangle().fill(Color.white.opacity(0.25))
                                                    Rectangle()
                                                        .fill(palette.accentGradient)
                                                        .frame(width: barGeo.size.width * min(max(ratio, 0), 1))
                                                }
                                            }
                                            .frame(height: 3)
                                        }
                                    }
                                }
                                .frame(width: 124, height: 70)
                                .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))

                                VStack(alignment: .leading, spacing: 4) {
                                    HStack(spacing: 6) {
                                        Text(ep.title.isEmpty ? "Tập \(ep.episode)" : ep.title)
                                            .font(.subheadline.weight(.semibold))
                                            .foregroundColor(.white)
                                            .lineLimit(1)
                                        Spacer(minLength: 0)
                                        if ep.watched == true {
                                            Image(systemName: "checkmark.circle.fill")
                                                .font(.caption)
                                                .foregroundColor(.green)
                                        }
                                    }
                                    if let ov = ep.overview, !ov.isEmpty {
                                        Text(ov)
                                            .font(.caption2)
                                            .foregroundColor(palette.textSecondary)
                                            .lineLimit(2)
                                    }
                                    if let rel = ep.released, !rel.isEmpty {
                                        Text(String(rel.prefix(10)))
                                            .font(.system(size: 10))
                                            .foregroundColor(palette.textSecondary.opacity(0.75))
                                    }
                                }
                                .frame(maxWidth: .infinity, alignment: .leading)
                            }
                        }
                        .buttonStyle(.plain)

                        Button {
                            if let epDl, epDl.status == .completed, let req = downloads.makePlayerRequest(for: epDl) {
                                appState.activePlayer = req
                            } else if let epDl, epDl.status == .downloading {
                                downloads.cancelOrDelete(id: epDl.id)
                            } else {
                                pickerTarget = StreamPickerTarget(
                                    detail: d,
                                    videoId: ep.id,
                                    title: "\(d.name) • S\(ep.season)E\(ep.episode)",
                                    isDownloadMode: true
                                )
                            }
                        } label: {
                            Group {
                                if let epDl, epDl.status == .downloading {
                                    VStack(spacing: 2) {
                                        ProgressView().tint(palette.accent).scaleEffect(0.7)
                                        Text("\(Int(epDl.progress * 100))%")
                                            .font(.system(size: 9, weight: .bold))
                                            .foregroundColor(palette.accent)
                                    }
                                } else if let epDl, epDl.status == .completed {
                                    Image(systemName: "checkmark.circle.fill")
                                        .font(.system(size: 20))
                                        .foregroundColor(.green)
                                } else {
                                    Image(systemName: "arrow.down.circle")
                                        .font(.system(size: 20))
                                        .foregroundColor(.white.opacity(0.8))
                                }
                            }
                            .frame(width: 34, height: 44)
                        }
                        .buttonStyle(.plain)
                    }
                    .padding(8)
                    .background(palette.surface)
                    .overlay(
                        RoundedRectangle(cornerRadius: 13, style: .continuous)
                            .stroke(palette.borderSubtle, lineWidth: 0.7)
                    )
                    .clipShape(RoundedRectangle(cornerRadius: 13, style: .continuous))
                    .contextMenu {
                        Button {
                            launchEpisodePlay(d, ep: ep, forceBestMatch: true)
                        } label: {
                            Label("Phát nguồn tốt nhất (Best Match)", systemImage: "sparkles")
                        }
                        Button {
                            pickerTarget = StreamPickerTarget(
                                detail: d,
                                videoId: ep.id,
                                title: "\(d.name) • S\(ep.season)E\(ep.episode)"
                            )
                        } label: {
                            Label("Chọn nguồn phát thủ công", systemImage: "list.bullet")
                        }
                        Button {
                            pickerTarget = StreamPickerTarget(
                                detail: d,
                                videoId: ep.id,
                                title: "\(d.name) • S\(ep.season)E\(ep.episode)",
                                isDownloadMode: true
                            )
                        } label: {
                            Label("Tải tập này về máy (offline)", systemImage: "arrow.down.circle")
                        }
                        Button {
                            Task {
                                _ = try? await JustinCoreBridge.shared.call(
                                    "library_mark_watched",
                                    payload: ["itemId": d.id, "type": d.type, "name": d.name, "videoId": ep.id],
                                    as: LibraryMarkResponse.self
                                )
                                appState.notifyPlaybackOrLibraryChanged()
                                await load()
                            }
                        } label: {
                            Label("Đánh dấu tập đã xem", systemImage: "checkmark.circle")
                        }
                    }
                    .padding(.horizontal, 16)
                }
            }
        }
    }

    private func playButtonTitle(_ d: MetaDetail) -> String {
        if d.resume != nil { return "Tiếp tục xem" }
        return settings.autoPlayBestStream ? "Phát ngay" : "Chọn nguồn & phát"
    }

    private func primaryVideoId(_ d: MetaDetail) -> (String, String) {
        if let r = d.resume, !r.videoId.isEmpty {
            if let ep = d.episodes.first(where: { $0.id == r.videoId }) {
                return (ep.id, "\(d.name) • S\(ep.season)E\(ep.episode)")
            }
            return (r.videoId, d.name)
        } else if let first = d.episodes.first {
            return (first.id, "\(d.name) • S\(first.season)E\(first.episode)")
        } else {
            return (d.id, d.name)
        }
    }

    private func openStreamPicker(_ d: MetaDetail) {
        let (vid, title) = primaryVideoId(d)
        pickerTarget = StreamPickerTarget(detail: d, videoId: vid, title: title)
    }

    private func launchPrimaryPlay(_ d: MetaDetail) {
        guard settings.autoPlayBestStream else {
            openStreamPicker(d)
            return
        }
        let (vid, title) = primaryVideoId(d)
        let target = StreamPickerTarget(detail: d, videoId: vid, title: title)
        Task {
            isAutoPlaying = true
            defer { isAutoPlaying = false }
            var payload: [String: Any] = [
                "type": d.type,
                "id": d.id,
                "videoId": vid,
                "title": d.name
            ]
            if let tmdb = d.tmdbId { payload["tmdbId"] = tmdb }
            if let imdb = d.imdbId { payload["imdbId"] = imdb }
            if let res = try? await JustinCoreBridge.shared.call("streams_load", payload: payload, as: StreamsResult.self),
               let best = pickBestStream(res.streams) {
                launchPlayer(target: target, stream: best)
            } else {
                pickerTarget = target
            }
        }
    }

    private func shareText(for d: MetaDetail) -> String {
        if let imdb = d.imdbId, !imdb.isEmpty {
            return "\(d.name) — https://www.imdb.com/title/\(imdb)/"
        }
        return d.name
    }

    private func launchEpisodePlay(_ d: MetaDetail, ep: EpisodeInfo, forceBestMatch: Bool = false) {
        let target = StreamPickerTarget(
            detail: d,
            videoId: ep.id,
            title: "\(d.name) • S\(ep.season)E\(ep.episode)"
        )
        guard forceBestMatch || settings.autoPlayBestStream else {
            pickerTarget = target
            return
        }
        Task {
            isAutoPlaying = true
            defer { isAutoPlaying = false }
            var payload: [String: Any] = [
                "type": d.type,
                "id": d.id,
                "videoId": ep.id,
                "title": d.name
            ]
            if let tmdb = d.tmdbId { payload["tmdbId"] = tmdb }
            if let imdb = d.imdbId { payload["imdbId"] = imdb }
            if let res = try? await JustinCoreBridge.shared.call("streams_load", payload: payload, as: StreamsResult.self),
               let best = pickBestStream(res.streams) {
                launchPlayer(target: target, stream: best)
            } else {
                pickerTarget = target
            }
        }
    }

    private func pickBestStream(_ streams: [StreamItem]) -> StreamItem? {
        StreamBestMatch.pickBest(
            streams,
            preferredQuality: settings.preferredMaxQuality,
            preferDirect: settings.preferDirectStreams,
            hideLowSeed: settings.hideLowSeedTorrents
        )
    }

    private func launchPlayer(target: StreamPickerTarget, stream: StreamItem, isManualSelection: Bool = false) {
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
            startPositionSec: resumeSec,
            isManualSelection: isManualSelection
        )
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
            appState.notifyPlaybackOrLibraryChanged()
        } catch {
            libraryErrorMessage = error.localizedDescription
        }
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
            let (prefetchVid, _) = primaryVideoId(d)
            let prefetchType = d.type
            let prefetchId = d.id
            let prefetchTitle = d.name
            let prefetchTmdb = d.tmdbId
            let prefetchImdb = d.imdbId
            Task.detached(priority: .utility) {
                var p: [String: Any] = [
                    "type": prefetchType,
                    "id": prefetchId,
                    "videoId": prefetchVid,
                    "title": prefetchTitle
                ]
                if let tmdb = prefetchTmdb { p["tmdbId"] = tmdb }
                if let imdb = prefetchImdb { p["imdbId"] = imdb }
                _ = try? await JustinCoreBridge.shared.call("streams_load", payload: p, as: StreamsResult.self)
            }
            if let rVid = d.resume?.videoId,
               let resumeEp = d.episodes.first(where: { $0.id == rVid }) {
                selectedSeason = resumeEp.season
            } else if let firstSeason = d.episodes.map({ $0.season }).min() {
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
    var isDownloadMode: Bool = false
}

enum StreamFilterKind: String, CaseIterable, Identifiable {
    case all = "Tất cả"
    case direct = "Trực tiếp"
    case torrent = "Torrent P2P"
    case uhd = "4K"
    case fhd = "1080p"

    var id: String { rawValue }
}

private struct StreamPickerSheet: View {
    @EnvironmentObject private var settings: AppSettings
    let target: StreamPickerTarget
    let onPlayDirect: (StreamItem) -> Void
    var onDownloadStream: ((StreamItem) -> Void)? = nil
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL

    @State private var streams: [StreamItem] = []
    @State private var selectedFilter: StreamFilterKind = .all
    @State private var isLoading = true
    @State private var errorMessage: String?
    @State private var copiedHint = false

    private var displayedStreams: [StreamItem] {
        let list = streams.filter { s in
            if settings.hideLowSeedTorrents && !s.isDirectPlayable && s.seeds <= 0 {
                return false
            }
            switch selectedFilter {
            case .all: return true
            case .direct: return s.isDirectPlayable
            case .torrent: return !s.isDirectPlayable && s.magnetURI != nil
            case .uhd: return s.quality.uppercased().contains("4K") || s.resolutionPx >= 2160
            case .fhd: return s.quality.contains("1080") || s.resolutionPx == 1080
            }
        }
        return StreamBestMatch.rank(
            list,
            preferredQuality: settings.preferredMaxQuality,
            preferDirect: settings.preferDirectStreams,
            hideLowSeed: settings.hideLowSeedTorrents
        )
    }

    var body: some View {
        let palette = settings.palette

        NavigationStack {
            VStack(spacing: 0) {
                if !isLoading && !streams.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(StreamFilterKind.allCases) { f in
                                let active = selectedFilter == f
                                Button {
                                    selectedFilter = f
                                } label: {
                                    Text(f.rawValue)
                                        .font(.caption.weight(.semibold))
                                        .foregroundColor(active ? palette.onAccent : .white.opacity(0.85))
                                        .padding(.horizontal, 12)
                                        .padding(.vertical, 6)
                                        .background {
                                            if active {
                                                Capsule().fill(palette.accentGradient)
                                            } else {
                                                Capsule().fill(palette.surfaceElevated)
                                            }
                                        }
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal, 16)
                        .padding(.vertical, 10)
                    }
                }

                Group {
                    if isLoading {
                        VStack(spacing: 12) {
                            ProgressView().tint(palette.accent)
                            Text("Đang tìm nguồn (KKPhim, Add-on, Torrentio, TorrentsDB, Peerflix)...")
                                .font(.caption)
                                .foregroundColor(palette.textSecondary)
                                .multilineTextAlignment(.center)
                        }
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .padding()
                    } else if displayedStreams.isEmpty {
                        VStack(spacing: 12) {
                            Image(systemName: "film.stack")
                                .font(.largeTitle)
                                .foregroundColor(.gray)
                            Text(errorMessage ?? "Không tìm thấy nguồn phát phù hợp với bộ lọc.")
                                .font(.callout)
                                .foregroundColor(palette.textSecondary)
                                .multilineTextAlignment(.center)
                            Button("Thử lại") {
                                Task { await loadStreams(forceRefresh: true) }
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(palette.accent)
                        }
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .padding()
                    } else {
                        List {
                            Section {
                                Text(target.isDownloadMode
                                    ? "Chọn nguồn để tải về máy xem offline (Direct/HLS/Torrent P2P + tự kèm phụ đề Vi/En). Với HLS/Torrent hãy giữ màn hình sáng khi tải."
                                    : "Phát trực tiếp cả Direct/HLS/Debrid lẫn Torrent P2P (MKV/HEVC/HDR) bằng lõi Rust + MPVKit (MoltenVK).")
                                    .font(.caption2)
                                    .foregroundColor(palette.textSecondary)
                            }
                            .listRowBackground(Color.clear)

                            ForEach(displayedStreams) { stream in
                                StreamRowView(
                                    stream: stream,
                                    palette: palette,
                                    preferredExternal: settings.externalPlayer,
                                    isBestMatch: stream.id == displayedStreams.first?.id,
                                    onPlay: {
                                        if target.isDownloadMode, let dl = onDownloadStream {
                                            dl(stream)
                                        } else if stream.isDirectPlayable || stream.magnetURI != nil {
                                            onPlayDirect(stream)
                                        }
                                    },
                                    onDownload: onDownloadStream.map { dl in { dl(stream) } },
                                    onOpenExternal: { app in
                                        if let raw = stream.url, let extURL = app.buildURL(for: raw) {
                                            openURL(extURL)
                                        }
                                    },
                                    onCopyMagnet: {
                                        if let mag = stream.magnetURI {
                                            UIPasteboard.general.string = mag
                                            copiedHint = true
                                            Task {
                                                try? await Task.sleep(nanoseconds: 2_000_000_000)
                                                copiedHint = false
                                            }
                                        }
                                    }
                                )
                                .listRowBackground(palette.surface)
                            }
                        }
                        .scrollContentBackground(.hidden)
                    }
                }
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle(target.isDownloadMode ? "Chọn nguồn tải offline" : "Chọn nguồn phát")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Đóng") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button {
                        Task { await loadStreams(forceRefresh: true) }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .disabled(isLoading)
                }
            }
            .overlay(alignment: .bottom) {
                if copiedHint {
                    Text("Đã sao chép liên kết Magnet")
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 14)
                        .padding(.vertical, 8)
                        .background(Color.green.opacity(0.92))
                        .clipShape(Capsule())
                        .padding(.bottom, 12)
                }
            }
        }
        .task {
            await loadStreams(forceRefresh: false)
        }
    }

    private func loadStreams(forceRefresh: Bool = false) async {
        isLoading = true
        errorMessage = nil
        defer { isLoading = false }
        var payload: [String: Any] = [
            "type": target.detail.type,
            "id": target.detail.id,
            "videoId": target.videoId,
            "title": target.detail.name
        ]
        if let tmdb = target.detail.tmdbId { payload["tmdbId"] = tmdb }
        if let imdb = target.detail.imdbId { payload["imdbId"] = imdb }
        if forceRefresh { payload["forceRefresh"] = true }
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

struct StreamRowView: View {
    let stream: StreamItem
    let palette: NuvioPalette
    let preferredExternal: ExternalPlayerApp
    var isBestMatch: Bool = false
    let onPlay: () -> Void
    var onDownload: (() -> Void)? = nil
    let onOpenExternal: (ExternalPlayerApp) -> Void
    let onCopyMagnet: () -> Void

    private var qualityColor: Color {
        let q = stream.quality.uppercased()
        if q.contains("4K") || stream.resolutionPx >= 2160 {
            return Color(hex: "#FFD45C")
        }
        if stream.isDirectPlayable {
            return palette.accent
        }
        return .orange
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            VStack(alignment: .leading, spacing: 6) {
                HStack(spacing: 7) {
                    Text(stream.quality.isEmpty ? "HD" : stream.quality)
                        .font(.system(size: 10.5, weight: .black))
                        .padding(.horizontal, 7)
                        .padding(.vertical, 2.5)
                        .background(qualityColor)
                        .foregroundColor(stream.quality.uppercased().contains("4K") ? .black : .white)
                        .clipShape(Capsule())

                    if isBestMatch {
                        HStack(spacing: 3) {
                            Image(systemName: "sparkles")
                                .font(.system(size: 8.5, weight: .bold))
                            Text("BEST MATCH")
                                .font(.system(size: 8.5, weight: .black))
                        }
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2.5)
                        .background(palette.accentGradient)
                        .foregroundColor(palette.onAccent)
                        .clipShape(Capsule())
                    }

                    if let hdr = stream.hdrTags, !hdr.isEmpty {
                        Text(hdr)
                            .font(.system(size: 9.5, weight: .bold))
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(Color.purple.opacity(0.32))
                            .foregroundColor(.white)
                            .clipShape(Capsule())
                    }

                    Text(stream.provider)
                        .font(.caption.weight(.bold))
                        .foregroundColor(.white)

                    if let sz = stream.sizeLabel, !sz.isEmpty {
                        Text(sz)
                            .font(.caption2)
                            .foregroundColor(palette.textSecondary)
                    }

                    Spacer()

                    if stream.isDirectPlayable {
                        Label("Phát ngay", systemImage: "bolt.fill")
                            .font(.caption2.weight(.semibold))
                            .foregroundColor(.green)
                    } else if stream.seeds > 0 {
                        Label("\(stream.seeds)", systemImage: "person.2.fill")
                            .font(.caption2.weight(.semibold))
                            .foregroundColor(.orange)
                    }
                }

                Text(stream.detailLine ?? stream.title)
                    .font(.caption)
                    .foregroundColor(.white.opacity(0.88))
                    .lineLimit(2)
            }
            .contentShape(Rectangle())
            .onTapGesture {
                onPlay()
            }

            HStack(spacing: 12) {
                if !stream.isDirectPlayable, stream.magnetURI != nil {
                    Text("Torrent P2P · Rust + MPVKit")
                        .font(.caption2)
                        .foregroundColor(palette.textSecondary)
                    Spacer()
                    if let onDownload {
                        Button {
                            onDownload()
                        } label: {
                            Label("Tải về", systemImage: "arrow.down.circle")
                                .font(.caption2.weight(.semibold))
                        }
                        .buttonStyle(.borderless)
                        .tint(.green)
                    }
                    Button("Sao chép Magnet") { onCopyMagnet() }
                        .font(.caption2.weight(.semibold))
                        .buttonStyle(.borderless)
                        .tint(.orange)
                } else if stream.isDirectPlayable {
                    Text("Direct / HLS")
                        .font(.caption2)
                        .foregroundColor(palette.textSecondary)
                    Spacer()
                    if let onDownload {
                        Button {
                            onDownload()
                        } label: {
                            Label("Tải về", systemImage: "arrow.down.circle")
                                .font(.caption2.weight(.semibold))
                        }
                        .buttonStyle(.borderless)
                        .tint(.green)
                    }
                    if preferredExternal != .none {
                        Button("Mở bằng \(preferredExternal.label)") {
                            onOpenExternal(preferredExternal)
                        }
                        .font(.caption2.weight(.semibold))
                        .buttonStyle(.borderless)
                        .tint(palette.accent)
                    }
                }
            }
        }
        .padding(.vertical, 4)
    }
}
