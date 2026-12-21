import SwiftUI
import UIKit
import ImageIO

enum ImageURLOptimizer {
    static func optimize(_ url: URL, isBackdrop: Bool) -> URL {
        let raw = url.absoluteString
        if raw.contains("image.tmdb.org/t/p/") {
            let target = isBackdrop ? "image.tmdb.org/t/p/w780/" : "image.tmdb.org/t/p/w342/"
            let updated = raw
                .replacingOccurrences(of: "image.tmdb.org/t/p/original/", with: target)
                .replacingOccurrences(of: "image.tmdb.org/t/p/w1280/", with: target)
                .replacingOccurrences(of: "image.tmdb.org/t/p/w780/", with: isBackdrop ? "image.tmdb.org/t/p/w780/" : "image.tmdb.org/t/p/w342/")
                .replacingOccurrences(of: "image.tmdb.org/t/p/w500/", with: isBackdrop ? "image.tmdb.org/t/p/w780/" : "image.tmdb.org/t/p/w342/")
            if let u = URL(string: updated) {
                return u
            }
        }
        if isBackdrop, raw.contains("images.metahub.space/background/large/") {
            let updated = raw.replacingOccurrences(
                of: "images.metahub.space/background/large/",
                with: "images.metahub.space/background/medium/"
            )
            if let u = URL(string: updated) {
                return u
            }
        }
        return url
    }
}

final class ImageCache {
    static let shared = ImageCache()

    private let memory = NSCache<NSString, UIImage>()

    private init() {
        memory.countLimit = 300
        memory.totalCostLimit = 64 * 1024 * 1024 // 64 MB
    }

    func image(for key: String) -> UIImage? {
        memory.object(forKey: key as NSString)
    }

    func store(_ image: UIImage, for key: String) {
        let cost = Int(image.size.width * image.size.height * image.scale * image.scale * 4)
        memory.setObject(image, forKey: key as NSString, cost: max(cost, 1))
    }

    func removeAll() {
        memory.removeAllObjects()
    }
}

actor ImageLoader {
    static let shared = ImageLoader()

    static let urlCache: URLCache = {
        let dir = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first?
            .appendingPathComponent("justin_tv_images", isDirectory: true)
        return URLCache(
            memoryCapacity: 64 * 1024 * 1024,
            diskCapacity: 256 * 1024 * 1024,
            directory: dir
        )
    }()

    private let session: URLSession
    private var inflight: [String: Task<UIImage?, Never>] = [:]

    private init() {
        let cfg = URLSessionConfiguration.default
        cfg.urlCache = Self.urlCache
        cfg.requestCachePolicy = .returnCacheDataElseLoad
        cfg.httpMaximumConnectionsPerHost = 12
        cfg.timeoutIntervalForRequest = 12
        cfg.timeoutIntervalForResource = 20
        cfg.waitsForConnectivity = false
        cfg.httpAdditionalHeaders = [
            "User-Agent": "JustinTV-iOS/1.1"
        ]
        self.session = URLSession(configuration: cfg)
    }

    static func configureSharedCache() {
        URLCache.shared = urlCache
    }

    static func cacheKey(for url: URL, maxPixelSize: Int) -> String {
        "\(url.absoluteString)|\(maxPixelSize)"
    }

    func load(url rawURL: URL, maxPixelSize: Int = 420, isBackdrop: Bool = false) async -> UIImage? {
        let url = ImageURLOptimizer.optimize(rawURL, isBackdrop: isBackdrop)
        let key = Self.cacheKey(for: url, maxPixelSize: maxPixelSize)

        if let hit = ImageCache.shared.image(for: key) {
            return hit
        }

        if let existing = inflight[key] {
            return await existing.value
        }

        let session = self.session
        let task = Task.detached(priority: .userInitiated) { () -> UIImage? in
            for attempt in 0..<2 {
                if Task.isCancelled { return nil }
                do {
                    var req = URLRequest(url: url, cachePolicy: .returnCacheDataElseLoad, timeoutInterval: 12)
                    req.setValue("image/*", forHTTPHeaderField: "Accept")
                    let (data, response) = try await session.data(for: req)
                    if let http = response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
                        if attempt == 0 && (http.statusCode >= 500 || http.statusCode == 429) {
                            try? await Task.sleep(nanoseconds: 350_000_000)
                            continue
                        }
                        return nil
                    }
                    guard !data.isEmpty, let decoded = Self.downsample(data: data, maxPixelSize: maxPixelSize) else {
                        return nil
                    }
                    ImageCache.shared.store(decoded, for: key)
                    return decoded
                } catch {
                    if attempt == 0 && !Task.isCancelled {
                        try? await Task.sleep(nanoseconds: 350_000_000)
                        continue
                    }
                    return nil
                }
            }
            return nil
        }

        inflight[key] = task
        let result = await task.value
        inflight.removeValue(forKey: key)
        return result
    }

    func prefetch(home: HomeData) {
        var targets: [(URL, Int, Bool)] = []
        if let hero = home.spotlight.first?.backdropURL {
            targets.append((hero, 960, true))
        }
        var cards: [MetaCard] = []
        cards.append(contentsOf: home.continueWatching.prefix(6))
        if let myList = home.myList {
            cards.append(contentsOf: myList.prefix(6))
        }
        cards.append(contentsOf: home.top10Movies.prefix(6))
        for card in cards {
            if let url = card.imageURL {
                targets.append((url, 420, false))
            }
        }
        for (url, size, isBackdrop) in targets.prefix(19) {
            Task.detached(priority: .utility) {
                _ = await ImageLoader.shared.load(url: url, maxPixelSize: size, isBackdrop: isBackdrop)
            }
        }
    }

    private static func downsample(data: Data, maxPixelSize: Int) -> UIImage? {
        let cfData = data as CFData
        let sourceOptions = [kCGImageSourceShouldCache: false] as CFDictionary
        guard let source = CGImageSourceCreateWithData(cfData, sourceOptions) else {
            return UIImage(data: data)
        }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPixelSize
        ]
        if let cgImage = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) {
            return UIImage(cgImage: cgImage)
        }
        return UIImage(data: data)
    }
}

struct CachedAsyncImage: View {
    let url: URL?
    var maxPixelSize: Int = 420
    var isBackdrop: Bool = false
    var showErrorIcon: Bool = true
    var contentMode: ContentMode = .fill
    var transparentPlaceholder: Bool = false

    @State private var image: UIImage?
    @State private var failed = false
    @State private var loadedFromNetwork = false
    @State private var pulse = false

    private var optimizedURL: URL? {
        guard let url else { return nil }
        return ImageURLOptimizer.optimize(url, isBackdrop: isBackdrop)
    }

    var body: some View {
        let currentURL = optimizedURL
        let syncHit: UIImage? = {
            if let img = image { return img }
            guard let u = currentURL else { return nil }
            let key = ImageLoader.cacheKey(for: u, maxPixelSize: maxPixelSize)
            return ImageCache.shared.image(for: key)
        }()

        ZStack {
            if let uiImage = syncHit {
                if contentMode == .fill {
                    Color.clear
                        .overlay(
                            Image(uiImage: uiImage)
                                .resizable()
                                .scaledToFill()
                        )
                        .clipped()
                        .transition(loadedFromNetwork ? .opacity : .identity)
                } else {
                    Image(uiImage: uiImage)
                        .resizable()
                        .scaledToFit()
                        .transition(loadedFromNetwork ? .opacity : .identity)
                }
            } else if transparentPlaceholder {
                Color.clear
            } else if failed || currentURL == nil {
                JTTheme.surface
                if showErrorIcon {
                    Image(systemName: "film")
                        .font(.title2)
                        .foregroundColor(.gray.opacity(0.5))
                }
            } else {
                JTTheme.surface
                    .overlay(
                        JTTheme.surfaceElevated.opacity(pulse ? 0.55 : 0.15)
                    )
                    .onAppear {
                        withAnimation(.easeInOut(duration: 0.9).repeatForever(autoreverses: true)) {
                            pulse = true
                        }
                    }
            }
        }
        .task(id: currentURL) {
            guard let rawURL = url else {
                failed = true
                return
            }
            let key = ImageLoader.cacheKey(
                for: ImageURLOptimizer.optimize(rawURL, isBackdrop: isBackdrop),
                maxPixelSize: maxPixelSize
            )
            if let hit = ImageCache.shared.image(for: key) {
                image = hit
                failed = false
                loadedFromNetwork = false
                return
            }
            failed = false
            let loaded = await ImageLoader.shared.load(
                url: rawURL,
                maxPixelSize: maxPixelSize,
                isBackdrop: isBackdrop
            )
            guard !Task.isCancelled else { return }
            if let loaded {
                withAnimation(.easeOut(duration: 0.18)) {
                    loadedFromNetwork = true
                    image = loaded
                }
            } else {
                failed = true
            }
        }
    }
}

struct TitleLogoView: View {
    let logoURLString: String?
    let fallbackTitle: String
    var maxWidth: CGFloat = 250
    var maxHeight: CGFloat = 76
    var alignment: Alignment = .leading
    var fontSize: CGFloat = 26

    @State private var logoImage: UIImage?

    private var logoURL: URL? {
        guard let s = logoURLString?.trimmingCharacters(in: .whitespacesAndNewlines), !s.isEmpty else {
            return nil
        }
        return URL(string: s)
    }

    private var textAlignment: TextAlignment {
        switch alignment {
        case .center: return .center
        case .trailing, .topTrailing, .bottomTrailing: return .trailing
        default: return .leading
        }
    }

    var body: some View {
        let syncLogo: UIImage? = {
            if let img = logoImage { return img }
            guard let u = logoURL else { return nil }
            let opt = ImageURLOptimizer.optimize(u, isBackdrop: true)
            let key = ImageLoader.cacheKey(for: opt, maxPixelSize: 640)
            return ImageCache.shared.image(for: key)
        }()

        Group {
            if let img = syncLogo {
                Image(uiImage: img)
                    .resizable()
                    .scaledToFit()
                    .frame(maxWidth: maxWidth, maxHeight: maxHeight, alignment: alignment)
                    .shadow(color: .black.opacity(0.65), radius: 8, x: 0, y: 2)
            } else {
                Text(fallbackTitle)
                    .font(.system(size: fontSize, weight: .black, design: .rounded))
                    .foregroundColor(.white)
                    .multilineTextAlignment(textAlignment)
                    .lineLimit(2)
                    .minimumScaleFactor(0.75)
                    .frame(maxWidth: maxWidth, alignment: alignment)
                    .shadow(color: .black.opacity(0.85), radius: 8, x: 0, y: 2)
            }
        }
        .task(id: logoURL) {
            guard let u = logoURL else { return }
            let opt = ImageURLOptimizer.optimize(u, isBackdrop: true)
            let key = ImageLoader.cacheKey(for: opt, maxPixelSize: 640)
            if let hit = ImageCache.shared.image(for: key) {
                logoImage = hit
                return
            }
            if let loaded = await ImageLoader.shared.load(url: u, maxPixelSize: 640, isBackdrop: true),
               !Task.isCancelled {
                logoImage = loaded
            }
        }
    }
}
