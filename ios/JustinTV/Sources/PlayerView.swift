import AVFoundation
import AVKit
import SwiftUI
import VLCKit

struct PlayerView: View {
    let request: PlayerLaunchRequest
    @EnvironmentObject private var appState: AppState
    @Environment(\.dismiss) private var dismiss

    @State private var avPlayer: AVPlayer?
    @StateObject private var vlcController = VLCPlayerController()

    @State private var resolvedURL: URL?
    @State private var usingVLC = false
    @State private var isTorrentSession = false
    @State private var torrentStatusText = ""
    @State private var torrentError: String?
    @State private var isBufferingTorrent = false
    @State private var statsTask: Task<Void, Never>?

    @State private var isPlaying = true
    @State private var showControls = true
    @State private var currentTime: Double = 0
    @State private var duration: Double = 0
    @State private var isScrubbing = false
    @State private var timeObserver: Any?

    @State private var skipSegments: [SkipSegment] = []
    @State private var subtitles: [SubtitleItem] = []
    @State private var selectedSubtitle: SubtitleItem?
    @State private var secondarySubtitle: SubtitleItem?
    @State private var primaryCues: [SubtitleCue] = []
    @State private var secondaryCues: [SubtitleCue] = []
    @State private var translatedCues: [SubtitleCue] = []
    @State private var isTranslatingSub = false
    @State private var enableAI = true
    @State private var enableDualSub = true
    @State private var subFontSize: Double = 18
    @State private var subBottomOffset: Double = 46
    @State private var showSubSheet = false
    @State private var lastProgressSaveAt: Double = 0
    @State private var resolvedFilename: String?

    private var activeSkip: SkipSegment? {
        skipSegments.first { currentTime >= $0.start && currentTime < ($0.end - 1) }
    }

    private var activeSubDisplay: ActiveSubtitleDisplay? {
        let base = SubtitleEngine.findCue(in: primaryCues, at: currentTime)
        let extra = enableDualSub ? SubtitleEngine.findCue(in: secondaryCues, at: currentTime) : nil
        let vi = SubtitleEngine.findCue(in: translatedCues, at: currentTime)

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

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            if usingVLC, resolvedURL != nil {
                VLCPlayerSurface(controller: vlcController)
                    .ignoresSafeArea()
                    .onTapGesture {
                        withAnimation(.easeInOut(duration: 0.2)) {
                            showControls.toggle()
                        }
                    }
            } else if let player = avPlayer {
                AVPlayerLayerView(player: player)
                    .ignoresSafeArea()
                    .onTapGesture {
                        withAnimation(.easeInOut(duration: 0.2)) {
                            showControls.toggle()
                        }
                    }
            }

            if let err = torrentError {
                VStack(spacing: 14) {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .font(.largeTitle)
                        .foregroundColor(.orange)
                    Text(err)
                        .font(.callout)
                        .foregroundColor(.white)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 24)
                    Button("Đóng") {
                        teardownPlayer()
                        dismiss()
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(JTTheme.accent)
                }
            } else if isBufferingTorrent || (resolvedURL == nil) || (usingVLC && vlcController.isBuffering) {
                VStack(spacing: 12) {
                    if !torrentStatusText.isEmpty {
                        Text(torrentStatusText)
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 16)
                            .padding(.vertical, 8)
                            .background(Color.black.opacity(0.65))
                            .clipShape(Capsule())
                    }
                    ProgressView()
                        .tint(JTTheme.accent)
                        .scaleEffect(1.25)
                }
                .allowsHitTesting(false)
            }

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
                    .padding(.bottom, subBottomOffset + (showControls ? 82 : 0))
                }
                .allowsHitTesting(false)
            }

            if showControls {
                controlsOverlay
            }

            if let skip = activeSkip {
                VStack {
                    Spacer()
                    HStack {
                        Spacer()
                        Button {
                            seek(to: skip.end)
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
                        .padding(.bottom, showControls ? 110 : 40)
                    }
                }
            }
        }
        .statusBarHidden(true)
        .onAppear {
            try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
            try? AVAudioSession.sharedInstance().setActive(true)
            Task { await startPlaybackFlow() }
        }
        .onDisappear { teardownPlayer() }
        .sheet(isPresented: $showSubSheet) {
            SubtitleSettingsSheet(
                subtitles: subtitles,
                selected: $selectedSubtitle,
                secondary: $secondarySubtitle,
                enableAI: $enableAI,
                enableDualSub: $enableDualSub,
                fontSize: $subFontSize,
                bottomOffset: $subBottomOffset,
                isTranslating: isTranslatingSub,
                onSelect: { item in
                    selectedSubtitle = item
                    Task { await applySubtitle(item) }
                },
                onSelectSecondary: { item in
                    secondarySubtitle = item
                    Task { await applySecondarySubtitle(item) }
                }
            )
        }
    }

    private var controlsOverlay: some View {
        VStack {
            HStack(spacing: 12) {
                Button {
                    saveProgress(ended: false)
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
                    .foregroundColor(.white.opacity(0.75))
                    .lineLimit(1)
                }
                Spacer()

                Button {
                    showSubSheet = true
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: "captions.bubble.fill")
                        if isTranslatingSub {
                            ProgressView().scaleEffect(0.6).tint(.white)
                        }
                    }
                    .font(.headline)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .background(Color.black.opacity(0.5))
                    .foregroundColor(.white)
                    .clipShape(Capsule())
                }
            }
            .padding(.horizontal, 20)
            .padding(.top, 18)

            Spacer()

            HStack(spacing: 40) {
                Button { seek(to: max(0, currentTime - 10)) } label: {
                    Image(systemName: "gobackward.10")
                        .font(.system(size: 30))
                        .foregroundColor(.white)
                }
                Button { togglePlayPause() } label: {
                    Image(systemName: isPlaying ? "pause.circle.fill" : "play.circle.fill")
                        .font(.system(size: 56))
                        .foregroundColor(.white)
                }
                Button { seek(to: min(max(duration, 1), currentTime + 10)) } label: {
                    Image(systemName: "goforward.10")
                        .font(.system(size: 30))
                        .foregroundColor(.white)
                }
            }

            Spacer()

            VStack(spacing: 6) {
                Slider(
                    value: Binding(
                        get: { duration > 0 ? currentTime : 0 },
                        set: { newVal in
                            isScrubbing = true
                            currentTime = newVal
                        }
                    ),
                    in: 0...max(duration, 1),
                    onEditingChanged: { editing in
                        if !editing {
                            isScrubbing = false
                            seek(to: currentTime)
                        }
                    }
                )
                .tint(JTTheme.accent)

                HStack {
                    Text(formatTime(currentTime))
                    Spacer()
                    Text(formatTime(duration))
                }
                .font(.caption2.monospacedDigit())
                .foregroundColor(.white.opacity(0.85))
            }
            .padding(.horizontal, 20)
            .padding(.bottom, 24)
        }
        .background(
            LinearGradient(
                colors: [Color.black.opacity(0.65), .clear, Color.black.opacity(0.75)],
                startPoint: .top,
                endPoint: .bottom
            )
            .ignoresSafeArea()
        )
    }

    private func startPlaybackFlow() async {
        resolvedFilename = request.stream.filename
        if request.stream.isDirectPlayable, let raw = request.stream.url, let url = URL(string: raw) {
            let lower = raw.lowercased()
            let needsVLC = lower.contains(".mkv") || lower.contains(".avi") || lower.contains(".wmv")
            resolvedURL = url
            usingVLC = needsVLC
            if needsVLC {
                startVLC(url: url, headers: request.stream.headers)
            } else {
                startAVPlayer(url: url, headers: request.stream.headers)
            }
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
            usingVLC = true
            isBufferingTorrent = false
            startVLC(url: url, headers: [:])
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

    private func startAVPlayer(url: URL, headers: [String: String]) {
        var options: [String: Any] = [:]
        if !headers.isEmpty {
            options["AVURLAssetHTTPHeaderFieldsKey"] = headers
        }
        let asset = AVURLAsset(url: url, options: options)
        let item = AVPlayerItem(asset: asset)
        let p = AVPlayer(playerItem: item)
        avPlayer = p

        let interval = CMTime(seconds: 0.5, preferredTimescale: 600)
        timeObserver = p.addPeriodicTimeObserver(forInterval: interval, queue: .main) { time in
            if !isScrubbing {
                let sec = CMTimeGetSeconds(time)
                if sec.isFinite { currentTime = sec }
            }
            if let dur = p.currentItem?.duration {
                let dSec = CMTimeGetSeconds(dur)
                if dSec.isFinite && dSec > 0 { duration = dSec }
            }
            maybeSavePeriodicProgress()
        }

        if request.startPositionSec > 3 {
            p.seek(to: CMTime(seconds: request.startPositionSec, preferredTimescale: 600))
        }
        p.play()
        isPlaying = true
    }

    private func startVLC(url: URL, headers: [String: String]) {
        vlcController.onTimeUpdate = { cur, dur in
            if !isScrubbing {
                currentTime = cur
            }
            if dur > 0 {
                duration = dur
            }
            maybeSavePeriodicProgress()
        }
        vlcController.onPlayingChange = { playing in
            isPlaying = playing
        }
        vlcController.play(url: url, headers: headers, startSeconds: request.startPositionSec)
        isPlaying = true
    }

    private func maybeSavePeriodicProgress() {
        if currentTime - lastProgressSaveAt >= 15 {
            lastProgressSaveAt = currentTime
            saveProgress(ended: false)
        }
    }

    private func teardownPlayer() {
        statsTask?.cancel()
        statsTask = nil
        saveProgress(ended: duration > 0 && currentTime >= duration - 10)
        if let obs = timeObserver, let p = avPlayer {
            p.removeTimeObserver(obs)
        }
        timeObserver = nil
        avPlayer?.pause()
        avPlayer = nil
        vlcController.stop()
        if isTorrentSession {
            Task {
                _ = try? await JustinCoreBridge.shared.call("torrent_stop", as: TorrentStopResponse.self)
            }
        }
    }

    private func togglePlayPause() {
        if usingVLC {
            vlcController.togglePlayPause()
        } else if let p = avPlayer {
            if isPlaying {
                p.pause()
                isPlaying = false
            } else {
                p.play()
                isPlaying = true
            }
        }
    }

    private func seek(to seconds: Double) {
        if usingVLC {
            vlcController.seek(to: seconds)
        } else {
            avPlayer?.seek(to: CMTime(seconds: seconds, preferredTimescale: 600))
        }
        currentTime = seconds
    }

    private func saveProgress(ended: Bool) {
        let offMs = Int64(max(0, currentTime) * 1000)
        let durMs = Int64(max(0, duration) * 1000)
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
            if let auto = subRes.subtitles.first(where: { $0.start }) ?? subRes.subtitles.first {
                selectedSubtitle = auto
                await applySubtitle(auto)
            }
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
            secondaryCues = SubtitleEngine.parse(content: raw)
        } catch {
            secondaryCues = []
        }
    }

    private func applySubtitle(_ item: SubtitleItem?, autoPairSecondary: Bool = true) async {
        guard let item = item else {
            primaryCues = []
            translatedCues = []
            secondarySubtitle = nil
            secondaryCues = []
            return
        }
        do {
            let raw = try await SubtitleEngine.download(urlString: item.url)
            let parsed = SubtitleEngine.parse(content: raw)
            primaryCues = parsed
            translatedCues = []

            let isVi = isVietnameseSub(item)
            if isVi {
                if enableDualSub && autoPairSecondary {
                    if let currentSec = secondarySubtitle, currentSec.id != item.id, !isVietnameseSub(currentSec) {
                        // Keep user's existing secondary subtitle
                    } else if let pair = subtitles.first(where: { $0.id != item.id && isEnglishSub($0) })
                        ?? subtitles.first(where: { $0.id != item.id && !isVietnameseSub($0) }) {
                        secondarySubtitle = pair
                        await applySecondarySubtitle(pair)
                    }
                }
                return
            }

            let needsTranslate = enableAI && appState.appLang == "vi"
            if needsTranslate {
                isTranslatingSub = true
                defer { isTranslatingSub = false }
                if let aiCues = try? await SubtitleEngine.translateSubtitleFile(urlString: item.url, targetLang: "vi"), !aiCues.isEmpty {
                    translatedCues = aiCues
                }
            }
        } catch {
            primaryCues = []
            translatedCues = []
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

final class VLCPlayerController: NSObject, ObservableObject, VLCMediaPlayerDelegate {
    let mediaPlayer = VLCMediaPlayer()
    @Published var isBuffering = true
    var onTimeUpdate: ((Double, Double) -> Void)?
    var onPlayingChange: ((Bool) -> Void)?

    private var pendingStartSec: Double = 0
    private var didSeekInitial = false
    private weak var attachedView: UIView?
    private var pendingPlay: (url: URL, headers: [String: String], startSeconds: Double)?

    override init() {
        super.init()
        mediaPlayer.delegate = self
    }

    func attach(to view: UIView) {
        if attachedView !== view {
            attachedView = view
            mediaPlayer.drawable = view
        } else if (mediaPlayer.drawable as? UIView) !== view {
            mediaPlayer.drawable = view
        }
        startPendingIfReady()
    }

    func viewLayoutDidUpdate(_ view: UIView) {
        attach(to: view)
        startPendingIfReady()
    }

    func play(url: URL, headers: [String: String], startSeconds: Double) {
        pendingStartSec = startSeconds
        didSeekInitial = false
        isBuffering = true
        pendingPlay = (url, headers, startSeconds)
        startPendingIfReady()
    }

    private func startPendingIfReady() {
        guard let req = pendingPlay else { return }
        guard let view = attachedView, view.window != nil, view.bounds.width > 1, view.bounds.height > 1 else {
            return
        }
        pendingPlay = nil

        let media = VLCMedia(url: req.url)
        var options: [String: Any] = [
            "network-caching": 3000,
            "file-caching": 1500
        ]
        if let ua = req.headers["User-Agent"] {
            options["http-user-agent"] = ua
        }
        if let ref = req.headers["Referer"] {
            options["http-referrer"] = ref
        }
        media.addOptions(options)

        if (mediaPlayer.drawable as? UIView) !== view {
            mediaPlayer.drawable = view
        }
        mediaPlayer.videoAspectRatio = nil
        mediaPlayer.scaleFactor = 0
        mediaPlayer.media = media
        mediaPlayer.play()
    }

    func togglePlayPause() {
        if mediaPlayer.isPlaying {
            mediaPlayer.pause()
            onPlayingChange?(false)
        } else {
            mediaPlayer.play()
            onPlayingChange?(true)
        }
    }

    func seek(to seconds: Double) {
        let targetMs = Int32(min(max(0, seconds * 1000.0), Double(Int32.max - 1)))
        mediaPlayer.time = VLCTime(int: targetMs)
    }

    func stop() {
        pendingPlay = nil
        mediaPlayer.stop()
        mediaPlayer.media = nil
        mediaPlayer.drawable = nil
        attachedView = nil
    }

    func mediaPlayerStateChanged(_ aNotification: Notification) {
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            switch self.mediaPlayer.state {
            case .playing:
                self.isBuffering = false
                self.onPlayingChange?(true)
                if !self.didSeekInitial && self.pendingStartSec > 3 {
                    self.didSeekInitial = true
                    self.seek(to: self.pendingStartSec)
                }
            case .paused:
                self.isBuffering = false
                self.onPlayingChange?(false)
            case .buffering, .opening:
                self.isBuffering = true
            case .ended, .stopped, .error:
                self.isBuffering = false
                self.onPlayingChange?(false)
            default:
                break
            }
        }
    }

    func mediaPlayerTimeChanged(_ aNotification: Notification) {
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            let cur = Double(self.mediaPlayer.time.intValue) / 1000.0
            let dur = Double(self.mediaPlayer.media?.length.intValue ?? 0) / 1000.0
            if cur >= 0 {
                self.isBuffering = false
                self.onTimeUpdate?(cur, max(0, dur))
            }
        }
    }
}

private final class VLCDrawableContainerView: UIView {
    weak var controller: VLCPlayerController?

    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window != nil {
            controller?.viewLayoutDidUpdate(self)
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        if bounds.width > 1 && bounds.height > 1 {
            controller?.viewLayoutDidUpdate(self)
        }
    }
}

private struct VLCPlayerSurface: UIViewRepresentable {
    let controller: VLCPlayerController

    func makeUIView(context: Context) -> VLCDrawableContainerView {
        let view = VLCDrawableContainerView()
        view.backgroundColor = .black
        view.clipsToBounds = true
        view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.controller = controller
        controller.attach(to: view)
        return view
    }

    func updateUIView(_ uiView: VLCDrawableContainerView, context: Context) {
        uiView.controller = controller
        controller.viewLayoutDidUpdate(uiView)
    }
}

private struct AVPlayerLayerView: UIViewControllerRepresentable {
    let player: AVPlayer

    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let vc = AVPlayerViewController()
        vc.player = player
        vc.showsPlaybackControls = false
        vc.videoGravity = .resizeAspect
        return vc
    }

    func updateUIViewController(_ uiViewController: AVPlayerViewController, context: Context) {
        if uiViewController.player !== player {
            uiViewController.player = player
        }
    }
}

private struct SubtitleSettingsSheet: View {
    let subtitles: [SubtitleItem]
    @Binding var selected: SubtitleItem?
    @Binding var secondary: SubtitleItem?
    @Binding var enableAI: Bool
    @Binding var enableDualSub: Bool
    @Binding var fontSize: Double
    @Binding var bottomOffset: Double
    let isTranslating: Bool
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
                }

                Section("Phụ đề chính · Dòng 1 (\(subtitles.count))") {
                    Button {
                        onSelect(nil)
                        dismiss()
                    } label: {
                        HStack {
                            Text("Tắt phụ đề")
                            Spacer()
                            if selected == nil {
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
                                if selected?.id == sub.id {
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
                                    if secondary?.id == sub.id {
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
