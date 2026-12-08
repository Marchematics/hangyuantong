package com.hobson.hangyuantong;

import android.annotation.SuppressLint;
import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.app.Activity;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 航院通 · 唯一的一个界面。
 *
 * 界面本身是 WebView 里那套 HTML/CSS/JS（和网页版同一份代码），
 * 原生这边只干三件网页干不了的事：
 *   1. 用 https://app.local/ 把 assets 里的页面当「同源网页」发出去；
 *      直接从 file:// 加载的话，localStorage 在部分 WebView 版本上不可靠，
 *      而课表/成绩缓存全靠它。
 *   2. 提供 Android.req()：真正的 HTTP 请求（带 cookie），见 NativeBridge。
 *   3. 提供 Keystore 加密的凭据存取，见 CredStore。
 */
public class MainActivity extends Activity {

    /**
     * UA 尾巴，两个 WebView 共用（这个窗口 + 办事入口那个 WebActivity）。
     *
     * 🔴 `build_apk.py` 用正则 `HangYuanTong/([\d.]+)` **从这一行**读版本号，
     *    再跟 app.js / version.json 对账。所以改版本号时这里必须跟着改，
     *    而且**不能删掉这段字符串**（正则找不到会直接判构建失败）。
     */
    public static final String UA_TAG = " HangYuanTong/0.61.0";

    private WebView web;

    /** 窗口栏用的小偏好：用户选的外观档（auto / dark / light），见 {@link #themePref}。 */
    private static final String PREF_BARS = "hyt.bars";
    private static final String KEY_THEME = "theme";

    /**
     * 用户在 App 里选的那一档外观：`auto` 跟随系统 / `dark` / `light`。
     *
     * <p>🔴 为什么要存这一份（2026-11-28）：状态栏、导航栏原来只看**系统**的
     * uiMode，可 App 自己还有一档「外观·夜间」。系统是浅色、用户在 App 里选了
     * 夜间时，页面转深、状态栏还是 #edf6ff，顶上挂一条亮白，底下的系统导航栏
     * 还是白的（用户：「夜间模式时屏幕顶部颜色不统一」）。
     * 现在网页那边每次 applyTheme 都把档位报过来（见 NativeBridge.barsTheme），
     * 这里存下来；{@link #onConfigurationChanged} 也按它算，不会把用户选的档
     * 覆盖回系统那一档。
     *
     * <p>🔴 还要**落盘**：冷启动时网页还没跑起来，那几百毫秒里窗口背景和状态栏
     * 得先是对的颜色，不然先亮一下再变深 —— 那一下比不均匀更刺眼。
     */
    private String themePref = "auto";

    /**
     * 界面现在是不是开着（0.50.0 v5）。
     *
     * 后台检查要用它：用户正盯着屏幕的时候，页面自己会查，后台那一路就该跳过，
     * 否则同一个请求发两遍，还会弹出「有新的」——而他眼前就写着那几条。
     *
     * 用 onResume/onPause 而不是 onCreate/onDestroy：按了 Home 还留在最近任务里，
     * Activity 没销毁但也不在眼前，那时候算「没开」。
     */
    static boolean alive = false;

    /** 网页发来的那次相机请求，正等着系统权限弹窗的结果。同一时间只可能有一条。 */
    private PermissionRequest camReq;
    private static final int REQ_CAMERA = 61;

    /**
     * 「用户去网页里自己登录教务系统」那个窗口（0.54.0 v34）。
     *
     * <p>请求码给 {@link NativeBridge#openWebLogin} 用，结果回到
     * `onActivityResult`：RESULT_OK = 网页那边认到教务首页（会话已经搬进
     * java.net 罐子），其余（含用户按返回）= 没登上。
     */
    public static final int REQ_EAMS_LOGIN = 62;

    /** 碰一碰的读卡 / 写卡（0.52.0 v7）。切后台要收工，所以留一个引用。 */
    private WaterNfc nfc;

    /**
     * 通知点进来要落在哪一页（0.47.8）。
     *
     * 「快上课了」应该直接到课表，「作业快截止」应该到学习页 —— 点开还要自己
     * 找一遍入口，等于这条提醒只做了一半。取值是 app.js 里的页面名
     * （schedule / exams / me …），在这里会被过滤成纯小写字母。
     */
    public static final String EXTRA_PAGE = "hyt_page";

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        // 外观档要**先读**：下面 applySystemBars / web.setBackgroundColor 都要用它。
        // 默认 auto，读不到（第一次装）就跟随系统，和以前一样。
        themePref = getSharedPreferences(PREF_BARS, MODE_PRIVATE)
                .getString(KEY_THEME, "auto");

        // 先把能确定是垃圾的清掉（旧安装包、残留的半截文件、cache 目录）。
        // 🔴 必须在下面 `new WebView` **之前** —— 运行中的 WebView 被抽掉缓存
        //    目录可能读到半截文件；启动时它还没起来，随便删。
        Store.sweep(this);

        // Cookie 由 HttpURLConnection 全局共享一份 —— 登录拿到的 JSESSIONID
        // 后续每个请求都要带上，否则教务系统一律当没登录。
        java.net.CookieManager cm = new java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ALL);
        java.net.CookieHandler.setDefault(cm);

        web = new WebView(this);
        web.setBackgroundColor(bgColor());
        // 2026-11-01：只有**调试包**才开 WebView 远程调试。
        // 真机上要量「每页到底超一屏多少」只能靠这个（WebView 里跑 JS 读
        // scrollHeight），模拟器视口是 390×844、真机是 360×792，差出来的
        // 30dp 宽度正好是一整个折行 —— 这就是之前「测试全绿、真机要滑」的原因。
        // 正式包 FLAG_DEBUGGABLE 为 0，这一句不执行，别人连不上你的 WebView。
        if ((getApplicationInfo().flags
                & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true);
        }
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);      // localStorage：课表/成绩/设置都存这儿
        s.setDatabaseEnabled(true);
        s.setUseWideViewPort(false);       // 页面自己做了响应式，别再缩放
        s.setLoadWithOverviewMode(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        /* 2026-12-08：把 WebView 的文字缩放钉回 100%。
         *
         * Android WebView 默认会把系统「字体大小」的倍率乘到网页的 px 字号上，
         * 而 CSS 的 `text-size-adjust: 100%` 在 Android WebView 里并不生效
         * （Chromium 的已知行为，不是我们写错）。系统字体调大后，课表这种
         * 固定 44px 宽的格子就会出现「字被放大、格子没变宽」——字挤出格子、
         * 课名被截断；网页里再把字号调到 90% 也只是在放大后的基数上乘 0.9，
         * 看起来几乎没变化。
         *
         * 这个 App 的字号由网页自己的 `--fs-k`（90%～125%）控制，所以这里
         * 必须把系统倍率关掉；否则两套缩放会叠在一起。办事入口的 WebActivity
         * 有自己的字号档位，本来就会设 `setTextZoom`，不受这一条影响。
         */
        s.setTextZoom(100);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUserAgentString(s.getUserAgentString() + UA_TAG);

        // 页面全在 assets 里，用不着访问手机上的文件。
        // 关掉能减少「万一页面被注入，借 file:// 读本地文件」这条路。
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        // 别让 WebView 存表单/密码（凭据自己用 Keystore 管，不走这里）
        s.setSaveFormData(false);

        web.addJavascriptInterface(new NativeBridge(web), "Android");
        // 下载更新走单独的接口对象：它跟「发 HTTP + 带 cookie」不是一回事，
        // 混在一个类里会让 NativeBridge 越来越像个杂物间。
        web.addJavascriptInterface(new UpdateDownloader(this), "AndroidUpdate");
        // 提醒和小组件又一个对象（0.47.8）：它要拿 Activity 才能向系统要权限，
        // 而 NativeBridge 只持有一个 WebView。分开放也方便单独判它的方法名。
        web.addJavascriptInterface(new Reminder(this), "AndroidRemind");
        // 后台自动检查（0.50.0 v5）：排闹钟、报真实状态的那一面。
        web.addJavascriptInterface(new AutoBridge(this), "AndroidAuto");
        // 碰一碰（0.52.0 v7）：读一张卡、写一张卡。单独一个对象，
        // 因为它要拿 Activity（读卡模式挂在窗口上），而 NativeBridge 只有 WebView。
        nfc = new WaterNfc(this, web);
        web.addJavascriptInterface(nfc, "AndroidNfc");
        // 渠道先建好：第一次发通知时才建的话，头一条有可能被系统吞掉
        // （渠道创建是异步生效的）。这里建不会打扰用户，也没有权限要求。
        Notify.ensureChannels(this);
        // 后台任务的「下一次」在任务开头就排好了（见 Auto 的类注释）。
        // 但被「强行停止」过、或者换机恢复备份之后，系统把排着的任务清掉了 ——
        // 那时链条就断了，而且界面上开关还亮着。这里只在**发现真的没排上**时补一个，
        // 不会每次开 App 都把计时器清零（那等于永远等不到那一次检查）。
        Auto.ensure(this);

        web.setWebViewClient(new WebViewClient() {
            /**
             * 渲染进程被系统回收 —— 必须接管，否则**整个 App 会被连坐杀掉**。
             *
             * <p>🔴 2026-11-18 体检发现的缺口。Android 8 起 WebView 的渲染/GPU
             * 进程是独立的，系统内存吃紧时 LMK 会直接把它干掉。默认行为是
             * 「客户端不接管 ⇒ 连宿主进程一起杀」，表现是**用着用着突然闪退**，
             * 而 logcat 里只有一行 `Render process gone`，连 Java 异常都没有 ——
             * 事后查日志根本查不出原因，只会被当成「玄学崩溃」。
             *
             * <p>返回 true 表示「我处理了」，系统就不再杀我们。这里重建一次
             * Activity（约 1 秒），页面回到首页 —— 主界面本来就只有一页，
             * 没有需要保的现场。
             *
             * <p>⚠️ 重建前必须自己 `destroy()` 旧的 WebView：进程已死，它再也
             * 画不出东西，只会在 native 层继续占着内存。而且 WebView 只能在
             * UI 线程销毁，趁现在（回调就在 UI 线程）最合适。
             *
             * <p>这个回调是 **API 26 才有的**（`RenderProcessGoneDetail` 也是那时
             * 引入的）。minSdk 是 23，所以 6.x/7.x 上这段永远不会被系统调到 ——
             * ART 对方法签名是懒解析，不调用就不去找那个类，不会因此启动失败。
             */
            @Override
            public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                try {
                    ViewGroup p = (ViewGroup) web.getParent();
                    if (p != null) p.removeView(web);
                    web.destroy();
                    web = null;
                } catch (Throwable ignored) { }
                recreate();
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                String host = req.getUrl().getHost();
                if (!"app.local".equals(host)) return null;
                String path = req.getUrl().getPath();
                if (path == null || path.equals("/")) path = "/index.html";
                // 首屏那一帧的深浅（2026-12-02）。
                //
                // 🔴 用户报「打开 App 经常闪一下」：网页把深浅写在 app.js 的
                //    `applyTheme()` 里，而 app.js 是 defer —— 浏览器可能在它跑之前
                //    就先画一帧，那一帧用的是 `:root` 的**浅色**值。深色档的人
                //    看到的就是「先白一下」，前后都是深色（录屏逐帧量：亮度
                //    228 夹在 38 和 39 中间）。
                //    WebView 底下那层已经是深色了（`setBackgroundColor`），
                //    但页面自己一画就把它盖住，所以那一帧还是浅的。
                //
                // 做法：在**index.html 这一份字节里**把 data-theme 写上。
                //    为什么不用 onPageStarted + evaluateJavascript：那时候文档
                //    可能还是 about:blank，属性写在旧 document 上，新文档一解析
                //    就没了；而这里改的是响应体本身，页面一出生就是对的。
                //    替换失败（`<html>` 那行被改过）只是回到改之前的样子，不报错。
                if ("/index.html".equals(path)) {
                    try {
                        java.io.InputStream in = getAssets().open("web" + path);
                        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                        in.close();
                        String html = new String(bo.toByteArray(), "UTF-8");
                        if (uiDark() && html.contains("<html lang=\"zh-CN\">")) {
                            html = html.replaceFirst("<html lang=\"zh-CN\">",
                                    "<html lang=\"zh-CN\" data-theme=\"dark\">");
                        }
                        return new WebResourceResponse("text/html", "utf-8",
                                new ByteArrayInputStream(html.getBytes("UTF-8")));
                    } catch (Throwable t) {
                        // 读失败就退回原来的流，别把首页搞成 404
                    }
                }
                try {
                    InputStream in = getAssets().open("web" + path);
                    return new WebResourceResponse(mimeOf(path), charsetOf(path), in);
                } catch (IOException e) {
                    // 缺文件就回 404，别让 WebView 去真网络上找 app.local（会挂很久）
                    return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
                            null, new ByteArrayInputStream(("404 " + path).getBytes()));
                }
            }

            /**
             * 页面只该待在 app.local 里。任何往外跳的链接一律拦下。
             *
             * 不拦的后果：点到一个外链，WebView 会真的去加载那个网站，
             * 页面 origin 就从 app.local 变成别人的站 —— 虽然 localStorage
             * 按 origin 隔离读不到课表，但一个「点一下就跑到陌生网站」的
             * App 会让人怀疑它到底在干什么。这条链路本来就不该有外部导航。
             */
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                String host = req.getUrl().getHost();
                return !"app.local".equals(host);
            }
        });

        applyCameraBridge();
        applySystemBars();
        // 缓存攒到 24 MB 才清一次（不清 cookie / localStorage，不会掉登录）。
        // 放在 loadUrl 之前：清完直接开始加载，用户看不到中间态。
        Store.trimWebViewCache(this, web);
        // 通知点进来的那一页拼在 URL 上，**不能**等加载完再 evaluateJavascript：
        // 页面什么时候加载完不由我们决定，早一步 evaluate 就直接丢了，
        // 表现是「点了通知只打开了 App，还停在首页」。
        String page = pageOf(getIntent());
        // 碰一碰（0.52.0 v7）：贴纸里的设备编号也从 URL 带进去。
        // 走 URL 而不是 load 完再调函数，理由同上 —— 冷启动时页面还没起来。
        String did = didOf(getIntent());
        // 碰一碰（0.52.0 v10）：这个编号是**碰卡**碰来的，还是别人递进来的一条链接。
        // 两者要做的事不一样 —— 见 fromTag 的说明。
        boolean fromTag = fromTag(getIntent());
        // 情侣课表的短码（2026-11-18）：和 did 一样走 URL，理由同上。
        String pairCode = pairOf(getIntent());
        StringBuilder url = new StringBuilder("https://app.local/index.html");
        boolean hasQ = false;
        if (!page.isEmpty()) {
            url.append("?p=").append(page);
            hasQ = true;
        }
        if (!did.isEmpty()) {
            url.append(hasQ ? "&" : "?").append("did=").append(Uri.encode(did));
            hasQ = true;
            if (fromTag) url.append("&nfc=1");
        }
        if (!pairCode.isEmpty()) {
            url.append(hasQ ? "&" : "?").append("pair=").append(Uri.encode(pairCode));
            hasQ = true;
        }
        web.loadUrl(url.toString());
    }

    /**
     * 应用已经开着的时候又点了一条通知。
     *
     * `launchMode="singleTop"` 让系统复用现有实例（走这里）而不是再开一个窗口，
     * 所以 URL 不会重新加载 —— 只能直接叫页面跳过去。
     *
     * 🔴 `window.__hytPage` 由 app.js 提供；页面要是还没加载完就调，它还不存在，
     *    这里得判空（`&&`），不能硬调。
     */
    @Override
    protected void onNewIntent(Intent it) {
        super.onNewIntent(it);
        setIntent(it);
        // 碰一碰：应用已经开着的时候又贴了一下那张贴纸。
        // 这时页面不会重新加载，只能直接叫它接水 —— 和通知那条路同一个理由。
        String did = didOf(it);
        if (web != null && !did.isEmpty()) {
            try {
                // 第二个参数 = 这条是不是真的碰卡碰来的。false 的时候页面先问一句
                // 「在这儿接水？」，不直接开阀（理由见 fromTag）。
                web.evaluateJavascript(
                        "window.__hytWater&&window.__hytWater('" + did + "',"
                                + (fromTag(it) ? "true" : "false") + ")", null);
            } catch (Throwable ignored) {
                // 页面正在重建：最坏就是停在首页，不该崩。
            }
            return;
        }
        // 情侣课表：应用开着的时候又扫了一次码 / 点了别人发来的链接（2026-11-18）。
        // 和碰一碰同一个道理：页面不会重新加载，只能直接叫它。
        String pairCode = pairOf(it);
        if (web != null && !pairCode.isEmpty()) {
            try {
                web.evaluateJavascript(
                        "window.__hytPair&&window.__hytPair('" + pairCode + "')", null);
            } catch (Throwable ignored) {
                // 页面正在重建：最坏就是停在首页，不该崩。
            }
            return;
        }
        String page = pageOf(it);
        if (page.isEmpty() || web == null) return;
        try {
            web.evaluateJavascript(
                    "window.__hytPage&&window.__hytPage('" + page + "')", null);
        } catch (Throwable ignored) {
            // 页面正在重建 / WebView 已销毁：最坏就是停在首页，不该崩。
        }
    }

    /**
     * 从「网页登录教务系统」那个窗口回来了（0.54.0 v34）。
     *
     * <p>只认两件事：登上了（RESULT_OK）/ 没登上（其余，含用户自己按返回）。
     * 页面那边靠 `window.__eamsWeb(0|1)` 分派 —— 登上了就用现有的会话继续同步，
     * 没登上就把「再用网页试一次」还回去，别把人困在一句错话里。
     *
     * <p>🔴 这里**不能**顺手判「ck 里有没有 JSESSIONID」：教务没登录时也有
     * 会话 cookie，拿它当证据等于把「没登上」说成「登上了」。
     * 认结果只认网页那边给的 `setResult`（它才是真看见 homeExt 的那一方）。
     */
    @Override
    protected void onActivityResult(int req, int code, Intent data) {
        super.onActivityResult(req, code, data);
        if (req != REQ_EAMS_LOGIN) return;
        if (web == null) return;
        try {
            web.evaluateJavascript(
                    "window.__eamsWeb&&window.__eamsWeb("
                            + (code == RESULT_OK ? "1" : "0") + ")", null);
        } catch (Throwable ignored) {
            // 页面正在重建：最坏是按钮状态没刷新，下次再点一次就好。
        }
    }

    /**
     * 从启动意图里取出页面名。**只留小写字母** —— 这个值会被拼进 URL 和
     * JavaScript 字符串，来自 Intent 的东西一律不可信（别的应用也能发 Intent）。
     */
    private static String pageOf(Intent it) {
        if (it == null) return "";
        String p = it.getStringExtra(EXTRA_PAGE);
        if (p == null) return "";
        p = p.replaceAll("[^a-z]", "");
        return p.length() > 20 ? p.substring(0, 20) : p;
    }

    /**
     * 从「碰一碰」的地址里取设备编号：hyt://water/&lt;编号&gt;。
     *
     * 🔴 只认我们自己的 scheme + host，别的（http、ilife、支付宝那几种）
     *    一律返回空串 —— 那几张卡不是我们的，接过来只会挡别人的路。
     * 🔴 值会被拼进 JavaScript 字符串，所以在这里就把字符集卡死：
     *    只留 [A-Za-z0-9_.:-]，长度 ≤64。设备编号本来就是数字串，
     *    放宽一个字符，就等于给外部 Intent 开了一个注入点。
     */
    private static String didOf(Intent it) {
        if (it == null) return "";
        Uri u = it.getData();
        if (u == null) return "";
        if (!"hyt".equalsIgnoreCase(u.getScheme())) return "";
        if (!"water".equalsIgnoreCase(u.getHost())) return "";
        String d = u.getQueryParameter("did");
        if (d == null || d.length() == 0) d = u.getLastPathSegment();
        if (d == null) return "";
        d = d.replaceAll("[^A-Za-z0-9_.:-]", "");
        return d.length() > 64 ? d.substring(0, 64) : d;
    }

    /**
     * 从「情侣课表」的地址里取短码：hyt://pair/&lt;码&gt;（2026-11-18）。
     *
     * 🔴 和 didOf 同一条规矩：只认自己的 scheme + host，字符集卡死到
     *    `[A-Za-z0-9]`，长度 ≤12。这个值会被拼进 JavaScript 字符串，
     *    放宽一个字符就等于给外部 Intent 开一个注入点。
     * 🔴 这个入口同样是 exported 的 —— 任何应用、任何网页都能把 App 叫起来。
     *    所以取到码之后**只弹确认**，绝不直接写进课表（见 app.js 的 __hytPair）。
     */
    private static String pairOf(Intent it) {
        if (it == null) return "";
        Uri u = it.getData();
        if (u == null) return "";
        if (!"hyt".equalsIgnoreCase(u.getScheme())) return "";
        if (!"pair".equalsIgnoreCase(u.getHost())) return "";
        String c = u.getQueryParameter("c");
        if (c == null || c.length() == 0) c = u.getLastPathSegment();
        if (c == null) return "";
        c = c.replaceAll("[^A-Za-z0-9]", "").toUpperCase();
        return c.length() > 12 ? c.substring(0, 12) : c;
    }

    /**
     * 这条 hyt://water 是不是**真的碰卡**碰来的。
     *
     * 🔴 为什么必须分清（0.52.0 v10）：
     *    `hyt://water/<设备号>` 这个入口是 exported 的 —— 任何应用都能
     *    `startActivity(new Intent(VIEW, Uri.parse("hyt://water/123")))`，
     *    网页里一句 `location.href = 'hyt://water/123'` 也能把我们叫起来。
     *    如果不管来源就开阀，等于给所有人一个「用你的账号、你的钱接水」的按钮：
     *    发个链接让人点一下就出水，人还不在机器边上。
     *    NFC 那一趟系统会塞 `EXTRA_TAG`（真实标签对象），伪造不出来 ——
     *    别的应用拿不到 `Tag`，只能拼一个 Uri。所以「带 Tag」才自动出水，
     *    不带的一律先问一句。
     */
    private static boolean fromTag(Intent it) {
        if (it == null) return false;
        try {
            return it.hasExtra(android.nfc.NfcAdapter.EXTRA_TAG);
        } catch (Throwable t) {
            // 没有 NFC 硬件 / 老系统：一律当成「不是碰卡」，走确认那一档。
            return false;
        }
    }

    /**
     * 网页要用相机（扫码加饮水机，0.31.0）。
     *
     * 🔴 WebView **不会**自己申请系统权限：网页里的 getUserMedia 先落到
     *    onPermissionRequest，只有 App 已经持有 CAMERA 才能 grant。
     *    不给这个 WebChromeClient 的话 WebView 一律直接拒绝，网页那边只看到
     *    NotAllowedError —— 表现是「点扫码永远是黑的」，而且**不报任何错**。
     * 🔴 只放行视频采集这一种。位置、麦克风、通知都不该因为这段代码被顺带许可。
     */
    private void applyCameraBridge() {
        web.getSettings().setMediaPlaybackRequiresUserGesture(false);   // 预览流是静音的，别等点击
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        boolean video = false;
                        for (String r : request.getResources()) {
                            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) video = true;
                        }
                        if (!video) { request.deny(); return; }
                        if (checkSelfPermission(Manifest.permission.CAMERA)
                                == PackageManager.PERMISSION_GRANTED) {
                            request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                            return;
                        }
                        // 一条没答完又来一条：旧的那条只能拒（它的浮层已经没了）
                        if (camReq != null) {
                            try { camReq.deny(); } catch (Exception e) { /* 已经失效 */ }
                        }
                        camReq = request;
                        requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
                    }
                });
            }
        });
    }

    /** 系统权限弹窗的结果：允许就放行网页那条请求，拒绝就 deny。 */
    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code != REQ_CAMERA) return;
        PermissionRequest p = camReq;
        camReq = null;
        if (p == null) return;
        try {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
                p.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            } else {
                p.deny();
            }
        } catch (Exception e) {
            // Activity 已经销毁 / 请求过期：让它去，网页那边会拿到错误自己说清楚
        }
    }

    /** 屏幕上**实际生效**的是深色吗：用户选的那一档压过系统那一档。 */
    private boolean uiDark() {
        if ("dark".equals(themePref)) return true;
        if ("light".equals(themePref)) return false;
        return (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    /**
     * 网页报过来的外观档（`app.js` 的 `applyTheme` 每次都会调，见
     * {@link NativeBridge#barsTheme}）。
     *
     * <p>只在**变了**的时候写盘：applyTheme 是启动、切页、系统换主题都会跑的，
     * 每次都 commit 一次没必要。颜色倒是每次都要重新套一遍 —— 系统换主题时
     * 档位可能没变（auto），但该取的那个颜色变了。
     */
    void setThemePref(String pref) {
        String p = ("dark".equals(pref) || "light".equals(pref)) ? pref : "auto";
        if (!p.equals(themePref)) {
            themePref = p;
            try {
                getSharedPreferences(PREF_BARS, MODE_PRIVATE).edit()
                        .putString(KEY_THEME, p).apply();
            } catch (Throwable t) {
                // 存不上只是下次冷启动会闪一下，不影响这次显示
            }
        }
        applySystemBars();
        if (web != null) web.setBackgroundColor(bgColor());
    }

    /** 状态栏跟着明暗模式走。硬写一个色的话，深色模式下顶上会挂一条亮白。 */
    private void applySystemBars() {
        Window w = getWindow();
        boolean dark = uiDark();
        if (Build.VERSION.SDK_INT >= 21) {
            // 🔴 取 app.css 的 --bg / --card（浅 #edf6ff / #fff，深 #0b1322 / #16223a）。
            //    2026-11-27 之前这里是 #0f1013 / #191b20 那套**中性炭灰**，
            //    而页面深色是**墨蓝**（#0b1322）—— 两者拼在一起，状态栏和页面之间
            //    有一道能看出来的接缝，图标区看着像「上面的另一个应用」。
            //    ⚠️ 深色还有第二层要求：页面的天色第一站也必须是 --bg（见 app.css
            //    里深色 `--sky` 的第一站），否则接缝从「色相不对」变成「同一色相里
            //    差 40 级」，一样看得出来。
            w.setStatusBarColor(Color.parseColor(dark ? "#0b1322" : "#edf6ff"));
            w.setNavigationBarColor(Color.parseColor(dark ? "#16223a" : "#ffffff"));
        }
        if (Build.VERSION.SDK_INT >= 23) {
            // 「浅色状态栏」= 深色图标。系统 API 里名字是反的，容易搞混。
            View dv = w.getDecorView();
            int flags = dv.getSystemUiVisibility();
            if (dark) flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            else flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            dv.setSystemUiVisibility(flags);
        }
    }

    /** WebView 还没画出第一帧时露出来的底。和 app.css 的 bg 同色（同 colors.xml）。 */
    private int bgColor() {
        return Color.parseColor(uiDark() ? "#0b1322" : "#edf6ff");
    }

    private static String mimeOf(String path) {
        String p = path.toLowerCase();
        if (p.endsWith(".html") || p.endsWith(".htm")) return "text/html";
        if (p.endsWith(".js")) return "application/javascript";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".json") || p.endsWith(".webmanifest")) return "application/json";
        return "application/octet-stream";
    }

    /** 文本类要给 charset，否则中文会变乱码（尤其 js/css）。 */
    private static String charsetOf(String path) {
        String m = mimeOf(path);
        if (m.startsWith("text/") || m.equals("application/javascript") || m.equals("application/json")) {
            return "utf-8";
        }
        return null;
    }

    @Override
    protected void onResume() {
        super.onResume();
        alive = true;
        // 打开 App 顺手补做（2026-12-01，见 Auto.kick）。
        // 🔴 为什么挂在这里而不是 onCreate：onCreate 只在冷启动来一次，用户
        //    把 App 留在后台、隔两小时再切回来（最常见的使用方式）根本没走到。
        //   🔴 判断、冷却、开关全在 kick 里：这里只叫一声，别在外面再判一遍
        //      （两处判断迟早会不一样，而症状是「有时候不跑」）。
        //   🔴 2026-12-02 起它不再起前台服务了（不走通知栏，见 QuietRun）；
        //      「Android 12+ 只许前台应用起服务」那一条对它已经不适用，
        //      onResume 仍然是对的挂载点 —— 切回来才算「打开」。
        try {
            Auto.kick(this);
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onPause() {
        alive = false;
        // 读卡模式开着时，**所有**标签都会被我们接走。人已经切走了还挂着，
        // 他下一次贴支付宝那一下就会被我们吞掉，而且他不知道为什么没反应。
        if (nfc != null) nfc.pause();
        super.onPause();
    }

    /**
     * 退到后台时把 WebView 那份 4 MB 指标文件删掉。
     *
     * <p>🔴 为什么不在启动时删就够了：实测「new WebView 之前删掉」之后，
     * 10 秒左右 WebView 会把它重新造出来（t+5s 不在、t+10s 又是 4,194,304 字节）。
     * 只在启动时清，等于每次开 App 白删一遍，用户去设置里看还是 4.8 MB。
     *
     * <p>放在 onStop 而不是 onPause：onPause 之后马上回来（比如弹了个系统框）
     * 也会走一遍，没必要；onStop 才是「真的离开了」。
     *
     * <p>删掉之后 Chromium 还 mmap 着它，空间要等进程退出才真的还回去 ——
     * 而用户划掉 App / 系统回收进程，正是「不用了」的那一刻。
     */
    @Override
    protected void onStop() {
        super.onStop();
        try {
            Store.trimBlinkMetrics(this);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onConfigurationChanged(Configuration cfg) {
        super.onConfigurationChanged(cfg);
        applySystemBars();
        web.setBackgroundColor(bgColor());
        // 网页那边也要跟着换。App 里 `prefers-color-scheme` 永远报 light、
        // 而且系统切换时不会发任何事件 ⇒ 不喊这一声，用户切了深色要等下次
        // 冷启动才跟上（页面还是全白，只有状态栏变黑了，看着像坏了）。
        // 用 evaluateJavascript 而不是 reload：重载会把课表滚动位置、输入框内容全丢掉。
        try {
            web.evaluateJavascript(
                    "typeof hytThemeSync === 'function' && hytThemeSync()", null);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 返回键先交给网页处理：关浮层 → 回课表 → 才真退出。
     *
     * 网页那边 window.appBack() 返回 true 表示「我处理了」。
     * 用 evaluateJavascript 拿返回值是异步的，所以这里只能同步等一下 ——
     * 但这是个纯 JS 表达式，几毫秒就回来了，不会卡。
     * targetSdk 33 且没开 enableOnBackInvokedCallback，onBackPressed 仍然有效。
     */
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        web.evaluateJavascript("(window.appBack && window.appBack()) ? '1' : '0'",
                new android.webkit.ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String v) {
                        if (!"\"1\"".equals(v)) finish();
                    }
                });
    }
}
