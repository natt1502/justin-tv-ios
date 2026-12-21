import Foundation
import SwiftUI

enum NavBarStyle: String, CaseIterable, Identifiable {
    case floating
    case classic

    var id: String { rawValue }

    var label: String {
        switch self {
        case .floating: return "Thanh nổi Justin"
        case .classic: return "TabBar chuẩn iOS"
        }
    }
}

enum PosterSizePreset: String, CaseIterable, Identifiable {
    case compact
    case medium
    case large

    var id: String { rawValue }

    var label: String {
        switch self {
        case .compact: return "Nhỏ"
        case .medium: return "Vừa"
        case .large: return "Lớn"
        }
    }

    var width: CGFloat {
        switch self {
        case .compact: return 102
        case .medium: return 120
        case .large: return 138
        }
    }

    var height: CGFloat {
        switch self {
        case .compact: return 153
        case .medium: return 180
        case .large: return 207
        }
    }

    var gridColumns: Int {
        switch self {
        case .compact: return 4
        case .medium: return 3
        case .large: return 2
        }
    }
}

enum HDRToneMappingMode: String, CaseIterable, Identifiable {
    case auto
    case bt2390 = "bt.2390"
    case hable
    case mobius
    case reinhard
    case clip

    var id: String { rawValue }

    var label: String {
        switch self {
        case .auto: return "Tự động (khuyên dùng)"
        case .bt2390: return "BT.2390 (HDR chuẩn)"
        case .hable: return "Hable (điện ảnh)"
        case .mobius: return "Mobius (sáng đều)"
        case .reinhard: return "Reinhard"
        case .clip: return "Clip"
        }
    }
}

enum AISubProvider: String, CaseIterable, Identifiable {
    case gemini
    case groq
    case openrouter
    case custom
    case gtx

    var id: String { rawValue }

    var label: String {
        switch self {
        case .gemini: return "Gemini (Miễn phí)"
        case .groq: return "Groq (Siêu nhanh)"
        case .openrouter: return "OpenRouter"
        case .custom: return "OpenAI-compatible"
        case .gtx: return "Google Translate (GTX)"
        }
    }

    var defaultModel: String {
        switch self {
        case .gemini: return "gemini-3.5-flash-lite"
        case .groq: return "llama-3.3-70b-versatile"
        case .openrouter: return "google/gemini-2.5-flash"
        case .custom: return "gpt-4o-mini"
        case .gtx: return ""
        }
    }

    var defaultBaseURL: String {
        switch self {
        case .groq: return "https://api.groq.com/openai/v1"
        case .openrouter: return "https://openrouter.ai/api/v1"
        case .custom: return "https://api.openai.com/v1"
        default: return ""
        }
    }

    var requiresKey: Bool {
        self != .gtx
    }
}

enum AISubStylePreset: String, CaseIterable, Identifiable {
    case natural
    case casual
    case formal

    var id: String { rawValue }

    var label: String {
        switch self {
        case .natural: return "Tự nhiên (Netflix)"
        case .casual: return "Thân mật / Đời thường"
        case .formal: return "Lịch sự / Trang trọng"
        }
    }
}

enum PreferredQualityPreset: String, CaseIterable, Identifiable {
    case auto
    case uhd4k
    case fhd1080
    case hd720

    var id: String { rawValue }

    var label: String {
        switch self {
        case .auto: return "Tự động (Cân bằng tốt nhất)"
        case .uhd4k: return "Ưu tiên 4K HDR"
        case .fhd1080: return "Ưu tiên 1080p mượt"
        case .hd720: return "Tiết kiệm mạng (720p)"
        }
    }
}

enum ExternalPlayerApp: String, CaseIterable, Identifiable {
    case none
    case infuse
    case vlc
    case outplayer

    var id: String { rawValue }

    var label: String {
        switch self {
        case .none: return "Không dùng"
        case .infuse: return "Infuse"
        case .vlc: return "VLC"
        case .outplayer: return "Outplayer"
        }
    }

    func buildURL(for streamURL: String) -> URL? {
        guard let encoded = streamURL.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) else {
            return nil
        }
        switch self {
        case .none:
            return nil
        case .infuse:
            return URL(string: "infuse://x-callback-url/play?url=\(encoded)")
        case .vlc:
            return URL(string: "vlc-x-callback://x-callback-url/stream?url=\(encoded)") ?? URL(string: "vlc://\(encoded)")
        case .outplayer:
            return URL(string: "outplayer://\(encoded)")
        }
    }
}

@MainActor
final class AppSettings: ObservableObject {
    static let shared = AppSettings()

    private let defaults = UserDefaults.standard
    private let prefix = "jt_set_"

    // MARK: - Giao diện & Bố cục
    @Published var themePreset: NuvioThemePreset {
        didSet { save(themePreset.rawValue, "themePreset") }
    }
    @Published var usePureBlackBackground: Bool {
        didSet { save(usePureBlackBackground, "usePureBlackBackground") }
    }
    @Published var navBarStyle: NavBarStyle {
        didSet { save(navBarStyle.rawValue, "navBarStyle") }
    }
    @Published var posterSize: PosterSizePreset {
        didSet { save(posterSize.rawValue, "posterSize") }
    }
    @Published var posterCornerRadius: Double {
        didSet { save(posterCornerRadius, "posterCornerRadius") }
    }
    @Published var showPosterTitles: Bool {
        didSet { save(showPosterTitles, "showPosterTitles") }
    }
    @Published var showRatingBadges: Bool {
        didSet { save(showRatingBadges, "showRatingBadges") }
    }
    @Published var showHeroCarousel: Bool {
        didSet { save(showHeroCarousel, "showHeroCarousel") }
    }
    @Published var useLandscapeContinueWatching: Bool {
        didSet { save(useLandscapeContinueWatching, "useLandscapeContinueWatching") }
    }

    // MARK: - Trình phát & Cử chỉ
    @Published var defaultResizeMode: MPVResizeMode {
        didSet { save(defaultResizeMode.rawValue, "defaultResizeMode") }
    }
    @Published var defaultPlaybackSpeed: Double {
        didSet { save(defaultPlaybackSpeed, "defaultPlaybackSpeed") }
    }
    @Published var seekStepSeconds: Int {
        didSet { save(seekStepSeconds, "seekStepSeconds") }
    }
    @Published var holdToSpeedEnabled: Bool {
        didSet { save(holdToSpeedEnabled, "holdToSpeedEnabled") }
    }
    @Published var holdToSpeedValue: Double {
        didSet { save(holdToSpeedValue, "holdToSpeedValue") }
    }
    @Published var touchGesturesEnabled: Bool {
        didSet { save(touchGesturesEnabled, "touchGesturesEnabled") }
    }
    @Published var autoHideControlsSeconds: Double {
        didSet { save(autoHideControlsSeconds, "autoHideControlsSeconds") }
    }
    @Published var autoLandscapePlayer: Bool {
        didSet { save(autoLandscapePlayer, "autoLandscapePlayer") }
    }
    @Published var keepScreenAwake: Bool {
        didSet { save(keepScreenAwake, "keepScreenAwake") }
    }
    @Published var showStreamBadgesInPlayer: Bool {
        didSet { save(showStreamBadgesInPlayer, "showStreamBadgesInPlayer") }
    }
    @Published var showRemainingTime: Bool {
        didSet { save(showRemainingTime, "showRemainingTime") }
    }
    @Published var autoSkipIntro: Bool {
        didSet { save(autoSkipIntro, "autoSkipIntro") }
    }
    @Published var autoSkipOutro: Bool {
        didSet { save(autoSkipOutro, "autoSkipOutro") }
    }
    @Published var autoPlayNextEpisode: Bool {
        didSet { save(autoPlayNextEpisode, "autoPlayNextEpisode") }
    }

    // MARK: - Video, HDR & Âm thanh (MPVKit)
    @Published var hardwareDecoding: Bool {
        didSet { save(hardwareDecoding, "hardwareDecoding") }
    }
    @Published var hdrToneMapping: HDRToneMappingMode {
        didSet { save(hdrToneMapping.rawValue, "hdrToneMapping") }
    }
    @Published var hdrComputePeak: Bool {
        didSet { save(hdrComputePeak, "hdrComputePeak") }
    }
    @Published var debandEnabled: Bool {
        didSet { save(debandEnabled, "debandEnabled") }
    }
    @Published var videoBrightness: Double {
        didSet { save(videoBrightness, "videoBrightness") }
    }
    @Published var videoContrast: Double {
        didSet { save(videoContrast, "videoContrast") }
    }
    @Published var videoSaturation: Double {
        didSet { save(videoSaturation, "videoSaturation") }
    }
    @Published var videoGamma: Double {
        didSet { save(videoGamma, "videoGamma") }
    }
    @Published var preferredAudioLang: String {
        didSet { save(preferredAudioLang, "preferredAudioLang") }
    }
    @Published var audioVolumeBoost: Double {
        didSet { save(audioVolumeBoost, "audioVolumeBoost") }
    }
    @Published var audioDelaySec: Double {
        didSet { save(audioDelaySec, "audioDelaySec") }
    }

    // MARK: - Phụ đề & Song ngữ
    @Published var preferredSubLang: String {
        didSet { save(preferredSubLang, "preferredSubLang") }
    }
    @Published var preferredSecondarySubLang: String {
        didSet { save(preferredSecondarySubLang, "preferredSecondarySubLang") }
    }
    @Published var swapDualSubOrder: Bool {
        didSet { save(swapDualSubOrder, "swapDualSubOrder") }
    }
    @Published var enableDualSub: Bool {
        didSet { save(enableDualSub, "enableDualSub") }
    }
    @Published var enableAISubTranslate: Bool {
        didSet { save(enableAISubTranslate, "enableAISubTranslate") }
    }
    @Published var subFontSize: Double {
        didSet { save(subFontSize, "subFontSize") }
    }
    @Published var subBottomOffset: Double {
        didSet { save(subBottomOffset, "subBottomOffset") }
    }
    @Published var subTextColorHex: String {
        didSet { save(subTextColorHex, "subTextColorHex") }
    }
    @Published var subSecondaryColorHex: String {
        didSet { save(subSecondaryColorHex, "subSecondaryColorHex") }
    }
    @Published var subBackgroundOpacity: Double {
        didSet { save(subBackgroundOpacity, "subBackgroundOpacity") }
    }
    @Published var subBold: Bool {
        didSet { save(subBold, "subBold") }
    }
    @Published var subShadowEnabled: Bool {
        didSet { save(subShadowEnabled, "subShadowEnabled") }
    }
    @Published var subDelaySec: Double {
        didSet { save(subDelaySec, "subDelaySec") }
    }
    @Published var aiSubProvider: AISubProvider {
        didSet { save(aiSubProvider.rawValue, "aiSubProvider") }
    }
    @Published var aiSubApiKey: String {
        didSet { save(aiSubApiKey, "aiSubApiKey") }
    }
    @Published var aiSubModel: String {
        didSet { save(aiSubModel, "aiSubModel") }
    }
    @Published var aiSubBaseURL: String {
        didSet { save(aiSubBaseURL, "aiSubBaseURL") }
    }
    @Published var aiSubStyle: AISubStylePreset {
        didSet { save(aiSubStyle.rawValue, "aiSubStyle") }
    }

    var effectiveAISubModel: String {
        let trimmed = aiSubModel.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? aiSubProvider.defaultModel : trimmed
    }

    var isContextAIReady: Bool {
        aiSubProvider.requiresKey && !aiSubApiKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    // MARK: - Nguồn phát & Tìm kiếm
    @Published var preferDirectStreams: Bool {
        didSet { save(preferDirectStreams, "preferDirectStreams") }
    }
    @Published var hideLowSeedTorrents: Bool {
        didSet { save(hideLowSeedTorrents, "hideLowSeedTorrents") }
    }
    @Published var autoPlayBestStream: Bool {
        didSet { save(autoPlayBestStream, "autoPlayBestStream") }
    }
    @Published var preferredMaxQuality: PreferredQualityPreset {
        didSet { save(preferredMaxQuality.rawValue, "preferredMaxQuality") }
    }
    @Published var autoSwitchStreamOnError: Bool {
        didSet { save(autoSwitchStreamOnError, "autoSwitchStreamOnError") }
    }
    @Published var externalPlayer: ExternalPlayerApp {
        didSet { save(externalPlayer.rawValue, "externalPlayer") }
    }
    @Published var recentSearches: [String] {
        didSet { save(recentSearches, "recentSearches") }
    }

    var palette: NuvioPalette {
        themePreset.palette(pureBlack: usePureBlackBackground)
    }

    private init() {
        let d = UserDefaults.standard
        func str(_ k: String, _ fallback: String) -> String {
            d.string(forKey: "jt_set_\(k)") ?? fallback
        }
        func bool(_ k: String, _ fallback: Bool) -> Bool {
            d.object(forKey: "jt_set_\(k)") as? Bool ?? fallback
        }
        func dbl(_ k: String, _ fallback: Double) -> Double {
            d.object(forKey: "jt_set_\(k)") as? Double ?? fallback
        }
        func int(_ k: String, _ fallback: Int) -> Int {
            d.object(forKey: "jt_set_\(k)") as? Int ?? fallback
        }

        themePreset = NuvioThemePreset(rawValue: str("themePreset", "crimson")) ?? .crimson
        usePureBlackBackground = bool("usePureBlackBackground", false)
        navBarStyle = NavBarStyle(rawValue: str("navBarStyle", "floating")) ?? .floating
        posterSize = PosterSizePreset(rawValue: str("posterSize", "medium")) ?? .medium
        posterCornerRadius = dbl("posterCornerRadius", 12)
        showPosterTitles = bool("showPosterTitles", true)
        showRatingBadges = bool("showRatingBadges", true)
        showHeroCarousel = bool("showHeroCarousel", true)
        useLandscapeContinueWatching = bool("useLandscapeContinueWatching", true)

        defaultResizeMode = MPVResizeMode(rawValue: int("defaultResizeMode", 0)) ?? .fit
        defaultPlaybackSpeed = dbl("defaultPlaybackSpeed", 1.0)
        seekStepSeconds = int("seekStepSeconds", 10)
        holdToSpeedEnabled = bool("holdToSpeedEnabled", true)
        holdToSpeedValue = dbl("holdToSpeedValue", 2.0)
        touchGesturesEnabled = bool("touchGesturesEnabled", true)
        autoHideControlsSeconds = dbl("autoHideControlsSeconds", 4.0)
        autoLandscapePlayer = bool("autoLandscapePlayer", true)
        keepScreenAwake = bool("keepScreenAwake", true)
        showStreamBadgesInPlayer = bool("showStreamBadgesInPlayer", true)
        showRemainingTime = bool("showRemainingTime", false)
        autoSkipIntro = bool("autoSkipIntro", false)
        autoSkipOutro = bool("autoSkipOutro", false)
        autoPlayNextEpisode = bool("autoPlayNextEpisode", true)

        hardwareDecoding = bool("hardwareDecoding", true)
        hdrToneMapping = HDRToneMappingMode(rawValue: str("hdrToneMapping", "auto")) ?? .auto
        hdrComputePeak = bool("hdrComputePeak", true)
        debandEnabled = bool("debandEnabled", false)
        videoBrightness = dbl("videoBrightness", 0)
        videoContrast = dbl("videoContrast", 0)
        videoSaturation = dbl("videoSaturation", 0)
        videoGamma = dbl("videoGamma", 0)
        preferredAudioLang = str("preferredAudioLang", "original")
        audioVolumeBoost = dbl("audioVolumeBoost", 100)
        audioDelaySec = dbl("audioDelaySec", 0)

        preferredSubLang = str("preferredSubLang", "vi")
        preferredSecondarySubLang = str("preferredSecondarySubLang", "auto")
        swapDualSubOrder = bool("swapDualSubOrder", false)
        enableDualSub = bool("enableDualSub", true)
        enableAISubTranslate = bool("enableAISubTranslate", true)
        subFontSize = dbl("subFontSize", 18)
        subBottomOffset = dbl("subBottomOffset", 42)
        subTextColorHex = str("subTextColorHex", "#FFFFFF")
        subSecondaryColorHex = str("subSecondaryColorHex", "#FFD54F")
        subBackgroundOpacity = dbl("subBackgroundOpacity", 0.55)
        subBold = bool("subBold", true)
        subShadowEnabled = bool("subShadowEnabled", true)
        subDelaySec = dbl("subDelaySec", 0)
        aiSubProvider = AISubProvider(rawValue: str("aiSubProvider", "gemini")) ?? .gemini
        aiSubApiKey = str("aiSubApiKey", "")
        aiSubModel = str("aiSubModel", "")
        aiSubBaseURL = str("aiSubBaseURL", "")
        aiSubStyle = AISubStylePreset(rawValue: str("aiSubStyle", "natural")) ?? .natural

        preferDirectStreams = bool("preferDirectStreams", true)
        hideLowSeedTorrents = bool("hideLowSeedTorrents", false)
        autoPlayBestStream = bool("autoPlayBestStream", true)
        preferredMaxQuality = PreferredQualityPreset(rawValue: str("preferredMaxQuality", "auto")) ?? .auto
        autoSwitchStreamOnError = bool("autoSwitchStreamOnError", false)
        externalPlayer = ExternalPlayerApp(rawValue: str("externalPlayer", "none")) ?? .none
        recentSearches = d.stringArray(forKey: "jt_set_recentSearches") ?? []
    }

    private func save(_ value: Any, _ key: String) {
        defaults.set(value, forKey: prefix + key)
    }

    // MARK: - Search history helpers
    func addRecentSearch(_ raw: String) {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        var list = recentSearches.filter { $0.caseInsensitiveCompare(trimmed) != .orderedSame }
        list.insert(trimmed, at: 0)
        if list.count > 10 {
            list = Array(list.prefix(10))
        }
        recentSearches = list
    }

    func removeRecentSearch(_ term: String) {
        recentSearches.removeAll { $0 == term }
    }

    func clearRecentSearches() {
        recentSearches = []
    }

    // MARK: - Resets & cache helpers
    func resetVideoEQ() {
        videoBrightness = 0
        videoContrast = 0
        videoSaturation = 0
        videoGamma = 0
    }

    func resetAllToDefaults() {
        themePreset = .crimson
        usePureBlackBackground = false
        navBarStyle = .floating
        posterSize = .medium
        posterCornerRadius = 12
        showPosterTitles = true
        showRatingBadges = true
        showHeroCarousel = true
        useLandscapeContinueWatching = true

        defaultResizeMode = .fit
        defaultPlaybackSpeed = 1.0
        seekStepSeconds = 10
        holdToSpeedEnabled = true
        holdToSpeedValue = 2.0
        touchGesturesEnabled = true
        autoHideControlsSeconds = 4.0
        autoLandscapePlayer = true
        keepScreenAwake = true
        showStreamBadgesInPlayer = true
        showRemainingTime = false
        autoSkipIntro = false
        autoSkipOutro = false
        autoPlayNextEpisode = true

        hardwareDecoding = true
        hdrToneMapping = .auto
        hdrComputePeak = true
        debandEnabled = false
        resetVideoEQ()
        preferredAudioLang = "original"
        audioVolumeBoost = 100
        audioDelaySec = 0

        preferredSubLang = "vi"
        preferredSecondarySubLang = "auto"
        swapDualSubOrder = false
        enableDualSub = true
        enableAISubTranslate = true
        subFontSize = 18
        subBottomOffset = 42
        subTextColorHex = "#FFFFFF"
        subSecondaryColorHex = "#FFD54F"
        subBackgroundOpacity = 0.55
        subBold = true
        subShadowEnabled = true
        subDelaySec = 0
        aiSubProvider = .gemini
        aiSubStyle = .natural
        aiSubModel = ""
        aiSubBaseURL = ""

        preferDirectStreams = true
        hideLowSeedTorrents = false
        autoPlayBestStream = true
        preferredMaxQuality = .auto
        autoSwitchStreamOnError = false
        externalPlayer = .none
    }

    func formattedImageCacheSize() -> String {
        let bytes = ImageLoader.urlCache.currentDiskUsage
        if bytes >= 1_048_576 {
            return String(format: "%.1f MB", Double(bytes) / 1_048_576.0)
        }
        return String(format: "%.0f KB", Double(bytes) / 1024.0)
    }

    func clearImageCache() {
        ImageCache.shared.removeAll()
        ImageLoader.urlCache.removeAllCachedResponses()
    }

    func clearSubtitleCache() {
        let dir = JustinCoreBridge.shared.dataDirectoryURL.appendingPathComponent("subs_cache", isDirectory: true)
        try? FileManager.default.removeItem(at: dir)
    }

    func formattedSubtitleCacheSize() -> String {
        let dir = JustinCoreBridge.shared.dataDirectoryURL.appendingPathComponent("subs_cache", isDirectory: true)
        guard let files = try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: [.fileSizeKey]) else {
            return "0 KB"
        }
        let total = files.reduce(Int64(0)) { acc, url in
            let sz = (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
            return acc + Int64(sz)
        }
        if total >= 1_048_576 {
            return String(format: "%.1f MB", Double(total) / 1_048_576.0)
        }
        return String(format: "%.0f KB", Double(total) / 1024.0)
    }

    func buildMPVInitialConfig() -> MPVInitialConfig {
        MPVInitialConfig(
            hardwareDecoding: hardwareDecoding,
            hdrToneMapping: hdrToneMapping,
            hdrComputePeak: hdrComputePeak,
            debandEnabled: debandEnabled,
            videoBrightness: videoBrightness,
            videoContrast: videoContrast,
            videoSaturation: videoSaturation,
            videoGamma: videoGamma,
            volumePercent: audioVolumeBoost,
            audioDelaySec: audioDelaySec,
            subDelaySec: subDelaySec,
            resizeMode: defaultResizeMode,
            speed: defaultPlaybackSpeed,
            preferredAudioLang: preferredAudioLang
        )
    }
}
