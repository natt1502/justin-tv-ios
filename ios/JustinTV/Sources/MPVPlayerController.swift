import Foundation
import UIKit
import AVFoundation
import QuartzCore
import SwiftUI
import Libmpv

struct MPVTrack: Identifiable, Hashable {
    let id: Int
    let type: String
    let title: String
    let lang: String
    let codec: String
    let selected: Bool

    var displayLabel: String {
        let trimSet = CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "-_•·"))
        let cleanedTitle = title.trimmingCharacters(in: trimSet)
        let isWatermark = cleanedTitle.range(
            of: #"^(?:www\.)?[a-z0-9-]+(?:\.[a-z0-9-]+)+$"#,
            options: [.regularExpression, .caseInsensitive]
        ) != nil
        let safeTitle = isWatermark ? "" : cleanedTitle

        let langCode = lang.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let localizedLang: String = {
            guard !langCode.isEmpty, langCode != "und", langCode != "unknown" else { return "" }
            let loc = Locale(identifier: "vi")
            guard let name = loc.localizedString(forLanguageCode: langCode),
                  !name.isEmpty,
                  name.caseInsensitiveCompare(langCode) != .orderedSame,
                  name.caseInsensitiveCompare("und") != .orderedSame else {
                return langCode.uppercased()
            }
            return name.prefix(1).uppercased(with: loc) + name.dropFirst()
        }()

        var parts: [String] = []
        if !localizedLang.isEmpty && !safeTitle.isEmpty && !safeTitle.localizedCaseInsensitiveContains(localizedLang) {
            parts.append("\(localizedLang) (\(safeTitle))")
        } else if !localizedLang.isEmpty {
            parts.append(localizedLang)
        } else if !safeTitle.isEmpty {
            parts.append(safeTitle)
        }
        if !codec.isEmpty {
            parts.append(codec.uppercased())
        }
        if parts.isEmpty {
            return "Track \(id)"
        }
        return parts.joined(separator: " · ")
    }
}

enum MPVResizeMode: Int, CaseIterable, Identifiable {
    case fit = 0
    case fill = 1
    case stretch = 2

    var id: Int { rawValue }

    var label: String {
        switch self {
        case .fit: return "Vừa"
        case .fill: return "Tràn"
        case .stretch: return "Giãn"
        }
    }

    var iconName: String {
        switch self {
        case .fit: return "aspectratio"
        case .fill: return "arrow.up.left.and.arrow.down.right"
        case .stretch: return "rectangle.arrowtriangle.2.outward"
        }
    }
}

struct MPVInitialConfig {
    var hardwareDecoding: Bool = true
    var hdrToneMapping: HDRToneMappingMode = .auto
    var hdrComputePeak: Bool = true
    var debandEnabled: Bool = false
    var videoBrightness: Double = 0
    var videoContrast: Double = 0
    var videoSaturation: Double = 0
    var videoGamma: Double = 0
    var volumePercent: Double = 100
    var audioDelaySec: Double = 0
    var subDelaySec: Double = 0
    var resizeMode: MPVResizeMode = .fit
    var speed: Double = 1.0
    var preferredAudioLang: String = "original"
}

final class MPVPlayerHost: ObservableObject {
    weak var vc: MPVPlayerViewController?

    @Published var isPlaying: Bool = false
    @Published var isBuffering: Bool = true
    @Published var currentTime: Double = 0
    @Published var duration: Double = 0
    @Published var bufferedTime: Double = 0
    @Published var speed: Double = 1.0
    @Published var volume: Double = 100
    @Published var audioDelay: Double = 0
    @Published var subDelay: Double = 0
    @Published var resizeMode: MPVResizeMode = .fit
    @Published var audioTracks: [MPVTrack] = []
    @Published var embeddedSubTracks: [MPVTrack] = []
    @Published var embeddedSubText: String = ""
    @Published var playbackError: String?

    var initialConfig = MPVInitialConfig()
    var onPeriodicTick: ((Double, Double) -> Void)?

    func applyInitialConfig(_ config: MPVInitialConfig) {
        initialConfig = config
        resizeMode = config.resizeMode
        speed = config.speed
        volume = config.volumePercent
        audioDelay = config.audioDelaySec
        subDelay = config.subDelaySec
        vc?.applyRuntimeConfig(config)
    }

    func load(url: URL, headers: [String: String], startSeconds: Double) {
        playbackError = nil
        isBuffering = true
        vc?.load(url: url, headers: headers, startSeconds: startSeconds)
    }

    func togglePlayPause() {
        vc?.togglePlayPause()
    }

    func setPaused(_ paused: Bool) {
        vc?.setPaused(paused)
    }

    func seek(to seconds: Double) {
        let clamped = max(0, duration > 0 ? min(seconds, duration) : seconds)
        currentTime = clamped
        vc?.seek(to: clamped)
    }

    func seekBy(_ delta: Double) {
        let next = max(0, duration > 0 ? min(currentTime + delta, duration) : currentTime + delta)
        currentTime = next
        vc?.seekBy(delta)
    }

    func setSpeed(_ nextSpeed: Double) {
        speed = nextSpeed
        vc?.setSpeed(nextSpeed)
    }

    func setVolume(_ percent: Double) {
        let clamped = min(max(percent, 0), 150)
        volume = clamped
        vc?.setVolume(clamped)
    }

    func setAudioDelay(_ seconds: Double) {
        let clamped = min(max(seconds, -2.0), 2.0)
        audioDelay = clamped
        vc?.setAudioDelay(clamped)
    }

    func setSubDelay(_ seconds: Double) {
        let clamped = min(max(seconds, -10.0), 10.0)
        subDelay = clamped
        vc?.setSubDelay(clamped)
    }

    func setVideoEQ(brightness: Double, contrast: Double, saturation: Double, gamma: Double) {
        vc?.setVideoEQ(brightness: brightness, contrast: contrast, saturation: saturation, gamma: gamma)
    }

    func setDeband(_ enabled: Bool) {
        vc?.setDeband(enabled)
    }

    func setToneMapping(_ mode: HDRToneMappingMode, computePeak: Bool) {
        vc?.setToneMapping(mode, computePeak: computePeak)
    }

    func setHardwareDecoding(_ enabled: Bool) {
        vc?.setHardwareDecoding(enabled)
    }

    func setResizeMode(_ mode: MPVResizeMode) {
        resizeMode = mode
        vc?.setResizeMode(mode)
    }

    func cycleResizeMode() {
        let all = MPVResizeMode.allCases
        let nextIdx = ((all.firstIndex(of: resizeMode) ?? 0) + 1) % all.count
        let next = all[nextIdx]
        resizeMode = next
        vc?.setResizeMode(next)
    }

    func selectAudioTrack(_ id: Int) {
        vc?.selectAudioTrack(id)
    }

    func selectEmbeddedSubtitle(_ id: Int?) {
        vc?.selectEmbeddedSubtitle(id)
    }

    func destroy() {
        vc?.destroyPlayer()
    }
}

final class MPVPlayerViewController: UIViewController {
    weak var host: MPVPlayerHost?

    private static let eventQueueKey = DispatchSpecificKey<Bool>()
    private let metalLayer = MetalLayer()
    private let eventQueue: DispatchQueue = {
        let q = DispatchQueue(label: "vn.justindo.mpv.events")
        q.setSpecific(key: eventQueueKey, value: true)
        return q
    }()
    private let stateLock = NSLock()
    private var mpv: OpaquePointer?
    private var pollTimer: Timer?
    private var lastAppliedDrawableSize: CGSize = .zero
    private var pendingLoad: (url: URL, headers: [String: String], startSeconds: Double)?
    private var pendingStartSec: Double = 0
    private var didSeekInitial = false
    private var hasActiveEmbeddedSub = false
    private var isDestroyed = false

    override var canBecomeFirstResponder: Bool { true }
    override var prefersHomeIndicatorAutoHidden: Bool { true }
    override var prefersStatusBarHidden: Bool { true }
    override var preferredScreenEdgesDeferringSystemGestures: UIRectEdge { [.bottom, .left, .right] }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        view.layer.masksToBounds = true

        metalLayer.contentsGravity = .resize
        metalLayer.contentsScale = view.window?.screen.nativeScale ?? UIScreen.main.nativeScale
        metalLayer.framebufferOnly = true
        metalLayer.backgroundColor = UIColor.black.cgColor
        metalLayer.wantsExtendedDynamicRangeContent = true
        metalLayer.anchorPoint = .zero
        metalLayer.position = .zero
        view.layer.addSublayer(metalLayer)

        layoutMetalLayer()
        setupMpv()
        startPolling()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        layoutMetalLayer()
        attemptStartPendingLoad()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        becomeFirstResponder()
        layoutMetalLayer()
        attemptStartPendingLoad()
    }

    override func viewWillTransition(to size: CGSize, with coordinator: UIViewControllerTransitionCoordinator) {
        super.viewWillTransition(to: size, with: coordinator)
        layoutMetalLayer()
        coordinator.animate(alongsideTransition: { [weak self] _ in
            self?.layoutMetalLayer()
        }, completion: { [weak self] _ in
            self?.layoutMetalLayer()
        })
    }

    deinit {
        destroyPlayer()
    }

    private func layoutMetalLayer() {
        let bounds = view.bounds
        guard bounds.width > 1 && bounds.height > 1 else { return }
        let scale = view.window?.screen.nativeScale ?? UIScreen.main.nativeScale
        let drawableSize = CGSize(width: bounds.width * scale, height: bounds.height * scale)

        CATransaction.begin()
        CATransaction.setDisableActions(true)
        metalLayer.contentsScale = scale
        metalLayer.position = .zero
        metalLayer.bounds = CGRect(origin: .zero, size: bounds.size)
        if drawableSize != lastAppliedDrawableSize {
            metalLayer.drawableSize = drawableSize
            lastAppliedDrawableSize = drawableSize
        }
        CATransaction.commit()
    }

    // MARK: - Libmpv setup (adapted from NuvioMobile MPVPlayerBridge.swift)

    private func setupMpv() {
        guard let ctx = mpv_create() else {
            DispatchQueue.main.async { [weak self] in
                self?.host?.playbackError = "Không khởi tạo được trình phát MPVKit."
            }
            return
        }

        mpv_request_log_messages(ctx, "warn")

        let cfg = host?.initialConfig ?? MPVInitialConfig()

        var layerPtr = Int64(Int(bitPattern: Unmanaged.passUnretained(metalLayer).toOpaque()))
        mpv_set_option(ctx, "wid", MPV_FORMAT_INT64, &layerPtr)
        mpv_set_option_string(ctx, "vo", "gpu-next")
        mpv_set_option_string(ctx, "gpu-api", "vulkan")
        mpv_set_option_string(ctx, "gpu-context", "moltenvk")
        mpv_set_option_string(ctx, "hwdec", cfg.hardwareDecoding ? "videotoolbox" : "no")
        mpv_set_option_string(ctx, "hwdec-software-fallback", "300")
        mpv_set_option_string(ctx, "ao", "audiounit")
        mpv_set_option_string(ctx, "audio-channels", "auto")
        mpv_set_option_string(ctx, "audio-fallback-to-null", "yes")
        mpv_set_option_string(ctx, "volume-max", "150")
        mpv_set_option_string(ctx, "vulkan-swap-mode", "fifo")
        mpv_set_option_string(ctx, "vulkan-queue-count", "1")
        mpv_set_option_string(ctx, "vulkan-async-compute", "no")
        mpv_set_option_string(ctx, "vulkan-async-transfer", "no")
        mpv_set_option_string(ctx, "video-rotate", "no")
        mpv_set_option_string(ctx, "keep-open", "yes")
        mpv_set_option_string(ctx, "target-colorspace-hint", "yes")
        mpv_set_option_string(ctx, "tone-mapping", cfg.hdrToneMapping.rawValue)
        mpv_set_option_string(ctx, "hdr-compute-peak", cfg.hdrComputePeak ? "yes" : "no")
        mpv_set_option_string(ctx, "deband", cfg.debandEnabled ? "yes" : "no")
        mpv_set_option_string(ctx, "cache", "yes")
        mpv_set_option_string(ctx, "demuxer-max-bytes", "48MiB")
        mpv_set_option_string(ctx, "demuxer-max-back-bytes", "24MiB")
        mpv_set_option_string(ctx, "cache-pause-initial", "no")
        mpv_set_option_string(ctx, "cache-pause-wait", "1")
        mpv_set_option_string(ctx, "demuxer-lavf-probesize", "1048576")
        mpv_set_option_string(ctx, "demuxer-lavf-analyzeduration", "1.5")
        mpv_set_option_string(ctx, "demuxer-readahead-secs", "20")
        mpv_set_option_string(ctx, "hls-bitrate", "max")
        mpv_set_option_string(ctx, "network-timeout", "20")
        mpv_set_option_string(ctx, "demuxer-lavf-o", "protocol_whitelist=file,http,https,tcp,tls,crypto,data")
        // Keep embedded subs decoded into sub-text while hiding libass drawing (no bundled fontconfig fonts on iOS).
        mpv_set_option_string(ctx, "sid", "no")
        mpv_set_option_string(ctx, "sub-visibility", "no")

        let initStatus = mpv_initialize(ctx)
        if initStatus < 0 {
            let errText = String(cString: mpv_error_string(initStatus))
            mpv_terminate_destroy(ctx)
            DispatchQueue.main.async { [weak self] in
                self?.host?.playbackError = "Lỗi khởi tạo MPVKit: \(errText)"
            }
            return
        }

        stateLock.lock()
        mpv = ctx
        stateLock.unlock()

        setResizeMode(cfg.resizeMode)
        setSpeed(cfg.speed)
        setVolume(cfg.volumePercent)
        setAudioDelay(cfg.audioDelaySec)
        setSubDelay(cfg.subDelaySec)
        setVideoEQ(
            brightness: cfg.videoBrightness,
            contrast: cfg.videoContrast,
            saturation: cfg.videoSaturation,
            gamma: cfg.videoGamma
        )

        let selfPtr = UnsafeMutableRawPointer(Unmanaged.passUnretained(self).toOpaque())
        mpv_set_wakeup_callback(ctx, { rawCtx in
            guard let rawCtx else { return }
            let controller = Unmanaged<MPVPlayerViewController>.fromOpaque(rawCtx).takeUnretainedValue()
            controller.scheduleEventDrain()
        }, selfPtr)
    }

    private func scheduleEventDrain() {
        eventQueue.async { [weak self] in
            guard let self else { return }
            while true {
                self.stateLock.lock()
                let ctx = self.mpv
                self.stateLock.unlock()
                guard let ctx else { return }

                guard let event = mpv_wait_event(ctx, 0) else { return }
                let eventId = event.pointee.event_id
                if eventId == MPV_EVENT_NONE { return }
                if eventId == MPV_EVENT_SHUTDOWN { return }

                switch eventId {
                case MPV_EVENT_FILE_LOADED:
                    DispatchQueue.main.async { [weak self] in
                        self?.handleFileLoaded()
                    }
                case MPV_EVENT_PLAYBACK_RESTART:
                    DispatchQueue.main.async { [weak self] in
                        self?.host?.isBuffering = false
                    }
                case MPV_EVENT_END_FILE:
                    if let dataPtr = event.pointee.data {
                        let endFile = dataPtr.assumingMemoryBound(to: mpv_event_end_file.self).pointee
                        if endFile.reason == MPV_END_FILE_REASON_ERROR {
                            let errCode = endFile.error
                            let msg = String(cString: mpv_error_string(errCode))
                            DispatchQueue.main.async { [weak self] in
                                self?.host?.isBuffering = false
                                self?.host?.isPlaying = false
                                self?.host?.playbackError = "Không phát được nguồn này: \(msg)"
                            }
                        }
                    }
                default:
                    break
                }
            }
        }
    }

    private func handleFileLoaded() {
        enumerateTracks()
        if let cfg = host?.initialConfig {
            setResizeMode(host?.resizeMode ?? cfg.resizeMode)
            setSpeed(host?.speed ?? cfg.speed)
            let pref = cfg.preferredAudioLang.lowercased()
            if pref != "original" && !pref.isEmpty, let tracks = host?.audioTracks, tracks.count > 1 {
                if let match = tracks.first(where: { track in
                    let l = track.lang.lowercased()
                    let t = track.title.lowercased()
                    switch pref {
                    case "vi": return l.hasPrefix("vi") || t.contains("viet")
                    case "en": return l == "en" || l.hasPrefix("en-") || l == "eng" || t.contains("english")
                    case "ja": return l.hasPrefix("ja") || l == "jpn" || t.contains("japan")
                    case "ko": return l.hasPrefix("ko") || l == "kor" || t.contains("korea")
                    default: return l.hasPrefix(pref)
                    }
                }) {
                    selectAudioTrack(match.id)
                }
            }
        }
        if !didSeekInitial && pendingStartSec > 3 {
            didSeekInitial = true
            seek(to: pendingStartSec)
        }
        setPaused(false)
    }

    // MARK: - Controls

    func load(url: URL, headers: [String: String], startSeconds: Double) {
        pendingStartSec = startSeconds
        didSeekInitial = false
        pendingLoad = (url, headers, startSeconds)
        attemptStartPendingLoad()
    }

    private func attemptStartPendingLoad() {
        guard let req = pendingLoad else { return }
        guard view.window != nil, view.bounds.width > 1, view.bounds.height > 1 else { return }

        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }

        pendingLoad = nil
        layoutMetalLayer()
        let isLoopback = req.url.host == "127.0.0.1" || req.url.host == "localhost"
        if isLoopback {
            mpv_set_property_string(ctx, "network-timeout", "45")
            mpv_set_property_string(ctx, "stream-lavf-o", "")
        } else {
            mpv_set_property_string(ctx, "network-timeout", "20")
            mpv_set_property_string(ctx, "stream-lavf-o", "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5")
        }
        applyHTTPHeaders(ctx, headers: req.headers)
        runCommand(ctx, args: ["loadfile", req.url.absoluteString, "replace"])
    }

    func togglePlayPause() {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        let paused = readFlag(ctx, "pause")
        setPaused(!paused)
    }

    func setPaused(_ paused: Bool) {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        mpv_set_property_string(ctx, "pause", paused ? "yes" : "no")
        DispatchQueue.main.async { [weak self] in
            self?.host?.isPlaying = !paused
        }
    }

    func seek(to seconds: Double) {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        runCommand(ctx, args: ["seek", String(format: "%.3f", max(0, seconds)), "absolute"])
    }

    func seekBy(_ delta: Double) {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        runCommand(ctx, args: ["seek", String(format: "%.3f", delta), "relative"])
    }

    func setSpeed(_ speed: Double) {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        var val = speed
        mpv_set_property(ctx, "speed", MPV_FORMAT_DOUBLE, &val)
    }

    func setVolume(_ percent: Double) {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        var val = min(max(percent, 0), 150)
        mpv_set_property(ctx, "volume", MPV_FORMAT_DOUBLE, &val)
    }

    func setAudioDelay(_ seconds: Double) {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        var val = min(max(seconds, -2.0), 2.0)
        mpv_set_property(ctx, "audio-delay", MPV_FORMAT_DOUBLE, &val)
    }

    func setSubDelay(_ seconds: Double) {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        var val = min(max(seconds, -10.0), 10.0)
        mpv_set_property(ctx, "sub-delay", MPV_FORMAT_DOUBLE, &val)
    }

    func setVideoEQ(brightness: Double, contrast: Double, saturation: Double, gamma: Double) {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        var b = min(max(brightness, -50), 50)
        var c = min(max(contrast, -50), 50)
        var s = min(max(saturation, -50), 50)
        var g = min(max(gamma, -50), 50)
        mpv_set_property(ctx, "brightness", MPV_FORMAT_DOUBLE, &b)
        mpv_set_property(ctx, "contrast", MPV_FORMAT_DOUBLE, &c)
        mpv_set_property(ctx, "saturation", MPV_FORMAT_DOUBLE, &s)
        mpv_set_property(ctx, "gamma", MPV_FORMAT_DOUBLE, &g)
    }

    func setDeband(_ enabled: Bool) {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        mpv_set_property_string(ctx, "deband", enabled ? "yes" : "no")
    }

    func setToneMapping(_ mode: HDRToneMappingMode, computePeak: Bool) {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        mpv_set_property_string(ctx, "tone-mapping", mode.rawValue)
        mpv_set_property_string(ctx, "hdr-compute-peak", computePeak ? "yes" : "no")
    }

    func applyRuntimeConfig(_ cfg: MPVInitialConfig) {
        setHardwareDecoding(cfg.hardwareDecoding)
        setToneMapping(cfg.hdrToneMapping, computePeak: cfg.hdrComputePeak)
        setDeband(cfg.debandEnabled)
        setResizeMode(cfg.resizeMode)
        setSpeed(cfg.speed)
        setVolume(cfg.volumePercent)
        setAudioDelay(cfg.audioDelaySec)
        setSubDelay(cfg.subDelaySec)
        setVideoEQ(
            brightness: cfg.videoBrightness,
            contrast: cfg.videoContrast,
            saturation: cfg.videoSaturation,
            gamma: cfg.videoGamma
        )
    }

    func setHardwareDecoding(_ enabled: Bool) {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        mpv_set_property_string(ctx, "hwdec", enabled ? "videotoolbox" : "no")
    }

    func setResizeMode(_ mode: MPVResizeMode) {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        switch mode {
        case .fit:
            mpv_set_property_string(ctx, "keepaspect", "yes")
            mpv_set_property_string(ctx, "panscan", "0")
        case .fill:
            mpv_set_property_string(ctx, "keepaspect", "yes")
            mpv_set_property_string(ctx, "panscan", "1")
        case .stretch:
            mpv_set_property_string(ctx, "keepaspect", "no")
            mpv_set_property_string(ctx, "panscan", "0")
        }
    }

    func selectAudioTrack(_ id: Int) {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        mpv_set_property_string(ctx, "aid", "\(id)")
        enumerateTracks()
    }

    func selectEmbeddedSubtitle(_ id: Int?) {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx else { return }
        if let id {
            hasActiveEmbeddedSub = true
            mpv_set_property_string(ctx, "sid", "\(id)")
        } else {
            hasActiveEmbeddedSub = false
            mpv_set_property_string(ctx, "sid", "no")
            DispatchQueue.main.async { [weak self] in
                self?.host?.embeddedSubText = ""
            }
        }
        enumerateTracks()
    }

    func destroyPlayer() {
        stateLock.lock()
        if isDestroyed {
            stateLock.unlock()
            return
        }
        isDestroyed = true
        let ctx = mpv
        mpv = nil
        stateLock.unlock()

        pendingLoad = nil
        pollTimer?.invalidate()
        pollTimer = nil

        if let ctx {
            mpv_set_wakeup_callback(ctx, nil, nil)
            if DispatchQueue.getSpecific(key: Self.eventQueueKey) == nil {
                eventQueue.sync {}
            }
            mpv_terminate_destroy(ctx)
        }
    }

    // MARK: - Polling & tracks

    private func startPolling() {
        pollTimer?.invalidate()
        pollTimer = Timer.scheduledTimer(withTimeInterval: 0.25, repeats: true) { [weak self] _ in
            self?.pollState()
        }
    }

    private func pollState() {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx, let host else { return }

        let pos = readDouble(ctx, "time-pos")
        let dur = readDouble(ctx, "duration")
        let cached = readDouble(ctx, "demuxer-cache-time")
        let paused = readFlag(ctx, "pause")
        let eof = readFlag(ctx, "eof-reached")
        let idle = readFlag(ctx, "core-idle")
        let seeking = readFlag(ctx, "seeking")
        let bufferingCache = readFlag(ctx, "paused-for-cache")

        let isLoading = (idle && !paused && !eof) || seeking || bufferingCache
        let isPlaying = !paused && !idle && !eof

        if host.isBuffering != isLoading {
            host.isBuffering = isLoading
        }
        if host.isPlaying != isPlaying {
            host.isPlaying = isPlaying
        }
        if dur.isFinite && dur > 0 && abs(host.duration - dur) >= 0.5 {
            host.duration = dur
        }
        if cached.isFinite && cached >= 0 && abs(host.bufferedTime - cached) >= 0.5 {
            host.bufferedTime = cached
        }
        if pos.isFinite && pos >= 0 && (abs(host.currentTime - pos) >= 0.25 || (pos == 0 && host.currentTime != 0)) {
            host.currentTime = pos
            host.onPeriodicTick?(pos, dur > 0 ? dur : host.duration)
        }
        if hasActiveEmbeddedSub {
            let rawSub = readString(ctx, "sub-text") ?? ""
            let subTxt = rawSub
                .replacingOccurrences(of: "\\N", with: "\n")
                .replacingOccurrences(of: #"\{[^}]*\}"#, with: "", options: .regularExpression)
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if host.embeddedSubText != subTxt {
                host.embeddedSubText = subTxt
            }
        } else if !host.embeddedSubText.isEmpty {
            host.embeddedSubText = ""
        }
    }

    private func enumerateTracks() {
        stateLock.lock()
        let ctx = mpv
        stateLock.unlock()
        guard let ctx, let host else { return }

        let countStr = readString(ctx, "track-list/count") ?? "0"
        let count = Int(countStr) ?? 0

        var audio: [MPVTrack] = []
        var subs: [MPVTrack] = []

        for i in 0..<count {
            let type = readString(ctx, "track-list/\(i)/type") ?? ""
            guard type == "audio" || type == "sub" else { continue }
            let id = Int(readString(ctx, "track-list/\(i)/id") ?? "") ?? 0
            guard id > 0 else { continue }
            let title = readString(ctx, "track-list/\(i)/title") ?? ""
            let lang = readString(ctx, "track-list/\(i)/lang") ?? ""
            let codec = readString(ctx, "track-list/\(i)/codec") ?? ""
            let selected = readFlag(ctx, "track-list/\(i)/selected")

            let track = MPVTrack(id: id, type: type, title: title, lang: lang, codec: codec, selected: selected)
            if type == "audio" {
                audio.append(track)
            } else {
                subs.append(track)
            }
        }

        host.audioTracks = audio
        host.embeddedSubTracks = subs
        hasActiveEmbeddedSub = subs.contains(where: { $0.selected })
    }

    // MARK: - C helpers

    private func applyHTTPHeaders(_ ctx: OpaquePointer, headers: [String: String]) {
        if headers.isEmpty {
            mpv_set_property_string(ctx, "http-header-fields", "")
            return
        }
        let serialized = headers
            .sorted { $0.key.localizedCaseInsensitiveCompare($1.key) == .orderedAscending }
            .map { key, value in
                let escaped = value
                    .replacingOccurrences(of: "\\", with: "\\\\")
                    .replacingOccurrences(of: ",", with: "\\,")
                return "\(key): \(escaped)"
            }
            .joined(separator: ",")
        mpv_set_property_string(ctx, "http-header-fields", serialized)
    }

    private func runCommand(_ ctx: OpaquePointer, args: [String]) {
        var cArgs: [UnsafeMutablePointer<CChar>?] = args.map { strdup($0) }
        cArgs.append(nil)
        defer {
            for ptr in cArgs {
                if let ptr { free(ptr) }
            }
        }
        cArgs.withUnsafeMutableBufferPointer { buf in
            let constPtr = buf.baseAddress!.withMemoryRebound(to: UnsafePointer<CChar>?.self, capacity: buf.count) { $0 }
            mpv_command(ctx, constPtr)
        }
    }

    private func readDouble(_ ctx: OpaquePointer, _ name: String) -> Double {
        var val: Double = 0
        let rc = mpv_get_property(ctx, name, MPV_FORMAT_DOUBLE, &val)
        return rc >= 0 ? val : 0
    }

    private func readFlag(_ ctx: OpaquePointer, _ name: String) -> Bool {
        var val: Int32 = 0
        let rc = mpv_get_property(ctx, name, MPV_FORMAT_FLAG, &val)
        return rc >= 0 && val != 0
    }

    private func readString(_ ctx: OpaquePointer, _ name: String) -> String? {
        guard let cStr = mpv_get_property_string(ctx, name) else { return nil }
        defer { mpv_free(cStr) }
        return String(cString: cStr)
    }
}

struct MPVPlayerSurface: UIViewControllerRepresentable {
    @ObservedObject var host: MPVPlayerHost

    func makeUIViewController(context: Context) -> MPVPlayerViewController {
        let vc = MPVPlayerViewController()
        vc.host = host
        host.vc = vc
        return vc
    }

    func updateUIViewController(_ uiViewController: MPVPlayerViewController, context: Context) {
        uiViewController.host = host
        host.vc = uiViewController
    }
}
