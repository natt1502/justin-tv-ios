import Foundation
import SwiftUI

@MainActor
final class AppState: ObservableObject {
    @Published var authStatus = AuthStatus(loggedIn: false)
    @Published var home: HomeData?
    @Published var isLoadingHome = false
    @Published var homeError: String?
    @Published var libraryItems: [LibraryItem] = []
    @Published var addons: [AddonSummary] = []
    @Published var appLang: String = UserDefaults.standard.string(forKey: "jt_ios_lang") ?? "vi"
    @Published var availableUpdate: AppUpdateInfo?
    @Published var activePlayer: PlayerLaunchRequest?
    @Published var playbackRevision: Int = 0

    private var didBootstrap = false

    func bootstrap() async {
        guard !didBootstrap else { return }
        didBootstrap = true

        var needImmediateRefresh = true
        var needBackgroundRefresh = false

        do {
            let boot = try await JustinCoreBridge.shared.call(
                "app_bootstrap",
                payload: ["lang": appLang],
                as: AppBootstrapResponse.self
            )
            authStatus = boot.auth
            addons = boot.addons
            if boot.cached, let cachedHome = boot.home {
                home = cachedHome
                needImmediateRefresh = false
                needBackgroundRefresh = boot.stale ?? false
                Task { await ImageLoader.shared.prefetch(home: cachedHome) }
            }
        } catch {
            homeError = error.localizedDescription
        }

        if needImmediateRefresh {
            await refreshHome()
        } else if needBackgroundRefresh {
            Task { await refreshHome() }
        }

        // Warm up torrent DHT engine after Home is already visible (0 impact on cold start)
        Task {
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            _ = try? await JustinCoreBridge.shared.call("torrent_warmup", as: TorrentWarmupResponse.self)
        }

        Task {
            if let upd = await AppUpdateChecker.checkLatest(force: false) {
                availableUpdate = upd
            }
        }
    }

    func refreshHome() async {
        isLoadingHome = true
        homeError = nil
        defer { isLoadingHome = false }
        do {
            let loaded = try await JustinCoreBridge.shared.call("home_load", as: HomeData.self)
            home = loaded
            Task {
                await loadAddons()
                await ImageLoader.shared.prefetch(home: loaded)
            }
        } catch {
            if home == nil {
                homeError = error.localizedDescription
            }
        }
    }

    func setLanguage(_ lang: String) async {
        appLang = lang
        UserDefaults.standard.set(lang, forKey: "jt_ios_lang")
        _ = try? await JustinCoreBridge.shared.call(
            "set_language",
            payload: ["lang": lang],
            as: LanguageResponse.self
        )
        await refreshHome()
    }

    func login(email: String, password: String) async throws {
        let status = try await JustinCoreBridge.shared.call(
            "auth_login",
            payload: ["email": email.trimmingCharacters(in: .whitespacesAndNewlines), "password": password],
            as: AuthStatus.self
        )
        authStatus = status
        await refreshHome()
        await loadAddons()
        await loadLibrary(typeFilter: "")
    }

    func logout() async {
        if let st = try? await JustinCoreBridge.shared.call("auth_logout", as: AuthStatus.self) {
            authStatus = st
        } else {
            authStatus = AuthStatus(loggedIn: false)
        }
        libraryItems = []
        await refreshHome()
        await loadAddons()
    }

    func loadAddons() async {
        if let res = try? await JustinCoreBridge.shared.call("addons_list", as: AddonsListResponse.self) {
            addons = res.addons
        }
    }

    func refreshAddons() async throws -> Int {
        let res = try await JustinCoreBridge.shared.call("addons_refresh", as: AddonsRefreshResponse.self)
        await loadAddons()
        await refreshHome()
        return res.count
    }

    func installAddon(url: String) async throws {
        let res = try await JustinCoreBridge.shared.call(
            "addons_install",
            payload: ["manifestUrl": url.trimmingCharacters(in: .whitespacesAndNewlines)],
            as: AddonsListResponse.self
        )
        addons = res.addons
        await refreshHome()
    }

    func removeAddon(transportUrl: String) async throws {
        let res = try await JustinCoreBridge.shared.call(
            "addons_remove",
            payload: ["transportUrl": transportUrl],
            as: AddonsListResponse.self
        )
        addons = res.addons
        await refreshHome()
    }

    func loadLibrary(typeFilter: String) async {
        if let res = try? await JustinCoreBridge.shared.call(
            "library_load",
            payload: ["type": typeFilter],
            as: LibraryListResponse.self
        ) {
            libraryItems = res.items
        }
    }

    func markWatched(card: MetaCard) async {
        if (try? await JustinCoreBridge.shared.call(
            "library_mark_watched",
            payload: ["itemId": card.id, "type": card.type, "name": card.name],
            as: LibraryMarkResponse.self
        )) != nil {
            notifyPlaybackOrLibraryChanged()
        }
    }

    func notifyPlaybackOrLibraryChanged() {
        playbackRevision += 1
        Task {
            if let cached = try? await JustinCoreBridge.shared.call(
                "home_cached",
                as: CachedHomeResponse.self
            ), cached.cached, let patched = cached.home {
                home = patched
            }
            await loadLibrary(typeFilter: "")
        }
    }

    @discardableResult
    func toggleLibrary(card: MetaCard) async throws -> Bool {
        let res = try await JustinCoreBridge.shared.call(
            "library_toggle",
            payload: [
                "itemId": card.id,
                "type": card.type,
                "name": card.name,
                "poster": card.poster ?? "",
                "year": card.releaseInfo ?? ""
            ],
            as: LibraryToggleResponse.self
        )
        notifyPlaybackOrLibraryChanged()
        return res.inLibrary
    }

    func dismissContinueWatching(itemId: String) async {
        if (try? await JustinCoreBridge.shared.call(
            "library_dismiss_continue",
            payload: ["itemId": itemId],
            as: LibraryDismissResponse.self
        )) != nil {
            notifyPlaybackOrLibraryChanged()
        }
    }
}
