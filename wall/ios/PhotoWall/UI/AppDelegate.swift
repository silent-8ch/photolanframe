import UIKit

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    var window: UIWindow?
    private var wall: WallViewController?

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        let window = UIWindow(frame: UIScreen.main.bounds)
        window.backgroundColor = .black
        let wall = WallViewController()
        window.rootViewController = wall
        window.makeKeyAndVisible()
        self.window = window
        self.wall = wall
        application.isIdleTimerDisabled = true
        return true
    }

    func application(_ application: UIApplication, supportedInterfaceOrientationsFor window: UIWindow?) -> UIInterfaceOrientationMask {
        // The wall view controller narrows this to the one orientation its rotation calls for.
        return .all
    }

    func applicationDidBecomeActive(_ application: UIApplication) {
        application.isIdleTimerDisabled = true
        wall?.appDidBecomeActive()
    }

    func applicationDidEnterBackground(_ application: UIApplication) {
        wall?.appDidEnterBackground()
    }
}
