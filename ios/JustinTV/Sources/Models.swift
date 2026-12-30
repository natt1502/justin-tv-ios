import Foundation

struct EmptyPayload: Decodable {}

struct LanguageResponse: Decodable {
    let lang: String
}

struct AuthStatus: Codable, Equatable {
    let loggedIn: Bool
    let email: String?
    let avatar: String?

    enum CodingKeys: String, CodingKey {
        case loggedIn = "logged_in"
        case email
        case avatar
    }

    init(loggedIn: Bool, email: String? = nil, avatar: String? = nil) {
        self.loggedIn = loggedIn
        self.email = email
        self.avatar = avatar
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        if let v = try? c.decode(Bool.self, forKey: .loggedIn) {
            loggedIn = v
        } else {
            let dyn = try decoder.container(keyedBy: DynamicCodingKey.self)
            loggedIn = (try? dyn.decode(Bool.self, forKey: DynamicCodingKey("loggedIn"))) ?? false
        }
        email = try? c.decode(String.self, forKey: .email)
        avatar = try? c.decode(String.self, forKey: .avatar)
    }
}

private struct DynamicCodingKey: CodingKey {
    var stringValue: String
    var intValue: Int? { nil }
    init(_ s: String) { self.stringValue = s }
    init?(stringValue: String) { self.stringValue = stringValue }
    init?(intValue: Int) { return nil }
}

struct AppBootstrapResponse: Decodable {
    let lang: String
    let auth: AuthStatus
    let addons: [AddonSummary]
    let cached: Bool
    let stale: Bool?
    let home: HomeData?
}

struct CachedHomeResponse: Decodable {
    let cached: Bool
    let stale: Bool?
    let home: HomeData?
}

struct HomeData: Codable {
    let spotlight: [MetaCard]
    let continueWatching: [MetaCard]
    let myList: [MetaCard]?
    let top10Movies: [MetaCard]
    let top10Series: [MetaCard]
    let rows: [CatalogRow]
}

struct CatalogRow: Codable, Identifiable {
    let id: String
    let title: String
    let kind: String?
    let items: [MetaCard]
}

struct MetaCard: Codable, Identifiable, Hashable {
    let id: String
    let type: String
    let name: String
    let poster: String?
    let background: String?
    let logo: String?
    let description: String?
    let imdbRating: String?
    let releaseInfo: String?
    let runtime: String?
    let genres: [String]?
    let rank: Int?
    let videoId: String?
    let episodeLabel: String?
    let progressRatio: Double?
    let timeOffsetMs: Int64?
    let durationMs: Int64?

    var imageURL: URL? {
        guard let s = poster ?? background, !s.isEmpty else { return nil }
        return URL(string: s)
    }

    var backdropURL: URL? {
        guard let s = background ?? poster, !s.isEmpty else { return nil }
        return URL(string: s)
    }
}

struct EpisodeInfo: Codable, Identifiable, Hashable {
    let id: String
    let season: Int
    let episode: Int
    let title: String
    let thumbnail: String?
    let overview: String?
    let released: String?
    let progressRatio: Double?
    let watched: Bool?
}

struct ResumeState: Codable, Hashable {
    let videoId: String
    let timeOffset: Int64
    let duration: Int64
}

struct MetaDetail: Codable, Identifiable {
    let id: String
    let type: String
    let name: String
    let poster: String?
    let background: String?
    let logo: String?
    let description: String
    let imdbRating: String?
    let releaseInfo: String?
    let runtime: String?
    let runtimeMinutes: Int?
    let genres: [String]
    let cast: [String]
    let tmdbId: String?
    let imdbId: String?
    let trailerYtId: String?
    let episodes: [EpisodeInfo]
    let resume: ResumeState?
    let inLibrary: Bool
}

struct StreamSubHint: Codable, Hashable {
    let url: String
    let lang: String
    let id: String?
}

struct StreamItem: Codable, Identifiable, Hashable {
    let id: String
    let provider: String
    let title: String
    let subtitle: String
    let quality: String
    let resolutionPx: Int
    let url: String?
    let infoHash: String?
    let fileIdx: Int?
    let trackers: [String]
    let filename: String?
    let videoSize: UInt64?
    let sizeLabel: String?
    let detailLine: String?
    let hdrTags: String?
    let hasEmbeddedSubHint: Bool
    let suppressAutoSub: Bool
    let headers: [String: String]
    let isDirectCdn: Bool
    let isTorrent: Bool
    let seeds: Int
    let bingeGroup: String?
    let badge: String?
    let score: Int
    let streamSubs: [StreamSubHint]

    var isDirectPlayable: Bool {
        guard let u = url?.trimmingCharacters(in: .whitespacesAndNewlines), !u.isEmpty else {
            return false
        }
        return !isTorrent && (u.hasPrefix("http://") || u.hasPrefix("https://") || u.hasPrefix("file://"))
    }

    var magnetURI: String? {
        guard let hash = infoHash?.trimmingCharacters(in: .whitespacesAndNewlines), !hash.isEmpty else {
            return nil
        }
        var comps = "magnet:?xt=urn:btih:\(hash)"
        let cleanTitle = (filename ?? title).addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? ""
        if !cleanTitle.isEmpty {
            comps += "&dn=\(cleanTitle)"
        }
        for tr in trackers.prefix(12) {
            if let enc = tr.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) {
                comps += "&tr=\(enc)"
            }
        }
        return comps
    }
}

struct StreamsResult: Codable {
    let quickPick: StreamItem?
    let streams: [StreamItem]
}

struct SubtitleItem: Codable, Identifiable, Hashable {
    var id: String { "\(source)|\(lang)|\(url)" }
    let url: String
    let lang: String
    let label: String
    let source: String
    let start: Bool
    let score: Int
    let isHashMatch: Bool
    let releaseHint: String?
}

struct SubtitlesResponse: Decodable {
    let subtitles: [SubtitleItem]
}

struct AddonSummary: Codable, Identifiable, Hashable {
    var id: String { transportUrl }
    let addonId: String?
    let name: String
    let version: String
    let transportUrl: String
    let description: String
    let types: [String]

    enum CodingKeys: String, CodingKey {
        case addonId = "id"
        case name, version, transportUrl, description, types
    }
}

struct AddonsListResponse: Decodable {
    let addons: [AddonSummary]
}

struct AddonsRefreshResponse: Decodable {
    let count: Int
}

struct SimilarResponse: Decodable {
    let items: [MetaCard]
}

struct SearchResponse: Decodable {
    let movies: [MetaCard]
    let series: [MetaCard]
}

struct DiscoverCatalogMeta: Codable, Identifiable, Hashable {
    var id: Int { index }
    let index: Int
    let title: String
    let type: String
    let genres: [String]
    let genreLabels: [String]
}

struct DiscoverResponse: Decodable {
    let catalogs: [DiscoverCatalogMeta]
    let items: [MetaCard]
}

struct LibraryState: Codable, Hashable {
    let lastWatched: String?
    let timeOffset: Int64?
    let duration: Int64?
    let videoId: String?
    let flaggedWatched: Int?
    let timesWatched: Int?
}

struct LibraryItem: Codable, Identifiable, Hashable {
    let id: String
    let name: String
    let type: String
    let poster: String?
    let year: String?
    let removed: Bool?
    let state: LibraryState?

    enum CodingKeys: String, CodingKey {
        case id = "_id"
        case name, type, poster, year, removed, state
    }

    func toMetaCard() -> MetaCard {
        let off = state?.timeOffset ?? 0
        let dur = state?.duration ?? 0
        let ratio = dur > 0 ? min(max(Double(off) / Double(dur), 0), 1) : nil
        return MetaCard(
            id: id,
            type: type,
            name: name,
            poster: poster,
            background: nil,
            logo: nil,
            description: nil,
            imdbRating: nil,
            releaseInfo: year,
            runtime: nil,
            genres: nil,
            rank: nil,
            videoId: state?.videoId,
            episodeLabel: nil,
            progressRatio: ratio,
            timeOffsetMs: off > 0 ? off : nil,
            durationMs: dur > 0 ? dur : nil
        )
    }
}

struct LibraryListResponse: Decodable {
    let items: [LibraryItem]
}

struct LibraryToggleResponse: Decodable {
    let inLibrary: Bool
}

struct LibraryDismissResponse: Decodable {
    let dismissed: Bool
}

struct LibraryMarkResponse: Decodable {
    let watched: Bool
}

struct ProgressSaveResponse: Decodable {
    let synced: Bool
    let timeOffset: Int64
    let warning: String?
}

struct SkipSegment: Codable, Identifiable, Hashable {
    var id: String { "\(type)|\(start)|\(end)" }
    let type: String
    let start: Double
    let end: Double
}

struct SkipSegmentsResponse: Decodable {
    let skips: [SkipSegment]
}

struct SubTranslateResponse: Decodable {
    let path: String
    let engine: String?
}

struct SubAutoSyncResponse: Decodable {
    let status: String
    let delaySec: Double
    let scale: Double
    let score: Double
    let byWords: Bool
    let speedAdjusted: Bool
    let referenceLabel: String?
    let syncedPath: String?
}

struct AISubTestResponse: Decodable {
    let ok: Bool
    let provider: String?
    let model: String?
    let sample: String?
    let error: String?
}

struct TranslateBatchItem: Decodable {
    let translated: String
    let changed: Bool
}

struct TranslateBatchResponse: Decodable {
    let items: [TranslateBatchItem]
}

struct PlayerLaunchRequest: Identifiable {
    let id = UUID()
    let meta: MetaDetail
    let videoId: String
    let title: String
    let stream: StreamItem
    let startPositionSec: Double
    var isManualSelection: Bool = false
}

struct TorrentStartResponse: Decodable {
    let torrentId: Int
    let url: String
    let filename: String
    let videoSize: UInt64
    let fileIdx: Int
    let infoHash: String
}

struct TorrentStatsResponse: Decodable {
    let active: Bool
    let state: String
    let progressBytes: UInt64
    let totalBytes: UInt64
    let downBytesPerSec: UInt64
    let peers: Int
    let seeds: Int
    let seen: Int
    let error: String?
}

struct TorrentStopResponse: Decodable {
    let stopped: Bool
}

struct TorrentDownloadStartResponse: Decodable {
    let downloadId: String
    let torrentId: Int
    let filename: String
    let videoSize: UInt64
    let fileIdx: Int
    let localPath: String
}

struct TorrentDownloadStatsResponse: Decodable {
    let active: Bool
    let state: String
    let progressBytes: UInt64
    let totalBytes: UInt64
    let downBytesPerSec: UInt64
    let peers: Int
    let seeds: Int
    let finished: Bool
    let localPath: String?
    let error: String?
}

struct TorrentDownloadCancelResponse: Decodable {
    let cancelled: Bool
}

struct HlsCleanResponse: Decodable {
    let playlist: String
    let removedSegments: Int?
    let removedSeconds: Double?
}

struct HlsPrepareCleanResponse: Decodable {
    let localUrl: String
    let localPath: String
    let resolvedUrl: String
    let removedSegments: Int
    let removedSeconds: Double
}

struct TorrentWarmupResponse: Decodable {
    let warming: Bool
}

enum StreamBestMatch {
    static func score(
        _ s: StreamItem,
        preferredQuality: PreferredQualityPreset,
        preferDirect: Bool,
        preferredBingeGroup: String? = nil,
        preferredAddon: String? = nil
    ) -> Int {
        var total = s.score

        if let bg = preferredBingeGroup, !bg.isEmpty, s.bingeGroup == bg {
            total += 400
        }

        if let addon = preferredAddon, !addon.isEmpty,
           s.provider.caseInsensitiveCompare(addon) == .orderedSame {
            total += 250
        }

        if s.isDirectPlayable {
            total += preferDirect ? 360 : 120
        } else {
            if s.seeds >= 50 {
                total += 220
            } else if s.seeds >= 15 {
                total += 140
            } else if s.seeds >= 5 {
                total += 70
            } else if s.seeds == 0 {
                total -= 500
            }
        }

        let upperQ = s.quality.uppercased()
        let is4K = s.resolutionPx >= 2160 || upperQ.contains("4K")
        let is1080 = s.resolutionPx == 1080 || s.quality.contains("1080")
        let is720 = s.resolutionPx == 720 || s.quality.contains("720")

        switch preferredQuality {
        case .auto:
            if is4K {
                total += (s.isDirectPlayable || s.seeds >= 20) ? 210 : 90
            } else if is1080 {
                total += 190
            } else if is720 {
                total += 80
            }
        case .uhd4k:
            if is4K {
                total += 280
            } else if is1080 {
                total += 150
            } else if is720 {
                total += 60
            }
        case .fhd1080:
            if is1080 {
                total += 260
            } else if is720 {
                total += 120
            } else if is4K {
                total -= 80
            }
        case .hd720:
            if is720 {
                total += 240
            } else if is1080 {
                total += 100
            } else if is4K {
                total -= 160
            }
        }

        if !s.isDirectPlayable {
            let gb = Double(s.videoSize ?? 0) / 1_073_741_824.0
            if gb > 25 {
                total -= 140
            } else if gb > 15 && preferredQuality != .uhd4k {
                total -= 60
            }
        }

        if !(s.hdrTags ?? "").isEmpty {
            total += 20
        }
        if s.hasEmbeddedSubHint || !s.streamSubs.isEmpty {
            total += 35
        }

        return total
    }

    static func rank(
        _ streams: [StreamItem],
        preferredQuality: PreferredQualityPreset,
        preferDirect: Bool,
        hideLowSeed: Bool,
        preferredBingeGroup: String? = nil,
        preferredAddon: String? = nil,
        excludingIds: Set<String> = []
    ) -> [StreamItem] {
        let filtered = streams.filter { s in
            if excludingIds.contains(s.id) { return false }
            if hideLowSeed && !s.isDirectPlayable && s.seeds <= 0 { return false }
            return s.isDirectPlayable || s.magnetURI != nil
        }
        return filtered.sorted { a, b in
            let sa = score(a, preferredQuality: preferredQuality, preferDirect: preferDirect, preferredBingeGroup: preferredBingeGroup, preferredAddon: preferredAddon)
            let sb = score(b, preferredQuality: preferredQuality, preferDirect: preferDirect, preferredBingeGroup: preferredBingeGroup, preferredAddon: preferredAddon)
            if sa != sb { return sa > sb }
            return a.seeds > b.seeds
        }
    }

    static func pickBest(
        _ streams: [StreamItem],
        preferredQuality: PreferredQualityPreset,
        preferDirect: Bool,
        hideLowSeed: Bool,
        preferredBingeGroup: String? = nil,
        preferredAddon: String? = nil,
        excludingIds: Set<String> = []
    ) -> StreamItem? {
        rank(
            streams,
            preferredQuality: preferredQuality,
            preferDirect: preferDirect,
            hideLowSeed: hideLowSeed,
            preferredBingeGroup: preferredBingeGroup,
            preferredAddon: preferredAddon,
            excludingIds: excludingIds
        ).first
    }
}

enum SubtitleLanguageMatcher {
    static func normalizedCode(_ raw: String) -> String {
        let lower = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if lower.isEmpty { return "" }
        let token = lower.split(whereSeparator: { $0 == "-" || $0 == "_" || $0 == " " }).first.map(String.init) ?? lower
        switch token {
        case "vi", "vie", "viet", "vietnamese":
            return "vi"
        case "en", "eng", "english":
            return "en"
        case "ko", "kor", "korean":
            return "ko"
        case "ja", "jpn", "japanese":
            return "ja"
        case "zh", "zho", "chi", "cmn", "chinese", "cht", "chs":
            return "zh"
        default:
            if lower.contains("viet") { return "vi" }
            if lower.contains("english") { return "en" }
            if lower.contains("korean") { return "ko" }
            if lower.contains("japanese") { return "ja" }
            if lower.contains("chinese") { return "zh" }
            return token
        }
    }

    static func matches(_ itemLang: String, target: String) -> Bool {
        let normTarget = normalizedCode(target)
        guard !normTarget.isEmpty else { return false }
        return normalizedCode(itemLang) == normTarget
    }

    static func languageLabel(_ code: String) -> String {
        switch normalizedCode(code) {
        case "auto": return "Tự động"
        case "vi": return "Tiếng Việt"
        case "en": return "English"
        case "ko": return "한국어 (Hàn)"
        case "ja": return "日本語 (Nhật)"
        case "zh": return "中文 (Trung)"
        case "off": return "Tắt"
        default: return code.uppercased()
        }
    }
}
