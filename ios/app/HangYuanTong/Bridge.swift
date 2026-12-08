import EventKit
import EventKitUI
import Foundation
import SafariServices
import UIKit
import WebKit

/// JS 与原生之间唯一的通道（iOS 版）。对位安卓的 `NativeBridge.java`。
///
/// 分工完全一样：这边**只负责发 HTTP 和管 cookie**，登录与解析全在 `native.js`。
/// 好处是两个平台跑同一份解析代码，量一次就对两边都算数。
///
/// ## 两条通道，一条同步一条异步
///
/// - **异步**（只有 `req` / `req2`）：JS 调
///   `window.webkit.messageHandlers.hyt.postMessage({k:'req',…})`，
///   这边发完请求再 `evaluateJavaScript("window.__nativeDone(id, json)")` 回去。
/// - **同步**（其余 36 个）：JS 调 `window.prompt("hyt:方法名\u0001参数…")`。
///
/// ### 为什么同步必须走 prompt
///
/// `postMessage` 是单向的；`addScriptMessageHandlerWithReply` 回的是 Promise。
/// 两者都**没法让 JS 当场拿到值** —— 而 `loadCred()` / `credState()` / `cookie()`
/// 这类调用在 `native.js` 里是直接当值用的（`if (!loadCred()) throw …`），
/// 改成异步要动几百处调用点，风险远大于收益。
///
/// `window.prompt()` 是 WKWebView 里**唯一**能让 JS 同步拿到返回值的口子：
/// 它会被 `WKUIDelegate` 的 `runJavaScriptTextInputPanelWithPrompt` 接住，
/// 我们直接 `completionHandler(结果)` —— 既不弹框也不阻塞。
///
/// 敢这么用还有一个前提：`app.js` 里**本来就不调** `prompt()` / `confirm()`
/// （安卓 WebView 没设 `WebChromeClient`，调了会返回 null 卡死，所以早就避开了）。
/// 这个名字是空着的，拿来当通道不会撞车。
final class Bridge: NSObject, WKScriptMessageHandler {

    /// 「外观」那个档（auto / dark / light）在 UserDefaults 里的键（2026-12-02）。
    ///
    /// 为什么要落到原生：`WebViewController` 要在**页面脚本跑之前**决定首屏的深浅，
    /// 不然深色档冷启动会先白一帧（用户说的「打开经常闪一下」）。
    static let themeKey = "hyt.themePref"

    /// 弹 Safari、弹日历都要用到它。
    weak var host: UIViewController?
    private weak var webView: WKWebView?

    /// 目录大小算起来慢（要递归），缓存一份。60 秒内的重复调用直接给旧值。
    private var storageCache: String = ""
    private var storageAt: Date = .distantPast

    func attach(webView: WKWebView, host: UIViewController) {
        self.webView = webView
        self.host = host
        // 网页视图建好后先算一次占用，等用户真去点「清除缓存」时就不用等了
        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 3) { [weak self] in
            self?.warmStorage()
        }
    }

    // MARK: - 异步通道

    func userContentController(_ userContentController: WKUserContentController,
                               didReceive message: WKScriptMessage) {
        guard message.name == "hyt" else { return }
        guard let d = message.body as? [String: Any] else { return }
        guard (d["k"] as? String) == "req" else { return }

        let id = (d["id"] as? NSNumber)?.intValue ?? 0
        let method = (d["method"] as? String) ?? "GET"
        let path = (d["path"] as? String) ?? ""
        let body = (d["body"] as? String) ?? ""
        let referer = (d["referer"] as? String) ?? ""
        let headers = (d["headers"] as? String) ?? ""

        // 请求在后台线程发（URLSession 本来就是并发的），回包再切回主线程
        // 去执行 JS —— evaluateJavaScript 必须在主线程。
        Net.send(method: method, path: path, body: body,
                 referer: referer, headersJSON: headers) { [weak self] r in
            DispatchQueue.main.async {
                self?.deliver(id: id, json: r.json)
            }
        }
    }

    private func deliver(id: Int, json: String) {
        guard let wv = webView else { return }
        let js = "window.__nativeDone(\(id), \(Bridge.jsLiteral(json)));"
        wv.evaluateJavaScript(js, completionHandler: nil)
    }

    /// 把任意字符串变成安全的 JS 字面量。
    ///
    /// 🔴 必须自己转义，不能拼 `"'\(s)'"`：回包里是整页 HTML，里面一定有
    ///    引号、反斜杠、换行。少转义一样就是把一个语法错误喂给页面 ——
    ///    而 `evaluateJavaScript` 的失败是**静默**的（completionHandler 里
    ///    没人看），表现成「请求发出去了，界面一直在转圈」。
    ///
    /// `\u2028` / `\u2029` 也要转：它们在 JSON 里合法，在 JS 源码里是换行。
    static func jsLiteral(_ s: String) -> String {
        var out = "\""
        for u in s.unicodeScalars {
            switch u {
            case "\"": out += "\\\""
            case "\\": out += "\\\\"
            case "\n": out += "\\n"
            case "\r": out += "\\r"
            case "\t": out += "\\t"
            case "\u{2028}": out += "\\u2028"
            case "\u{2029}": out += "\\u2029"
            default:
                if u.value < 0x20 {
                    out += String(format: "\\u%04x", u.value)
                } else {
                    out.unicodeScalars.append(u)
                }
            }
        }
        return out + "\""
    }

    // MARK: - 同步通道

    /// 接住 `window.prompt("hyt:…")`，当场把值送回去。
    ///
    /// 只认 `hyt:` 前缀 —— 别的 prompt 一律回 nil，免得以后页面真要用它时行为变了。
    func handleSync(_ prompt: String) -> String {
        guard prompt.hasPrefix("hyt:") else { return "" }
        var parts = String(prompt.dropFirst(4)).components(separatedBy: "\u{01}")
        guard !parts.isEmpty else { return "" }
        let name = parts.removeFirst()
        return dispatch(name, parts)
    }

    private func dispatch(_ name: String, _ a: [String]) -> String {
        func arg(_ i: Int) -> String { i < a.count ? a[i] : "" }

        switch name {

        // ---------------------------------------------------------- 教务账号
        case "loadCred": return CredStore.load(.jw)
        case "saveCred": return CredStore.save(.jw, user: arg(0), pass: arg(1))
        case "credState": return CredStore.state(.jw)
        case "clearCred": CredStore.clear(.jw); return ""

        // ---------------------------------------------------------- 门户账号
        case "loadPortalCred": return CredStore.load(.portal)
        case "savePortalCred": return CredStore.save(.portal, user: arg(0), pass: arg(1))
        case "portalCredState": return CredStore.state(.portal)
        case "clearPortalCred": CredStore.clear(.portal); return ""

        // ---------------------------------------------------------- 本机存储
        case "storageInfo": return storageInfo()
        case "clearWebCache": LocalStore.clearWebCache(); return ""
        case "saveWater": return CredStore.saveText(.water, arg(0))
        case "loadWater": return CredStore.loadText(.water)
        case "waterState": return CredStore.textState(.water)
        case "clearWater": CredStore.clear(.water); return ""
        // 财务处（缴费）。和安卓 saveCw/loadCw/cwState/clearCw 同名同义。
        case "saveCw": return CredStore.saveText(.cw, arg(0))
        case "loadCw": return CredStore.loadText(.cw)
        case "cwState": return CredStore.textState(.cw)
        case "clearCw": CredStore.clear(.cw); return ""

        // ------------------------------------------------------ 笑联洗衣账号
        // 对位安卓 CredStore.saveXlPwd / loadXlPwd / xlPwdState / clearXlPwd。
        // 🔴 这四条缺了的症状不是「洗衣页打不开」，而是**每次进去都要重输手机号
        //    和密码** —— 页面判 `typeof Android.loadXlPwd === 'function'` 判不到
        //    就退回「不记住」，不报错，看起来像产品设计成这样。
        case "saveXlPwd": return CredStore.save(.xl, user: arg(0), pass: arg(1))
        case "loadXlPwd": return CredStore.load(.xl)
        case "xlPwdState": return CredStore.state(.xl)
        case "clearXlPwd": CredStore.clear(.xl); return ""

        // ---------------------------------------------------------- 学习通
        case "cxAes": return CxCrypto.aesB64(arg(0))
        case "cxDumpCookies": return CxCrypto.dumpCookies()
        case "cxLoadCookies": return "\(CxCrypto.loadCookies(arg(0)))"
        case "cxHasLogin": return CxCrypto.hasLogin() ? "1" : "0"
        case "cxSave": return CredStore.saveText(.cxCookie, arg(0))
        case "cxLoad": return CredStore.loadText(.cxCookie)
        case "cxClear": CredStore.clear(.cxCookie); return ""
        case "cxState": return CredStore.textState(.cxCookie)
        case "saveCxPwd": return CredStore.save(.cxPwd, user: arg(0), pass: arg(1))
        case "loadCxPwd": return CredStore.load(.cxPwd)
        case "cxPwdState": return CredStore.state(.cxPwd)
        case "clearCxPwd": CredStore.clear(.cxPwd); return ""
        case "cxClearCookies": return "\(CxCrypto.clearCookies())"
        // 扫描判定「过期」之前搬一次网页端的会话（对位安卓的 CxCookies）。
        case "cxSyncWeb": return "\(CxCrypto.syncFromWeb())"

        // ---------------------------------------------------------- Cookie
        case "clearCookies": return CookieJar.clearAll() ? "1" : "0"
        case "cookie": return CookieJar.cookie(url: arg(0), name: arg(1))
        case "putCookie":
            return CookieJar.putCookie(url: arg(0), name: arg(1), value: arg(2),
                                       domain: arg(3), path: arg(4))
        // 🔴 明文 http 的站点（郑航体育）用不了上面那个：`putCookie` 强制
        //    `.secure = TRUE`，那条 cookie 永远只在 https 上发。
        case "putWebCookie":
            return CookieJar.putWebCookie(url: arg(0), name: arg(1), value: arg(2))
        case "webCookie":
            WebCookieCache.shared.refresh()
            return WebCookieCache.shared.value(url: arg(0), name: arg(1))
        case "webCookieLike":
            WebCookieCache.shared.refresh()
            return WebCookieCache.shared.values(url: arg(0), prefix: arg(1))
        case "webCookieAll":
            WebCookieCache.shared.refresh()
            return WebCookieCache.shared.header(url: arg(0))
        case "clearCookiesFor": return CookieJar.clear(host: arg(0)) ? "1" : "0"
        // 只清学工那一家的旧票根（对位安卓 `NativeBridge.schoolClearCookies`）。
        // 换票前先清：热启动时罐里的旧 `customsid` 会把刚换的新会话顶掉。
        case "schoolClearCookies":
            return "\(CookieJar.clearCount(domainSuffix: "xssq.zua.edu.cn"))"

        // ---------------------------------------------------------- 打开外部
        case "openWeb": return openWeb(url: arg(0), title: arg(1))
        case "openWebEx": return openWeb(url: arg(0), title: arg(1))
        case "openUrl": openURL(arg(0)); return ""
        case "openApp": return "notinstalled"
        case "hasApp": return "0"
        case "addCalendar":
            return addCalendar(title: arg(0), desc: arg(1), loc: arg(2),
                               beginMs: Double(arg(3)) ?? 0,
                               endMs: Double(arg(4)) ?? 0,
                               allDay: arg(5) == "1")
        case "shareFile":
            return shareFile(name: arg(0), text: arg(1))

        // ---------------------------------------------------------- 主题 / 支付
        // 系统是不是深色。安卓那边 WebView 的 prefers-color-scheme 永远报 light，
        // 所以要问原生；WKWebView 本身报得准，但页面**先问原生、问不到才回退**，
        // 这里老实回答就行 —— 不回的话「跟随系统」在 iOS 上靠回退也能对，
        // 但 barsTheme 就没有落点，状态栏会一直是浅色。
        case "dark": return isDark() ? "1" : "0"
        // 传的是**档位**（auto / dark / light），不是算好的黑白：
        // auto 档要由系统换主题时自己重算，传死值就再也跟不上了。
        case "barsTheme": return barsTheme(arg(0))
        // 把支付宝的 orderInfo 递给收银台（对位安卓 NativeBridge.payAlipay）。
        // 🔴 不集成支付宝 SDK：PayTask.payV2 干的就是发这个 URL，
        //    appId=20000125 是收银台。多背一个 SDK 只为了发一条 URL 不划算。
        case "payAlipay": return payAlipay(arg(0))

        default:
            // 认不出的名字**不能崩**，也不能返回一句含糊的话。空串会让调用方
            // 当成「没拿到值」退回自己的兜底路径，这是最安全的失败方式。
            return ""
        }
    }

    // MARK: - 存储占用

    private func storageInfo() -> String {
        if !storageCache.isEmpty, Date().timeIntervalSince(storageAt) < 60 {
            return storageCache
        }
        return computeStorage()
    }

    private func warmStorage() {
        _ = computeStorage()
    }

    private func computeStorage() -> String {
        let s = LocalStore.info()
        if s != "{}" {
            storageCache = s
            storageAt = Date()
        }
        return s
    }

    // MARK: - 主题

    /// 系统现在是不是深色。
    ///
    /// 拿 `host` 的 traitCollection 而不是 `UITraitCollection.current`：
    /// 这条调用发生在 `runJavaScriptTextInputPanelWithPrompt` 里，线程是对的，
    /// 但 `current` 反映的是「此刻正在绘制的层级」，桥回调时它不一定是我们
    /// 那个窗口 —— 拿它判会在切换主题的瞬间给出上一档。
    private func isDark() -> Bool {
        if let h = host { return h.traitCollection.userInterfaceStyle == .dark }
        return UITraitCollection.current.userInterfaceStyle == .dark
    }

    /// 把外观档位落到窗口上，返回空串 = 报过去了。
    ///
    /// 只设一次 `overrideUserInterfaceStyle` 就够了：它会被 present 出来的
    /// 网页窗口、日历面板继承下去。auto 档设 `.unspecified`，让系统换主题时
    /// 自己重算 —— 这一步不能算成具体的 .light/.dark，否则第二天系统变深色，
    /// App 还停在浅色。
    private func barsTheme(_ pref: String) -> String {
        let p = pref.lowercased()
        // 记住用户选的档：下次冷启动时 `themeBootScript()` 要在**任何脚本之前**
        // 就知道首屏该用浅色还是深色，那时候网页还没跑，问不到它。
        if p == "dark" || p == "light" || p == "auto" {
            UserDefaults.standard.set(p, forKey: Bridge.themeKey)
        }
        let style: UIUserInterfaceStyle
        if p == "dark" {
            style = .dark
        } else if p == "light" {
            style = .light
        } else {
            style = .unspecified
        }
        guard let h = host else { return "none" }
        DispatchQueue.main.async {
            h.overrideUserInterfaceStyle = style
            h.setNeedsStatusBarAppearanceUpdate()
        }
        return ""
    }

    // MARK: - 支付

    /// 调起支付宝收银台。返回 "1" = 已拉起，"0" = 这个壳拉不起来。
    ///
    /// 🔴 单子是服务端建的，钱一分没动。返回 "0" 时页面写的是
    ///    「单子还在，去手机上付」，不是「充值失败」—— 这个措辞在 app.js 里。
    /// 🔴 必须先 `canOpenURL` 再 `open`：`open` 的 completion 是异步的，
    ///    而 JS 这边要当场拿布尔值。`canOpenURL` 恰好是同步的，而且它需要
    ///    Info.plist 的 `LSApplicationQueriesSchemes` 里有 `alipays` ——
    ///    少了那条声明会**永远**返回 false，表现就是「装了支付宝也说没装」。
    private func payAlipay(_ orderInfo: String) -> String {
        let s = orderInfo.trimmingCharacters(in: .whitespacesAndNewlines)
        if s.isEmpty { return "0" }
        // 和安卓 Uri.encode 同一个口径：只留字母数字，其余全部百分号转义。
        // 少转义一个 & 就会被当成参数分隔符，orderInfo 直接被截断。
        guard let esc = s.addingPercentEncoding(withAllowedCharacters: .alphanumerics),
              let u = URL(string: "alipays://platformapi/startapp?appId=20000125&orderSuffix=" + esc),
              UIApplication.shared.canOpenURL(u) else {
            return "0"
        }
        UIApplication.shared.open(u, options: [:], completionHandler: nil)
        return "1"
    }

    // MARK: - 外部网页

    /// 开一个应用内的网页窗口，返回空串 = 成功（和安卓一致）。
    ///
    /// 🔴 2026-11-21 从 `SFSafariViewController` 换成自己的 `WKWebView`：
    ///    Safari 用的是另一个 App 的 cookie 罐，读不到 `CookieJar` 里那张门票，
    ///    表现是「门户登录了、点开学校应用又要登录」，而且登录那一跳丢掉的路由
    ///    我们补不回来。具体代价与收益见 `WebPageViewController` 顶部那段。
    private func openWeb(url: String, title: String) -> String {
        let u = url.trimmingCharacters(in: .whitespacesAndNewlines)
        guard u.hasPrefix("http://") || u.hasPrefix("https://"),
              let real = URL(string: u) else {
            return "fail: 不是 http/https"
        }
        guard let host = host else { return "fail: 界面还没准备好" }

        // prompt 的回调还在等我们返回，不能在这里同步 present ——
        // 先回空串，下一轮 runloop 再弹。
        DispatchQueue.main.async {
            // 已经开着一个网页窗口时不再叠一层：iOS 的 present 会直接失败，
            // 而调用方以为成功了，界面就成了「点了没反应」。
            if host.presentedViewController is WebPageViewController { return }
            let vc = WebPageViewController(url: real, title: title)
            host.present(vc, animated: true)
        }
        return ""
    }

    private func openURL(_ url: String) {
        let u = url.trimmingCharacters(in: .whitespacesAndNewlines)
        guard u.hasPrefix("http://") || u.hasPrefix("https://"),
              let real = URL(string: u) else { return }
        DispatchQueue.main.async {
            UIApplication.shared.open(real, options: [:], completionHandler: nil)
        }
    }

    // MARK: - 日历

    /// 把一场考试放进系统日历：拉起日历 App 的「新建事件」界面，内容都填好。
    ///
    /// 🔴 不直接往日历数据库里写：那要多一层写入权限，而且写进去就绕过了用户确认 ——
    ///    万一我们算错了时间，用户根本不知道这条日程是哪来的。
    ///    走 `EKEventEditViewController` 是**把内容递给日历**，用户看一眼、
    ///    点保存才真的写进去。少一个权限，也多一道人工确认。
    ///
    /// 返回空串 = 成功拉起，`fail: …` = 打不开。
    private func addCalendar(title: String, desc: String, loc: String,
                             beginMs: Double, endMs: Double, allDay: Bool) -> String {
        guard beginMs > 0 else { return "fail: 没有开始时间" }
        guard let host = host else { return "fail: 界面还没准备好" }

        let begin = Date(timeIntervalSince1970: beginMs / 1000)
        var end = Date(timeIntervalSince1970: max(endMs, beginMs) / 1000)
        if end <= begin { end = begin.addingTimeInterval(2 * 60 * 60) }

        let store = EKEventStore()
        let ev = EKEvent(eventStore: store)
        ev.title = title
        ev.startDate = begin
        ev.endDate = end
        ev.isAllDay = allDay
        if !desc.isEmpty { ev.notes = desc }
        if !loc.isEmpty { ev.location = loc }

        let vc = EKEventEditViewController()
        vc.eventStore = store
        vc.event = ev
        vc.editViewDelegate = self

        DispatchQueue.main.async {
            host.present(vc, animated: true)
        }
        return ""
    }

    /// 把一段文本存成 `.ics`，交给系统「共享」面板（对位安卓的 `NativeBridge.shareFile`）。
    ///
    /// 为什么不是一条条 `addCalendar`：那是给**单场考试**用的，一次弹一个确认框
    /// 才合理。整学期课表是几百个事件，一条条弹等于让用户把课表手抄一遍。
    ///
    /// 临时文件写在 `temporaryDirectory`：系统会自己清，用户手机里不留垃圾。
    /// 返回空串 = 已拉起，`fail: …` = 失败（界面上如实说）。
    private func shareFile(name: String, text: String) -> String {
        guard !text.isEmpty else { return "fail: 没有内容" }
        guard text.utf8.count <= 4 * 1024 * 1024 else { return "fail: 内容太大" }
        guard let host = host else { return "fail: 界面还没准备好" }

        var n = name.trimmingCharacters(in: .whitespacesAndNewlines)
        if !n.hasSuffix(".ics") { n += ".ics" }
        // 和安卓 `ShareProvider` 的白名单保持一致：只认字母数字、点、横线、下划线、汉字。
        guard n.range(of: "^[\\w.\\-\\u{4e00}-\\u{9fa5}]{1,80}$",
                      options: .regularExpression) != nil else {
            return "fail: 文件名不合适"
        }

        let url = FileManager.default.temporaryDirectory.appendingPathComponent(n)
        do {
            try text.write(to: url, atomically: true, encoding: .utf8)
        } catch {
            return "fail: \(error.localizedDescription)"
        }

        // prompt 的回调还在等我们返回，不能在这里同步 present —— 先回空串，下一轮再弹。
        DispatchQueue.main.async {
            let vc = UIActivityViewController(activityItems: [url], applicationActivities: nil)
            // iPad 上不给 sourceView 会崩（popover 没有锚点）。
            if let pop = vc.popoverPresentationController {
                pop.sourceView = host.view
                pop.sourceRect = CGRect(x: host.view.bounds.midX,
                                        y: host.view.bounds.midY, width: 0, height: 0)
                pop.permittedArrowDirections = []
            }
            host.present(vc, animated: true)
        }
        return ""
    }
}

// MARK: - 日历界面的关闭

extension Bridge: EKEventEditViewDelegate {
    func eventEditViewController(_ controller: EKEventEditViewController,
                                 didCompleteWith action: EKEventEditViewAction) {
        controller.dismiss(animated: true, completion: nil)
    }
}
