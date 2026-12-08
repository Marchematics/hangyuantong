package com.hobson.hangyuantong;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 后台真正干活的那一段：起一个看不见的网页，跑完回调。0.50.0 v5 加。
 *
 * ================================================================
 * 为什么是「起一个看不见的网页」而不是用 Java 重写一遍
 * ================================================================
 * 「查学习通」和「做积分任务」的代码全在 `native.js` / `app.js` 里：
 * 认 cookie、算签名、判断哪条任务还能做几次、连续两次失败就停……
 * 随便抄错一条，表现都是「后台跑出来的结果和界面上不一样」，而且不报错。
 * 所以后台点的是**同一份页面**（`index.html?bg=1`），只是不进正常启动流程
 * （见 app.js 末尾那段）。
 *
 * 代价是这几分钟要多占一份内存，跑完 WebView 销毁，平时一点都不占。
 *
 * ================================================================
 * 🔴 2026-11-28：从 AutoJob 里拆出来（v18）
 * ================================================================
 * 同一个「跑一轮」现在有**两个发起方**：
 *   · 系统按点叫醒的 {@link AutoJob}（JobService，不需要常驻通知）；
 *   · 用户点「现在试一次」的 {@link AutoNow}（前台服务，立刻跑、带进行中通知）。
 * 两边的网页生命周期完全一样，只有「谁发起、跑完通知谁说」不同。
 * 抄成两份的话，改了一边忘了另一边，症状是「手动能查、自动不行」，
 * 而那种不对称最难查 —— 所以这里只管「跑」，结果交给 {@link Sink}。
 *
 * ================================================================
 * 🔴 这个 WebView 不挂在任何窗口上
 * ================================================================
 * 不需要画，只需要 JS 和网络。不 attach 就不渲染，省电省内存；
 * 也因此不能做依赖布局的事（量元素宽高），后台这几个任务本来也不需要。
 *
 * 🔴 也正因为不 attach，**不能**用 `WebView.post*` 来定时 ——
 *    没人 attach 过的 View 只会把 Runnable 塞进 `mRunQueue`，永不执行，
 *    而且 `postDelayed` 还返回 true（见 NativeBridge.wake 的注释）。
 *    这里的定时一律走 `Handler(Looper.getMainLooper())`。
 *
 * ================================================================
 * 🔴 超时必须自己管
 * ================================================================
 * 网页卡住（网络半死不活）时没人会来叫停，这一轮就会一直占着 ——
 * 系统 10 分钟一到连进程一起杀，表现成「后台有时候跑一半就没了」。
 * 所以每个任务都配硬超时，到点无论如何都收工，并把「这次没跑完」记下来。
 */
final class BgRun {

    /** 跑一轮的出口。两个方法都在主线程被调用。 */
    interface Sink {
        /** 有结论了（成功、失败、超时都走这里）。**只会来一次**。 */
        void done(String note, String json);

        /** 扫描进度（第几门 / 共几门）。可以不来，也可以重复来同一个数。 */
        void tick(int i, int n);
    }

    /** 查学习通要逐个班级扫，课多的账号 2~3 分钟很正常。
     *  🔴 2026-11-09 从 150 秒放到 300 秒：原来卡在这里，用户看到的是
     *     「上次没查成：这次没查完（等了太久）」，而学习通那边其实查得好好的。
     *  🔴 2026-11-16 又从 300 秒放到 480 秒：等待改为原生定时器之后
     *     （见 NativeBridge.wake）一轮全扫约 2 分钟，但课多的账号（40 门）
     *     加上被平台限速的那几分钟，300 秒仍然贴线。8 分钟在系统 10 分钟
     *     上限之内，留出了余量。 */
    static final long TIMEOUT_CX = 480_000L;
    /** 积分任务封顶 9 分钟：系统的任务时限大约就是这么久。
     *  跑不完不要紧 —— 每成功一次就落一笔，明天接着来。 */
    static final long TIMEOUT_WT = 9 * 60_000L;

    private final Context ctx;
    private final boolean cx;
    private final Sink sink;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private WebView web;
    /** 桥要留住：收工时叫它 halt()，把没到点的唤醒撤掉。 */
    private NativeBridge nb;
    private boolean finished = false;
    /** 网页报回来的扫描进度（第几门 / 共几门）。超时那一句要拿它说话。 */
    private int progI = 0;
    private int progN = 0;
    /** 这一轮是什么时候开始的（超时那份上报要写「等了多久」）。 */
    private final long t0 = System.currentTimeMillis();

    BgRun(Context c, boolean cx, Sink sink) {
        this.ctx = c;
        this.cx = cx;
        this.sink = sink;
    }

    int progI() {
        return progI;
    }

    int progN() {
        return progN;
    }

    /**
     * 每 1.2 秒**推一步**，再问一句「跑到哪一步了」。
     *
     * 🔴 为什么要 Java 来问，而不是让网页自己循环（2026-11-09）：
     *    这个 WebView 不挂在任何窗口上，Chromium 把它当「隐藏页面」，
     *    `setTimeout` 先被节流到 1 秒/次，隐藏久了变 1 分钟/次。
     *    原来网页里是「睡 1.5 秒 → 查一次」，结果 140 秒里只查了几次，
     *    扫描明明还活着却被判超时 —— 用户说的「后台经常没法成功检查」。
     *    `evaluateJavascript` 不走定时器，页面藏起来照样立刻执行。
     *
     * 🔴 这两件事必须一起做（2026-11-11 补）。
     *    原来这里只调 `bgState()`（纯查询），推进全靠网页自己那个
     *    `setInterval` —— 那个定时器在隐藏页面里被节流到 1 分钟一次，
     *    一轮扫描几十步就是几十分钟，必然撞 5 分钟上限。
     *    `evaluateJavascript` 不走定时器，页面藏起来照样立刻执行。
     *
     * 🔴 间隔从 2.5 秒收到 1.2 秒：一步一个请求，一百步原本要 250 秒，
     *    贴着 300 秒的超时线。收到 1.2 秒之后是 120 秒，留足余量。
     *    `bgStep()` 自己有 busy 锁，调密了也不会并发。
     */
    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (finished || web == null) return;
            try {
                web.evaluateJavascript(
                    "(function(){try{if(window.bgStep)window.bgStep();}catch(e){}" +
                    "return (window.bgState&&window.bgState())||'';})()",
                        new android.webkit.ValueCallback<String>() {
                            @Override
                            public void onReceiveValue(String value) {
                                if (finished) return;
                                String s = unquote(value);
                                if (s == null || s.isEmpty()) return;
                                try {
                                    JSONObject o = new JSONObject(s);
                                    // 进度：网页那边把「扫到第几门」一起交回来了
                                    // （见 app.js 的 bgState）。超时那一句要用它。
                                    progI = o.optInt("i", progI);
                                    progN = o.optInt("n", progN);
                                    try {
                                        sink.tick(progI, progN);
                                    } catch (Throwable ignored) {
                                    }
                                    // ok 是 null ⇒ 还在跑；有值（true/false）才算这一轮有结论。
                                    if (!o.isNull("ok")) finish("", s);
                                } catch (Throwable ignored) {
                                }
                            }
                        });
            } catch (Throwable ignored) {
            }
            ui.postDelayed(this, 1200L);
        }
    };

    /** evaluateJavascript 把字符串又套了一层 JSON 引号，这里拆回来。 */
    private static String unquote(String v) {
        if (v == null) return null;
        if (v.equals("null")) return null;
        try {
            return new org.json.JSONArray("[" + v + "]").optString(0, "");
        } catch (Throwable t) {
            return null;
        }
    }

    private final Runnable timeout = new Runnable() {
        @Override
        public void run() {
            if (finished) return;
            // 「这次没查完（等了太久），下一轮再试」—— 2026-11-13 用户嫌面板上
            // 一整行说半天。这句话会拼在「学习通上次查是 3 分钟前，」后面，
            // 前缀里已经有「上次」了，这里再说一遍「这次」就是两个时间点打架。
            // 🔴 2026-11-16：把**扫到第几门**带上。用户报了十几遍「后台检查还是
            //    不行」，而我们每次只有一句「等太久」—— 是压根没动、还是差最后
            //    两门，这两种要改的地方完全相反。39/40 就是超时太短，
            //    0/40 才是卡住（那时它自己会说卡在哪一步）。
            String why;
            if (cx) {
                why = progN > 0
                    ? ("没查完 " + progI + "/" + progN)
                    : "没查完（等太久）";
            } else {
                why = "没跑完（等太久）";
            }
            finish(why, null);
        }
    };

    /** 起页面，开始这一轮。 */
    @SuppressLint("SetJavaScriptEnabled")
    void start() {
        try {
            web = new WebView(ctx);
            web.setBackgroundColor(Color.TRANSPARENT);
            // 后台这一张是**没人看**的：告诉 Chromium「它的渲染不重要，随时可以
            // 回收」，它就不会和前台抢 GPU/合成线程（API 26 起才有，老机器跳过）。
            // 🔴 只影响渲染优先级，不影响 JS 执行 —— 扫描照跑，别以为这会把它停掉。
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true);
            }
            WebSettings s = web.getSettings();
            s.setJavaScriptEnabled(true);
            // 🔴 必须开：账号、缓存、上次扫到的结果全在 localStorage 里，
            //    和前台那个 WebView 是同一份。不开的话后台看到一片空白，
            //    表现是「后台说没登录，可明明登录着」。
            s.setDomStorageEnabled(true);
            s.setCacheMode(WebSettings.LOAD_DEFAULT);
            s.setUserAgentString(s.getUserAgentString() + MainActivity.UA_TAG);
            s.setAllowFileAccess(false);
            s.setAllowContentAccess(false);

            nb = new NativeBridge(web);
            web.addJavascriptInterface(nb, "Android");
            web.addJavascriptInterface(new Bridge(), "AndroidBg");

            web.setWebViewClient(new WebViewClient() {
                @Override
                public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                    if (!"app.local".equals(req.getUrl().getHost())) return null;
                    String path = req.getUrl().getPath();
                    if (path == null || path.equals("/")) path = "/index.html";
                    try {
                        InputStream in = ctx.getAssets().open("web" + path);
                        return new WebResourceResponse(mimeOf(path), charsetOf(path), in);
                    } catch (IOException e) {
                        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
                            null, new ByteArrayInputStream(("404 " + path).getBytes()));
                    }
                }

                @Override
                public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                    return !"app.local".equals(req.getUrl().getHost());
                }
            });

            ui.postDelayed(timeout, cx ? TIMEOUT_CX : TIMEOUT_WT);
            // 🔴 进度由**这里**推，不靠网页自己的 setTimeout（见下面 poll 的注释）。
            ui.postDelayed(poll, 1200L);
            // bg=1 让 app.js 跳过正常启动（不画界面、不查更新、不排提醒），
            // 只把这一件事做完就回调。
            web.loadUrl("https://app.local/index.html?bg=1&job=" + (cx ? "cx" : "wt"));
        } catch (Throwable t) {
            finish("后台页面起不来（" + t.getMessage() + "）", null);
        }
    }

    /** 收工：撤掉定时器、销毁网页。**不回调 sink**（发起方自己收尾时用）。 */
    void stop() {
        finished = true;
        try {
            ui.removeCallbacksAndMessages(null);
        } catch (Throwable ignored) {
        }
        destroy();
    }

    /** 网页那边跑完了（或超时）。**只会生效一次**。 */
    private void finish(final String note, final String json) {
        if (finished) return;
        finished = true;
        try {
            ui.removeCallbacksAndMessages(null);
        } catch (Throwable ignored) {
        }
        // 🔴 2026-11-28：`json == null` = 页面没交出结论（起不来 / 跑满超时）。
        //    这两种只有 Java 知道 —— 网页那边连一句话都没机会发。所以在这里
        //    传一份现场：哪一路、扫到第几、等了多久。用户再说「后台不行」，
        //    我们手上就不再只有一句转述。
        if (json == null) {
            long ms = System.currentTimeMillis() - t0;
            Diag.send(ctx, cx ? "cx" : "wt", String.valueOf(note),
                      "prog " + progI + "/" + progN + " · " + (ms / 1000) + "s");
        }
        destroy();
        // 先拆干净再叫发起方：那边可能立刻发通知、甚至停掉自己这个服务。
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    sink.done(note, json);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void destroy() {
        try {
            if (nb != null) {
                nb.halt();
                nb = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (web != null) {
                web.stopLoading();
                web.loadUrl("about:blank");
                web.destroy();
            }
        } catch (Throwable ignored) {
        }
        web = null;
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

    private static String charsetOf(String path) {
        String m = mimeOf(path);
        if (m.startsWith("text/") || m.equals("application/javascript")
                || m.equals("application/json")) {
            return "utf-8";
        }
        return null;
    }

    /** 网页跑完之后回调这里。
     *  🔴 JS 桥是在 WebView 自己的线程上调过来的，销毁 WebView 必须在主线程 ——
     *     所以先 post 一下，别在这里直接 finish。 */
    private final class Bridge {
        @android.webkit.JavascriptInterface
        public void done(final String json) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    finish("", json);
                }
            });
        }
    }
}
