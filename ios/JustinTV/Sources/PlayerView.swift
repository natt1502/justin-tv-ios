import AVFoundation
import SwiftUI

struct PlayerView: View {
    let request: PlayerLaunchRequest
    @EnvironmentObject private var appState: AppState
    @Environment(\.dismiss) private var dismiss

    @StateObject private var mpvHost = MPVPlayerHost()

    @State private var resolvedURL: URL?
    @State private var isTorrentSession = false
    @State private var torrentStatusText = ""
    @State private var torrentError: String?
    @State private var isBufferingTorrent = false
    @State private var statsTask: Task<Void, Never>?
    @State private var hideControlsTask: Task<Void, Never>?
    @State private var seekToastTask: Task<Void, Never>?
    @State private var seekToastText: String?

    @State private var showControls = true
    @State private var isLocked = false
    @State private var isScrubbing = false
    @State private var scrubTime: Double = 0

    @State private var skipSegments: [SkipSegment] = []
    @State private var subtitles: [SubtitleItem] = []
    @State private var selectedSubtitle: SubtitleItem?
    @State private var secondarySubtitle: SubtitleItem?
    @State private var selectedEmbeddedSubId: Int?
    @State private var primaryCues: [SubtitleCue] = []
    @State private var secondaryCues: [SubtitleCue] = []
    @State private var translatedCues: [SubtitleCue] = []
    @State private var isTranslatingSub = false
    @State private var subtitleStatusMessage = ""
    @State private var enableAI = true
    @State private var enableDualSub = true
    @State private var subFontSize: Double = 18
    @State private var subBottomOffset: Double = 42
    @State private var showSubSheet = false
    @State private var showAudioSheet = false
    @State private var lastProgressSaveAt: Double = 0
    @State private var resolvedFilename: String?

    private var displayTime: Double {
        isScrubbing ? scrubTime : mpvHost.currentTime
    }

    private var activeSkip: SkipSegment? {
        skipSegments.first { displayTime >= $0.start && displayTime < ($0.end - 1) }
    }

    private var activeSubDisplay: ActiveSubtitleDisplay? {
        if selectedEmbeddedSubId != nil {
            let txt = mpvHost.embeddedSubText
            return txt.isEmpty ? nil : ActiveSubtitleDisplay(primary: txt, secondary: nil)
        }
        let base = SubtitleEngine.findCue(in: primaryCues, at: displayTime)
        let extra = enableDualSub ? SubtitleEngine.findCue(in: secondaryCues, at: displayTime) : nil
        let vi = SubtitleEngine.findCue(in: translatedCues, at: displayTime)

        if let v = vi {
            if enableDualSub {
                let sec = extra?.text ?? base?.text
                if let s = sec, s != v.text {
                    return ActiveSubtitleDisplay(primary: v.text, secondary: s)
                }
            }
            return ActiveSubtitleDisplay(primary: v.text, secondary: nil)
        }
        if let b = base {
            if enableDualSub, let s = extra?.text, s != b.text {
                return ActiveSubtitleDisplay(primary: b.text, secondary: s)
            }
            return ActiveSubtitleDisplay(primary: b.text, secondary: nil)
        }
        if enableDualSub, let s = extra?.text {
            return ActiveSubtitleDisplay(primary: s, secondary: nil)
        }
        return nil
    }

    private var displayError: String? {
        torrentError ?? mpvHost.playbackError
    }

    private var isBuffering: Bool {
        displayError == nil && (isBufferingTorrent || resolvedURL == nil || mpvHost.isBuffering)
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            // Unified Nuvio MPVKit + MoltenVK Metal surface
            MPVPlayerSurface(host: mpvHost)
                .ignoresSafeArea()

            // Gesture layer: single tap toggles controls, double tap left/right seeks ±10s
            GeometryReader { geo in
                HStack(spacing: 0) {
                    Color.clear
                        .contentShape(Rectangle())
                        .onTapGesture(count: 2) {
                            guard !isLocked else { return }
                            performRelativeSeek(-10)
                        }
                        .onTapGesture(count: 1) {
                            handleSurfaceTap()
                        }

                    Color.clear
                        .contentShape(Rectangle())
                        .onTapGesture(count: 2) {
                            guard !isLocked else { return }
                            performRelativeSeek(10)
                        }
                        .onTapGesture(count: 1) {
                            handleSurfaceTap()
                        }
                }
                .frame(width: geo.size.width, height: geo.size.height)
            }
            .ignoresSafeArea()

            // Double-tap seek feedback pill
            if let toast = seekToastText {
                Text(toast)
                    .font(.subheadline.weight(.bold))
                    .foregroundColor(.white)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 8)
                    .background(Color.black.opacity(0.72))
                    .clipShape(Capsule())
                    .transition(.opacity)
                    .allowsHitTesting(false)
            }

            // Error overlay
            if let err = displayError {
                VStack(spacing: 14) {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .font(.largeTitle)
                        .foregroundColor(.orange)
                    Text(err)
                        .font(.callout)
                        .foregroundColor(.white)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 28)
                    HStack(spacing: 12) {
                        Button("Thử lại") {
                            torrentError = nil
                            mpvHost.playbackError = nil
                            Task { await startPlaybackFlow() }
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(JTTheme.accent)

                        Button("Đóng") {
                            teardownPlayer()
                            dismiss()
                        }
                        .buttonStyle(.bordered)
                        .tint(.white)
                    }
                }
                .padding(24)
                .background(Color.black.opacity(0.78))
                .clipShape(RoundedRectangle(cornerRadius: 16))
            } else if isBuffering {
                VStack(spacing: 12) {
                    if !torrentStatusText.isEmpty {
                        Text(torrentStatusText)
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 16)
                            .padding(.vertical, 8)
                            .background(Color.black.opacity(0.68))
                            .clipShape(Capsule())
                    }
                    ProgressView()
                        .tint(JTTheme.accent)
                        .scaleEffect(1.25)
                }
                .allowsHitTesting(false)
            }

            // Crisp SwiftUI Dual Sub overlay
            if let sub = activeSubDisplay {
                VStack(spacing: 4) {
                    Spacer()
                    VStack(spacing: 3) {
                        Text(sub.primary)
                            .font(.system(size: subFontSize, weight: .semibold))
                            .foregroundColor(.white)
                            .multilineTextAlignment(.center)
                            .shadow(color: .black, radius: 3, x: 0, y: 1)
                        if let sec = sub.secondary, !sec.isEmpty {
                            Text(sec)
                                .font(.system(size: max(12, subFontSize - 4), weight: .regular))
                                .foregroundColor(.yellow.opacity(0.92))
                                .multilineTextAlignment(.center)
                                .shadow(color: .black, radius: 3, x: 0, y: 1)
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(Color.black.opacity(0.55))
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                    .padding(.horizontal, 24)
                    .padding(.bottom, subBottomOffset + ((showControls && !isLocked) ? 74 : 0))
                }
                .allowsHitTesting(false)
            }

            // Lock mode minimal unlock pill
            if isLocked {
                if showControls {
                    VStack {
                        HStack {
                            Spacer()
                            Button {
                                isLocked = false
                                scheduleControlsAutoHide()
                            } label: {
                                Label("Mở khóa", systemImage: "lock.open.fill")
                                    .font(.caption.weight(.bold))
                                    .padding(.horizontal, 14)
                                    .padding(.vertical, 8)
                                    .background(Color.black.opacity(0.72))
                                    .foregroundColor(.white)
                                    .clipShape(Capsule())
                            }
                            .padding(.top, 18)
                            .padding(.trailing, 20)
                        }
                        Spacer()
                    }
                }
            } else if showControls {
                controlsOverlay
            }

            // Skip intro / outro pill
            if let skip = activeSkip, !isLocked {
                VStack {
                    Spacer()
                    HStack {
                        Spacer()
                        Button {
                            mpvHost.seek(to: skip.end)
                            scheduleControlsAutoHide()
                        } label: {
                            Label(skip.type == "outro" ? "Bỏ qua kết thúc" : "Bỏ qua mở đầu", systemImage: "forward.fill")
                                .font(.caption.weight(.bold))
                                .padding(.horizontal, 14)
                                .padding(.vertical, 8)
                                .background(Color.black.opacity(0.75))
                                .foregroundColor(.white)
                                .overlay(Capsule().stroke(Color.white.opacity(0.45), lineWidth: 1))
                                .clipShape(Capsule())
                        }
                        .padding(.trailing, 24)
                        .padding(.bottom, showControls ? 96 : 34)
                    }
                }
            }
        }
        .statusBarHidden(true)
        .persistentSystemOverlays(.hidden)
        .onAppear {
            OrientationLockCoordinator.shared.setLandscapeLock(true)
            UIApplication.shared.isIdleTimerDisabled = true
            try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
            try? AVAudioSession.sharedInstance().setActive(true)
            mpvHost.onPeriodicTick = { cur, _ in
                if cur - lastProgressSaveAt >= 15 {
                    lastProgressSaveAt = cur
                    saveProgress(ended: false)
                }
            }
            scheduleControlsAutoHide()
            Task { await startPlaybackFlow() }
        }
        .onDisappear {
            teardownPlayer()
        }
        .onChange(of: mpvHost.embeddedSubTracks) { tracks in
            if primaryCues.isEmpty && selectedEmbeddedSubId == nil && !tracks.isEmpty {
                autoSelectEmbeddedFallback(tracks)
            }
        }
        .sheet(isPresented: $showAudioSheet) {
            AudioTrackSheet(
                tracks: mpvHost.audioTracks,
                onSelect: { id in
                    mpvHost.selectAudioTrack(id)
                }
            )
        }
        .sheet(isPresented: $showSubSheet) {
            SubtitleSettingsSheet(
                embeddedTracks: mpvHost.embeddedSubTracks,
                selectedEmbeddedId: selectedEmbeddedSubId,
                subtitles: subtitles,
                selected: $selectedSubtitle,
                secondary: $secondarySubtitle,
                enableAI: $enableAI,
                enableDualSub: $enableDualSub,
                fontSize: $subFontSize,
                bottomOffset: $subBottomOffset,
                isTranslating: isTranslatingSub,
                statusMessage: subtitleStatusMessage,
                onSelectEmbedded: { trackId in
                    selectedEmbeddedSubId = trackId
                    if trackId != nil {
                        selectedSubtitle = nil
                        secondarySubtitle = nil
                        primaryCues = []
                        secondaryCues = []
                        translatedCues = []
                        subtitleStatusMessage = "Đang dùng phụ đề nhúng trong video (MKV)"
                    }
                    mpvHost.selectEmbeddedSubtitle(trackId)
                },
                onSelect: { item in
                    selectedEmbeddedSubId = nil
                    mpvHost.selectEmbeddedSubtitle(nil)
                    selectedSubtitle = item
                    Task { _ = await applySubtitle(item) }
                },
                onSelectSecondary: { item in
                    selectedEmbeddedSubId = nil
                    mpvHost.selectEmbeddedSubtitle(nil)
                    secondarySubtitle = item
                    Task { await applySecondarySubtitle(item) }
                }
            )
        }
    }

    private var controlsOverlay: some View {
        VStack {
            // Top bar
            HStack(spacing: 10) {
                Button {
                    saveProgress(ended: false)
                    teardownPlayer()
                    dismiss()
                } label: {
                    Image(systemName: "xmark.circle.fill")
                        .font(.title2)
                        .foregroundColor(.white)
                }

                VStack(alignment: .leading, spacing: 2) {
                    Text(request.title)
                        .font(.subheadline.weight(.semibold))
                        .foregroundColor(.white)
                        .lineLimit(1)
                    HStack(spacing: 6) {
                        Text("\(request.stream.quality) · \(request.stream.provider)")
                        if isTorrentSession && !torrentStatusText.isEmpty {
                            Text("· \(torrentStatusText)")
                        }
                    }
                    .font(.caption2)
                    .foregroundColor(.white.opacity(0.78))
                    .lineLimit(1)
                }

                Spacer()

                // Playback speed menu
                Menu {
                    ForEach([0.75, 1.0, 1.25, 1.5, 2.0], id: \.self) { spd in
                        Button {
                            mpvHost.setSpeed(spd)
                            scheduleControlsAutoHide()
                        } label: {
                            HStack {
                                Text(spd == 1.0 ? "1.0x (Chuẩn)" : String(format: "%.2gx", spd))
                                if abs(mpvHost.speed - spd) < 0.01 {
                                    Image(systemName: "checkmark")
                                }
                            }
                        }
                    }
                } label: {
                    Text(mpvHost.speed == 1.0 ? "1x" : String(format: "%.2gx", mpvHost.speed))
                        .font(.caption.weight(.bold))
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(Color.black.opacity(0.5))
                        .foregroundColor(.white)
                        .clipShape(Capsule())
                }

                // Aspect ratio / resize toggle
                Button {
                    mpvHost.cycleResizeMode()
                    scheduleControlsAutoHide()
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: mpvHost.resizeMode.iconName)
                        Text(mpvHost.resizeMode.label)
                            .font(.caption2.weight(.semibold))
                    }
                    .padding(.horizontal, 9)
                    .padding(.vertical, 6)
                    .background(Color.black.opacity(0.5))
                    .foregroundColor(.white)
                    .clipShape(Capsule())
                }

                // Audio track selector
                if mpvHost.audioTracks.count > 1 {
                    Button {
                        showAudioSheet = true
                    } label: {
                        Image(systemName: "waveform")
                            .font(.subheadline.weight(.semibold))
                            .padding(.horizontal, 9)
                            .padding(.vertical, 6)
                            .background(Color.black.opacity(0.5))
                            .foregroundColor(.white)
                            .clipShape(Capsule())
                    }
                }

                // Subtitles & Dual Sub button
                Button {
                    showSubSheet = true
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: "captions.bubble.fill")
                        if isTranslatingSub {
                            ProgressView().scaleEffect(0.6).tint(.white)
                        }
                    }
                    .font(.subheadline.weight(.semibold))
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .background(Color.black.opacity(0.5))
                    .foregroundColor(.white)
                    .clipShape(Capsule())
                }

                // Screen lock button
                Button {
                    isLocked = true
                    showControls = true
                    scheduleControlsAutoHide()
                } label: {
                    Image(systemName: "lock.fill")
                        .font(.subheadline)
                        .padding(7)
                        .background(Color.black.opacity(0.5))
                        .foregroundColor(.white)
                        .clipShape(Circle())
                }
            }
            .padding(.horizontal, 18)
            .padding(.top, 14)

            Spacer()

            // Center controls (hidden when buffering spinner is active)
            if !isBuffering && displayError == nil {
                HStack(spacing: 48) {
                    Button {
                        performRelativeSeek(-10)
                    } label: {
                        Image(systemName: "gobackward.10")
                            .font(.system(size: 30))
                            .foregroundColor(.white)
                    }

                    Button {
                        mpvHost.togglePlayPause()
                        scheduleControlsAutoHide()
                    } label: {
                        Image(systemName: mpvHost.isPlaying ? "pause.circle.fill" : "play.circle.fill")
                            .font(.system(size: 60))
                            .foregroundColor(.white)
                    }

                    Button {
                        performRelativeSeek(10)
                    } label: {
                        Image(systemName: "goforward.10")
                            .font(.system(size: 30))
                            .foregroundColor(.white)
                    }
                }
            }

            Spacer()

            // Bottom progress bar with buffered indicator
            VStack(spacing: 6) {
                ZStack(alignment: .leading) {
                    GeometryReader { geo in
                        let dur = max(mpvHost.duration, 1)
                        let bufRatio = min(max(mpvHost.bufferedTime / dur, 0), 1)
                        ZStack(alignment: .leading) {
                            Capsule()
                                .fill(Color.white.opacity(0.22))
                                .frame(height: 4)
                            Capsule()
                                .fill(Color.white.opacity(0.45))
                                .frame(width: geo.size.width * bufRatio, height: 4)
                        }
                        .frame(maxHeight: .infinity, alignment: .center)
                    }
                    .frame(height: 20)
                    .allowsHitTesting(false)

                    Slider(
                        value: Binding(
                            get: { displayTime },
                            set: { newVal in
                                isScrubbing = true
                                scrubTime = newVal
                            }
                        ),
                        in: 0...max(mpvHost.duration, 1),
                        onEditingChanged: { editing in
                            if editing {
                                hideControlsTask?.cancel()
                            } else {
                                isScrubbing = false
                                mpvHost.seek(to: scrubTime)
                                scheduleControlsAutoHide()
                            }
                        }
                    )
                    .tint(JTTheme.accent)
                }

                HStack {
                    Text(formatTime(displayTime))
                    Spacer()
                    Text(formatTime(mpvHost.duration))
                }
                .font(.caption2.monospacedDigit())
                .foregroundColor(.white.opacity(0.88))
            }
            .padding(.horizontal, 18)
            .padding(.bottom, 18)
        }
        .background(
            LinearGradient(
                colors: [Color.black.opacity(0.72), .clear, Color.black.opacity(0.78)],
                startPoint: .top,
                endPoint: .bottom
            )
            .ignoresSafeArea()
            .allowsHitTesting(false)
        )
    }

    // MARK: - Interaction helpers

    private func handleSurfaceTap() {
        withAnimation(.easeInOut(duration: 0.2)) {
            showControls.toggle()
        }
        if showControls {
            scheduleControlsAutoHide()
        } else {
            hideControlsTask?.cancel()
        }
    }

    private func scheduleControlsAutoHide() {
        hideControlsTask?.cancel()
        hideControlsTask = Task {
            try? await Task.sleep(nanoseconds: 4_000_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                if mpvHost.isPlaying && !isScrubbing && !showSubSheet && !showAudioSheet {
                    withAnimation(.easeInOut(duration: 0.25)) {
                        showControls = false
                    }
                }
            }
        }
    }

    private func performRelativeSeek(_ delta: Double) {
        mpvHost.seekBy(delta)
        seekToastTask?.cancel()
        withAnimation(.easeOut(duration: 0.12)) {
            seekToastText = delta > 0 ? "+\(Int(delta))s" : "\(Int(delta))s"
        }
        seekToastTask = Task {
            try? await Task.sleep(nanoseconds: 800_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                withAnimation(.easeIn(duration: 0.18)) {
                    seekToastText = nil
                }
            }
        }
        scheduleControlsAutoHide()
    }

    // MARK: - Playback & Rust core integration

    private func startPlaybackFlow() async {
        resolvedFilename = request.stream.filename
        if request.stream.isDirectPlayable, let raw = request.stream.url, let url = URL(string: raw) {
            isTorrentSession = false
            isBufferingTorrent = false
            resolvedURL = url
            mpvHost.load(url: url, headers: request.stream.headers, startSeconds: request.startPositionSec)
            await loadMetadataAndSubtitles()
            return
        }

        guard request.stream.magnetURI != nil || !(request.stream.infoHash ?? "").isEmpty else {
            torrentError = "Nguồn phát không có URL hoặc InfoHash hợp lệ."
            return
        }

        isTorrentSession = true
        isBufferingTorrent = true
        torrentStatusText = "Đang kết nối P2P & lấy metadata..."
        startStatsPolling()

        var payload: [String: Any] = [
            "infoHash": request.stream.infoHash ?? "",
            "trackers": request.stream.trackers
        ]
        if let mag = request.stream.magnetURI { payload["magnet"] = mag }
        if let fi = request.stream.fileIdx, fi >= 0 { payload["fileIdx"] = fi }

        do {
            let started = try await JustinCoreBridge.shared.call(
                "torrent_start",
                payload: payload,
                as: TorrentStartResponse.self
            )
            guard let url = URL(string: started.url) else {
                torrentError = "Không tạo được URL phát nội bộ."
                isBufferingTorrent = false
                return
            }
            resolvedFilename = started.filename
            resolvedURL = url
            isBufferingTorrent = false
            mpvHost.load(url: url, headers: [:], startSeconds: request.startPositionSec)
            await loadMetadataAndSubtitles()
        } catch {
            isBufferingTorrent = false
            torrentError = error.localizedDescription
        }
    }

    private func startStatsPolling() {
        statsTask?.cancel()
        statsTask = Task {
            while !Task.isCancelled {
                if let st = try? await JustinCoreBridge.shared.call("torrent_stats", as: TorrentStatsResponse.self), st.active {
                    let mbps = Double(st.downBytesPerSec) / 1_048_576.0
                    let count = max(st.peers, st.seeds)
                    await MainActor.run {
                        if st.state == "initializing" {
                            torrentStatusText = "Đang lấy metadata P2P..."
                        } else {
                            let speedStr = String(format: "%.1f MB/s", mbps).replacingOccurrences(of: ".", with: ",")
                            torrentStatusText = "\(count) nguồn chia sẻ · \(speedStr)"
                        }
                    }
                }
                try? await Task.sleep(nanoseconds: 1_000_000_000)
            }
        }
    }

    private func teardownPlayer() {
        statsTask?.cancel()
        statsTask = nil
        hideControlsTask?.cancel()
        hideControlsTask = nil
        seekToastTask?.cancel()
        seekToastTask = nil
        OrientationLockCoordinator.shared.setLandscapeLock(false)
        UIApplication.shared.isIdleTimerDisabled = false
        saveProgress(ended: mpvHost.duration > 0 && mpvHost.currentTime >= mpvHost.duration - 10)
        mpvHost.destroy()
        if isTorrentSession {
            Task {
                _ = try? await JustinCoreBridge.shared.call("torrent_stop", as: TorrentStopResponse.self)
            }
        }
    }

    private func saveProgress(ended: Bool) {
        let offMs = Int64(max(0, mpvHost.currentTime) * 1000)
        let durMs = Int64(max(0, mpvHost.duration) * 1000)
        guard offMs > 5_000 || ended else { return }
        let meta = request.meta
        let vid = request.videoId
        Task {
            _ = try? await JustinCoreBridge.shared.call(
                "library_save_progress",
                payload: [
                    "itemId": meta.id,
                    "type": meta.type,
                    "name": meta.name,
                    "poster": meta.poster ?? "",
                    "videoId": vid,
                    "timeOffset": offMs,
                    "duration": durMs,
                    "ended": ended
                ],
                as: ProgressSaveResponse.self
            )
        }
    }

    private func loadMetadataAndSubtitles() async {
        var skipPayload: [String: Any] = ["videoId": request.videoId]
        if let imdb = request.meta.imdbId { skipPayload["imdbId"] = imdb }
        if let skipRes = try? await JustinCoreBridge.shared.call("skip_segments_load", payload: skipPayload, as: SkipSegmentsResponse.self) {
            skipSegments = skipRes.skips
        }

        let streamSubsPayload = request.stream.streamSubs.map {
            ["url": $0.url, "lang": $0.lang, "id": $0.id ?? ""]
        }
        var subPayload: [String: Any] = [
            "type": request.meta.type,
            "videoId": request.videoId,
            "preferredSubLang": appState.appLang,
            "suppressAutoSub": request.stream.suppressAutoSub,
            "streamSubs": streamSubsPayload
        ]
        if let imdb = request.meta.imdbId { subPayload["imdbId"] = imdb }
        if let fn = resolvedFilename ?? request.stream.filename { subPayload["filename"] = fn }

        if let subRes = try? await JustinCoreBridge.shared.call("subtitles_load", payload: subPayload, as: SubtitlesResponse.self) {
            subtitles = subRes.subtitles
            let candidates: [SubtitleItem] = {
                var list: [SubtitleItem] = []
                if let auto = subRes.subtitles.first(where: { $0.start }) {
                    list.append(auto)
                }
                for s in subRes.subtitles where !list.contains(where: { $0.id == s.id }) {
                    list.append(s)
                    if list.count >= 4 { break }
                }
                return list
            }()

            var loadedAny = false
            for candidate in candidates {
                selectedSubtitle = candidate
                if await applySubtitle(candidate) {
                    loadedAny = true
                    break
                }
            }
            if !loadedAny {
                selectedSubtitle = nil
                if !mpvHost.embeddedSubTracks.isEmpty {
                    autoSelectEmbeddedFallback(mpvHost.embeddedSubTracks)
                } else if candidates.isEmpty {
                    subtitleStatusMessage = "Không tìm thấy phụ đề addon cho phim này"
                } else {
                    subtitleStatusMessage = "Không tải được phụ đề addon — thử chọn nguồn khác"
                }
            }
        } else {
            subtitleStatusMessage = "Không tải được danh sách phụ đề"
            if !mpvHost.embeddedSubTracks.isEmpty {
                autoSelectEmbeddedFallback(mpvHost.embeddedSubTracks)
            }
        }
    }

    private func autoSelectEmbeddedFallback(_ tracks: [MPVTrack]) {
        guard !tracks.isEmpty else { return }
        let pick = tracks.first(where: {
            let l = $0.lang.lowercased()
            return l.hasPrefix("vi") || l.contains("viet")
        }) ?? tracks.first(where: {
            let l = $0.lang.lowercased()
            return l == "en" || l.hasPrefix("en-") || l == "eng" || l.contains("english")
        }) ?? tracks.first
        if let pick {
            selectedEmbeddedSubId = pick.id
            mpvHost.selectEmbeddedSubtitle(pick.id)
            subtitleStatusMessage = "Tự chọn phụ đề nhúng: \(pick.displayLabel)"
        }
    }

    private func isVietnameseSub(_ item: SubtitleItem) -> Bool {
        let normLang = item.lang.lowercased()
        return normLang.hasPrefix("vi") || normLang.contains("viet")
    }

    private func isEnglishSub(_ item: SubtitleItem) -> Bool {
        let normLang = item.lang.lowercased()
        return normLang == "en" || normLang.hasPrefix("en-") || normLang.hasPrefix("en_") || normLang == "eng" || normLang.contains("english")
    }

    private func applySecondarySubtitle(_ item: SubtitleItem?) async {
        guard let item = item else {
            secondaryCues = []
            return
        }
        do {
            let raw = try await SubtitleEngine.download(urlString: item.url)
            let parsed = SubtitleEngine.parse(content: raw)
            secondaryCues = parsed
            if parsed.isEmpty {
                subtitleStatusMessage = "Phụ đề phụ trống hoặc sai định dạng"
            }
        } catch {
            secondaryCues = []
            subtitleStatusMessage = "Không tải được phụ đề phụ"
        }
    }

    @discardableResult
    private func applySubtitle(_ item: SubtitleItem?, autoPairSecondary: Bool = true) async -> Bool {
        guard let item = item else {
            primaryCues = []
            translatedCues = []
            secondarySubtitle = nil
            secondaryCues = []
            subtitleStatusMessage = "Đã tắt phụ đề"
            return false
        }
        do {
            let raw = try await SubtitleEngine.download(urlString: item.url)
            let parsed = SubtitleEngine.parse(content: raw)
            primaryCues = parsed
            translatedCues = []

            if parsed.isEmpty {
                subtitleStatusMessage = "File phụ đề rỗng hoặc sai định dạng — thử nguồn khác"
                return false
            }

            subtitleStatusMessage = "Đã tải \(parsed.count) dòng phụ đề"

            let isVi = isVietnameseSub(item)
            if isVi {
                if enableDualSub && autoPairSecondary {
                    if let currentSec = secondarySubtitle, currentSec.id != item.id, !isVietnameseSub(currentSec) {
                        // Keep existing secondary subtitle
                    } else if let pair = subtitles.first(where: { $0.id != item.id && isEnglishSub($0) })
                        ?? subtitles.first(where: { $0.id != item.id && !isVietnameseSub($0) }) {
                        secondarySubtitle = pair
                        await applySecondarySubtitle(pair)
                    }
                }
                return true
            }

            let needsTranslate = enableAI && appState.appLang == "vi"
            if needsTranslate {
                isTranslatingSub = true
                defer { isTranslatingSub = false }
                if let aiCues = try? await SubtitleEngine.translateSubtitleFile(urlString: item.url, targetLang: "vi"), !aiCues.isEmpty {
                    translatedCues = aiCues
                    subtitleStatusMessage = "Đã dịch AI \(aiCues.count) dòng"
                }
            }
            return true
        } catch {
            primaryCues = []
            translatedCues = []
            subtitleStatusMessage = "Không tải được phụ đề này — thử nguồn khác"
            return false
        }
    }

    private func formatTime(_ sec: Double) -> String {
        guard sec.isFinite && sec >= 0 else { return "00:00" }
        let total = Int(sec)
        let h = total / 3600
        let m = (total % 3600) / 60
        let s = total % 60
        if h > 0 { return String(format: "%d:%02d:%02d", h, m, s) }
        return String(format: "%02d:%02d", m, s)
    }
}

private struct AudioTrackSheet: View {
    let tracks: [MPVTrack]
    let onSelect: (Int) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                ForEach(tracks) { track in
                    Button {
                        onSelect(track.id)
                        dismiss()
                    } label: {
                        HStack {
                            Text(track.displayLabel)
                                .foregroundColor(.white)
                            Spacer()
                            if track.selected {
                                Image(systemName: "checkmark")
                                    .foregroundColor(JTTheme.accent)
                            }
                        }
                    }
                }
            }
            .navigationTitle("Âm thanh")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Xong") { dismiss() }
                }
            }
        }
        .presentationDetents([.medium])
    }
}

private struct SubtitleSettingsSheet: View {
    let embeddedTracks: [MPVTrack]
    let selectedEmbeddedId: Int?
    let subtitles: [SubtitleItem]
    @Binding var selected: SubtitleItem?
    @Binding var secondary: SubtitleItem?
    @Binding var enableAI: Bool
    @Binding var enableDualSub: Bool
    @Binding var fontSize: Double
    @Binding var bottomOffset: Double
    let isTranslating: Bool
    let statusMessage: String
    let onSelectEmbedded: (Int?) -> Void
    let onSelect: (SubtitleItem?) -> Void
    let onSelectSecondary: (SubtitleItem?) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section("Tùy chỉnh phụ đề") {
                    Toggle("Phụ đề song ngữ (Dual Sub)", isOn: $enableDualSub)
                    Toggle("Tự dịch AI khi thiếu sub Việt", isOn: $enableAI)
                    VStack(alignment: .leading) {
                        Text("Cỡ chữ: \(Int(fontSize)) pt").font(.caption)
                        Slider(value: $fontSize, in: 13...28, step: 1)
                    }
                    VStack(alignment: .leading) {
                        Text("Vị trí cách đáy: \(Int(bottomOffset)) pt").font(.caption)
                        Slider(value: $bottomOffset, in: 20...140, step: 4)
                    }
                    if !statusMessage.isEmpty {
                        Text(statusMessage)
                            .font(.caption)
                            .foregroundColor(JTTheme.textSecondary)
                    }
                }

                if !embeddedTracks.isEmpty {
                    Section("Phụ đề nhúng trong video (MKV)") {
                        ForEach(embeddedTracks) { track in
                            Button {
                                onSelectEmbedded(track.id)
                                dismiss()
                            } label: {
                                HStack {
                                    Text(track.displayLabel)
                                        .font(.subheadline)
                                        .foregroundColor(.white)
                                    Spacer()
                                    if selectedEmbeddedId == track.id {
                                        Image(systemName: "checkmark").foregroundColor(JTTheme.accent)
                                    }
                                }
                            }
                        }
                    }
                }

                Section("Phụ đề chính từ Addon · Dòng 1 (\(subtitles.count))") {
                    Button {
                        onSelectEmbedded(nil)
                        onSelect(nil)
                        dismiss()
                    } label: {
                        HStack {
                            Text("Tắt phụ đề")
                            Spacer()
                            if selected == nil && selectedEmbeddedId == nil {
                                Image(systemName: "checkmark").foregroundColor(JTTheme.accent)
                            }
                        }
                    }

                    ForEach(subtitles) { sub in
                        Button {
                            onSelect(sub)
                            dismiss()
                        } label: {
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(sub.label)
                                        .font(.subheadline)
                                        .foregroundColor(.white)
                                    Text("\(sub.lang.uppercased()) · \(sub.source)")
                                        .font(.caption2)
                                        .foregroundColor(JTTheme.textSecondary)
                                }
                                Spacer()
                                if selected?.id == sub.id && selectedEmbeddedId == nil {
                                    Image(systemName: "checkmark").foregroundColor(JTTheme.accent)
                                }
                            }
                        }
                    }
                }

                if enableDualSub {
                    Section("Phụ đề phụ từ Addon · Dòng 2") {
                        Button {
                            onSelectSecondary(nil)
                            dismiss()
                        } label: {
                            HStack {
                                Text("Tự động / Không chọn thêm")
                                Spacer()
                                if secondary == nil {
                                    Image(systemName: "checkmark").foregroundColor(JTTheme.accent)
                                }
                            }
                        }

                        ForEach(subtitles.filter { $0.id != selected?.id }) { sub in
                            Button {
                                onSelectSecondary(sub)
                                dismiss()
                            } label: {
                                HStack {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(sub.label)
                                            .font(.subheadline)
                                            .foregroundColor(.white)
                                        Text("\(sub.lang.uppercased()) · \(sub.source)")
                                            .font(.caption2)
                                            .foregroundColor(JTTheme.textSecondary)
                                    }
                                    Spacer()
                                    if secondary?.id == sub.id && selectedEmbeddedId == nil {
                                        Image(systemName: "checkmark").foregroundColor(JTTheme.accent)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle(isTranslating ? "Đang dịch AI..." : "Phụ đề & Song ngữ")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Xong") { dismiss() }
                }
            }
        }
        .presentationDetents([.medium, .large])
    }
}
