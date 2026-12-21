import UIKit

final class JustinAppDelegate: NSObject, UIApplicationDelegate {
    func application(
        _ application: UIApplication,
        supportedInterfaceOrientationsFor window: UIWindow?
    ) -> UIInterfaceOrientationMask {
        OrientationLockCoordinator.shared.supportedOrientations
    }
}

final class OrientationLockCoordinator {
    static let shared = OrientationLockCoordinator()

    private(set) var supportedOrientations: UIInterfaceOrientationMask = .allButUpsideDown

    private init() {}

    func setLandscapeLock(_ enabled: Bool) {
        let isPad = UIDevice.current.userInterfaceIdiom == .pad
        let nextMask: UIInterfaceOrientationMask = enabled ? .landscape : (isPad ? .all : .allButUpsideDown)
        let targetOrientation: UIInterfaceOrientationMask = enabled ? .landscape : (isPad ? .all : .portrait)
        supportedOrientations = nextMask

        DispatchQueue.main.async {
            if #available(iOS 16.0, *) {
                let prefs = UIWindowScene.GeometryPreferences.iOS(interfaceOrientations: targetOrientation)
                UIApplication.shared.connectedScenes
                    .compactMap { $0 as? UIWindowScene }
                    .forEach { scene in
                        scene.requestGeometryUpdate(prefs) { _ in }
                        scene.windows.forEach { window in
                            window.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
                        }
                    }
            } else {
                UIViewController.attemptRotationToDeviceOrientation()
            }
        }
    }
}
