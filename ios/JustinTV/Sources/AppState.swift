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

        do {
            _ = try await JustinCoreBridge.shared.call(
                "set_language",
                payload: ["lang": appLang],
                as: LanguageResponse.self
            )
            authStatus = try await JustinCoreBridge.shared.call(
                "auth_status",
                as: AuthStatus.self
            )
            let cached = try await JustinCoreBridge.shared.call(
                "home_cached",
                as: CachedHomeResponse.self
            )
            if cached.cached, let cachedHome = cached.home {
                home = cachedHome
                Task { await ImageLoader.shared.prefetch(home: cachedHome) }
            }
        } catch {
            homeError = error.localizedDescription
        }

        await refreshHome()
        Task {
            await loadAddons()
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
            Task { await ImageLoader.shared.prefetch(home: loaded) }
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
            await refreshHome()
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
