import SwiftUI

@main
struct JustinTVApp: App {
    @UIApplicationDelegateAdaptor(JustinAppDelegate.self) private var appDelegate
    @StateObject private var appState = AppState()
    @StateObject private var settings = AppSettings.shared

    init() {
        ImageLoader.configureSharedCache()
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(appState)
                .environmentObject(settings)
                .environmentObject(OfflineDownloadManager.shared)
                .preferredColorScheme(.dark)
                .task {
                    await appState.bootstrap()
                }
        }
    }
}
