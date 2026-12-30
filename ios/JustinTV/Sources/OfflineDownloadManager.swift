import Foundation
import SwiftUI
import UIKit

struct OfflineSubTrack: Codable, Hashable {
    let lang: String
    let label: String
    let relativePath: String
}

enum OfflineDownloadStatus: String, Codable {
    case downloading
    case completed
    case failed
}

enum OfflineDownloadSourceKind: String, Codable {
    case direct
    case hls
    case torrent

    var label: String {
        switch self {
        case .direct: return "Direct"
        case .hls: return "HLS"
        case .torrent: return "Torrent P2P"
        }
    }
}

struct OfflineDownloadItem: Codable, Identifiable, Hashable {
    let id: String
    let mediaId: String
    let mediaType: String
    let videoId: String
    let title: String
    let episodeLabel: String?
    let posterURL: String?
    let backdropURL: String?
    let quality: String
    let provider: String
    let sourceKind: OfflineDownloadSourceKind
    var status: OfflineDownloadStatus
    var progress: Double
    var bytesDownloaded: UInt64
    var totalBytes: UInt64
    var speedBytesPerSec: UInt64
    var localVideoRelativePath: String?
    var subtitles: [OfflineSubTrack]
    var errorMessage: String?
    let createdAt: Double

    var formattedProgressText: String {
        let pct = Int((min(max(progress, 0), 1)) * 100)
        if status == .downloading {
            let spd = speedBytesPerSec > 0 ? " · \(OfflineDownloadManager.formatBytes(speedBytesPerSec))/s" : ""
            return "\(pct)%\(spd)"
        }
        return "\(OfflineDownloadManager.formatBytes(totalBytes > 0 ? totalBytes : bytesDownloaded))"
    }
}

@MainActor
final class OfflineDownloadManager: NSObject, ObservableObject {
    static let shared = OfflineDownloadManager()

    @Published private(set) var items: [OfflineDownloadItem] = []
    @Published private(set) var cachedStorageSizeText: String = "0 KB"

    private var bgSession: URLSession!
    private var activeDirectTasks: [Int: String] = [:]
    private var directSpeedTrackers: [String: (lastTime: TimeInterval, lastBytes: Int64)] = [:]
    private var activeSwiftTasks: [String: Task<Void, Never>] = [:]
    private var subtitleTasks: [String: Task<Void, Never>] = [:]
    private var activeTorrentIds: Set<String> = []

    private let baseDir: URL
    private let manifestURL: URL

    private override init() {
        let dir = JustinCoreBridge.shared.dataDirectoryURL.appendingPathComponent("downloads_ios", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        self.baseDir = dir
        self.manifestURL = dir.appendingPathComponent("manifest.json")
        super.init()

        let cfg = URLSessionConfiguration.background(withIdentifier: "vn.justindo.tv.ios.bgdownloads")
        cfg.isDiscretionary = false
        cfg.sessionSendsLaunchEvents = true
        cfg.allowsCellularAccess = true
        self.bgSession = URLSession(configuration: cfg, delegate: self, delegateQueue: nil)

        loadManifest()
        updateIdleTimer()
    }

    nonisolated static func formatBytes(_ bytes: UInt64) -> String {
        let formatter = ByteCountFormatter()
        formatter.countStyle = .file
        return formatter.string(fromByteCount: Int64(min(bytes, UInt64(Int64.max))))
    }

    private static func sanitizeId(_ raw: String) -> String {
        let cleaned = raw.unicodeScalars.map { sc -> Character in
            let ch = Character(sc)
            if (ch.isASCII && ch.isLetter) || (ch.isASCII && ch.isNumber) || ch == "-" || ch == "_" {
                return ch
            }
            return "_"
        }
        let s = String(cleaned.prefix(72))
        return s.isEmpty ? UUID().uuidString : s
    }

    private func itemDirectory(for id: String) -> URL {
        let dir = baseDir.appendingPathComponent(id, isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    private func loadManifest() {
        guard let data = try? Data(contentsOf: manifestURL),
              var decoded = try? JSONDecoder().decode([OfflineDownloadItem].self, from: data) else {
            items = []
            return
        }
        // Any in-flight HLS/Torrent task from a prior terminated process cannot auto-resume silently
        for idx in decoded.indices {
            if decoded[idx].status == .downloading && decoded[idx].sourceKind != .direct {
                decoded[idx].status = .failed
                decoded[idx].speedBytesPerSec = 0
                decoded[idx].errorMessage = "Bị gián đoạn khi thoát app — nhấn để tải lại"
            }
        }
        items = decoded.sorted { $0.createdAt > $1.createdAt }
        saveManifest()
        refreshStorageSizeAsync()
    }

    private func saveManifest() {
        let snapshot = items
        if let data = try? JSONEncoder().encode(snapshot) {
            try? data.write(to: manifestURL, options: .atomic)
        }
    }

    var hasActiveForegroundDownload: Bool {
        items.contains { $0.status == .downloading && ($0.sourceKind == .hls || $0.sourceKind == .torrent) }
    }

    private func updateIdleTimer() {
        UIApplication.shared.isIdleTimerDisabled = hasActiveForegroundDownload
    }

    func item(forVideoId videoId: String) -> OfflineDownloadItem? {
        items.first { $0.videoId == videoId && $0.status == .downloading }
            ?? items.first { $0.videoId == videoId && $0.status == .completed }
            ?? items.first { $0.videoId == videoId }
    }

    func localVideoURL(for item: OfflineDownloadItem) -> URL? {
        guard item.status == .completed, let rel = item.localVideoRelativePath, !rel.isEmpty else {
            return nil
        }
        if rel.hasPrefix("/") {
            let u = URL(fileURLWithPath: rel)
            return FileManager.default.fileExists(atPath: u.path) ? u : nil
        }
        let u = baseDir.appendingPathComponent(rel)
        return FileManager.default.fileExists(atPath: u.path) ? u : nil
    }

    func localSubtitles(forVideoId videoId: String) -> [SubtitleItem] {
        guard let dl = items.first(where: { $0.videoId == videoId && $0.status == .completed }) else {
            return []
        }
        return dl.subtitles.compactMap { sub in
            let url = baseDir.appendingPathComponent(sub.relativePath)
            guard FileManager.default.fileExists(atPath: url.path) else { return nil }
            return SubtitleItem(
                url: url.absoluteString,
                lang: sub.lang,
                label: "Offline · \(sub.label)",
                source: "offline",
                start: sub.lang == "vi",
                score: sub.lang == "vi" ? 10000 : 9000,
                isHashMatch: true,
                releaseHint: "Đã lưu trên máy"
            )
        }
    }

    func makePlayerRequest(for item: OfflineDownloadItem) -> PlayerLaunchRequest? {
        guard let url = localVideoURL(for: item) else { return nil }
        let meta = MetaDetail(
            id: item.mediaId,
            type: item.mediaType,
            name: item.title,
            poster: item.posterURL,
            background: item.backdropURL,
            logo: nil,
            description: "",
            imdbRating: nil,
            releaseInfo: nil,
            runtime: nil,
            runtimeMinutes: nil,
            genres: [],
            cast: [],
            tmdbId: nil,
            imdbId: item.mediaId.hasPrefix("tt") ? item.mediaId : nil,
            trailerYtId: nil,
            episodes: [],
            resume: nil,
            inLibrary: false
        )
        let stream = StreamItem(
            id: "offline_\(item.id)",
            provider: "Offline",
            title: item.title,
            subtitle: item.quality,
            quality: item.quality,
            resolutionPx: item.quality.uppercased().contains("4K") ? 2160 : (item.quality.contains("1080") ? 1080 : 720),
            url: url.absoluteString,
            infoHash: nil,
            fileIdx: nil,
            trackers: [],
            filename: url.lastPathComponent,
            videoSize: item.totalBytes > 0 ? item.totalBytes : nil,
            sizeLabel: Self.formatBytes(item.totalBytes > 0 ? item.totalBytes : item.bytesDownloaded),
            detailLine: "Phát offline từ máy (\(item.sourceKind.label))",
            hdrTags: nil,
            hasEmbeddedSubHint: false,
            suppressAutoSub: false,
            headers: [:],
            isDirectCdn: true,
            isTorrent: false,
            seeds: 0,
            bingeGroup: nil,
            badge: "OFFLINE",
            score: 9999,
            streamSubs: []
        )
        let displayTitle = item.episodeLabel.map { "\(item.title) • \($0)" } ?? item.title
        return PlayerLaunchRequest(
            meta: meta,
            videoId: item.videoId,
            title: displayTitle,
            stream: stream,
            startPositionSec: 0,
            isManualSelection: true
        )
    }

    func startDownload(
        detail: MetaDetail,
        videoId: String,
        episodeLabel: String?,
        stream: StreamItem
    ) {
        if let existing = items.first(where: { $0.videoId == videoId && $0.status == .downloading }) {
            _ = existing
            return
        }

        let dlId = Self.sanitizeId("\(videoId)_\(Int(Date().timeIntervalSince1970))")
        let sourceKind: OfflineDownloadSourceKind
        if let raw = stream.url?.lowercased(), !stream.isTorrent, raw.hasPrefix("http") {
            sourceKind = (raw.contains(".m3u8") || raw.contains("/m3u8")) ? .hls : .direct
        } else {
            sourceKind = .torrent
        }

        let newItem = OfflineDownloadItem(
            id: dlId,
            mediaId: detail.id,
            mediaType: detail.type,
            videoId: videoId,
            title: detail.name,
            episodeLabel: episodeLabel,
            posterURL: detail.poster,
            backdropURL: detail.background,
            quality: stream.quality.isEmpty ? "HD" : stream.quality,
            provider: stream.provider,
            sourceKind: sourceKind,
            status: .downloading,
            progress: 0,
            bytesDownloaded: 0,
            totalBytes: stream.videoSize ?? 0,
            speedBytesPerSec: 0,
            localVideoRelativePath: nil,
            subtitles: [],
            errorMessage: nil,
            createdAt: Date().timeIntervalSince1970
        )

        items.insert(newItem, at: 0)
        saveManifest()
        updateIdleTimer()

        // Bundle vi + en subtitles in background
        let subTask = Task.detached(priority: .utility) { [weak self] in
            await self?.bundleSubtitles(downloadId: dlId, detail: detail, videoId: videoId, stream: stream)
            await MainActor.run { [weak self] in
                self?.subtitleTasks.removeValue(forKey: dlId)
            }
        }
        subtitleTasks[dlId] = subTask

        switch sourceKind {
        case .direct:
            startDirectDownload(id: dlId, stream: stream)
        case .hls:
            let task = Task { [weak self] in
                guard let self else { return }
                await self.runHLSDownload(id: dlId, stream: stream)
            }
            activeSwiftTasks[dlId] = task
        case .torrent:
            let task = Task { [weak self] in
                guard let self else { return }
                await self.runTorrentDownload(id: dlId, stream: stream)
            }
            activeSwiftTasks[dlId] = task
        }
    }

    func cancelOrDelete(id: String) {
        subtitleTasks[id]?.cancel()
        subtitleTasks.removeValue(forKey: id)
        activeSwiftTasks[id]?.cancel()
        activeSwiftTasks.removeValue(forKey: id)

        if let taskId = activeDirectTasks.first(where: { $0.value == id })?.key {
            activeDirectTasks.removeValue(forKey: taskId)
            bgSession.getAllTasks { tasks in
                tasks.first(where: { $0.taskIdentifier == taskId })?.cancel()
            }
        }
        directSpeedTrackers.removeValue(forKey: id)

        if activeTorrentIds.contains(id) {
            activeTorrentIds.remove(id)
            Task {
                _ = try? await JustinCoreBridge.shared.call(
                    "torrent_download_cancel",
                    payload: ["downloadId": id, "deleteFiles": true],
                    as: TorrentDownloadCancelResponse.self
                )
            }
        }

        let dir = baseDir.appendingPathComponent(id, isDirectory: true)
        try? FileManager.default.removeItem(at: dir)
        if let rustPath = items.first(where: { $0.id == id })?.localVideoRelativePath, rustPath.hasPrefix("/") {
            try? FileManager.default.removeItem(atPath: rustPath)
        }

        items.removeAll { $0.id == id }
        saveManifest()
        updateIdleTimer()
        refreshStorageSizeAsync()
    }

    func deleteAll() {
        let ids = items.map { $0.id }
        for id in ids {
            cancelOrDelete(id: id)
        }
        try? FileManager.default.removeItem(at: baseDir)
        try? FileManager.default.createDirectory(at: baseDir, withIntermediateDirectories: true)
        items = []
        saveManifest()
        updateIdleTimer()
        refreshStorageSizeAsync()
    }

    func refreshStorageSizeAsync() {
        let iosDir = baseDir
        let rustDlDir = JustinCoreBridge.shared.dataDirectoryURL.appendingPathComponent("downloads", isDirectory: true)
        Task.detached(priority: .utility) { [weak self] in
            let text = Self.computeDirectorySizeText(iosDir: iosDir, rustDir: rustDlDir)
            await MainActor.run { [weak self] in
                self?.cachedStorageSizeText = text
            }
        }
    }

    nonisolated private static func computeDirectorySizeText(iosDir: URL, rustDir: URL) -> String {
        let fm = FileManager.default
        var total: UInt64 = 0
        for root in [iosDir, rustDir] {
            if let enumerator = fm.enumerator(at: root, includingPropertiesForKeys: [.fileSizeKey], options: [.skipsHiddenFiles]) {
                for case let fileURL as URL in enumerator {
                    if let vals = try? fileURL.resourceValues(forKeys: [.fileSizeKey]), let sz = vals.fileSize {
                        total += UInt64(max(sz, 0))
                    }
                }
            }
        }
        return formatBytes(total)
    }

    func formattedTotalStorageSize() -> String {
        let fm = FileManager.default
        var total: UInt64 = 0
        if let enumerator = fm.enumerator(at: baseDir, includingPropertiesForKeys: [.fileSizeKey], options: [.skipsHiddenFiles]) {
            for case let fileURL as URL in enumerator {
                if let vals = try? fileURL.resourceValues(forKeys: [.fileSizeKey]), let sz = vals.fileSize {
                    total += UInt64(max(sz, 0))
                }
            }
        }
        let rustDlDir = JustinCoreBridge.shared.dataDirectoryURL.appendingPathComponent("downloads", isDirectory: true)
        if let enumerator = fm.enumerator(at: rustDlDir, includingPropertiesForKeys: [.fileSizeKey], options: [.skipsHiddenFiles]) {
            for case let fileURL as URL in enumerator {
                if let vals = try? fileURL.resourceValues(forKeys: [.fileSizeKey]), let sz = vals.fileSize {
                    total += UInt64(max(sz, 0))
                }
            }
        }
        return Self.formatBytes(total)
    }

    // MARK: - Subtitle Bundler

    private func bundleSubtitles(downloadId: String, detail: MetaDetail, videoId: String, stream: StreamItem) async {
        var payload: [String: Any] = [
            "type": detail.type,
            "videoId": videoId,
            "preferredSubLang": "vi",
            "suppressAutoSub": stream.suppressAutoSub,
            "streamSubs": stream.streamSubs.map { ["url": $0.url, "lang": $0.lang, "id": $0.id ?? ""] }
        ]
        if let imdb = detail.imdbId { payload["imdbId"] = imdb }
        if let fn = stream.filename { payload["filename"] = fn }
        if let sz = stream.videoSize, sz > 0 { payload["videoSize"] = Int(sz) }

        guard let res = try? await JustinCoreBridge.shared.call("subtitles_load", payload: payload, as: SubtitlesResponse.self) else {
            return
        }

        let sorted = res.subtitles.sorted {
            if $0.isHashMatch != $1.isHashMatch { return $0.isHashMatch && !$1.isHashMatch }
            return $0.score > $1.score
        }
        let viPick = sorted.first { SubtitleLanguageMatcher.matches($0.lang, target: "vi") }
        let enPick = sorted.first { SubtitleLanguageMatcher.matches($0.lang, target: "en") }

        let dir = itemDirectory(for: downloadId)
        var saved: [OfflineSubTrack] = []
        for (lang, pick) in [("vi", viPick), ("en", enPick)] {
            guard let pick else { continue }
            guard let rawText = try? await SubtitleEngine.download(urlString: pick.url), !rawText.isEmpty else {
                continue
            }
            let fileName = "sub_\(lang).srt"
            let dest = dir.appendingPathComponent(fileName)
            if (try? rawText.write(to: dest, atomically: true, encoding: .utf8)) != nil {
                saved.append(OfflineSubTrack(lang: lang, label: pick.label, relativePath: "\(downloadId)/\(fileName)"))
            }
        }

        if !saved.isEmpty {
            updateItem(id: downloadId) { item in
                item.subtitles = saved
            }
            saveManifest()
        }
    }

    // MARK: - Direct HTTP Download

    private func startDirectDownload(id: String, stream: StreamItem) {
        guard let raw = stream.url, let url = URL(string: raw) else {
            failItem(id: id, message: "URL tải xuống không hợp lệ")
            return
        }
        var req = URLRequest(url: url)
        for (k, v) in stream.headers {
            req.setValue(v, forHTTPHeaderField: k)
        }
        let task = bgSession.downloadTask(with: req)
        activeDirectTasks[task.taskIdentifier] = id
        directSpeedTrackers[id] = (Date().timeIntervalSince1970, 0)
        task.resume()
    }

    // MARK: - HLS (.m3u8) Download

    private func runHLSDownload(id: String, stream: StreamItem) async {
        guard let raw = stream.url, let rootURL = URL(string: raw) else {
            failItem(id: id, message: "URL HLS không hợp lệ")
            return
        }
        let dir = itemDirectory(for: id)

        do {
            let (playlistText, resolvedURL) = try await fetchAndResolveHLSPlaylist(url: rootURL, headers: stream.headers)
            try Task.checkCancellation()

            // Optional ad-strip via Rust core
            let cleanedText: String
            if let cleanRes = try? await JustinCoreBridge.shared.call(
                "hls_clean",
                payload: ["playlist": playlistText, "url": resolvedURL.absoluteString],
                as: HlsCleanResponse.self
            ), !cleanRes.playlist.isEmpty {
                cleanedText = cleanRes.playlist
            } else {
                cleanedText = playlistText
            }

            let lines = cleanedText.components(separatedBy: .newlines)
            var segmentURLs: [(lineIndex: Int, url: URL, localName: String)] = []
            var keyURLs: [(lineIndex: Int, originalLine: String, url: URL, localName: String)] = []

            var segIdx = 0
            var keyIdx = 0
            for (idx, rawLine) in lines.enumerated() {
                let line = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
                if line.isEmpty { continue }
                if line.hasPrefix("#EXT-X-KEY:"), let uriRange = line.range(of: "URI=\"") {
                    let after = line[uriRange.upperBound...]
                    if let endQuote = after.firstIndex(of: "\"") {
                        let uriStr = String(after[..<endQuote])
                        if let absURL = URL(string: uriStr, relativeTo: resolvedURL)?.absoluteURL {
                            let localName = "key_\(keyIdx).bin"
                            keyIdx += 1
                            keyURLs.append((idx, line, absURL, localName))
                        }
                    }
                } else if !line.hasPrefix("#") {
                    if let absURL = URL(string: line, relativeTo: resolvedURL)?.absoluteURL {
                        let ext = absURL.pathExtension.isEmpty ? "ts" : absURL.pathExtension
                        let localName = String(format: "seg_%05d.%@", segIdx, ext)
                        segIdx += 1
                        segmentURLs.append((idx, absURL, localName))
                    }
                }
            }

            guard !segmentURLs.isEmpty else {
                throw URLError(.cannotParseResponse)
            }

            // Download encryption keys if any
            let cfg = URLSessionConfiguration.default
            cfg.timeoutIntervalForRequest = 20
            let session = URLSession(configuration: cfg)
            var localLines = lines

            for k in keyURLs {
                try Task.checkCancellation()
                var req = URLRequest(url: k.url)
                for (hk, hv) in stream.headers { req.setValue(hv, forHTTPHeaderField: hk) }
                let (data, _) = try await session.data(for: req)
                try data.write(to: dir.appendingPathComponent(k.localName), options: .atomic)
                if let uriRange = k.originalLine.range(of: "URI=\"") {
                    let after = k.originalLine[uriRange.upperBound...]
                    if let endQuote = after.firstIndex(of: "\"") {
                        let replaced = k.originalLine.replacingCharacters(in: uriRange.upperBound..<endQuote, with: k.localName)
                        localLines[k.lineIndex] = replaced
                    }
                }
            }

            // Concurrent segment downloads (6 workers)
            let totalCount = segmentURLs.count
            var completedCount = 0
            var totalDownloaded: UInt64 = 0
            let startTime = Date().timeIntervalSince1970
            var lastUIUpdate: TimeInterval = 0

            try await withThrowingTaskGroup(of: (Int, String, UInt64).self) { group in
                var nextIdx = 0
                let concurrency = min(6, totalCount)
                for _ in 0..<concurrency {
                    let seg = segmentURLs[nextIdx]
                    nextIdx += 1
                    group.addTask {
                        let sz = try await Self.downloadSegment(session: session, url: seg.url, dest: dir.appendingPathComponent(seg.localName), headers: stream.headers)
                        return (seg.lineIndex, seg.localName, sz)
                    }
                }

                while let (lineIdx, localName, sz) = try await group.next() {
                    try Task.checkCancellation()
                    localLines[lineIdx] = localName
                    completedCount += 1
                    totalDownloaded += sz

                    let now = Date().timeIntervalSince1970
                    if now - lastUIUpdate >= 0.35 || completedCount == totalCount {
                        lastUIUpdate = now
                        let elapsed = max(now - startTime, 0.1)
                        let speed = UInt64(Double(totalDownloaded) / elapsed)
                        let estTotal = completedCount > 0 ? UInt64(Double(totalDownloaded) / Double(completedCount) * Double(totalCount)) : totalDownloaded
                        let prog = Double(completedCount) / Double(totalCount)
                        updateItem(id: id) { item in
                            item.progress = prog
                            item.bytesDownloaded = totalDownloaded
                            item.totalBytes = estTotal
                            item.speedBytesPerSec = speed
                        }
                    }

                    if nextIdx < totalCount {
                        let seg = segmentURLs[nextIdx]
                        nextIdx += 1
                        group.addTask {
                            let sz = try await Self.downloadSegment(session: session, url: seg.url, dest: dir.appendingPathComponent(seg.localName), headers: stream.headers)
                            return (seg.lineIndex, seg.localName, sz)
                        }
                    }
                }
            }

            let localPlaylistName = "local.m3u8"
            let playlistOut = localLines.joined(separator: "\n")
            try playlistOut.write(to: dir.appendingPathComponent(localPlaylistName), atomically: true, encoding: .utf8)

            activeSwiftTasks.removeValue(forKey: id)
            updateItem(id: id) { item in
                item.status = .completed
                item.progress = 1.0
                item.bytesDownloaded = totalDownloaded
                item.totalBytes = totalDownloaded
                item.speedBytesPerSec = 0
                item.localVideoRelativePath = "\(id)/\(localPlaylistName)"
                item.errorMessage = nil
            }
            saveManifest()
            updateIdleTimer()
            refreshStorageSizeAsync()
        } catch is CancellationError {
            activeSwiftTasks.removeValue(forKey: id)
            updateIdleTimer()
        } catch {
            failItem(id: id, message: "Lỗi tải HLS: \(error.localizedDescription)")
        }
    }

    private func fetchAndResolveHLSPlaylist(url: URL, headers: [String: String]) async throws -> (String, URL) {
        var req = URLRequest(url: url, timeoutInterval: 20)
        for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
        let (data, resp) = try await URLSession.shared.data(for: req)
        if let http = resp as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
            throw URLError(.badServerResponse)
        }
        let finalURL = resp.url ?? url
        let text = String(decoding: data, as: UTF8.self)
        guard text.contains("#EXT-X-STREAM-INF") else {
            return (text, finalURL)
        }
        // Pick highest bandwidth variant
        let lines = text.components(separatedBy: .newlines)
        var bestBW = -1
        var bestURI: String?
        for i in lines.indices {
            let line = lines[i].trimmingCharacters(in: .whitespacesAndNewlines)
            if line.hasPrefix("#EXT-X-STREAM-INF") {
                var bw = 0
                if let range = line.range(of: "BANDWIDTH=") {
                    let digits = line[range.upperBound...].prefix { $0.isNumber }
                    bw = Int(digits) ?? 0
                }
                if i + 1 < lines.count {
                    let next = lines[i + 1].trimmingCharacters(in: .whitespacesAndNewlines)
                    if !next.isEmpty && !next.hasPrefix("#") && bw >= bestBW {
                        bestBW = bw
                        bestURI = next
                    }
                }
            }
        }
        if let bestURI, let variantURL = URL(string: bestURI, relativeTo: finalURL)?.absoluteURL {
            var vReq = URLRequest(url: variantURL, timeoutInterval: 20)
            for (k, v) in headers { vReq.setValue(v, forHTTPHeaderField: k) }
            let (vData, vResp) = try await URLSession.shared.data(for: vReq)
            return (String(decoding: vData, as: UTF8.self), vResp.url ?? variantURL)
        }
        return (text, finalURL)
    }

    private static func downloadSegment(session: URLSession, url: URL, dest: URL, headers: [String: String]) async throws -> UInt64 {
        for attempt in 0..<3 {
            try Task.checkCancellation()
            do {
                var req = URLRequest(url: url, timeoutInterval: 20)
                for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
                let (data, resp) = try await session.data(for: req)
                if let http = resp as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
                    throw URLError(.badServerResponse)
                }
                try data.write(to: dest, options: .atomic)
                return UInt64(data.count)
            } catch {
                if attempt == 2 { throw error }
                try await Task.sleep(nanoseconds: 400_000_000)
            }
        }
        return 0
    }

    // MARK: - Torrent P2P Download

    private func runTorrentDownload(id: String, stream: StreamItem) async {
        activeTorrentIds.insert(id)
        var payload: [String: Any] = [
            "downloadId": id,
            "infoHash": stream.infoHash ?? "",
            "trackers": stream.trackers
        ]
        if let mag = stream.magnetURI { payload["magnet"] = mag }
        if let fi = stream.fileIdx, fi >= 0 { payload["fileIdx"] = fi }

        do {
            let started = try await JustinCoreBridge.shared.call(
                "torrent_download_start",
                payload: payload,
                as: TorrentDownloadStartResponse.self
            )
            updateItem(id: id) { item in
                item.totalBytes = started.videoSize
                item.localVideoRelativePath = started.localPath
            }
            saveManifest()

            while !Task.isCancelled {
                try await Task.sleep(nanoseconds: 1_000_000_000)
                let st = try await JustinCoreBridge.shared.call(
                    "torrent_download_stats",
                    payload: ["downloadId": id],
                    as: TorrentDownloadStatsResponse.self
                )
                if let err = st.error, !err.isEmpty {
                    activeTorrentIds.remove(id)
                    failItem(id: id, message: err)
                    return
                }
                let prog = st.totalBytes > 0 ? Double(st.progressBytes) / Double(st.totalBytes) : 0
                if st.finished {
                    activeTorrentIds.remove(id)
                    activeSwiftTasks.removeValue(forKey: id)
                    updateItem(id: id) { item in
                        item.status = .completed
                        item.progress = 1.0
                        item.bytesDownloaded = st.totalBytes > 0 ? st.totalBytes : st.progressBytes
                        item.totalBytes = st.totalBytes > 0 ? st.totalBytes : st.progressBytes
                        item.speedBytesPerSec = 0
                        if let p = st.localPath, !p.isEmpty {
                            item.localVideoRelativePath = p
                        }
                        item.errorMessage = nil
                    }
                    saveManifest()
                    updateIdleTimer()
                    refreshStorageSizeAsync()
                    return
                }
                updateItem(id: id) { item in
                    item.progress = min(max(prog, 0), 0.999)
                    item.bytesDownloaded = st.progressBytes
                    if st.totalBytes > 0 { item.totalBytes = st.totalBytes }
                    item.speedBytesPerSec = st.downBytesPerSec
                }
            }
        } catch is CancellationError {
            activeTorrentIds.remove(id)
            activeSwiftTasks.removeValue(forKey: id)
            updateIdleTimer()
        } catch {
            activeTorrentIds.remove(id)
            failItem(id: id, message: "Lỗi tải Torrent: \(error.localizedDescription)")
        }
    }

    // MARK: - Helpers

    private func updateItem(id: String, mutate: (inout OfflineDownloadItem) -> Void) {
        if let idx = items.firstIndex(where: { $0.id == id }) {
            mutate(&items[idx])
        }
    }

    private func failItem(id: String, message: String) {
        activeSwiftTasks.removeValue(forKey: id)
        updateItem(id: id) { item in
            item.status = .failed
            item.speedBytesPerSec = 0
            item.errorMessage = message
        }
        saveManifest()
        updateIdleTimer()
        refreshStorageSizeAsync()
    }
}

extension OfflineDownloadManager: URLSessionDownloadDelegate {
    nonisolated func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didWriteData bytesWritten: Int64,
        totalBytesWritten: Int64,
        totalBytesExpectedToWrite: Int64
    ) {
        let taskId = downloadTask.taskIdentifier
        Task { @MainActor in
            guard let id = self.activeDirectTasks[taskId] else { return }
            let now = Date().timeIntervalSince1970
            var speed: UInt64 = 0
            if let prev = self.directSpeedTrackers[id] {
                let dt = now - prev.lastTime
                if dt >= 0.35 {
                    let db = max(totalBytesWritten - prev.lastBytes, 0)
                    speed = UInt64(Double(db) / dt)
                    self.directSpeedTrackers[id] = (now, totalBytesWritten)
                } else {
                    return
                }
            } else {
                self.directSpeedTrackers[id] = (now, totalBytesWritten)
            }
            let total = totalBytesExpectedToWrite > 0 ? UInt64(totalBytesExpectedToWrite) : 0
            let prog = total > 0 ? Double(totalBytesWritten) / Double(total) : 0
            self.updateItem(id: id) { item in
                item.bytesDownloaded = UInt64(max(totalBytesWritten, 0))
                if total > 0 { item.totalBytes = total }
                item.progress = min(max(prog, 0), 0.999)
                item.speedBytesPerSec = speed
            }
        }
    }

    nonisolated func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didFinishDownloadingTo location: URL
    ) {
        let taskId = downloadTask.taskIdentifier
        let suggested = downloadTask.response?.suggestedFilename ?? "video.mp4"
        let tmpCopy = FileManager.default.temporaryDirectory.appendingPathComponent("jt_dl_\(UUID().uuidString)_\(suggested)")
        do {
            try FileManager.default.copyItem(at: location, to: tmpCopy)
        } catch {
            Task { @MainActor in
                if let id = self.activeDirectTasks.removeValue(forKey: taskId) {
                    self.failItem(id: id, message: "Không lưu được file tải xuống")
                }
            }
            return
        }

        Task { @MainActor in
            guard let id = self.activeDirectTasks.removeValue(forKey: taskId) else {
                try? FileManager.default.removeItem(at: tmpCopy)
                return
            }
            self.directSpeedTrackers.removeValue(forKey: id)
            let dir = self.itemDirectory(for: id)
            let safeName = suggested.replacingOccurrences(of: "/", with: "_")
            let dest = dir.appendingPathComponent(safeName)
            try? FileManager.default.removeItem(at: dest)
            do {
                try FileManager.default.moveItem(at: tmpCopy, to: dest)
                let attrs = try? FileManager.default.attributesOfItem(atPath: dest.path)
                let size = (attrs?[.size] as? NSNumber)?.uint64Value ?? 0
                self.updateItem(id: id) { item in
                    item.status = .completed
                    item.progress = 1.0
                    item.bytesDownloaded = size
                    item.totalBytes = size
                    item.speedBytesPerSec = 0
                    item.localVideoRelativePath = "\(id)/\(safeName)"
                    item.errorMessage = nil
                }
                self.saveManifest()
                self.updateIdleTimer()
                self.refreshStorageSizeAsync()
            } catch {
                try? FileManager.default.removeItem(at: tmpCopy)
                self.failItem(id: id, message: "Lỗi ghi file offline: \(error.localizedDescription)")
            }
        }
    }

    nonisolated func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let error else { return }
        let nsErr = error as NSError
        if nsErr.code == NSURLErrorCancelled { return }
        let taskId = task.taskIdentifier
        Task { @MainActor in
            guard let id = self.activeDirectTasks.removeValue(forKey: taskId) else { return }
            self.directSpeedTrackers.removeValue(forKey: id)
            self.failItem(id: id, message: error.localizedDescription)
        }
    }
}
