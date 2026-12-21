import AVFoundation
import AVKit
import SwiftUI

struct PlayerView: View {
    let request: PlayerLaunchRequest
    @EnvironmentObject private var appState: AppState
    @Environment(\.dismiss) private var dismiss

    @State private var player: AVPlayer?
    @State private var isPlaying = true
    @State private var showControls = true
    @State private var currentTime: Double = 0
    @State private var duration: Double = 0
    @State private var isScrubbing = false
    @State private var timeObserver: Any?

    @State private var skipSegments: [SkipSegment] = []
    @State private var subtitles: [SubtitleItem] = []
    @State private var selectedSubtitle: SubtitleItem?
    @State private var primaryCues: [SubtitleCue] = []
    @State private var translatedCues: [SubtitleCue] = []
    @State private var isTranslatingSub = false
    @State private var enableAI = true
    @State private var enableDualSub = true
    @State private var subFontSize: Double = 18
    @State private var subBottomOffset: Double = 46
    @State private var showSubSheet = false
    @State private var lastProgressSaveAt: Double = 0

    private var activeSkip: SkipSegment? {
        skipSegments.first { currentTime >= $0.start && currentTime < ($0.end - 1) }
    }

    private var activeSubDisplay: ActiveSubtitleDisplay? {
        let base = SubtitleEngine.findCue(in: primaryCues, at: currentTime)
        let vi = SubtitleEngine.findCue(in: translatedCues, at: currentTime)
        if let v = vi {
            if enableDualSub, let b = base, b.text != v.text {
                return ActiveSubtitleDisplay(primary: v.text, secondary: b.text)
            }
            return ActiveSubtitleDisplay(primary: v.text, secondary: nil)
        }
        if let b = base {
            return ActiveSubtitleDisplay(primary: b.text, secondary: nil)
        }
        return nil
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            if let player = player {
                AVPlayerLayerView(player: player)
                    .ignoresSafeArea()
                    .onTapGesture {
                        withAnimation(.easeInOut(duration: 0.2)) {
                            showControls.toggle()
                        }
                    }
            } else {
                ProgressView("Đang mở luồng phát...")
                    .tint(JTTheme.accent)
                    .foregroundColor(.white)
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
        .onAppear { setupPlayer() }
        .onDisappear { teardownPlayer() }
        .task { await loadMetadataAndSubtitles() }
        .sheet(isPresented: $showSubSheet) {
            SubtitleSettingsSheet(
                subtitles: subtitles,
                selected: $selectedSubtitle,
                enableAI: $enableAI,
                enableDualSub: $enableDualSub,
                fontSize: $subFontSize,
                bottomOffset: $subBottomOffset,
                isTranslating: isTranslatingSub,
                onSelect: { item in
                    selectedSubtitle = item
                    Task { await applySubtitle(item) }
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
                    Text("\(request.stream.quality) · \(request.stream.provider)")
                        .font(.caption2)
                        .foregroundColor(.white.opacity(0.75))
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

    private func setupPlayer() {
        guard let rawUrl = request.stream.url, let url = URL(string: rawUrl) else { return }
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
        try? AVAudioSession.sharedInstance().setActive(true)

        var options: [String: Any] = [:]
        if !request.stream.headers.isEmpty {
            options["AVURLAssetHTTPHeaderFieldsKey"] = request.stream.headers
        }
        let asset = AVURLAsset(url: url, options: options)
        let item = AVPlayerItem(asset: asset)
        let p = AVPlayer(playerItem: item)
        self.player = p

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
            if currentTime - lastProgressSaveAt >= 15 {
                lastProgressSaveAt = currentTime
                saveProgress(ended: false)
            }
        }

        if request.startPositionSec > 3 {
            p.seek(to: CMTime(seconds: request.startPositionSec, preferredTimescale: 600))
        }
        p.play()
        isPlaying = true
    }

    private func teardownPlayer() {
        saveProgress(ended: duration > 0 && currentTime >= duration - 10)
        if let obs = timeObserver, let p = player {
            p.removeTimeObserver(obs)
        }
        timeObserver = nil
        player?.pause()
        player = nil
    }

    private func togglePlayPause() {
        guard let p = player else { return }
        if isPlaying {
            p.pause()
            isPlaying = false
        } else {
            p.play()
            isPlaying = true
        }
    }

    private func seek(to seconds: Double) {
        player?.seek(to: CMTime(seconds: seconds, preferredTimescale: 600))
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
        if let fn = request.stream.filename { subPayload["filename"] = fn }

        if let subRes = try? await JustinCoreBridge.shared.call("subtitles_load", payload: subPayload, as: SubtitlesResponse.self) {
            subtitles = subRes.subtitles
            if let auto = subRes.subtitles.first(where: { $0.start }) ?? subRes.subtitles.first {
                selectedSubtitle = auto
                await applySubtitle(auto)
            }
        }
    }

    private func applySubtitle(_ item: SubtitleItem?) async {
        guard let item = item else {
            primaryCues = []
            translatedCues = []
            return
        }
        do {
            let raw = try await SubtitleEngine.download(urlString: item.url)
            let parsed = SubtitleEngine.parse(content: raw)
            primaryCues = parsed
            translatedCues = []

            let normLang = item.lang.lowercased()
            let needsTranslate = enableAI && appState.appLang == "vi" && !normLang.hasPrefix("vi") && !normLang.contains("viet")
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
    @Binding var enableAI: Bool
    @Binding var enableDualSub: Bool
    @Binding var fontSize: Double
    @Binding var bottomOffset: Double
    let isTranslating: Bool
    let onSelect: (SubtitleItem?) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section("Tùy chỉnh phụ đề") {
                    Toggle("Tự động dịch AI sang Tiếng Việt", isOn: $enableAI)
                    Toggle("Phụ đề song ngữ (Dual Sub)", isOn: $enableDualSub)
                    VStack(alignment: .leading) {
                        Text("Cỡ chữ: \(Int(fontSize)) pt").font(.caption)
                        Slider(value: $fontSize, in: 13...28, step: 1)
                    }
                    VStack(alignment: .leading) {
                        Text("Vị trí cách đáy: \(Int(bottomOffset)) pt").font(.caption)
                        Slider(value: $bottomOffset, in: 20...140, step: 4)
                    }
                }

                Section("Nguồn phụ đề (\(subtitles.count))") {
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
