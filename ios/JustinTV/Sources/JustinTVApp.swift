import SwiftUI

@main
struct JustinTVApp: App {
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
