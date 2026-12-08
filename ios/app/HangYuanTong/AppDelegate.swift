import UIKit

/// 进程级的事留在这里。**窗口不在这里建** —— 从 iOS 27 起，用最新 SDK 构建的
/// App 必须采用 UIScene 生命周期，否则根本不启动（点图标直接闪回桌面，
/// 控制台那行是 “UIScene life cycle is required for apps built with this SDK”，
/// 见 Apple TN3187）。窗口的创建搬到 `SceneDelegate`。
@main
final class AppDelegate: UIResponder, UIApplicationDelegate {

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {

        // 🔴 Cookie 接收策略必须是 always。
        //    默认的 onlyFromMainDocumentDomain 只收「主文档同域」下的 Set-Cookie，
        //    而教务系统是登录时从 jwglxt.zua.edu.cn 下发、后续跳转到别的路径，
        //    主文档域一变就漏收。漏收的表现是「登录成功但下一页说没登录」，
        //    查起来极其费劲 —— 因为每一句代码都是对的，只是 cookie 没进罐子。
        HTTPCookieStorage.shared.cookieAcceptPolicy = .always

        return true
    }
}
