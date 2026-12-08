import UIKit

/// 窗口的唯一创建处（iOS 27 / 最新 SDK 起强制 UIScene 生命周期）。
///
/// 为什么不是可选项：用最新 SDK 构建、且 Info.plist 里没有
/// `UIApplicationSceneManifest` 的 App，系统**不让启动** —— 编译能过、能装上，
/// 点图标就闪回桌面。控制台里只有一句
/// “UIScene life cycle is required for apps built with this SDK”。
/// 这一版之前就是老写法（在 AppDelegate 里 `UIWindow(frame:)`），
/// 换到 Xcode 27 之后全平台都起不来了。
final class SceneDelegate: UIResponder, UIWindowSceneDelegate {

    /// 🔴 必须强引用住。UIKit 只是弱着问 SceneDelegate 要 window，
    /// 这里不留一份，方法一返回窗口就没了 —— 表现是启动后黑屏，或者直接退桌面。
    var window: UIWindow?

    func scene(_ scene: UIScene,
               willConnectTo session: UISceneSession,
               options connectionOptions: UIScene.ConnectionOptions) {

        // 只有窗口场景才建窗口；用 guard 而不是强转，是为了以后多场景时不崩。
        guard let windowScene = scene as? UIWindowScene else { return }

        let win = UIWindow(windowScene: windowScene)
        win.rootViewController = WebViewController()
        win.makeKeyAndVisible()
        window = win
    }
}
