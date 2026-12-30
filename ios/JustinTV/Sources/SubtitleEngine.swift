import Foundation

struct SubtitleCue: Identifiable, Hashable {
    let id: Int
    let start: Double
    let end: Double
    let text: String
}

struct ActiveSubtitleDisplay: Equatable {
    let primary: String
    let secondary: String?
}

final class SubtitleEngine {
    static func parse(content rawContent: String) -> [SubtitleCue] {
        var normalized = rawContent
        if normalized.hasPrefix("\u{FEFF}") {
            normalized.removeFirst()
        }
        normalized = normalized
            .replacingOccurrences(of: "\u{FEFF}", with: "")
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")

        if normalized.contains("[Events]") && normalized.contains("Dialogue:") {
            let assCues = parseASS(normalized)
            if !assCues.isEmpty {
                return assCues
            }
        }
        return parseLineByLine(normalized)
    }

    private static func parseASS(_ content: String) -> [SubtitleCue] {
        let lines = content.components(separatedBy: "\n")
        var cues: [SubtitleCue] = []
        var idx = 0

        for rawLine in lines {
            let line = rawLine.trimmingCharacters(in: .whitespaces)
            guard line.hasPrefix("Dialogue:") else { continue }
            let payload = String(line.dropFirst("Dialogue:".count))
            let parts = payload.split(separator: ",", maxSplits: 9, omittingEmptySubsequences: false)
            guard parts.count >= 10,
                  let start = parseTimestamp(String(parts[1])),
                  let end = parseTimestamp(String(parts[2])),
                  end > start else { continue }

            let rawText = String(parts[9])
                .replacingOccurrences(of: "\\N", with: "\n")
                .replacingOccurrences(of: "\\n", with: "\n")
                .replacingOccurrences(of: "\\h", with: " ")
            let cleanText = stripTags(rawText)
            guard !cleanText.isEmpty else { continue }

            cues.append(SubtitleCue(id: idx, start: start, end: end, text: cleanText))
            idx += 1
        }
        return cues.sorted { $0.start < $1.start }
    }

    private static func parseLineByLine(_ content: String) -> [SubtitleCue] {
        let lines = content.components(separatedBy: "\n")
        var cues: [SubtitleCue] = []
        var idx = 0
        var i = 0

        while i < lines.count {
            let trimmed = lines[i].trimmingCharacters(in: .whitespaces)
            guard trimmed.contains("-->") else {
                i += 1
                continue
            }

            let parts = trimmed.components(separatedBy: "-->")
            guard parts.count >= 2,
                  let start = parseTimestamp(parts[0]),
                  let end = parseTimestamp(parts[1]),
                  end > start else {
                i += 1
                continue
            }

            i += 1
            var textLines: [String] = []
            while i < lines.count {
                let cur = lines[i].trimmingCharacters(in: .whitespaces)
                if cur.isEmpty {
                    i += 1
                    break
                }
                if cur.contains("-->") {
                    // Missing blank line between cues — back up if previous collected line was numeric index.
                    if let last = textLines.last, Int(last) != nil {
                        textLines.removeLast()
                    }
                    break
                }
                textLines.append(cur)
                i += 1
            }

            let cleanText = stripTags(textLines.joined(separator: "\n"))
            if !cleanText.isEmpty {
                cues.append(SubtitleCue(id: idx, start: start, end: end, text: cleanText))
                idx += 1
            }
        }
        return cues.sorted { $0.start < $1.start }
    }

    private static func parseTimestamp(_ raw: String) -> Double? {
        let token = raw.trimmingCharacters(in: .whitespaces)
            .split(separator: " ")
            .first
            .map(String.init) ?? ""
        let fixed = token.replacingOccurrences(of: ",", with: ".")
        let parts = fixed.split(separator: ":").map(String.init)
        if parts.count == 3,
           let h = Double(parts[0]),
           let m = Double(parts[1]),
           let s = Double(parts[2]) {
            return h * 3600 + m * 60 + s
        }
        if parts.count == 2,
           let m = Double(parts[0]),
           let s = Double(parts[1]) {
            return m * 60 + s
        }
        return nil
    }

    private static func stripTags(_ s: String) -> String {
        if s.contains("{\\p1}") || s.contains("{\\p2}") || s.contains("{\\p3}") || s.contains("{\\p4}") {
            return ""
        }
        return s.replacingOccurrences(of: "<[^>]+>", with: "", options: .regularExpression)
            .replacingOccurrences(of: #"\{[^}]*\}"#, with: "", options: .regularExpression)
            .replacingOccurrences(of: "&amp;", with: "&")
            .replacingOccurrences(of: "&lt;", with: "<")
            .replacingOccurrences(of: "&gt;", with: ">")
            .replacingOccurrences(of: "&quot;", with: "\"")
            .replacingOccurrences(of: "&#39;", with: "'")
            .replacingOccurrences(of: "&apos;", with: "'")
            .replacingOccurrences(of: "&nbsp;", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func decodeText(data: Data) -> String {
        if let utf8 = String(data: data, encoding: .utf8) {
            return utf8
        }
        if let utf16 = String(data: data, encoding: .utf16) {
            return utf16
        }
        if let win1252 = String(data: data, encoding: .windowsCP1252) {
            return win1252
        }
        if let latin1 = String(data: data, encoding: .isoLatin1) {
            return latin1
        }
        return String(decoding: data, as: UTF8.self)
    }

    static func download(urlString: String) async throws -> String {
        let trimmed = urlString.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.hasPrefix("file://"), let fileURL = URL(string: trimmed) {
            let data = try Data(contentsOf: fileURL)
            return decodeText(data: data)
        }
        guard let url = URL(string: trimmed) else {
            throw URLError(.badURL)
        }
        var req = URLRequest(url: url)
        req.timeoutInterval = 15
        req.setValue(
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148",
            forHTTPHeaderField: "User-Agent"
        )
        req.setValue("text/plain,text/vtt,application/x-subrip,*/*", forHTTPHeaderField: "Accept")
        let (data, resp) = try await URLSession.shared.data(for: req)
        if let http = resp as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
            throw URLError(.badServerResponse)
        }
        return decodeText(data: data)
    }

    static func translateSubtitleFile(
        urlString: String,
        targetLang: String,
        mediaTitle: String = "",
        mediaType: String = "movie",
        aiProvider: String = "gtx",
        aiApiKey: String = "",
        aiModel: String = "",
        aiBaseUrl: String = "",
        styleHint: String = "natural"
    ) async throws -> (cues: [SubtitleCue], engine: String) {
        let cacheDir = JustinCoreBridge.shared.dataDirectoryURL.appendingPathComponent("subs_cache", isDirectory: true)
        try? FileManager.default.createDirectory(at: cacheDir, withIntermediateDirectories: true)
        let trimmedKey = aiApiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedModel = aiModel.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedBase = aiBaseUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        let cacheTag = (!trimmedKey.isEmpty && aiProvider != "gtx")
            ? "llm_\(aiProvider)_\(styleHint)_\(trimmedModel)_\(trimmedBase)"
            : "gtx"
        let keyHash = fnv1a64Hex("\(urlString)|\(targetLang)|\(cacheTag)")
        let key = "\(keyHash)_\(targetLang)_\((!trimmedKey.isEmpty && aiProvider != "gtx") ? "llm" : "gtx").srt"
        let outURL = cacheDir.appendingPathComponent(key)

        let res = try await JustinCoreBridge.shared.call(
            "sub_translate",
            payload: [
                "url": urlString,
                "targetLang": targetLang,
                "outPath": outURL.path,
                "mediaTitle": mediaTitle,
                "mediaType": mediaType,
                "aiProvider": aiProvider,
                "aiApiKey": trimmedKey,
                "aiModel": aiModel.trimmingCharacters(in: .whitespacesAndNewlines),
                "aiBaseUrl": aiBaseUrl.trimmingCharacters(in: .whitespacesAndNewlines),
                "styleHint": styleHint
            ],
            as: SubTranslateResponse.self
        )
        let data = try Data(contentsOf: URL(fileURLWithPath: res.path))
        return (parse(content: decodeText(data: data)), res.engine ?? "gtx")
    }

    static func testContextTranslator(
        aiProvider: String,
        aiApiKey: String,
        aiModel: String,
        aiBaseUrl: String,
        styleHint: String
    ) async throws -> AISubTestResponse {
        try await JustinCoreBridge.shared.call(
            "ai_sub_test",
            payload: [
                "targetLang": "vi",
                "aiProvider": aiProvider,
                "aiApiKey": aiApiKey.trimmingCharacters(in: .whitespacesAndNewlines),
                "aiModel": aiModel.trimmingCharacters(in: .whitespacesAndNewlines),
                "aiBaseUrl": aiBaseUrl.trimmingCharacters(in: .whitespacesAndNewlines),
                "styleHint": styleHint
            ],
            as: AISubTestResponse.self
        )
    }

    private static func fnv1a64Hex(_ s: String) -> String {
        var hash: UInt64 = 0xcbf29ce484222325
        for byte in s.utf8 {
            hash ^= UInt64(byte)
            hash = hash &* 0x100000001b3
        }
        return String(format: "%016llx", hash)
    }

    static func applyTimingTransform(cues: [SubtitleCue], scale: Double, delaySec: Double) -> [SubtitleCue] {
        guard !cues.isEmpty else { return [] }
        return cues.map { cue in
            let s = max(0, cue.start * scale + delaySec)
            let e = max(s + 0.2, cue.end * scale + delaySec)
            return SubtitleCue(id: cue.id, start: s, end: e, text: cue.text)
        }
    }

    static func autoSyncSubtitle(
        currentUrl: String,
        currentLang: String,
        playheadSec: Double,
        filename: String?,
        candidates: [SubtitleItem],
        mediaType: String,
        videoId: String,
        imdbId: String?
    ) async throws -> SubAutoSyncResponse {
        let candPayload: [[String: Any]] = candidates.map { item in
            var dict: [String: Any] = [
                "url": item.url,
                "lang": item.lang,
                "source": item.source,
                "isHashMatch": item.isHashMatch,
                "label": item.label
            ]
            if let rh = item.releaseHint, !rh.isEmpty {
                dict["releaseHint"] = rh
            }
            return dict
        }
        var payload: [String: Any] = [
            "currentUrl": currentUrl,
            "currentLang": currentLang,
            "playheadSec": max(0, playheadSec),
            "candidates": candPayload,
            "type": mediaType,
            "videoId": videoId
        ]
        if let fn = filename, !fn.isEmpty {
            payload["filename"] = fn
        }
        if let tt = imdbId, !tt.isEmpty {
            payload["imdbId"] = tt
        }
        return try await JustinCoreBridge.shared.call("sub_auto_sync", payload: payload, as: SubAutoSyncResponse.self)
    }

    static func findCue(in cues: [SubtitleCue], at time: Double) -> SubtitleCue? {
        guard !cues.isEmpty else { return nil }
        var low = 0
        var high = cues.count - 1
        var hitIndex: Int?
        while low <= high {
            let mid = (low + high) / 2
            let cue = cues[mid]
            if time < cue.start {
                high = mid - 1
            } else if time > cue.end {
                low = mid + 1
            } else {
                hitIndex = mid
                break
            }
        }
        guard let idx = hitIndex else { return nil }
        var active: [SubtitleCue] = [cues[idx]]
        var left = idx - 1
        while left >= 0 && idx - left <= 4 {
            let c = cues[left]
            if c.start <= time && time <= c.end {
                active.insert(c, at: 0)
            } else if c.end < time - 10 {
                break
            }
            left -= 1
        }
        var right = idx + 1
        while right < cues.count && right - idx <= 4 {
            let c = cues[right]
            if c.start <= time && time <= c.end {
                active.append(c)
            } else if c.start > time {
                break
            }
            right += 1
        }
        if active.count == 1 {
            return active[0]
        }
        var seen = Set<String>()
        var lines: [String] = []
        for c in active {
            let t = c.text.trimmingCharacters(in: .whitespacesAndNewlines)
            if !t.isEmpty && seen.insert(t).inserted {
                lines.append(t)
            }
        }
        return SubtitleCue(id: active[0].id, start: active[0].start, end: active[0].end, text: lines.joined(separator: "\n"))
    }
}
