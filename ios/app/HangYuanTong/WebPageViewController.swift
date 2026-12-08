import UIKit
import WebKit

/// 应用内的网页窗口。对位安卓的 `WebActivity`。
///
/// ## 为什么不继续用 `SFSafariViewController`
///
/// 2026-11-21 之前，`openWeb` 一律弹 `SFSafariViewController`。它有地址栏、
/// 有返回、能存密码，看起来更省事，但它是**另一个 App 的浏览器**，我们插不进手：
///
/// 1. **cookie 不共享** —— 它用 Safari 的罐子，读不到 `CookieJar` 里那张门票。
///    表现是「门户明明登录了，点开学校应用又要登录」。
/// 2. **补不了 hash** —— 学校那套是 hash 路由，登录那一跳会把 `#/…` 吃掉。
///    安卓已经在 `restoreHash` 里补了（v60），Safari 这边连补的机会都没有。
/// 3. **UA 不对** —— Safari 报自己是 iPhone Safari，而教务系统按 UA 分派模板，
///    `native.js` 里所有表格列序都是照**安卓那套模板**量的。
///
/// 换成自己的 `WKWebView` 之后这三条一起解决：罐子能和主界面共用（同一个
/// `WKWebsiteDataStore.default()`）、hash 能补、UA 能钉成和安卓一模一样。
///
/// ## 代价
///
/// 地址栏、返回、密码自动填充得自己搭。这一版只给了「关闭 / 标题 / 刷新」——
/// 学校页面里的跳转都在站内，有刷新就够了；真要拿地址去别处，错误页上有
/// 「用浏览器打开」。
final class WebPageViewController: UIViewController {

    // MARK: - 入参

    private let startUrl: URL
    /// 进窗口时 hash 路由那一段（不含 `#`）。空 = 这个页面不用补。
    private let startHash: String
    private let pageTitle: String

    // MARK: - 视图

    private var web: WKWebView!
    private var bar: UIView!
    private var titleLabel: UILabel!
    /// 标题下面那行地址（10pt）。空地址时整个收起，不占位置。
    private var urlLabel: UILabel!
    private var progressBar: UIView!
    private var progressWidth: NSLayoutConstraint!
    private var errBox: UIView?

    // MARK: - 记账

    /// 补 hash 补过几次。上限 4 次，防「补完被打掉」来回拉锯。
    private var hashTry = 0
    /// 这一轮导航的阶梯已经排过了（`didFinish` 会被叫多次）。
    private var hashScheduled = false
    /// 人的手指碰过屏幕没有 —— **唯一**判断「是不是用户自己翻走了」的依据。
    private var userTouched = false
    private var retryIdx = 0

    /// 补 hash 的三个时点。学校那个包一两兆，页面起来得慢，
    /// 早补的那次会被它挂载时自己的默认路由盖掉。
    private static let hashSteps: [Double] = [0.55, 1.6, 3.2]
    private static let hashLimit = 4
    private static let accent = UIColor(red: 0.13, green: 0.45, blue: 0.86, alpha: 1)

    init(url: URL, title: String) {
        startUrl = url
        startHash = url.fragment ?? ""
        pageTitle = title.isEmpty ? (url.host ?? "网页") : title
        super.init(nibName: nil, bundle: nil)
        modalPresentationStyle = .fullScreen
    }

    required init?(coder: NSCoder) {
        fatalError("这个窗口只从代码里建")
    }

    deinit {
        web?.removeObserver(self, forKeyPath: "estimatedProgress")
    }

    override var preferredStatusBarStyle: UIStatusBarStyle { .darkContent }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .white
        buildBar()
        buildWeb()
        buildProgress()
        openWithCookies()
    }

    // MARK: - 搭起来

    private func buildBar() {
        bar = UIView()
        bar.backgroundColor = .white
        bar.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(bar)

        titleLabel = UILabel()
        titleLabel.text = pageTitle
        // 17 / 10 与安卓那两行同一组（17sp 标题 + 10sp 地址）。iOS 的字号
        // 单位就是 pt，所以数值直接对齐，不用换算。
        titleLabel.font = .systemFont(ofSize: 17, weight: .semibold)
        titleLabel.textColor = UIColor(white: 0.12, alpha: 1)
        titleLabel.textAlignment = .center
        titleLabel.lineBreakMode = .byTruncatingTail
        titleLabel.translatesAutoresizingMaskIntoConstraints = false

        // 地址行：告诉用户「这个页是从哪儿来的」。用 10pt 和浅灰，
        // 它只是背景信息 —— 抢了标题的注意力，不如不写。
        urlLabel = UILabel()
        urlLabel.font = .systemFont(ofSize: 10)
        urlLabel.textColor = UIColor(white: 0.55, alpha: 1)
        urlLabel.textAlignment = .center
        urlLabel.lineBreakMode = .byTruncatingTail
        urlLabel.isHidden = true
        urlLabel.translatesAutoresizingMaskIntoConstraints = false

        // 🔴 竖排容器而不是「两个 label 各摆各的」：地址隐藏时（还没加载完、
        //    或者读不到地址）stack 会自动收掉那一行，标题仍然垂直居中，
        //    不需要再维护一套「有地址 / 没地址」的约束。
        let titleCol = UIStackView(arrangedSubviews: [titleLabel, urlLabel])
        titleCol.axis = .vertical
        // .fill 不是 .center：.center 会让 label 宽度等于文字宽度，
        // 长标题就不截断了，直接顶到「关闭 / 刷新」上。
        titleCol.alignment = .fill
        titleCol.spacing = 0
        titleCol.translatesAutoresizingMaskIntoConstraints = false
        bar.addSubview(titleCol)

        let close = UIButton(type: .system)
        close.setTitle("关闭", for: .normal)
        close.titleLabel?.font = .systemFont(ofSize: 15)
        close.setTitleColor(WebPageViewController.accent, for: .normal)
        close.addTarget(self, action: #selector(doClose), for: .touchUpInside)
        close.translatesAutoresizingMaskIntoConstraints = false
        bar.addSubview(close)

        let reload = UIButton(type: .system)
        reload.setImage(UIImage(systemName: "arrow.clockwise"), for: .normal)
        reload.tintColor = WebPageViewController.accent
        reload.addTarget(self, action: #selector(doRefresh), for: .touchUpInside)
        reload.translatesAutoresizingMaskIntoConstraints = false
        bar.addSubview(reload)

        let line = UIView()
        line.backgroundColor = UIColor(white: 0.90, alpha: 1)
        line.translatesAutoresizingMaskIntoConstraints = false
        bar.addSubview(line)

        NSLayoutConstraint.activate([
            bar.topAnchor.constraint(equalTo: view.topAnchor),
            bar.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            bar.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            bar.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor,
                                        constant: 44),

            close.leadingAnchor.constraint(equalTo: bar.leadingAnchor, constant: 8),
            close.bottomAnchor.constraint(equalTo: bar.bottomAnchor),
            close.widthAnchor.constraint(equalToConstant: 56),
            close.heightAnchor.constraint(equalToConstant: 44),

            reload.trailingAnchor.constraint(equalTo: bar.trailingAnchor, constant: -8),
            reload.bottomAnchor.constraint(equalTo: bar.bottomAnchor),
            reload.widthAnchor.constraint(equalToConstant: 44),
            reload.heightAnchor.constraint(equalToConstant: 44),

            // 两行标题占满「关闭」和「刷新」之间那段，垂直居中。
            // 不用固定 44 高：地址那一行隐藏时高 27，显示时 37，都居中。
            titleCol.centerYAnchor.constraint(equalTo: bar.centerYAnchor),
            titleCol.leadingAnchor.constraint(equalTo: close.trailingAnchor, constant: 6),
            titleCol.trailingAnchor.constraint(equalTo: reload.leadingAnchor, constant: -6),

            line.leadingAnchor.constraint(equalTo: bar.leadingAnchor),
            line.trailingAnchor.constraint(equalTo: bar.trailingAnchor),
            line.bottomAnchor.constraint(equalTo: bar.bottomAnchor),
            line.heightAnchor.constraint(equalToConstant: 0.5),
        ])
    }

    private func buildWeb() {
        let cfg = WKWebViewConfiguration()
        cfg.allowsInlineMediaPlayback = true
        cfg.defaultWebpagePreferences.allowsContentJavaScript = true
        // 🔴 必须和主界面那个 WebView 用同一个罐子，否则「门户的票」还是过不来。
        cfg.websiteDataStore = .default()

        web = WKWebView(frame: .zero, configuration: cfg)
        web.navigationDelegate = self
        web.uiDelegate = self
        // 和安卓 `WebActivity` 报同一个 UA：学校的模板是按它分派的。
        web.customUserAgent = Net.UA
        web.allowsBackForwardNavigationGestures = false
        web.isOpaque = false
        web.backgroundColor = .white
        web.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(web)

        NSLayoutConstraint.activate([
            web.topAnchor.constraint(equalTo: bar.bottomAnchor),
            web.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            web.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            web.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])

        // 手指一碰就算「人自己翻走了」。这个探针不能吃掉事件，
        // 否则页面里的滚动、点击全废。
        //
        // 🔴 必须带 `target:action:` —— `UIGestureRecognizer` 没有无参 init，
        //    写 `TouchProbe()` 编译期就报「缺参数」。
        let probe = TouchProbe(target: nil, action: nil)
        probe.onDown = { [weak self] in self?.userTouched = true }
        probe.cancelsTouchesInView = false
        probe.delaysTouchesBegan = false
        probe.delaysTouchesEnded = false
        web.addGestureRecognizer(probe)

        // 🔴 iOS 没有硬件返回键。学校页面点进二级页之后，不补这一条就只能
        //    关掉整个窗口重来。安卓那边是系统的返回键，这里用 iOS 的惯例：
        //    从左边缘往右划。没有上一页就关窗口 —— 和「返回到底」给人的预期一致。
        let edge = UIScreenEdgePanGestureRecognizer(target: self,
                                                    action: #selector(onEdgePan(_:)))
        edge.edges = .left
        web.addGestureRecognizer(edge)

        web.addObserver(self, forKeyPath: "estimatedProgress", options: [.new], context: nil)
    }

    @objc private func onEdgePan(_ g: UIScreenEdgePanGestureRecognizer) {
        guard g.state == .ended else { return }
        if web.canGoBack {
            web.goBack()
        } else {
            dismiss(animated: true, completion: nil)
        }
    }

    private func buildProgress() {
        progressBar = UIView()
        progressBar.backgroundColor = WebPageViewController.accent
        progressBar.alpha = 0
        progressBar.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(progressBar)

        progressWidth = progressBar.widthAnchor.constraint(equalToConstant: 0)
        NSLayoutConstraint.activate([
            progressBar.topAnchor.constraint(equalTo: bar.bottomAnchor),
            progressBar.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            progressBar.heightAnchor.constraint(equalToConstant: 2),
            progressWidth,
        ])
    }

    override func observeValue(forKeyPath keyPath: String?, of object: Any?,
                               change: [NSKeyValueChangeKey: Any]?,
                               context: UnsafeMutableRawPointer?) {
        guard keyPath == "estimatedProgress", let w = web else { return }
        // 观察者是在 `buildWeb` 里挂的，而进度条在 `buildProgress` 里才建 ——
        // 中间要是来了一次回调，这里会是 nil。
        guard progressBar != nil, progressWidth != nil else { return }
        let p = CGFloat(max(0.0, min(1.0, w.estimatedProgress)))
        progressWidth.constant = view.bounds.width * p
        let done = p >= 1.0
        UIView.animate(withDuration: 0.15, animations: {
            self.view.layoutIfNeeded()
            self.progressBar.alpha = done ? 0 : 1
        })
    }

    // MARK: - 打开

    /// 先把原生罐里的 cookie 灌进网页罐，再加载。
    ///
    /// 门户登录走的是 `Net`（`URLSession` + `HTTPCookieStorage`），票落在原生罐里。
    /// 网页罐是另一套（`WKHTTPCookieStore`），直接打开学校页面只会看到登录页 ——
    /// 这正是 iOS 上「已登录还要登录」的根因。
    ///
    /// 🔴 **一条都不过滤**，哪怕目标站换了个域名也要全搬。原因见安卓
    ///    `WebActivity.injectCookies` 那段：学校认的 `CASTGC` 种在
    ///    `sfrz.zua.edu.cn`，而用户点的应用在 `xssq.zua.edu.cn` ——
    ///    按目标域名筛，等于把唯一那张门票滤掉了，页面照样弹登录。
    ///
    /// 和安卓的差别只有一处：`WKHTTPCookieStore.setCookie` 有完成回调，
    /// 全部写完再加载就行，不必像安卓那样读回来轮询「生效了没有」。
    private func openWithCookies() {
        let list = CookieJar.all
        if list.isEmpty {
            load(startUrl)
            return
        }
        let store = web.configuration.websiteDataStore.httpCookieStore
        let group = DispatchGroup()
        for c in list {
            group.enter()
            store.setCookie(c) { group.leave() }
        }
        group.notify(queue: .main) { [weak self] in
            guard let s = self else { return }
            s.load(s.startUrl)
        }
    }

    private func load(_ u: URL) {
        hideError()
        userTouched = false
        hashScheduled = false
        retryIdx = 0
        let req = URLRequest(url: u)
        web.load(req)
    }

    @objc private func doClose() {
        dismiss(animated: true, completion: nil)
    }

    /// 刷新 = 重来一轮：补 hash 的计数、触碰标记、重试次数全部归零。
    /// 不归零的话，刷新后 hash 又被打掉，而 `userTouched` 已经置位，
    /// 于是永远补不回来（安卓 v60 踩过这个坑）。
    @objc private func doRefresh() {
        hashTry = 0
        hashScheduled = false
        userTouched = false
        retryIdx = 0
        hideError()
        // 走 `reloadFromOrigin`：普通 reload 会拿缓存，「刷新了还是旧页面」。
        web.reloadFromOrigin()
    }

    // MARK: - 补 hash

    /** 页面加载完就排一串补救。多次调用只排一轮。 */
    private func armHash() {
        if hashScheduled || startHash.isEmpty { return }
        hashScheduled = true
        for d in WebPageViewController.hashSteps {
            DispatchQueue.main.asyncAfter(deadline: .now() + d) { [weak self] in
                self?.restoreHash()
            }
        }
    }

    /// 把进窗口时的 hash 补回去。
    ///
    /// 四道闸门（照抄安卓 `restoreHash`，少一条就会捣乱）：
    /// 主机相同、在同一个应用前缀下、跳过 `shiro-cas` 那一跳、
    /// **人没碰过屏幕**。
    ///
    /// 用 `location.hash = …` 而不是重新 `load`：后者会再吃一遍登录跳转，
    /// hash 再丢一次，于是无限循环。
    private func restoreHash() {
        guard !startHash.isEmpty, hashTry < WebPageViewController.hashLimit else { return }
        guard !userTouched else { return }
        guard let cur = web.url else { return }
        guard let ch = cur.host, let sh = startUrl.host,
              ch.lowercased() == sh.lowercased() else { return }

        var prefix = startUrl.path
        if prefix.hasSuffix("/") { prefix = String(prefix.dropLast()) }
        let path = cur.path
        if !prefix.isEmpty && !path.hasPrefix(prefix) { return }
        if path.contains("shiro-cas") { return }

        let want = "#" + startHash
        let now = cur.fragment.map { "#" + $0 } ?? ""
        if now == want { return }

        hashTry += 1
        let lit = Bridge.jsLiteral(want)
        let js = "if (location.hash !== \(lit)) { location.hash = \(lit); }"
        web.evaluateJavaScript(js, completionHandler: nil)
    }

    // MARK: - 连不上

    /// `retrying` 为真时只显示一句「正在重新连接」，不摆按钮 ——
    /// 这时候摆按钮会让人以为已经失败了。
    private func showError(_ detail: String, retrying: Bool) {
        hideError()

        let box = UIView()
        box.backgroundColor = .white
        box.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(box)

        let head = UILabel()
        head.text = retrying ? "正在重新连接" : "这个网站暂时没连上"
        head.font = .systemFont(ofSize: 17, weight: .semibold)
        head.textColor = UIColor(white: 0.15, alpha: 1)
        head.textAlignment = .center
        head.translatesAutoresizingMaskIntoConstraints = false
        box.addSubview(head)

        let sub = UILabel()
        sub.text = retrying ? "网络不太稳定，稍等一下。" : detail
        sub.font = .systemFont(ofSize: 14)
        sub.textColor = UIColor(white: 0.45, alpha: 1)
        sub.textAlignment = .center
        sub.numberOfLines = 0
        sub.translatesAutoresizingMaskIntoConstraints = false
        box.addSubview(sub)

        var buttons: [UIButton] = []
        if !retrying {
            buttons.append(makeButton("再试一次", filled: true,
                                      action: #selector(retryNow)))
            buttons.append(makeButton("用浏览器打开", filled: false,
                                      action: #selector(openInBrowser)))
        }

        NSLayoutConstraint.activate([
            box.topAnchor.constraint(equalTo: bar.bottomAnchor),
            box.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            box.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            box.bottomAnchor.constraint(equalTo: view.bottomAnchor),

            head.centerXAnchor.constraint(equalTo: box.centerXAnchor),
            head.centerYAnchor.constraint(equalTo: box.centerYAnchor, constant: -54),
            head.leadingAnchor.constraint(greaterThanOrEqualTo: box.leadingAnchor, constant: 28),

            sub.topAnchor.constraint(equalTo: head.bottomAnchor, constant: 10),
            sub.centerXAnchor.constraint(equalTo: box.centerXAnchor),
            sub.leadingAnchor.constraint(greaterThanOrEqualTo: box.leadingAnchor, constant: 28),
            sub.trailingAnchor.constraint(lessThanOrEqualTo: box.trailingAnchor, constant: -28),
        ])

        var anchor = sub.bottomAnchor
        var gap: CGFloat = 28
        for b in buttons {
            box.addSubview(b)
            NSLayoutConstraint.activate([
                b.centerXAnchor.constraint(equalTo: box.centerXAnchor),
                b.topAnchor.constraint(equalTo: anchor, constant: gap),
                b.widthAnchor.constraint(equalToConstant: 208),
                b.heightAnchor.constraint(equalToConstant: 44),
            ])
            anchor = b.bottomAnchor
            gap = 12
        }

        errBox = box
    }

    private func makeButton(_ text: String, filled: Bool, action: Selector) -> UIButton {
        let b = UIButton(type: .system)
        b.setTitle(text, for: .normal)
        b.titleLabel?.font = .systemFont(ofSize: 15, weight: .medium)
        b.layer.cornerRadius = 12
        b.layer.masksToBounds = true
        if filled {
            b.backgroundColor = WebPageViewController.accent
            b.setTitleColor(.white, for: .normal)
        } else {
            b.backgroundColor = .white
            b.setTitleColor(WebPageViewController.accent, for: .normal)
            b.layer.borderWidth = 1
            b.layer.borderColor = WebPageViewController.accent.withAlphaComponent(0.35).cgColor
        }
        b.addTarget(self, action: action, for: .touchUpInside)
        b.translatesAutoresizingMaskIntoConstraints = false
        return b
    }

    private func hideError() {
        errBox?.removeFromSuperview()
        errBox = nil
    }

    @objc private func retryNow() {
        hashTry = 0
        hashScheduled = false
        userTouched = false
        retryIdx = 0
        load(startUrl)
    }

    @objc private func openInBrowser() {
        let u = web.url ?? startUrl
        UIApplication.shared.open(u, options: [:], completionHandler: nil)
    }

    /// 连不上的分类处理。
    ///
    /// 安卓那边 wiki 是被**按域名的 SNI 封锁**掐掉的（见 `WikiFetch`），重试救不了；
    /// iOS 这里还没实测过同一套封锁，所以先给两次自动重试 —— 如果只是网络抖动，
    /// 用户不必看见错误页。
    private func handleFail(_ error: Error) {
        let e = error as NSError
        if e.code == NSURLErrorCancelled { return }

        let retriable = (e.code == NSURLErrorNetworkConnectionLost
            || e.code == NSURLErrorCannotConnectToHost
            || e.code == NSURLErrorTimedOut
            || e.code == NSURLErrorCannotFindHost)

        if retriable && retryIdx < 2 {
            retryIdx += 1
            let delay: Double = retryIdx == 1 ? 1.5 : 4.0
            showError("", retrying: true)
            DispatchQueue.main.asyncAfter(deadline: .now() + delay) { [weak self] in
                guard let s = self else { return }
                s.load(s.startUrl)
            }
            return
        }

        let detail: String
        switch e.code {
        case NSURLErrorNotConnectedToInternet:
            detail = "手机现在没有网络，连上网再试。"
        case NSURLErrorTimedOut:
            detail = "等太久没有回应，可能是网络不太稳定。"
        case NSURLErrorServerCertificateUntrusted,
             NSURLErrorSecureConnectionFailed:
            detail = "这个网站的安全证书有问题，先别在这里输入账号密码。"
        default:
            detail = "可能是网络不太稳定。"
        }
        showError(detail, retrying: false)
    }
}

// MARK: - 导航

extension WebPageViewController: WKNavigationDelegate {

    func webView(_ webView: WKWebView,
                 decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {

        guard let u = navigationAction.request.url else {
            decisionHandler(.allow)
            return
        }
        // 非 http(s)（tel: / mailto: / itms-apps: …）交给系统，别在网页里当页面加载。
        if !(u.scheme == "http" || u.scheme == "https" || u.scheme == "about") {
            UIApplication.shared.open(u, options: [:], completionHandler: nil)
            decisionHandler(.cancel)
            return
        }
        if navigationAction.targetFrame == nil {
            // target="_blank"：没有这个分支就是「点了没反应」。
            webView.load(navigationAction.request)
            decisionHandler(.cancel)
            return
        }
        decisionHandler(.allow)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        // 地址只在**加载完**才更新，不放在 didStartProvisionalNavigation：
        // 一次点击常常先起三四个重定向，每跳一下地址就闪一次，像坏了。
        showUrl(webView.url)
        armHash()
    }

    /// 把地址精简成一行小字。
    ///
    /// 规则和安卓 `WebActivity.shortUrl` 逐条对齐 —— 两边显示同一句话，
    /// 用户截图问「这是哪个页面」时不会一个有一个没有。
    private func showUrl(_ u: URL?) {
        let s = WebPageViewController.shortUrl(u?.absoluteString)
        urlLabel.text = s
        urlLabel.isHidden = s.isEmpty
    }

    /// `https://a.b/c?x=1#/y` → `a.b/c`。
    ///
    /// 去掉协议、`www.`、query 和 fragment：query 里常有 ticket 和学号，
    /// 摆在标题下面既不好看也没必要。超过 64 字截断（label 自己还会再截一次）。
    static func shortUrl(_ u: String?) -> String {
        guard var s = u?.trimmingCharacters(in: .whitespacesAndNewlines), !s.isEmpty else {
            return ""
        }
        if let i = s.firstIndex(of: "#") { s = String(s[..<i]) }
        if let i = s.firstIndex(of: "?") { s = String(s[..<i]) }
        if s.hasPrefix("https://") {
            s = String(s.dropFirst(8))
        } else if s.hasPrefix("http://") {
            s = String(s.dropFirst(7))
        }
        if s.hasPrefix("www.") { s = String(s.dropFirst(4)) }
        while s.hasSuffix("/") { s.removeLast() }
        s = s.removingPercentEncoding ?? s
        if s.count > 64 { s = String(s.prefix(64)) + "…" }
        return s
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!,
                 withError error: Error) {
        handleFail(error)
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!,
                 withError error: Error) {
        handleFail(error)
    }
}

// MARK: - 页面里的对话框

extension WebPageViewController: WKUIDelegate {

    func webView(_ webView: WKWebView,
                 runJavaScriptAlertPanelWithMessage message: String,
                 initiatedByFrame frame: WKFrameInfo,
                 completionHandler: @escaping () -> Void) {
        let a = UIAlertController(title: nil, message: message, preferredStyle: .alert)
        a.addAction(UIAlertAction(title: "好", style: .default) { _ in completionHandler() })
        present(a, animated: true)
    }

    func webView(_ webView: WKWebView,
                 runJavaScriptConfirmPanelWithMessage message: String,
                 initiatedByFrame frame: WKFrameInfo,
                 completionHandler: @escaping (Bool) -> Void) {
        let a = UIAlertController(title: nil, message: message, preferredStyle: .alert)
        a.addAction(UIAlertAction(title: "取消", style: .cancel) { _ in completionHandler(false) })
        a.addAction(UIAlertAction(title: "确定", style: .default) { _ in completionHandler(true) })
        present(a, animated: true)
    }

    /// `window.open()` / `target="_blank"` 那条路。
    ///
    /// 🔴 不实现这个方法，页面里这种链接**点了完全没反应** —— 没有报错、
    ///    没有弹窗，就是不跳。学校那种老系统里这种写法不少。
    ///    这里不另开窗口（手机上再叠一层更难退回），直接在同一个视图里打开。
    func webView(_ webView: WKWebView,
                 createWebViewWith configuration: WKWebViewConfiguration,
                 for navigationAction: WKNavigationAction,
                 windowFeatures: WKWindowFeatures) -> WKWebView? {
        if let u = navigationAction.request.url {
            webView.load(URLRequest(url: u))
        }
        return nil
    }

    /// 页面自己调 `window.close()`（有些学校页面点了「返回」会这么干）。
    func webViewDidClose(_ webView: WKWebView) {
        dismiss(animated: true, completion: nil)
    }
}

// MARK: - 手指探针

/// 只做一件事：记下「有手指按到页面上」。
///
/// 不能用手势的 `touchesBegan` 直接把状态置成 `.recognized` —— 那会把事件从
/// `WKWebView` 手里抢走。这里立刻置 `.failed`，事件照常往下走，只留一个标记。
final class TouchProbe: UIGestureRecognizer {

    var onDown: (() -> Void)?

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) {
        super.touchesBegan(touches, with: event)
        onDown?()
        state = .failed
    }
}
