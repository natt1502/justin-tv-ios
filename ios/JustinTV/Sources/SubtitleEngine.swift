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
    static func parse(content: String) -> [SubtitleCue] {
        let normalized = content
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")
        let blocks = normalized.components(separatedBy: "\n\n")
        var cues: [SubtitleCue] = []
        var idx = 0

        for rawBlock in blocks {
            let lines = rawBlock
                .split(separator: "\n", omittingEmptySubsequences: false)
                .map { String($0).trimmingCharacters(in: .whitespaces) }
            guard let timeLineIdx = lines.firstIndex(where: { $0.contains("-->") }) else { continue }
            let timeLine = lines[timeLineIdx]
            let parts = timeLine.components(separatedBy: "-->")
            guard parts.count >= 2,
                  let start = parseTimestamp(parts[0]),
                  let end = parseTimestamp(parts[1]),
                  end > start else { continue }

            let textLines = lines[(timeLineIdx + 1)...].filter { !$0.isEmpty }
            guard !textLines.isEmpty else { continue }
            let cleanText = stripTags(textLines.joined(separator: "\n"))
            guard !cleanText.isEmpty else { continue }

            cues.append(SubtitleCue(id: idx, start: start, end: end, text: cleanText))
            idx += 1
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
        s.replacingOccurrences(of: "<[^>]+>", with: "", options: .regularExpression)
            .replacingOccurrences(of: #"\{\\[^}]*\}"#, with: "", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func download(urlString: String) async throws -> String {
        guard let url = URL(string: urlString) else {
            throw URLError(.badURL)
        }
        var req = URLRequest(url: url)
        req.timeoutInterval = 12
        let (data, resp) = try await URLSession.shared.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
            throw URLError(.badServerResponse)
        }
        return String(data: data, encoding: .utf8)
            ?? String(decoding: data, as: UTF8.self)
    }

    static func translateSubtitleFile(urlString: String, targetLang: String) async throws -> [SubtitleCue] {
        let cacheDir = JustinCoreBridge.shared.dataDirectoryURL.appendingPathComponent("subs_cache", isDirectory: true)
        try? FileManager.default.createDirectory(at: cacheDir, withIntermediateDirectories: true)
        let key = "\(abs(urlString.hashValue))_\(targetLang).srt"
        let outURL = cacheDir.appendingPathComponent(key)

        let res = try await JustinCoreBridge.shared.call(
            "sub_translate",
            payload: [
                "url": urlString,
                "targetLang": targetLang,
                "outPath": outURL.path
            ],
            as: SubTranslateResponse.self
        )
        let text = try String(contentsOfFile: res.path, encoding: .utf8)
        return parse(content: text)
    }

    static func findCue(in cues: [SubtitleCue], at time: Double) -> SubtitleCue? {
        guard !cues.isEmpty else { return nil }
        var low = 0
        var high = cues.count - 1
        while low <= high {
            let mid = (low + high) / 2
            let cue = cues[mid]
            if time < cue.start {
                high = mid - 1
            } else if time > cue.end {
                low = mid + 1
            } else {
                return cue
            }
        }
        return nil
    }
}
