import AVFoundation
import SwiftUI
import UIKit

struct PlayerView: View {
    let request: PlayerLaunchRequest
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var settings: AppSettings
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase

    @StateObject private var mpvHost = MPVPlayerHost()

    // Live mutable playback context (supports in-player episode/stream switching)
    @State private var currentStream: StreamItem
    @State private var currentVideoId: String
    @State private var currentTitle: String
    @State private var currentStartPos: Double

    @State private var resolvedURL: URL?
    @State private var isTorrentSession = false
    @State private var torrentStatusText = ""
    @State private var torrentError: String?
    @State private var torrentStallSeconds: Int = 0
    @State private var lastTorrentLivePeers: Int = 0
    @State private var lastTorrentSeenPeers: Int = 0
    @State private var isBufferingTorrent = false
    @State private var statsTask: Task<Void, Never>?
    @State private var hideControlsTask: Task<Void, Never>?
    @State private var toastTask: Task<Void, Never>?
    @State private var hudToastText: String?

    @State private var showControls = true
    @State private var isLocked = false
    @State private var isScrubbing = false
    @State private var scrubTime: Double = 0

    // Gesture states
    @State private var isHoldingSpeed = false
    @State private var speedBeforeHold: Double = 1.0
    @State private var activeVerticalGesture: VerticalGestureSide?
    @State private var gestureStartValue: Double = 0
    @State private var gestureHudValue: Double = 0

    // Skip & Next Episode
    @State private var skipSegments: [SkipSegment] = []
    @State private var autoSkippedIds: Set<String> = []
    @State private var dismissedNextEpisode = false
    @State private var nextEpCountdown: Int? = nil
    @State private var nextEpTimerTask: Task<Void, Never>?

    // Sleep timer & auto-fallback
    @State private var sleepTimerMode: SleepTimerOption = .off
    @State private var sleepRemainingSec: Int = 0
    @State private var sleepTimerTask: Task<Void, Never>?
    @State private var failedStreamIds: Set<String> = []
    @State private var autoFallbackAttempts = 0
    @State private var isManualStreamSelection: Bool
    @State private var playbackGeneration: Int = 0
    @State private var playbackTask: Task<Void, Never>?
    @State private var fallbackTask: Task<Void, Never>?
    @State private var hasTornDown = false
    @State private var wasPlayingBeforeBackground = false

    // Subtitles
    @State private var subtitles: [SubtitleItem] = []
    @State private var selectedSubtitle: SubtitleItem?
    @State private var secondarySubtitle: SubtitleItem?
    @State private var selectedEmbeddedSubId: Int?
    @State private var primaryCues: [SubtitleCue] = []
    @State private var basePrimaryCues: [SubtitleCue] = []
    @State private var secondaryCues: [SubtitleCue] = []
    @State private var translatedCues: [SubtitleCue] = []
    @State private var baseTranslatedCues: [SubtitleCue] = []
    @State private var isTranslatingSub = false
    @State private var isSyncingSub = false
    @State private var subtitleStatusMessage = ""

    // Sheets
    @State private var showSubSheet = false
    @State private var showAudioSheet = false
    @State private var showVideoSheet = false
    @State private var showEpisodesSheet = false
    @State private var showStreamSwitchSheet = false

    @State private var lastProgressSaveAt: Double = 0
    @State private var resolvedFilename: String?

    init(request: PlayerLaunchRequest) {
        self.request = request
        _currentStream = State(initialValue: request.stream)
        _currentVideoId = State(initialValue: request.videoId)
        _currentTitle = State(initialValue: request.title)
        _currentStartPos = State(initialValue: request.startPositionSec)
        _isManualStreamSelection = State(initialValue: request.isManualSelection)
    }

    private enum VerticalGestureSide {
        case brightness
        case volume
    }

    private enum SleepTimerOption: Equatable {
        case off
        case minutes(Int)
        case endOfEpisode
    }

    private var displayTime: Double {
        isScrubbing ? scrubTime : mpvHost.currentTime
    }

    private var activeSkip: SkipSegment? {
        skipSegments.first { displayTime >= $0.start && displayTime < ($0.end - 1) }
    }

    private var nextEpisode: EpisodeInfo? {
        let eps = request.meta.episodes.sorted {
            if $0.season != $1.season { return $0.season < $1.season }
            return $0.episode < $1.episode
        }
        guard let idx = eps.firstIndex(where: { $0.id == currentVideoId }), idx + 1 < eps.count else {
            return nil
        }
        return eps[idx + 1]
    }

    private var shouldShowNextEpisodeCard: Bool {
        guard settings.autoPlayNextEpisode,
              !dismissedNextEpisode,
              !isLocked,
              nextEpisode != nil,
              mpvHost.duration > 60 else { return false }
        let remaining = mpvHost.duration - displayTime
        return remaining > 0 && remaining <= 25
    }

    private var activeSubDisplay: ActiveSubtitleDisplay? {
        if selectedEmbeddedSubId != nil {
            let txt = mpvHost.embeddedSubText
            return txt.isEmpty ? nil : ActiveSubtitleDisplay(primary: txt, secondary: nil)
        }
        let adjustedTime = displayTime - settings.subDelaySec
        let base = SubtitleEngine.findCue(in: primaryCues, at: adjustedTime)
        let extra = settings.enableDualSub ? SubtitleEngine.findCue(in: secondaryCues, at: adjustedTime) : nil
        let vi = SubtitleEngine.findCue(in: translatedCues, at: adjustedTime)

        func pairDisplay(_ top: String, _ bottom: String?) -> ActiveSubtitleDisplay {
            if settings.enableDualSub, let b = bottom, !b.isEmpty, b != top {
                return settings.swapDualSubOrder
                    ? ActiveSubtitleDisplay(primary: b, secondary: top)
                    : ActiveSubtitleDisplay(primary: top, secondary: b)
            }
            return ActiveSubtitleDisplay(primary: top, secondary: nil)
        }

        if let v = vi {
            let sec = extra?.text ?? base?.text
            return pairDisplay(v.text, sec)
        }
        if let b = base {
            return pairDisplay(b.text, extra?.text)
        }
        if settings.enableDualSub, let s = extra?.text {
            return ActiveSubtitleDisplay(primary: s, secondary: nil)
        }
        return nil
    }

    private var displayError: String? {
        if let te = torrentError {
            return te
        }
        guard let mpvErr = mpvHost.playbackError else {
            return nil
        }
        if isTorrentSession && lastTorrentLivePeers == 0 && mpvHost.currentTime < 0.5 {
            if lastTorrentSeenPeers > 0 {
                return "Nguồn Torrent này không có máy chia sẻ kết nối được (0 peer sống / \(lastTorrentSeenPeers) IP) — bấm Đổi nguồn để chọn KKPhim hoặc nguồn khác."
            }
            return "Không tìm thấy máy chia sẻ P2P cho nguồn này — bấm Đổi nguồn để chọn KKPhim hoặc nguồn khác."
        }
        return mpvErr
    }

    private var isBuffering: Bool {
        displayError == nil && (isBufferingTorrent || resolvedURL == nil || mpvHost.isBuffering)
    }

    private var anySheetPresented: Bool {
        showSubSheet || showAudioSheet || showVideoSheet || showEpisodesSheet || showStreamSwitchSheet
    }

    var body: some View {
        let palette = settings.palette

        ZStack {
            Color.black.ignoresSafeArea()

            // Unified Nuvio MPVKit + MoltenVK Metal surface
            MPVPlayerSurface(host: mpvHost)
                .ignoresSafeArea()

            // Gesture layer (tap, double-tap seek, vertical swipe brightness/volume, hold speed)
            gestureLayer
                .ignoresSafeArea()

            // Hold-to-speed floating badge at top
            if isHoldingSpeed {
                VStack {
                    HStack(spacing: 6) {
                        Image(systemName: "forward.fill")
                            .font(.caption.weight(.bold))
                        Text(String(format: "%.2gx", settings.holdToSpeedValue))
                            .font(.caption.weight(.black))
                    }
                    .foregroundColor(palette.onAccent)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 7)
                    .background(palette.accentGradient)
                    .clipShape(Capsule())
                    .padding(.top, 20)
                    Spacer()
                }
                .allowsHitTesting(false)
                .transition(.opacity)
            }

            // Vertical swipe brightness/volume HUD pill
            if let side = activeVerticalGesture {
                verticalGestureHUD(side: side, value: gestureHudValue, palette: palette)
                    .allowsHitTesting(false)
            }

            // Seek / action toast pill
            if let toast = hudToastText {
                Text(toast)
                    .font(.subheadline.weight(.bold))
                    .foregroundColor(.white)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 8)
                    .background(.ultraThinMaterial)
                    .background(Color.black.opacity(0.55))
                    .clipShape(Capsule())
                    .overlay(Capsule().stroke(Color.white.opacity(0.18), lineWidth: 0.7))
                    .transition(.opacity)
                    .allowsHitTesting(false)
            }

            // Error overlay
            if let err = displayError {
                errorOverlay(err: err, palette: palette)
            } else if isBuffering {
                VStack(spacing: 12) {
                    VStack(spacing: 12) {
                        if !torrentStatusText.isEmpty && settings.showStreamBadgesInPlayer {
                            Text(torrentStatusText)
                                .font(.subheadline.weight(.semibold))
                                .foregroundColor(.white)
                                .padding(.horizontal, 16)
                                .padding(.vertical, 8)
                                .background(.ultraThinMaterial)
                                .background(Color.black.opacity(0.52))
                                .clipShape(Capsule())
                        }
                        ProgressView()
                            .tint(palette.accent)
                            .scaleEffect(1.25)
                    }
                    .allowsHitTesting(false)

                    if isTorrentSession && torrentStallSeconds >= 10 {
                        Button {
                            showStreamSwitchSheet = true
                        } label: {
                            Label("P2P đang chậm · Đổi nguồn khác", systemImage: "arrow.triangle.2.circlepath")
                                .font(.caption.weight(.bold))
                                .foregroundColor(.white)
                                .padding(.horizontal, 16)
                                .padding(.vertical, 9)
                                .background(palette.accentGradient)
                                .clipShape(Capsule())
                                .shadow(color: .black.opacity(0.45), radius: 8, x: 0, y: 3)
                        }
                        .buttonStyle(.plain)
                        .padding(.top, 4)
                    }
                }
            }

            // Crisp SwiftUI Dual Sub overlay
            if let sub = activeSubDisplay {
                VStack(spacing: 4) {
                    Spacer()
                    VStack(spacing: 3) {
                        Text(sub.primary)
                            .font(.system(size: settings.subFontSize, weight: settings.subBold ? .semibold : .regular))
                            .foregroundColor(Color(hex: settings.subTextColorHex))
                            .multilineTextAlignment(.center)
                            .shadow(color: settings.subShadowEnabled ? .black : .clear, radius: 3, x: 0, y: 1)
                        if let sec = sub.secondary, !sec.isEmpty {
                            Text(sec)
                                .font(.system(size: max(12, settings.subFontSize - 4), weight: .regular))
                                .foregroundColor(Color(hex: settings.subSecondaryColorHex))
                                .multilineTextAlignment(.center)
                                .shadow(color: settings.subShadowEnabled ? .black : .clear, radius: 3, x: 0, y: 1)
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(Color.black.opacity(settings.subBackgroundOpacity))
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                    .padding(.horizontal, 24)
                    .padding(.bottom, settings.subBottomOffset + ((showControls && !isLocked) ? 104 : 0))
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
                                    .background(.ultraThinMaterial)
                                    .background(Color.black.opacity(0.55))
                                    .foregroundColor(.white)
                                    .clipShape(Capsule())
                                    .overlay(Capsule().stroke(Color.white.opacity(0.22), lineWidth: 0.7))
                            }
                            .padding(.top, 18)
                            .padding(.trailing, 20)
                        }
                        Spacer()
                    }
                }
            } else if showControls {
                controlsOverlay(palette: palette)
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
                                .background(.ultraThinMaterial)
                                .background(Color.black.opacity(0.58))
                                .foregroundColor(.white)
                                .overlay(Capsule().stroke(Color.white.opacity(0.35), lineWidth: 0.9))
                                .clipShape(Capsule())
                        }
                        .padding(.trailing, 24)
                        .padding(.bottom, showControls ? 128 : 34)
                    }
                }
            }

            // Next Episode floating card
            if shouldShowNextEpisodeCard, let nextEp = nextEpisode {
                VStack {
                    Spacer()
                    HStack {
                        Spacer()
                        nextEpisodeCard(nextEp, palette: palette)
                            .padding(.trailing, 20)
                            .padding(.bottom, showControls ? 128 : 28)
                    }
                }
                .transition(.move(edge: .trailing).combined(with: .opacity))
            }
        }
        .statusBarHidden(true)
        .persistentSystemOverlays(.hidden)
        .onAppear {
            mpvHost.applyInitialConfig(settings.buildMPVInitialConfig())
            if settings.autoLandscapePlayer {
                OrientationLockCoordinator.shared.setLandscapeLock(true)
            }
            UIApplication.shared.isIdleTimerDisabled = settings.keepScreenAwake
            try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
            try? AVAudioSession.sharedInstance().setActive(true)
            mpvHost.onPeriodicTick = { cur, _ in
                if abs(cur - lastProgressSaveAt) >= 15 {
                    lastProgressSaveAt = cur
                    saveProgress(ended: false)
                }
                checkAutoSkip(at: cur)
                if sleepTimerMode == .endOfEpisode && mpvHost.duration > 30 && cur >= mpvHost.duration - 3 {
                    triggerSleepTimerShutdown()
                }
            }
            scheduleControlsAutoHide()
            launchCurrentPlayback(stopPreviousTorrent: false)
        }
        .onChange(of: scenePhase) { phase in
            switch phase {
            case .background:
                wasPlayingBeforeBackground = mpvHost.isPlaying
                mpvHost.setPaused(true)
                saveProgress(ended: false)
            case .active:
                if wasPlayingBeforeBackground && !hasTornDown {
                    wasPlayingBeforeBackground = false
                    mpvHost.setPaused(false)
                }
            default:
                break
            }
        }
        .onChange(of: isLocked) { locked in
            if locked && isHoldingSpeed {
                isHoldingSpeed = false
                mpvHost.setSpeed(speedBeforeHold)
            }
        }
        .onChange(of: anySheetPresented) { presented in
            if presented && isHoldingSpeed {
                isHoldingSpeed = false
                mpvHost.setSpeed(speedBeforeHold)
            }
        }
        .onDisappear {
            teardownPlayer()
        }
        .onChange(of: mpvHost.embeddedSubTracks) { tracks in
            if primaryCues.isEmpty && selectedEmbeddedSubId == nil && !tracks.isEmpty && settings.preferredSubLang != "off" {
                autoSelectEmbeddedFallback(tracks)
            }
        }
        .onChange(of: shouldShowNextEpisodeCard) { visible in
            if visible {
                startNextEpisodeCountdownIfNeeded()
            } else {
                cancelNextEpisodeCountdown()
            }
        }
        .onChange(of: mpvHost.playbackError) { err in
            if err != nil && !isManualStreamSelection {
                attemptAutoFallbackStream(forGeneration: playbackGeneration)
            }
        }
        .sheet(isPresented: $showAudioSheet) {
            AudioTrackSheet(
                tracks: mpvHost.audioTracks,
                host: mpvHost
            )
            .environmentObject(settings)
        }
        .sheet(isPresented: $showVideoSheet) {
            InPlayerVideoSettingsSheet(host: mpvHost)
                .environmentObject(settings)
        }
        .sheet(isPresented: $showEpisodesSheet) {
            InPlayerEpisodesSheet(
                meta: request.meta,
                currentVideoId: currentVideoId,
                onSelect: { ep in
                    showEpisodesSheet = false
                    switchToEpisode(ep)
                }
            )
            .environmentObject(settings)
        }
        .sheet(isPresented: $showStreamSwitchSheet) {
            InPlayerStreamSwitcherSheet(
                meta: request.meta,
                videoId: currentVideoId,
                currentStreamId: currentStream.id,
                onSelect: { newStream in
                    showStreamSwitchSheet = false
                    switchToStream(newStream, isManual: true)
                }
            )
            .environmentObject(settings)
        }
        .sheet(isPresented: $showSubSheet) {
            SubtitleSettingsSheet(
                embeddedTracks: mpvHost.embeddedSubTracks,
                selectedEmbeddedId: selectedEmbeddedSubId,
                subtitles: subtitles,
                selected: $selectedSubtitle,
                secondary: $secondarySubtitle,
                isTranslating: isTranslatingSub,
                isSyncing: isSyncingSub,
                canAutoSync: selectedSubtitle != nil && !primaryCues.isEmpty,
                statusMessage: subtitleStatusMessage,
                onDelayChanged: { newDelay in
                    settings.subDelaySec = newDelay
                    mpvHost.setSubDelay(newDelay)
                },
                onAutoSync: {
                    Task { await runAutoSyncSubtitle() }
                },
                onSelectEmbedded: { trackId in
                    selectedEmbeddedSubId = trackId
                    if trackId != nil {
                        selectedSubtitle = nil
                        secondarySubtitle = nil
                        primaryCues = []
                        basePrimaryCues = []
                        secondaryCues = []
                        translatedCues = []
                        baseTranslatedCues = []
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
                },
                onAutoPairSecondary: {
                    guard let current = selectedSubtitle else { return }
                    Task {
                        if let pair = pickBestSecondarySubtitle(primary: current) {
                            secondarySubtitle = pair
                            await applySecondarySubtitle(pair)
                        } else {
                            secondarySubtitle = nil
                            secondaryCues = []
                        }
                    }
                },
                onReapplySubtitles: {
                    Task {
                        if settings.preferredSubLang == "off" {
                            selectedEmbeddedSubId = nil
                            mpvHost.selectEmbeddedSubtitle(nil)
                            selectedSubtitle = nil
                            secondarySubtitle = nil
                            primaryCues = []
                            basePrimaryCues = []
                            secondaryCues = []
                            translatedCues = []
                            baseTranslatedCues = []
                            subtitleStatusMessage = "Đã tắt phụ đề"
                        } else if let current = selectedSubtitle {
                            _ = await applySubtitle(current, autoPairSecondary: true)
                        } else {
                            await loadMetadataAndSubtitles()
                        }
                    }
                }
            )
            .environmentObject(settings)
        }
    }

    // MARK: - Gesture Layer

    private var gestureLayer: some View {
        GeometryReader { geo in
            let w = geo.size.width
            let h = geo.size.height

            HStack(spacing: 0) {
                Color.clear
                    .contentShape(Rectangle())
                    .onTapGesture(count: 2) {
                        guard !isLocked else { return }
                        performRelativeSeek(-Double(settings.seekStepSeconds))
                    }
                    .onTapGesture(count: 1) {
                        handleSurfaceTap()
                    }
                    .gesture(
                        DragGesture(minimumDistance: 24)
                            .onChanged { value in
                                guard settings.touchGesturesEnabled, !isLocked else { return }
                                // Ignore drags starting near top/bottom bars
                                guard value.startLocation.y > 54 && value.startLocation.y < h - 84 else { return }
                                guard abs(value.translation.height) > abs(value.translation.width) else { return }
                                if activeVerticalGesture == nil {
                                    activeVerticalGesture = .brightness
                                    gestureStartValue = Double(UIScreen.main.brightness)
                                    if isHoldingSpeed {
                                        isHoldingSpeed = false
                                        mpvHost.setSpeed(speedBeforeHold)
                                    }
                                }
                                if activeVerticalGesture == .brightness {
                                    let delta = -Double(value.translation.height) / Double(max(h * 0.55, 180))
                                    let next = min(max(gestureStartValue + delta, 0.05), 1.0)
                                    UIScreen.main.brightness = CGFloat(next)
                                    gestureHudValue = next
                                }
                            }
                            .onEnded { _ in
                                activeVerticalGesture = nil
                            }
                    )

                Color.clear
                    .contentShape(Rectangle())
                    .onTapGesture(count: 2) {
                        guard !isLocked else { return }
                        performRelativeSeek(Double(settings.seekStepSeconds))
                    }
                    .onTapGesture(count: 1) {
                        handleSurfaceTap()
                    }
                    .gesture(
                        DragGesture(minimumDistance: 24)
                            .onChanged { value in
                                guard settings.touchGesturesEnabled, !isLocked else { return }
                                guard value.startLocation.y > 54 && value.startLocation.y < h - 84 else { return }
                                guard abs(value.translation.height) > abs(value.translation.width) else { return }
                                if activeVerticalGesture == nil {
                                    activeVerticalGesture = .volume
                                    gestureStartValue = mpvHost.volume
                                    if isHoldingSpeed {
                                        isHoldingSpeed = false
                                        mpvHost.setSpeed(speedBeforeHold)
                                    }
                                }
                                if activeVerticalGesture == .volume {
                                    let delta = -Double(value.translation.height) / Double(max(h * 0.55, 180)) * 150.0
                                    let next = min(max(gestureStartValue + delta, 0), 150)
                                    mpvHost.setVolume(next)
                                    gestureHudValue = next / 150.0
                                }
                            }
                            .onEnded { _ in
                                activeVerticalGesture = nil
                            }
                    )
            }
            .frame(width: w, height: h)
            .simultaneousGesture(
                LongPressGesture(minimumDuration: 0.35)
                    .onEnded { _ in
                        guard settings.holdToSpeedEnabled,
                              !isLocked,
                              !anySheetPresented,
                              activeVerticalGesture == nil,
                              mpvHost.isPlaying else { return }
                        UIImpactFeedbackGenerator(style: .medium).impactOccurred()
                        speedBeforeHold = mpvHost.speed
                        isHoldingSpeed = true
                        mpvHost.setSpeed(settings.holdToSpeedValue)
                    }
                    .sequenced(before: DragGesture(minimumDistance: 0))
                    .onEnded { _ in
                        if isHoldingSpeed {
                            isHoldingSpeed = false
                            mpvHost.setSpeed(speedBeforeHold)
                        }
                    }
            )
        }
    }

    private func verticalGestureHUD(side: VerticalGestureSide, value: Double, palette: NuvioPalette) -> some View {
        HStack {
            if side == .brightness {
                Spacer().frame(width: 28)
            } else {
                Spacer()
            }

            VStack(spacing: 8) {
                Image(systemName: side == .brightness ? "sun.max.fill" : (value <= 0.01 ? "speaker.slash.fill" : "speaker.wave.3.fill"))
                    .font(.subheadline.weight(.bold))
                    .foregroundColor(.white)
                ZStack(alignment: .bottom) {
                    Capsule()
                        .fill(Color.white.opacity(0.25))
                        .frame(width: 5, height: 92)
                    Capsule()
                        .fill(palette.accentGradient)
                        .frame(width: 5, height: 92 * CGFloat(min(max(value, 0), 1)))
                }
                Text(side == .brightness ? "\(Int(value * 100))%" : "\(Int(value * 150))%")
                    .font(.caption2.monospacedDigit().weight(.bold))
                    .foregroundColor(.white)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 14)
            .background(.ultraThinMaterial)
            .background(Color.black.opacity(0.45))
            .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).stroke(Color.white.opacity(0.18), lineWidth: 0.7))

            if side == .volume {
                Spacer().frame(width: 28)
            } else {
                Spacer()
            }
        }
    }

    // MARK: - Nuvio 2-Tier Frosted Controls Overlay

    private func controlsOverlay(palette: NuvioPalette) -> some View {
        VStack(spacing: 0) {
            // Top bar
            HStack(spacing: 10) {
                Button {
                    saveProgress(ended: false)
                    teardownPlayer()
                    dismiss()
                } label: {
                    Image(systemName: "chevron.left")
                        .font(.system(size: 16, weight: .bold))
                        .foregroundColor(.white)
                        .frame(width: 36, height: 36)
                        .background(.ultraThinMaterial)
                        .background(Color.black.opacity(0.38))
                        .clipShape(Circle())
                        .overlay(Circle().stroke(Color.white.opacity(0.18), lineWidth: 0.7))
                }

                VStack(alignment: .leading, spacing: 2) {
                    Text(currentTitle)
                        .font(.subheadline.weight(.bold))
                        .foregroundColor(.white)
                        .lineLimit(1)
                    if settings.showStreamBadgesInPlayer {
                        HStack(spacing: 6) {
                            Text("\(currentStream.quality) · \(currentStream.provider)")
                            if isTorrentSession && !torrentStatusText.isEmpty {
                                Text("· \(torrentStatusText)")
                            }
                        }
                        .font(.caption2)
                        .foregroundColor(.white.opacity(0.78))
                        .lineLimit(1)
                    }
                }

                Spacer()

                // Sleep timer
                Menu {
                    Button {
                        setSleepTimer(.off)
                    } label: {
                        HStack {
                            Text("Tắt hẹn giờ")
                            if sleepTimerMode == .off { Image(systemName: "checkmark") }
                        }
                    }
                    ForEach([15, 30, 45, 60], id: \.self) { mins in
                        Button {
                            setSleepTimer(.minutes(mins))
                        } label: {
                            HStack {
                                Text("\(mins) phút")
                                if sleepTimerMode == .minutes(mins) { Image(systemName: "checkmark") }
                            }
                        }
                    }
                    Button {
                        setSleepTimer(.endOfEpisode)
                    } label: {
                        HStack {
                            Text("Hết tập này")
                            if sleepTimerMode == .endOfEpisode { Image(systemName: "checkmark") }
                        }
                    }
                } label: {
                    Image(systemName: sleepTimerMode == .off ? "moon.zzz" : "moon.zzz.fill")
                        .font(.system(size: 13.5, weight: .semibold))
                        .foregroundColor(sleepTimerMode == .off ? .white : palette.accent)
                        .frame(width: 34, height: 34)
                        .background(.ultraThinMaterial)
                        .background(Color.black.opacity(0.38))
                        .clipShape(Circle())
                        .overlay(Circle().stroke(sleepTimerMode == .off ? Color.white.opacity(0.18) : palette.accent.opacity(0.65), lineWidth: 0.7))
                }

                // Stream switcher
                Button {
                    showStreamSwitchSheet = true
                } label: {
                    topIconButton("arrow.triangle.2.circlepath")
                }

                // Episode switcher (series only)
                if request.meta.episodes.count > 1 {
                    Button {
                        showEpisodesSheet = true
                    } label: {
                        topIconButton("list.bullet")
                    }
                }

                // Video / HDR / EQ settings
                Button {
                    showVideoSheet = true
                } label: {
                    topIconButton("slider.horizontal.3")
                }

                // Screen lock
                Button {
                    isLocked = true
                    showControls = true
                    scheduleControlsAutoHide()
                } label: {
                    topIconButton("lock.fill")
                }
            }
            .padding(.horizontal, 18)
            .padding(.top, 14)

            Spacer()

            // Center glass controls
            if !isBuffering && displayError == nil {
                HStack(spacing: 42) {
                    Button {
                        performRelativeSeek(-Double(settings.seekStepSeconds))
                    } label: {
                        Image(systemName: seekSymbol(backward: true))
                            .font(.system(size: 24, weight: .semibold))
                            .foregroundColor(.white)
                            .frame(width: 48, height: 48)
                            .background(.ultraThinMaterial)
                            .background(Color.black.opacity(0.32))
                            .clipShape(Circle())
                            .overlay(Circle().stroke(Color.white.opacity(0.18), lineWidth: 0.7))
                    }

                    Button {
                        mpvHost.togglePlayPause()
                        scheduleControlsAutoHide()
                    } label: {
                        Image(systemName: mpvHost.isPlaying ? "pause.fill" : "play.fill")
                            .font(.system(size: 28, weight: .bold))
                            .foregroundColor(.white)
                            .frame(width: 66, height: 66)
                            .background(.ultraThinMaterial)
                            .background(Color.black.opacity(0.42))
                            .clipShape(Circle())
                            .overlay(Circle().stroke(Color.white.opacity(0.32), lineWidth: 1))
                            .shadow(color: .black.opacity(0.5), radius: 12, x: 0, y: 4)
                    }

                    Button {
                        performRelativeSeek(Double(settings.seekStepSeconds))
                    } label: {
                        Image(systemName: seekSymbol(backward: false))
                            .font(.system(size: 24, weight: .semibold))
                            .foregroundColor(.white)
                            .frame(width: 48, height: 48)
                            .background(.ultraThinMaterial)
                            .background(Color.black.opacity(0.32))
                            .clipShape(Circle())
                            .overlay(Circle().stroke(Color.white.opacity(0.18), lineWidth: 0.7))
                    }
                }
            }

            Spacer()

            // Bottom scrubber + action pills
            VStack(spacing: 8) {
                NuvioScrubberBar(
                    currentTime: displayTime,
                    duration: max(mpvHost.duration, 1),
                    bufferedTime: mpvHost.bufferedTime,
                    palette: palette,
                    onEditingChanged: { editing, targetTime in
                        if editing {
                            isScrubbing = true
                            scrubTime = targetTime
                            hideControlsTask?.cancel()
                        } else {
                            isScrubbing = false
                            mpvHost.seek(to: targetTime)
                            scheduleControlsAutoHide()
                        }
                    }
                )

                HStack {
                    Text(formatTime(displayTime))
                        .font(.caption2.monospacedDigit().weight(.semibold))
                        .foregroundColor(.white.opacity(0.92))

                    Spacer()

                    // Action pills row (scrollable so portrait never overflows)
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                        Menu {
                            ForEach([0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 2.5], id: \.self) { spd in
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
                            bottomPill(label: mpvHost.speed == 1.0 ? "1x" : String(format: "%.2gx", mpvHost.speed), icon: "speedometer")
                        }

                        Button {
                            mpvHost.cycleResizeMode()
                            scheduleControlsAutoHide()
                        } label: {
                            bottomPill(label: mpvHost.resizeMode.label, icon: mpvHost.resizeMode.iconName)
                        }

                        if activeSkip == nil {
                            Button {
                                performRelativeSeek(85)
                            } label: {
                                bottomPill(label: "+85s", icon: "forward.end.fill")
                            }
                        }

                        Button {
                            showAudioSheet = true
                        } label: {
                            bottomPill(label: "Âm thanh", icon: "waveform")
                        }

                        Button {
                            showSubSheet = true
                        } label: {
                            HStack(spacing: 4) {
                                Image(systemName: "captions.bubble.fill")
                                    .font(.caption2.weight(.semibold))
                                if isTranslatingSub {
                                    ProgressView().scaleEffect(0.55).tint(.white)
                                } else {
                                    Text("Phụ đề")
                                        .font(.caption2.weight(.semibold))
                                }
                            }
                            .padding(.horizontal, 10)
                            .padding(.vertical, 6)
                            .background(.ultraThinMaterial)
                            .background(Color.black.opacity(0.35))
                            .foregroundColor(.white)
                            .clipShape(Capsule())
                            .overlay(Capsule().stroke(Color.white.opacity(0.16), lineWidth: 0.6))
                        }
                        }
                        .padding(.horizontal, 4)
                    }

                    Spacer()

                    Button {
                        settings.showRemainingTime.toggle()
                    } label: {
                        Text(rightTimeText())
                            .font(.caption2.monospacedDigit().weight(.semibold))
                            .foregroundColor(.white.opacity(0.92))
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 18)
            .padding(.bottom, 16)
        }
        .background(
            LinearGradient(
                colors: [Color.black.opacity(0.75), .clear, .clear, Color.black.opacity(0.84)],
                startPoint: .top,
                endPoint: .bottom
            )
            .ignoresSafeArea()
            .allowsHitTesting(false)
        )
    }

    private func topIconButton(_ systemName: String) -> some View {
        Image(systemName: systemName)
            .font(.system(size: 13.5, weight: .semibold))
            .foregroundColor(.white)
            .frame(width: 34, height: 34)
            .background(.ultraThinMaterial)
            .background(Color.black.opacity(0.38))
            .clipShape(Circle())
            .overlay(Circle().stroke(Color.white.opacity(0.18), lineWidth: 0.7))
    }

    private func bottomPill(label: String, icon: String) -> some View {
        HStack(spacing: 4) {
            Image(systemName: icon)
                .font(.caption2.weight(.semibold))
            Text(label)
                .font(.caption2.weight(.semibold))
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(.ultraThinMaterial)
        .background(Color.black.opacity(0.35))
        .foregroundColor(.white)
        .clipShape(Capsule())
        .overlay(Capsule().stroke(Color.white.opacity(0.16), lineWidth: 0.6))
    }

    private func errorOverlay(err: String, palette: NuvioPalette) -> some View {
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
                Button("Đổi nguồn") {
                    showStreamSwitchSheet = true
                }
                .buttonStyle(.bordered)
                .tint(.white)

                Button("Thử lại") {
                    torrentError = nil
                    mpvHost.playbackError = nil
                    launchCurrentPlayback(stopPreviousTorrent: isTorrentSession)
                }
                .buttonStyle(.borderedProminent)
                .tint(palette.accent)

                Button("Đóng") {
                    teardownPlayer()
                    dismiss()
                }
                .buttonStyle(.bordered)
                .tint(.white)
            }
        }
        .padding(24)
        .background(.ultraThinMaterial)
        .background(Color.black.opacity(0.7))
        .clipShape(RoundedRectangle(cornerRadius: 18))
    }

    private func nextEpisodeCard(_ ep: EpisodeInfo, palette: NuvioPalette) -> some View {
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                Text("TẬP TIẾP THEO")
                    .font(.system(size: 9.5, weight: .heavy))
                    .foregroundColor(palette.accent)
                Text("S\(ep.season)E\(ep.episode) · \(ep.title.isEmpty ? "Tập \(ep.episode)" : ep.title)")
                    .font(.caption.weight(.bold))
                    .foregroundColor(.white)
                    .lineLimit(1)
            }
            Button(nextEpCountdown.map { "Tự phát \($0)s" } ?? "Phát") {
                cancelNextEpisodeCountdown()
                switchToEpisode(ep)
            }
            .font(.caption.weight(.bold))
            .foregroundColor(palette.onAccent)
            .padding(.horizontal, 12)
            .padding(.vertical, 6)
            .background(palette.accentGradient)
            .clipShape(Capsule())

            Button {
                cancelNextEpisodeCountdown()
                dismissedNextEpisode = true
            } label: {
                Image(systemName: "xmark")
                    .font(.caption2.weight(.bold))
                    .foregroundColor(.white.opacity(0.75))
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 10)
        .background(.ultraThinMaterial)
        .background(Color.black.opacity(0.6))
        .clipShape(RoundedRectangle(cornerRadius: 14))
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(Color.white.opacity(0.18), lineWidth: 0.8))
    }

    private func seekSymbol(backward: Bool) -> String {
        let step = settings.seekStepSeconds
        if [5, 10, 15, 30].contains(step) {
            return backward ? "gobackward.\(step)" : "goforward.\(step)"
        }
        return backward ? "gobackward.10" : "goforward.10"
    }

    private func rightTimeText() -> String {
        let dur = max(mpvHost.duration, 0)
        if settings.showRemainingTime && dur > 0 {
            let rem = max(0, dur - displayTime)
            return "-\(formatTime(rem))"
        }
        return formatTime(dur)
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
        let ns = UInt64(max(settings.autoHideControlsSeconds, 2.0) * 1_000_000_000)
        hideControlsTask = Task {
            try? await Task.sleep(nanoseconds: ns)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                if mpvHost.isPlaying && !isScrubbing && !anySheetPresented {
                    withAnimation(.easeInOut(duration: 0.25)) {
                        showControls = false
                    }
                }
            }
        }
    }

    private func showToast(_ text: String) {
        toastTask?.cancel()
        withAnimation(.easeOut(duration: 0.12)) {
            hudToastText = text
        }
        toastTask = Task {
            try? await Task.sleep(nanoseconds: 900_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                withAnimation(.easeIn(duration: 0.18)) {
                    hudToastText = nil
                }
            }
        }
    }

    private func performRelativeSeek(_ delta: Double) {
        mpvHost.seekBy(delta)
        showToast(delta > 0 ? "+\(Int(delta))s" : "\(Int(delta))s")
        scheduleControlsAutoHide()
    }

    private func checkAutoSkip(at cur: Double) {
        guard let skip = skipSegments.first(where: { cur >= $0.start && cur < ($0.end - 1) }) else { return }
        guard !autoSkippedIds.contains(skip.id) else { return }
        let shouldSkip = (skip.type == "outro" && settings.autoSkipOutro) || (skip.type != "outro" && settings.autoSkipIntro)
        if shouldSkip {
            autoSkippedIds.insert(skip.id)
            mpvHost.seek(to: skip.end)
            showToast(skip.type == "outro" ? "Đã tự bỏ qua kết thúc" : "Đã tự bỏ qua mở đầu")
        }
    }

    // MARK: - Sleep Timer & Next Episode Countdown

    private func setSleepTimer(_ mode: SleepTimerOption) {
        sleepTimerTask?.cancel()
        sleepTimerTask = nil
        sleepTimerMode = mode
        switch mode {
        case .off:
            sleepRemainingSec = 0
            showToast("Đã tắt hẹn giờ")
        case .endOfEpisode:
            sleepRemainingSec = 0
            showToast("Sẽ tắt khi hết tập này")
        case .minutes(let mins):
            sleepRemainingSec = mins * 60
            showToast("Hẹn giờ tắt sau \(mins) phút")
            sleepTimerTask = Task {
                while !Task.isCancelled {
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    guard !Task.isCancelled else { return }
                    await MainActor.run {
                        sleepRemainingSec -= 1
                        if sleepRemainingSec <= 0 {
                            triggerSleepTimerShutdown()
                        }
                    }
                    if sleepRemainingSec <= 0 { break }
                }
            }
        }
    }

    private func triggerSleepTimerShutdown() {
        sleepTimerTask?.cancel()
        sleepTimerTask = nil
        sleepTimerMode = .off
        sleepRemainingSec = 0
        showToast("Đã hết giờ hẹn tắt")
        saveProgress(ended: false)
        teardownPlayer()
        dismiss()
    }

    private func startNextEpisodeCountdownIfNeeded() {
        guard sleepTimerMode != .endOfEpisode, nextEpisode != nil, nextEpTimerTask == nil else { return }
        nextEpCountdown = 10
        nextEpTimerTask = Task {
            for sec in stride(from: 9, through: 0, by: -1) {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                guard !Task.isCancelled else { return }
                await MainActor.run {
                    nextEpCountdown = sec
                }
            }
            guard !Task.isCancelled else { return }
            await MainActor.run {
                if let ep = nextEpisode {
                    cancelNextEpisodeCountdown()
                    switchToEpisode(ep)
                }
            }
        }
    }

    private func cancelNextEpisodeCountdown() {
        nextEpTimerTask?.cancel()
        nextEpTimerTask = nil
        nextEpCountdown = nil
    }

    private func attemptAutoFallbackStream(forGeneration gen: Int) {
        guard !isManualStreamSelection,
              settings.autoSwitchStreamOnError,
              autoFallbackAttempts < 2,
              gen == playbackGeneration else { return }
        failedStreamIds.insert(currentStream.id)
        autoFallbackAttempts += 1
        let targetVideoId = currentVideoId
        let meta = request.meta
        let currentIsDirect = currentStream.isDirectPlayable
        let currentBinge = currentStream.bingeGroup
        let currentAddon = currentStream.provider
        let excluded = failedStreamIds

        fallbackTask?.cancel()
        fallbackTask = Task {
            var payload: [String: Any] = [
                "type": meta.type,
                "id": meta.id,
                "videoId": targetVideoId,
                "title": meta.name
            ]
            if let tmdb = meta.tmdbId { payload["tmdbId"] = tmdb }
            if let imdb = meta.imdbId { payload["imdbId"] = imdb }
            if let res = try? await JustinCoreBridge.shared.call("streams_load", payload: payload, as: StreamsResult.self) {
                guard !Task.isCancelled, gen == playbackGeneration, !isManualStreamSelection else { return }
                let sameKindCandidates = res.streams.filter { $0.isDirectPlayable == currentIsDirect }
                guard let next = StreamBestMatch.pickBest(
                    sameKindCandidates,
                    preferredQuality: settings.preferredMaxQuality,
                    preferDirect: currentIsDirect ? settings.preferDirectStreams : false,
                    hideLowSeed: settings.hideLowSeedTorrents,
                    preferredBingeGroup: currentBinge,
                    preferredAddon: currentAddon,
                    excludingIds: excluded
                ) else { return }
                showToast("Nguồn lỗi — tự chuyển nguồn dự phòng cùng loại...")
                switchToStream(next, isManual: false)
            }
        }
    }

    // MARK: - Live Episode / Stream switching

    private func launchCurrentPlayback(stopPreviousTorrent: Bool) {
        playbackGeneration += 1
        let gen = playbackGeneration
        torrentStallSeconds = 0
        lastTorrentLivePeers = 0
        lastTorrentSeenPeers = 0
        playbackTask?.cancel()
        fallbackTask?.cancel()
        statsTask?.cancel()
        statsTask = nil
        playbackTask = Task {
            if stopPreviousTorrent {
                _ = try? await JustinCoreBridge.shared.call("torrent_stop", as: TorrentStopResponse.self)
            }
            guard !Task.isCancelled, gen == playbackGeneration else { return }
            await startPlaybackFlow(generation: gen)
        }
    }

    private func switchToStream(_ newStream: StreamItem, isManual: Bool = false) {
        let keepPos = mpvHost.currentTime > 3 ? mpvHost.currentTime : currentStartPos
        let shouldStopTorrent = isTorrentSession
        playbackGeneration += 1
        playbackTask?.cancel()
        fallbackTask?.cancel()
        statsTask?.cancel()
        statsTask = nil
        if isManual {
            isManualStreamSelection = true
            failedStreamIds = []
            autoFallbackAttempts = 0
        }
        torrentError = nil
        mpvHost.playbackError = nil
        torrentStallSeconds = 0
        lastTorrentLivePeers = 0
        lastTorrentSeenPeers = 0
        primaryCues = []
        secondaryCues = []
        translatedCues = []
        selectedSubtitle = nil
        secondarySubtitle = nil
        selectedEmbeddedSubId = nil
        mpvHost.selectEmbeddedSubtitle(nil)
        subtitleStatusMessage = "Đang kiểm tra phụ đề cho nguồn mới..."
        currentStream = newStream
        currentStartPos = keepPos
        launchCurrentPlayback(stopPreviousTorrent: shouldStopTorrent)
    }

    private func switchToEpisode(_ ep: EpisodeInfo) {
        cancelNextEpisodeCountdown()
        failedStreamIds = []
        autoFallbackAttempts = 0
        let finishedCurrent = mpvHost.duration > 30 && mpvHost.currentTime >= mpvHost.duration * 0.85
        saveProgress(ended: finishedCurrent)
        let prevIsDirect = currentStream.isDirectPlayable
        let prevBinge = currentStream.bingeGroup
        let prevAddon = currentStream.provider
        let wasTorrent = isTorrentSession

        playbackGeneration += 1
        let gen = playbackGeneration
        playbackTask?.cancel()
        fallbackTask?.cancel()
        statsTask?.cancel()
        statsTask = nil

        dismissedNextEpisode = false
        autoSkippedIds.removeAll()
        primaryCues = []
        secondaryCues = []
        translatedCues = []
        selectedSubtitle = nil
        secondarySubtitle = nil
        selectedEmbeddedSubId = nil
        currentVideoId = ep.id
        currentTitle = "\(request.meta.name) • S\(ep.season)E\(ep.episode)"
        currentStartPos = 0
        torrentError = nil
        mpvHost.playbackError = nil
        torrentStallSeconds = 0
        lastTorrentLivePeers = 0
        lastTorrentSeenPeers = 0
        torrentStatusText = "Đang tìm nguồn cho S\(ep.season)E\(ep.episode)..."
        isBufferingTorrent = true

        playbackTask = Task {
            if wasTorrent {
                _ = try? await JustinCoreBridge.shared.call("torrent_stop", as: TorrentStopResponse.self)
            }
            guard !Task.isCancelled, gen == playbackGeneration else { return }

            var payload: [String: Any] = [
                "type": request.meta.type,
                "id": request.meta.id,
                "videoId": ep.id,
                "title": request.meta.name
            ]
            if let tmdb = request.meta.tmdbId { payload["tmdbId"] = tmdb }
            if let imdb = request.meta.imdbId { payload["imdbId"] = imdb }
            if let res = try? await JustinCoreBridge.shared.call("streams_load", payload: payload, as: StreamsResult.self) {
                guard !Task.isCancelled, gen == playbackGeneration else { return }
                let preferredPool = prevIsDirect
                    ? res.streams
                    : res.streams.filter { !$0.isDirectPlayable }
                let candidates = preferredPool.isEmpty ? res.streams : preferredPool
                if let best = StreamBestMatch.pickBest(
                    candidates,
                    preferredQuality: settings.preferredMaxQuality,
                    preferDirect: prevIsDirect ? settings.preferDirectStreams : false,
                    hideLowSeed: settings.hideLowSeedTorrents,
                    preferredBingeGroup: prevBinge,
                    preferredAddon: prevAddon
                ) {
                    currentStream = best
                    await startPlaybackFlow(generation: gen)
                } else {
                    isBufferingTorrent = false
                    torrentError = "Không tìm thấy nguồn phát cho tập S\(ep.season)E\(ep.episode)."
                }
            } else {
                guard !Task.isCancelled, gen == playbackGeneration else { return }
                isBufferingTorrent = false
                torrentError = "Không tìm thấy nguồn phát cho tập S\(ep.season)E\(ep.episode)."
            }
        }
    }

    // MARK: - Playback & Rust core integration

    private var currentStreamHasBuiltInVietsub: Bool {
        if currentStream.suppressAutoSub {
            return true
        }
        guard currentStream.isDirectCdn, currentStream.streamSubs.isEmpty else {
            return false
        }
        let low = "\(currentStream.provider) \(currentStream.title)".lowercased()
        return low.contains("kkphim")
            || low.contains("phimapi")
            || low.contains("vietsub")
            || low.contains("thuyết minh")
            || low.contains("thuyet minh")
            || low.contains("lồng tiếng")
            || low.contains("long tieng")
    }

    private func startPlaybackFlow(generation gen: Int) async {
        guard !Task.isCancelled, gen == playbackGeneration else { return }
        resolvedFilename = currentStream.filename
        if currentStream.isDirectPlayable, let raw = currentStream.url, let origURL = URL(string: raw) {
            isTorrentSession = false
            isBufferingTorrent = false

            var targetURL = origURL
            let lowerRaw = raw.lowercased()
            let isRemoteHLS = (lowerRaw.hasPrefix("http://") || lowerRaw.hasPrefix("https://"))
                && (lowerRaw.contains(".m3u8") || currentStream.isDirectCdn)

            if isRemoteHLS {
                var cleanPayload: [String: Any] = ["url": raw]
                if !currentStream.headers.isEmpty {
                    cleanPayload["headers"] = currentStream.headers
                }
                if let cleaned = try? await JustinCoreBridge.shared.call(
                    "hls_prepare_clean",
                    payload: cleanPayload,
                    as: HlsPrepareCleanResponse.self
                ), !Task.isCancelled, gen == playbackGeneration,
                   let cleanURL = URL(string: cleaned.localUrl) {
                    targetURL = cleanURL
                    if cleaned.removedSegments > 0 {
                        showToast("Đã chặn \(cleaned.removedSegments) đoạn quảng cáo")
                    }
                }
            }

            guard !Task.isCancelled, gen == playbackGeneration else { return }
            resolvedURL = targetURL
            mpvHost.load(url: targetURL, headers: currentStream.headers, startSeconds: currentStartPos)
            await loadMetadataAndSubtitles()
            return
        }

        guard currentStream.magnetURI != nil || !(currentStream.infoHash ?? "").isEmpty else {
            torrentError = "Nguồn phát không có URL hoặc InfoHash hợp lệ."
            return
        }

        isTorrentSession = true
        isBufferingTorrent = true
        torrentStatusText = "Đang kết nối P2P & lấy metadata..."
        startStatsPolling()

        var payload: [String: Any] = [
            "infoHash": currentStream.infoHash ?? "",
            "trackers": currentStream.trackers
        ]
        if let mag = currentStream.magnetURI { payload["magnet"] = mag }
        if let fi = currentStream.fileIdx, fi >= 0 { payload["fileIdx"] = fi }

        do {
            let started = try await JustinCoreBridge.shared.call(
                "torrent_start",
                payload: payload,
                as: TorrentStartResponse.self
            )
            guard !Task.isCancelled, gen == playbackGeneration else { return }
            guard let url = URL(string: started.url) else {
                torrentError = "Không tạo được URL phát nội bộ."
                isBufferingTorrent = false
                return
            }
            resolvedFilename = started.filename
            resolvedURL = url
            isBufferingTorrent = false
            mpvHost.load(url: url, headers: [:], startSeconds: currentStartPos)
            await loadMetadataAndSubtitles()
        } catch {
            guard !Task.isCancelled, gen == playbackGeneration else { return }
            isBufferingTorrent = false
            torrentError = error.localizedDescription
            if !isManualStreamSelection {
                attemptAutoFallbackStream(forGeneration: gen)
            }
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
                        lastTorrentLivePeers = count
                        lastTorrentSeenPeers = st.seen
                        if st.state == "error" || (st.error?.isEmpty == false) {
                            isBufferingTorrent = false
                            torrentStallSeconds = 0
                            torrentError = st.error ?? "Lỗi kết nối P2P."
                            statsTask?.cancel()
                            statsTask = nil
                        } else if st.state == "initializing" {
                            torrentStatusText = "Đang lấy metadata P2P..."
                            if mpvHost.currentTime < 0.5 {
                                torrentStallSeconds += 1
                            }
                        } else {
                            if st.downBytesPerSec == 0 && mpvHost.currentTime < 0.5 {
                                torrentStallSeconds += 1
                            } else {
                                torrentStallSeconds = 0
                            }
                            if count == 0 && st.seen >= 50 && torrentStallSeconds >= 10 {
                                torrentStatusText = "Nguồn P2P không có peer sống (thấy \(st.seen) IP nhưng 0 kết nối)"
                            } else if count == 0 && st.seen > 0 {
                                torrentStatusText = "Đang bắt tay \(st.seen) nguồn P2P..."
                            } else if count == 0 {
                                torrentStatusText = "Đang tìm nguồn P2P (Tracker/DHT)..."
                            } else {
                                let speedStr = String(format: "%.1f MB/s", mbps).replacingOccurrences(of: ".", with: ",")
                                torrentStatusText = "\(count) nguồn chia sẻ · \(speedStr)"
                            }
                        }
                    }
                }
                try? await Task.sleep(nanoseconds: 1_000_000_000)
            }
        }
    }

    private func teardownPlayer() {
        guard !hasTornDown else { return }
        hasTornDown = true
        playbackGeneration += 1
        playbackTask?.cancel()
        playbackTask = nil
        fallbackTask?.cancel()
        fallbackTask = nil
        statsTask?.cancel()
        statsTask = nil
        hideControlsTask?.cancel()
        hideControlsTask = nil
        toastTask?.cancel()
        toastTask = nil
        sleepTimerTask?.cancel()
        sleepTimerTask = nil
        cancelNextEpisodeCountdown()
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
        let vid = currentVideoId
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
        let isLocalOffline = currentStream.url?.hasPrefix("file://") == true
        let offlineSubs = OfflineDownloadManager.shared.localSubtitles(forVideoId: currentVideoId)

        if !isLocalOffline {
            var skipPayload: [String: Any] = ["videoId": currentVideoId]
            if let imdb = request.meta.imdbId { skipPayload["imdbId"] = imdb }
            if let skipRes = try? await JustinCoreBridge.shared.call("skip_segments_load", payload: skipPayload, as: SkipSegmentsResponse.self) {
                skipSegments = skipRes.skips
            }
        }

        if settings.preferredSubLang == "off" {
            subtitleStatusMessage = "Phụ đề đang tắt theo cài đặt"
            return
        }

        if isLocalOffline {
            subtitles = offlineSubs
            if let first = offlineSubs.first(where: { $0.start }) ?? offlineSubs.first {
                selectedSubtitle = first
                _ = await applySubtitle(first)
                if offlineSubs.count > 1, settings.enableDualSub, let second = offlineSubs.first(where: { $0.id != first.id }) {
                    secondarySubtitle = second
                }
            } else {
                subtitleStatusMessage = "Phát offline (chưa có phụ đề lưu sẵn)"
            }
            return
        }

        let streamSubsPayload = currentStream.streamSubs.map {
            ["url": $0.url, "lang": $0.lang, "id": $0.id ?? ""]
        }
        var subPayload: [String: Any] = [
            "type": request.meta.type,
            "videoId": currentVideoId,
            "preferredSubLang": settings.preferredSubLang,
            "suppressAutoSub": currentStream.suppressAutoSub,
            "streamSubs": streamSubsPayload
        ]
        if let imdb = request.meta.imdbId { subPayload["imdbId"] = imdb }
        if let fn = resolvedFilename ?? currentStream.filename { subPayload["filename"] = fn }
        if let sz = currentStream.videoSize, sz > 0 { subPayload["videoSize"] = Int(sz) }

        if let subRes = try? await JustinCoreBridge.shared.call("subtitles_load", payload: subPayload, as: SubtitlesResponse.self) {
            subtitles = offlineSubs + subRes.subtitles

            if currentStreamHasBuiltInVietsub {
                primaryCues = []
                secondaryCues = []
                translatedCues = []
                selectedSubtitle = nil
                secondarySubtitle = nil
                selectedEmbeddedSubId = nil
                mpvHost.selectEmbeddedSubtitle(nil)
                subtitleStatusMessage = "Nguồn đã có sẵn Vietsub/Lồng tiếng — đã tự tắt phụ đề"
                return
            }

            let candidates: [SubtitleItem] = {
                var list: [SubtitleItem] = []
                func appendUnique(_ item: SubtitleItem) {
                    if !list.contains(where: { $0.id == item.id }) {
                        list.append(item)
                    }
                }
                let sortedByScore = subRes.subtitles.sorted {
                    if $0.isHashMatch != $1.isHashMatch { return $0.isHashMatch && !$1.isHashMatch }
                    return $0.score > $1.score
                }
                // 1) Exact match with user's preferred primary language
                for s in sortedByScore where SubtitleLanguageMatcher.matches(s.lang, target: settings.preferredSubLang) {
                    appendUnique(s)
                    if list.count >= 2 { break }
                }
                // 2) Core auto-selected candidate
                if let auto = subRes.subtitles.first(where: { $0.start }) {
                    appendUnique(auto)
                }
                // 3) If translating to Vietnamese, prefer clean English or secondary language as source
                if settings.preferredSubLang == "vi" && settings.enableAISubTranslate {
                    for s in sortedByScore where SubtitleLanguageMatcher.matches(s.lang, target: "en") {
                        appendUnique(s)
                        if list.count >= 4 { break }
                    }
                    if settings.preferredSecondarySubLang != "auto" && settings.preferredSecondarySubLang != "off" {
                        for s in sortedByScore where SubtitleLanguageMatcher.matches(s.lang, target: settings.preferredSecondarySubLang) {
                            appendUnique(s)
                            if list.count >= 4 { break }
                        }
                    }
                }
                // 4) Remaining top-scored subtitles
                for s in sortedByScore {
                    appendUnique(s)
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
            if currentStreamHasBuiltInVietsub {
                primaryCues = []
                secondaryCues = []
                translatedCues = []
                selectedSubtitle = nil
                secondarySubtitle = nil
                selectedEmbeddedSubId = nil
                mpvHost.selectEmbeddedSubtitle(nil)
                subtitleStatusMessage = "Nguồn đã có sẵn Vietsub/Lồng tiếng — đã tự tắt phụ đề"
                return
            }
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
        SubtitleLanguageMatcher.matches(item.lang, target: "vi")
    }

    private func isEnglishSub(_ item: SubtitleItem) -> Bool {
        SubtitleLanguageMatcher.matches(item.lang, target: "en")
    }

    private func pickBestSecondarySubtitle(primary: SubtitleItem) -> SubtitleItem? {
        guard settings.enableDualSub, settings.preferredSecondarySubLang != "off" else { return nil }
        let primaryCode = SubtitleLanguageMatcher.normalizedCode(primary.lang)
        let pool = subtitles
            .filter { $0.id != primary.id && SubtitleLanguageMatcher.normalizedCode($0.lang) != primaryCode }
            .sorted {
                if $0.isHashMatch != $1.isHashMatch { return $0.isHashMatch && !$1.isHashMatch }
                return $0.score > $1.score
            }
        guard !pool.isEmpty else { return nil }

        let target = settings.preferredSecondarySubLang
        if target != "auto" {
            if let exact = pool.first(where: { SubtitleLanguageMatcher.matches($0.lang, target: target) }) {
                return exact
            }
        }
        // Smart auto pairing: EN <-> VI, or any other language -> EN, then highest-scored fallback
        if primaryCode == "en" {
            return pool.first(where: { isVietnameseSub($0) }) ?? pool.first
        }
        return pool.first(where: { isEnglishSub($0) }) ?? pool.first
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
            basePrimaryCues = []
            translatedCues = []
            baseTranslatedCues = []
            secondarySubtitle = nil
            secondaryCues = []
            subtitleStatusMessage = "Đã tắt phụ đề"
            return false
        }
        do {
            let raw = try await SubtitleEngine.download(urlString: item.url)
            let parsed = SubtitleEngine.parse(content: raw)
            primaryCues = parsed
            basePrimaryCues = parsed
            translatedCues = []
            baseTranslatedCues = []

            if parsed.isEmpty {
                subtitleStatusMessage = "File phụ đề rỗng hoặc sai định dạng — thử nguồn khác"
                return false
            }

            // Always turn off embedded sub so downloaded/AI/Dual Sub is never hidden
            selectedEmbeddedSubId = nil
            mpvHost.selectEmbeddedSubtitle(nil)

            subtitleStatusMessage = "Đã tải \(parsed.count) dòng phụ đề"

            let isVi = isVietnameseSub(item)
            let matchesPreferred = SubtitleLanguageMatcher.matches(item.lang, target: settings.preferredSubLang)
            if isVi || (matchesPreferred && settings.preferredSubLang != "vi") {
                if settings.enableDualSub && autoPairSecondary {
                    if let currentSec = secondarySubtitle,
                       currentSec.id != item.id,
                       SubtitleLanguageMatcher.normalizedCode(currentSec.lang) != SubtitleLanguageMatcher.normalizedCode(item.lang) {
                        // Keep existing secondary subtitle
                    } else if let pair = pickBestSecondarySubtitle(primary: item) {
                        secondarySubtitle = pair
                        await applySecondarySubtitle(pair)
                    }
                }
                return true
            }

            let needsTranslate = settings.enableAISubTranslate && (settings.preferredSubLang == "vi" || appState.appLang == "vi")
            if needsTranslate {
                isTranslatingSub = true
                defer { isTranslatingSub = false }
                do {
                    let result = try await SubtitleEngine.translateSubtitleFile(
                        urlString: item.url,
                        targetLang: "vi",
                        mediaTitle: currentTitle,
                        mediaType: request.meta.type,
                        aiProvider: settings.aiSubProvider.rawValue,
                        aiApiKey: settings.aiSubApiKey,
                        aiModel: settings.aiSubModel,
                        aiBaseUrl: settings.aiSubBaseURL,
                        styleHint: settings.aiSubStyle.rawValue
                    )
                    if !result.cues.isEmpty {
                        translatedCues = result.cues
                        baseTranslatedCues = result.cues
                        if result.engine == "llm" {
                            subtitleStatusMessage = "Đã dịch AI ngữ cảnh (\(result.cues.count) dòng)"
                        } else {
                            subtitleStatusMessage = "Đã dịch nhanh GTX (\(result.cues.count) dòng)"
                        }
                        if settings.enableDualSub && autoPairSecondary {
                            let targetSec = settings.preferredSecondarySubLang
                            if targetSec == "off" || targetSec == "auto" {
                                // In auto mode after AI translate, show original source text (base?.text) as line 2
                                secondarySubtitle = nil
                                secondaryCues = []
                            } else if !SubtitleLanguageMatcher.matches(item.lang, target: targetSec) {
                                if let pair = pickBestSecondarySubtitle(primary: item) {
                                    secondarySubtitle = pair
                                    await applySecondarySubtitle(pair)
                                }
                            }
                        }
                    } else {
                        subtitleStatusMessage = "Dịch AI trả về rỗng — đang dùng phụ đề gốc"
                    }
                } catch {
                    subtitleStatusMessage = "Dịch AI lỗi: \(error.localizedDescription)"
                }
            } else if settings.enableDualSub && autoPairSecondary {
                if let pair = pickBestSecondarySubtitle(primary: item) {
                    secondarySubtitle = pair
                    await applySecondarySubtitle(pair)
                }
            }
            return true
        } catch {
            primaryCues = []
            basePrimaryCues = []
            translatedCues = []
            baseTranslatedCues = []
            subtitleStatusMessage = "Không tải được phụ đề này — thử nguồn khác"
            return false
        }
    }

    private func runAutoSyncSubtitle() async {
        guard !isSyncingSub, let active = selectedSubtitle else { return }
        isSyncingSub = true
        subtitleStatusMessage = "Đang phân tích & tự đồng bộ phụ đề..."
        defer { isSyncingSub = false }
        do {
            let res = try await SubtitleEngine.autoSyncSubtitle(
                currentUrl: active.url,
                currentLang: active.lang,
                playheadSec: mpvHost.currentTime,
                filename: resolvedFilename ?? currentStream.filename,
                candidates: subtitles.filter { $0.url != active.url },
                mediaType: request.meta.type,
                videoId: currentVideoId,
                imdbId: request.meta.imdbId
            )
            switch res.status {
            case "ok":
                let srcPrimary = basePrimaryCues.isEmpty ? primaryCues : basePrimaryCues
                primaryCues = SubtitleEngine.applyTimingTransform(cues: srcPrimary, scale: res.scale, delaySec: res.delaySec)
                if !baseTranslatedCues.isEmpty {
                    translatedCues = SubtitleEngine.applyTimingTransform(cues: baseTranslatedCues, scale: res.scale, delaySec: res.delaySec)
                }
                let fpsNote = res.speedAdjusted ? " (chỉnh FPS)" : ""
                let msg = String(format: "✓ Tự đồng bộ: %+.2f giây%@", res.delaySec, fpsNote)
                subtitleStatusMessage = msg
                showToast(msg)
            case "no_ref":
                subtitleStatusMessage = "Chưa có phụ đề tham chiếu để tự đồng bộ"
            case "unsure":
                subtitleStatusMessage = "Chưa tìm được độ lệch chắc chắn — hãy chỉnh tay"
            default:
                subtitleStatusMessage = "Không đọc được phụ đề để đồng bộ"
            }
        } catch {
            subtitleStatusMessage = "Lỗi tự đồng bộ: \(error.localizedDescription)"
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

// MARK: - Custom Nuvio Cinema Scrubber Bar

private struct NuvioScrubberBar: View {
    let currentTime: Double
    let duration: Double
    let bufferedTime: Double
    let palette: NuvioPalette
    let onEditingChanged: (Bool, Double) -> Void

    @State private var isDragging = false
    @State private var dragProgress: Double = 0

    private var activeProgress: Double {
        if isDragging { return dragProgress }
        return duration > 0 ? min(max(currentTime / duration, 0), 1) : 0
    }

    private var bufferedProgress: Double {
        duration > 0 ? min(max(bufferedTime / duration, 0), 1) : 0
    }

    var body: some View {
        GeometryReader { geo in
            let w = max(geo.size.width, 1)
            let trackH: CGFloat = isDragging ? 7 : 4.5
            let handleD: CGFloat = isDragging ? 16 : 12

            ZStack(alignment: .leading) {
                Capsule()
                    .fill(Color.white.opacity(0.22))
                    .frame(height: trackH)

                Capsule()
                    .fill(Color.white.opacity(0.45))
                    .frame(width: w * bufferedProgress, height: trackH)

                Capsule()
                    .fill(palette.accentGradient)
                    .frame(width: max(0, w * activeProgress), height: trackH)

                Circle()
                    .fill(.white)
                    .frame(width: handleD, height: handleD)
                    .shadow(color: palette.accent.opacity(0.75), radius: isDragging ? 6 : 3)
                    .offset(x: max(0, min(w - handleD, w * activeProgress - handleD / 2)))
            }
            .frame(maxHeight: .infinity, alignment: .center)
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { value in
                        let ratio = min(max(Double(value.location.x / w), 0), 1)
                        isDragging = true
                        dragProgress = ratio
                        onEditingChanged(true, ratio * duration)
                    }
                    .onEnded { value in
                        let ratio = min(max(Double(value.location.x / w), 0), 1)
                        isDragging = false
                        onEditingChanged(false, ratio * duration)
                    }
            )
        }
        .frame(height: 24)
        .animation(.easeOut(duration: 0.12), value: isDragging)
    }
}

// MARK: - In-Player Sheets

private struct AudioTrackSheet: View {
    @EnvironmentObject private var settings: AppSettings
    let tracks: [MPVTrack]
    @ObservedObject var host: MPVPlayerHost
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let palette = settings.palette

        NavigationStack {
            List {
                if !tracks.isEmpty {
                    Section("Kênh âm thanh") {
                        ForEach(tracks) { track in
                            Button {
                                host.selectAudioTrack(track.id)
                                dismiss()
                            } label: {
                                HStack {
                                    Text(track.displayLabel)
                                        .foregroundColor(.white)
                                    Spacer()
                                    if track.selected {
                                        Image(systemName: "checkmark")
                                            .foregroundColor(palette.accent)
                                    }
                                }
                            }
                        }
                    }
                }

                Section("Khuếch đại & Đồng bộ") {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("Âm lượng khuếch đại: \(Int(host.volume))%")
                            .font(.caption)
                        Slider(
                            value: Binding(
                                get: { host.volume },
                                set: { v in
                                    host.setVolume(v)
                                }
                            ),
                            in: 0...150,
                            step: 5
                        )
                        .tint(palette.accent)
                    }

                    VStack(alignment: .leading, spacing: 6) {
                        Text(String(format: "Độ trễ âm thanh: %+.1f giây", host.audioDelay))
                            .font(.caption)
                        HStack(spacing: 8) {
                            ForEach([-0.5, -0.1, 0.0, 0.1, 0.5], id: \.self) { step in
                                Button(step == 0 ? "0" : String(format: "%+.1f", step)) {
                                    let next = step == 0 ? 0 : host.audioDelay + step
                                    host.setAudioDelay(next)
                                    settings.audioDelaySec = host.audioDelay
                                }
                                .font(.caption2.weight(.bold))
                                .buttonStyle(.bordered)
                                .tint(step == 0 ? .gray : palette.accent)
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
        .presentationDetents([.medium, .large])
    }
}

private struct InPlayerVideoSettingsSheet: View {
    @EnvironmentObject private var settings: AppSettings
    @ObservedObject var host: MPVPlayerHost
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let palette = settings.palette

        NavigationStack {
            List {
                Section("Giải mã & HDR (MPVKit)") {
                    Toggle("Giải mã phần cứng (VideoToolbox)", isOn: $settings.hardwareDecoding)
                        .onChange(of: settings.hardwareDecoding) { val in
                            host.setHardwareDecoding(val)
                        }

                    Picker("Tone Mapping HDR", selection: $settings.hdrToneMapping) {
                        ForEach(HDRToneMappingMode.allCases) { m in
                            Text(m.label).tag(m)
                        }
                    }
                    .onChange(of: settings.hdrToneMapping) { val in
                        host.setToneMapping(val, computePeak: settings.hdrComputePeak)
                    }

                    Toggle("HDR Peak Detection", isOn: $settings.hdrComputePeak)
                        .onChange(of: settings.hdrComputePeak) { val in
                            host.setToneMapping(settings.hdrToneMapping, computePeak: val)
                        }

                    Toggle("Khử sọc màu (Deband)", isOn: $settings.debandEnabled)
                        .onChange(of: settings.debandEnabled) { val in
                            host.setDeband(val)
                        }
                }

                Section("Cân chỉnh hình ảnh") {
                    eqSlider("Độ sáng", value: $settings.videoBrightness)
                    eqSlider("Độ tương phản", value: $settings.videoContrast)
                    eqSlider("Độ bão hòa", value: $settings.videoSaturation)
                    eqSlider("Gamma", value: $settings.videoGamma)

                    Button("Đặt lại hình ảnh mặc định") {
                        settings.resetVideoEQ()
                        applyEQ()
                    }
                    .foregroundColor(palette.accent)
                }
            }
            .navigationTitle("Video & HDR")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Xong") { dismiss() }
                }
            }
        }
        .presentationDetents([.medium, .large])
    }

    private func eqSlider(_ title: String, value: Binding<Double>) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(title).font(.caption)
                Spacer()
                Text(String(format: "%+.0f", value.wrappedValue))
                    .font(.caption.monospacedDigit())
                    .foregroundColor(settings.palette.textSecondary)
            }
            Slider(value: value, in: -50...50, step: 1)
                .tint(settings.palette.accent)
                .onChange(of: value.wrappedValue) { _ in
                    applyEQ()
                }
        }
    }

    private func applyEQ() {
        host.setVideoEQ(
            brightness: settings.videoBrightness,
            contrast: settings.videoContrast,
            saturation: settings.videoSaturation,
            gamma: settings.videoGamma
        )
    }
}

private struct InPlayerEpisodesSheet: View {
    @EnvironmentObject private var settings: AppSettings
    let meta: MetaDetail
    let currentVideoId: String
    let onSelect: (EpisodeInfo) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let palette = settings.palette

        NavigationStack {
            List {
                ForEach(meta.episodes) { ep in
                    let isCurrent = ep.id == currentVideoId
                    Button {
                        onSelect(ep)
                    } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("S\(ep.season)E\(ep.episode) · \(ep.title.isEmpty ? "Tập \(ep.episode)" : ep.title)")
                                    .font(.subheadline.weight(isCurrent ? .bold : .regular))
                                    .foregroundColor(isCurrent ? palette.accent : .white)
                                if let ov = ep.overview, !ov.isEmpty {
                                    Text(ov)
                                        .font(.caption2)
                                        .foregroundColor(palette.textSecondary)
                                        .lineLimit(1)
                                }
                            }
                            Spacer()
                            if isCurrent {
                                Image(systemName: "play.fill")
                                    .foregroundColor(palette.accent)
                            }
                        }
                    }
                }
            }
            .navigationTitle("Chọn tập")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Đóng") { dismiss() }
                }
            }
        }
        .presentationDetents([.medium, .large])
    }
}

private struct InPlayerStreamSwitcherSheet: View {
    @EnvironmentObject private var settings: AppSettings
    @Environment(\.openURL) private var openURL
    let meta: MetaDetail
    let videoId: String
    let currentStreamId: String
    let onSelect: (StreamItem) -> Void
    @Environment(\.dismiss) private var dismiss

    @State private var streams: [StreamItem] = []
    @State private var isLoading = true
    @State private var errorMessage: String?

    var body: some View {
        let palette = settings.palette

        NavigationStack {
            Group {
                if isLoading {
                    VStack(spacing: 12) {
                        ProgressView().tint(palette.accent)
                        Text("Đang tải danh sách nguồn...")
                            .font(.caption)
                            .foregroundColor(palette.textSecondary)
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                } else if streams.isEmpty {
                    VStack(spacing: 12) {
                        Image(systemName: "film.stack")
                            .font(.largeTitle)
                            .foregroundColor(.gray)
                        Text(errorMessage ?? "Không tìm thấy nguồn khác.")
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
                        ForEach(streams) { s in
                            StreamRowView(
                                stream: s,
                                palette: palette,
                                preferredExternal: settings.externalPlayer,
                                isBestMatch: s.id == streams.first?.id,
                                onPlay: { onSelect(s) },
                                onOpenExternal: { app in
                                    if let raw = s.url, let ext = app.buildURL(for: raw) {
                                        openURL(ext)
                                    }
                                },
                                onCopyMagnet: {
                                    if let mag = s.magnetURI {
                                        UIPasteboard.general.string = mag
                                    }
                                }
                            )
                            .listRowBackground(s.id == currentStreamId ? palette.accent.opacity(0.18) : palette.surface)
                        }
                    }
                    .scrollContentBackground(.hidden)
                }
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle("Đổi nguồn phát")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button {
                        Task { await loadStreams(forceRefresh: true) }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .disabled(isLoading)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Đóng") { dismiss() }
                }
            }
        }
        .presentationDetents([.medium, .large])
        .task {
            await loadStreams(forceRefresh: false)
        }
    }

    private func loadStreams(forceRefresh: Bool) async {
        isLoading = true
        errorMessage = nil
        defer { isLoading = false }
        var payload: [String: Any] = [
            "type": meta.type,
            "id": meta.id,
            "videoId": videoId,
            "title": meta.name
        ]
        if let tmdb = meta.tmdbId { payload["tmdbId"] = tmdb }
        if let imdb = meta.imdbId { payload["imdbId"] = imdb }
        if forceRefresh { payload["forceRefresh"] = true }
        do {
            let res = try await JustinCoreBridge.shared.call("streams_load", payload: payload, as: StreamsResult.self)
            streams = StreamBestMatch.rank(
                res.streams,
                preferredQuality: settings.preferredMaxQuality,
                preferDirect: settings.preferDirectStreams,
                hideLowSeed: settings.hideLowSeedTorrents
            )
        } catch {
            errorMessage = error.localizedDescription
        }
    }
}

private struct SubtitleSettingsSheet: View {
    @EnvironmentObject private var settings: AppSettings
    let embeddedTracks: [MPVTrack]
    let selectedEmbeddedId: Int?
    let subtitles: [SubtitleItem]
    @Binding var selected: SubtitleItem?
    @Binding var secondary: SubtitleItem?
    let isTranslating: Bool
    let isSyncing: Bool
    let canAutoSync: Bool
    let statusMessage: String
    let onDelayChanged: (Double) -> Void
    let onAutoSync: () -> Void
    let onSelectEmbedded: (Int?) -> Void
    let onSelect: (SubtitleItem?) -> Void
    let onSelectSecondary: (SubtitleItem?) -> Void
    let onAutoPairSecondary: () -> Void
    let onReapplySubtitles: () -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let palette = settings.palette

        NavigationStack {
            List {
                Section("Tùy chỉnh phụ đề") {
                    Picker("Ngôn ngữ chính (Dòng 1)", selection: $settings.preferredSubLang) {
                        Text("Tiếng Việt").tag("vi")
                        Text("English").tag("en")
                        Text("한국어 (Hàn)").tag("ko")
                        Text("日本語 (Nhật)").tag("ja")
                        Text("中文 (Trung)").tag("zh")
                        Text("Tắt mặc định").tag("off")
                    }
                    .onChange(of: settings.preferredSubLang) { _ in
                        onReapplySubtitles()
                    }
                    Toggle("Phụ đề song ngữ (Dual Sub)", isOn: $settings.enableDualSub)
                        .onChange(of: settings.enableDualSub) { _ in
                            onReapplySubtitles()
                        }
                    if settings.enableDualSub {
                        Picker("Ngôn ngữ phụ Dual Sub (Dòng 2)", selection: $settings.preferredSecondarySubLang) {
                            Text("Tự động (Ưu tiên EN)").tag("auto")
                            Text("English").tag("en")
                            Text("Tiếng Việt").tag("vi")
                            Text("한국어 (Hàn)").tag("ko")
                            Text("日本語 (Nhật)").tag("ja")
                            Text("中文 (Trung)").tag("zh")
                            Text("Không tự chọn").tag("off")
                        }
                        .onChange(of: settings.preferredSecondarySubLang) { _ in
                            onAutoPairSecondary()
                        }
                        Toggle("Đảo vị trí dòng trên / dưới", isOn: $settings.swapDualSubOrder)
                    }
                    Toggle("Tự dịch AI khi thiếu sub Việt", isOn: $settings.enableAISubTranslate)
                        .onChange(of: settings.enableAISubTranslate) { _ in
                            onReapplySubtitles()
                        }
                    Toggle("Chữ đậm", isOn: $settings.subBold)
                    Toggle("Đổ bóng chữ", isOn: $settings.subShadowEnabled)

                    VStack(alignment: .leading) {
                        Text("Cỡ chữ: \(Int(settings.subFontSize)) pt").font(.caption)
                        Slider(value: $settings.subFontSize, in: 13...32, step: 1)
                            .tint(palette.accent)
                    }
                    VStack(alignment: .leading) {
                        Text("Vị trí cách đáy: \(Int(settings.subBottomOffset)) pt").font(.caption)
                        Slider(value: $settings.subBottomOffset, in: 16...160, step: 4)
                            .tint(palette.accent)
                    }
                    VStack(alignment: .leading) {
                        Text("Độ mờ nền: \(Int(settings.subBackgroundOpacity * 100))%").font(.caption)
                        Slider(value: $settings.subBackgroundOpacity, in: 0...0.85, step: 0.05)
                            .tint(palette.accent)
                    }
                    VStack(alignment: .leading, spacing: 6) {
                        Button {
                            onAutoSync()
                        } label: {
                            HStack(spacing: 8) {
                                if isSyncing {
                                    ProgressView()
                                        .tint(palette.accent)
                                        .scaleEffect(0.85)
                                } else {
                                    Image(systemName: "waveform.badge.magnifyingglass")
                                        .foregroundColor(palette.accent)
                                }
                                Text(isSyncing ? "Đang tự đồng bộ phụ đề..." : "Tự động đồng bộ phụ đề (Auto Sync)")
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundColor(canAutoSync ? .white : palette.textSecondary)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(.vertical, 4)
                        }
                        .disabled(!canAutoSync || isSyncing)

                        Text(String(format: "Đồng bộ thời gian: %+.1f giây", settings.subDelaySec))
                            .font(.caption)
                        HStack(spacing: 8) {
                            ForEach([-0.5, -0.1, 0.0, 0.1, 0.5], id: \.self) { step in
                                Button(step == 0 ? "0" : String(format: "%+.1f", step)) {
                                    let next = step == 0 ? 0 : min(max(settings.subDelaySec + step, -10), 10)
                                    onDelayChanged(next)
                                }
                                .font(.caption2.weight(.bold))
                                .buttonStyle(.bordered)
                                .tint(step == 0 ? .gray : palette.accent)
                            }
                        }
                    }

                    if !statusMessage.isEmpty {
                        Text(statusMessage)
                            .font(.caption)
                            .foregroundColor(palette.textSecondary)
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
                                        Image(systemName: "checkmark").foregroundColor(palette.accent)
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
                                Image(systemName: "checkmark").foregroundColor(palette.accent)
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
                                        .foregroundColor(palette.textSecondary)
                                }
                                Spacer()
                                if selected?.id == sub.id && selectedEmbeddedId == nil {
                                    Image(systemName: "checkmark").foregroundColor(palette.accent)
                                }
                            }
                        }
                    }
                }

                if settings.enableDualSub {
                    Section("Phụ đề phụ từ Addon · Dòng 2") {
                        Button {
                            onSelectSecondary(nil)
                            dismiss()
                        } label: {
                            HStack {
                                Text("Tự động / Không chọn thêm")
                                Spacer()
                                if secondary == nil {
                                    Image(systemName: "checkmark").foregroundColor(palette.accent)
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
                                            .foregroundColor(palette.textSecondary)
                                    }
                                    Spacer()
                                    if secondary?.id == sub.id && selectedEmbeddedId == nil {
                                        Image(systemName: "checkmark").foregroundColor(palette.accent)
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
