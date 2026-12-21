import SwiftUI

@main
struct JustinTVApp: App {
    @UIApplicationDelegateAdaptor(JustinAppDelegate.self) private var appDelegate
    @StateObject private var appState = AppState()

    init() {
        ImageLoader.configureSharedCache()
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(appState)
                .preferredColorScheme(.dark)
                .task {
                    await appState.bootstrap()
                }
        }
    }
}
