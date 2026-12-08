package com.hobson.hangyuantong;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.Manifest;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.text.InputType;
import android.text.TextUtils;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JsResult;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceError;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * 「办事入口」点进去之后的那个窗口：App 内的 WebView，**带着门户的 cookie**。
 *
 * ================================================================
 * 为什么需要这个 Activity（而不是继续交给系统浏览器）
 * ================================================================
 * 门户的 19 个办事系统（请假、第二课堂、打印中心……）全走 CAS 统一登录。
 * CAS 的免登录靠一张叫 `CASTGC` 的 cookie —— 在 Python 那套代码里我管它叫
 * 「身份证」：门票（customsid / Authorization）过期了，拿身份证能换新的，
 * 不用再输密码。
 *
 * 问题在于：**身份证存在哪儿**。
 *
 *   - App 自己发请求走的是 HttpURLConnection，cookie 存在
 *     `java.net.CookieManager` 这个罐子里（MainActivity.onCreate 里 setDefault 的那个）。
 *   - WebView 有它自己的一套，叫 `android.webkit.CookieManager`。
 *
 * 这是两个完全独立的罐子，互相看不见。以前点办事入口是交给**系统浏览器**打开，
 * 那是第三个罐子 —— 所以每次都要重新登录。
 *
 * 这个 Activity 干的事就是：把第一个罐子里的 cookie 倒进第二个罐子，再开网页。
 * 倒过去之后，WebView 访问 xssq.zua.edu.cn 之类的站点时，CAS 能看见 CASTGC，
 * 直接发票据放行 —— 一次都不用再登。
 *
 * ================================================================
 * 三个容易踩的地方
 * ================================================================
 * 1. 🔴 **Domain 属性必须原样带上**。CASTGC 那种跨子域的 cookie，如果只按
 *    当前 host 当「仅此域名」写进去，`sfrz` 有了、`xssq` 没有，免登录就废了。
 * 2. 🔴 **setAcceptCookie(true) 要在 setCookie 之前调**，否则静默丢弃，
 *    不报错、网页照样弹登录页 —— 看起来像「CASTGC 过期了」。
 * 3. ⚠️ WebView 的罐子会落盘（同一个 App 下次启动还在）。所以「断开门户」
 *    必须连这个罐子一起清，否则 App 里显示「没连」，点进去却还是登录态。
 *    清理在 NativeBridge.clearCookiesFor 里做的。
 *
 * ================================================================
 * 回灌（2026-10-25 补上，原来这里是「已知缺口」）
 * ================================================================
 * 以前这里写着「**不回灌**：在 WebView 里重新登录拿到的 cookie 不会写回
 * java.net 那个罐子，所以『校园』页仍然会显示过期」。
 *
 * 那个缺口害了一个真 bug：用户点「打开学习通」→ 在 WebView 里登录 →
 * 回主界面点「重新检查」→ App 说「还没登录学习通」。
 * 两边都没错，错的是搬运只做了单向。
 *
 * 现在 `syncBackCookies()` 按 host 逐个问、逐条写回（理由和「为什么可以猜」
 * 都写在那个方法的注释里），并且 `persistBack()` 会把结果落盘。
 *
 * ================================================================
 * 0.17.3 补上的三件「点了没反应」（原来写在「已知缺口」里）
 * ================================================================
 * 这一版把公告正文、郑航百科、找回密码也从系统浏览器搬进来了，进来的流量
 * 变多，那三个坑就从「偶尔撞上」变成「迟早撞上」：
 *
 * 1. **文件上传**（`<input type=file>`）：原来没接 `onShowFileChooser`，
 *    请假单要传病历、报销要传发票，点了**什么都不发生**。现在接了。
 * 2. **下载链接**：原来没接 `DownloadListener`，公告附件（PDF/DOC）点了没反应。
 *    现在用系统 DownloadManager 下，**把 WebView 的 cookie 一起带上** ——
 *    要登录才能下的附件，交给系统浏览器是下不动的（那是第三个罐子）。
 * 3. **`window.open`**：WebView 默认 `setSupportMultipleWindows(false)`，
 *    有些办事系统（打印中心之类）用 window.open 开新窗口 ⇒ 点了没反应。
 *    现在把新窗口的地址接回这一个窗口。
 *
 * ⚠️ 这三条都只在真机上能验，电脑上跑不了 —— 别拿「代码里写着」当「真机上行」。
 */
public class WebActivity extends Activity {

    public static final String EXTRA_URL = "url";
    public static final String EXTRA_TITLE = "title";
    /** false = 这个地址本来就不用登录（公告正文、百科）⇒ 别弹「登录已过期」。
     *  缺省 true，保持老行为：老版本 JS 只传两个参数，那时候只用来开办事系统。 */
    public static final String EXTRA_WARN = "warn";

    /**
     * 这个窗口是为什么开的（0.54.0 v34）。
     *
     * 现在只有一个值：{@link #GOAL_EAMS} —— 「用户在这里自己登录教务系统」。
     * 带了这个 extra，窗口在**认到教务首页那一刻自己关掉**，并把结果回给
     * 主界面（`onActivityResult`），主界面再叫页面接着同步。
     *
     * <p>🔴 为什么不做成「让用户在网页里点完、自己按返回」：按返回是两种结果
     * （登上了 / 放弃了）而界面分不出来，只能一律当成功去重试一次 ——
     * 没登上时用户看到的是「又在转圈」，比不提供兜底更让人糊涂。
     */
    public static final String EXTRA_GOAL = "goal";
    public static final String GOAL_EAMS = "eams";

    private static final int REQ_FILE = 1001;
    /** 网页要定位时那次系统权限申请（见 onGeolocationPermissionsShowPrompt）。 */
    private static final int REQ_GEO = 1002;

    /** 正在等用户点「允许定位」的那条网页请求。
     *  页面一次只会问一次，但保险起见还是只留最新一条 —— 旧的那条回调
     *  已经失效，再 invoke 会抛。 */
    private String geoOrigin = null;
    private GeolocationPermissions.Callback geoCb = null;

    /** 这个窗口是不是「让用户自己登录教务系统」那条兜底路（见 EXTRA_GOAL）。
     *  做成字段而不是 onCreate 的局部变量：`onPageFinished` 那个匿名类要读它，
     *  而局部变量在后面被赋值过就**不是 effectively final**，编译直接不过。 */
    private boolean goalEams = false;

    /**
     * 「整页装进屏幕」的那段脚本（2026-10-28，用户截图：「打开时的比例很奇怪」）。
     *
     * ================================================================
     * 病根：办事系统写的是「响应式」，画的却是桌面版
     * ================================================================
     * 请假管理那一页（截图 1440×3168，≈411dp）是这样的：
     *
     *   `<meta name=viewport content="width=device-width">`  ← 说自己响应式
     *   但里面是 `width:1200px` 的桌面布局                  ← 实际不是
     *
     * 于是 WebView 老老实实按 411dp 布局，页面却要 1200px 宽 ⇒
     * **右边三分之二被切掉**（截图里右栏只剩一条 40px 的缝，「暂无申请」竖着排）。
     * 而 `setUseWideViewPort(true)` / `setLoadWithOverviewMode(true)` 在这时候
     * 帮不上忙：那两个开关管的是「页面**没有** viewport 声明」的情况，
     * 页面自己声明了 `width=device-width`，WebView 就按它说的来。
     *
     * ================================================================
     * 做法：在页面内缩，**一个网络请求都不发**
     * ================================================================
     * 三层兜底，一层比一层更「只是视觉」：
     *   ① `body.style.zoom` → ② `html.style.zoom` → ③ `body.style.transform`
     *
     * 🔴 **`meta viewport` 那条路已经拆了**（2026-10-28）。原来是「把 viewport
     *    改成 `width=1200`，让浏览器自己整页缩放」。实测（`_lab/_m2.py`）：
     *    运行时改 `meta[name=viewport]` **不会重新布局** —— 红点还在 x=24，
     *    页面照样被切；可它把 `documentElement.clientWidth` 改成了 1200，
     *    于是所有宽度读数全部失真（`body.scrollWidth` 从 1200 变成 3504）。
     *    一个「看着生效了、其实没效果、还毁掉测量」的步骤，删掉比留着好。
     *
     * 🔴 **`setInitialScale` + `reload()` 那条路也拆了**（同一天，更严重）。
     *    CAS 的票是一次性的：reload = 拿用过的票再敲一次门 ⇒ 被拒 ⇒ 跳登录
     *    ⇒ 又跳回来 ⇒ **重定向环**。用户看到的正是「整页白屏、进度条反复横跳、
     *    2.4 MB/s 一直跑」。⇒ 页面适配只能做不改导航的动作。
     *
     * 三条纪律：
     *   1. **只在横向溢出时动**。`w0 <= vw*1.12` 直接 return —— CAS 登录页、
     *      公告正文、学习通都是正常响应式的，动了就是帮倒忙（把能看清的页面缩小）。
     *   2. **同一页只动一次**（`data-hyt-fit`）。`onPageFinished` 不是「每页一次」，
     *      CAS 换票和内部 302 都会让它再响，不防就会越缩越小。
     *   3. **不锁缩放**：缩小之后字会很小，双指放大是主要的补偿手段，不能禁。
     *
     * 配套探针：`_lab/out/check_webview_fit.py` —— 它把这段脚本**原文**抠出来，
     * 在 Playwright 的移动视口里跑两遍：桌面版页面必须被装进屏幕，
     * 响应式页面必须**一个字节都没被改**。
     */
    static final String FIT_JS =
            "(function(){try{"
            + "var d=document.documentElement,b=document.body||d;"
            // 🔴 同一页只动一次。`onPageFinished` 不是「每页一次」——
            //    CAS 换票、系统内部 302 都会让它再响一次。
            //    缩过之后 `d.scrollWidth` 已经是 411，`w0<=vis*1.12` 本来就会提前
            //    return；这个标记是**第二道闸**：万一某一层没改布局（比如 transform
            //    那条 `overflowX=hidden` 生效后 scrollWidth 被夹住），别再来一遍。
            + "if(d.getAttribute('data-hyt-fit'))return;"
            // 🔴 「屏幕有多宽」必须用 visualViewport.width，不能用 window.innerWidth。
            //    后者在「内容比屏幕宽」的时候会**跟着内容一起变大**（实测：
            //    411dp 的视口里，一个 1200px 的页面量出来 innerWidth=1200），
            //    拿它当分母就永远判成「装得下」，于是这段代码一次都不会生效 ——
            //    而且不报错。第一版就是这么写的，探针 [2] 三条全红才看出来。
            + "var vv=window.visualViewport||null;"
            + "var vis=(vv&&vv.width)||d.clientWidth||0;"
            // 🔴🔴 2026-10-29：两道「别叠乘」的守卫。这一天量出来的东西：
            //    教务首页 body{min-width:1260px} 且没有 viewport meta ⇒ WebView
            //    按 980 排版、overview 压到 0.49；这段代码再 zoom 0.38 ⇒ 字 2.4dp。
            //    对照组（同一页、只让浏览器缩）字 4.95dp，差 4 倍 —— 而
            //    「糊成一团」正是用户连着 8 次说的「比例还是很奇怪」。
            //
            //    ① 浏览器已经缩过了（visualViewport.scale < 1）⇒ 它已经替我们
            //       把整页塞进屏幕了，这里再缩一次就是叠乘，只会更小。
            + "if(vv&&vv.scale&&Math.abs(vv.scale-1)>0.05)return;"
            //    ② 页面自己能横向滚 ⇒ 交给浏览器原生滚动，不要接管。
            //       只有 `overflow-x:hidden`（滚不动、超出部分直接被裁掉）
            //       那种页面才值得用 zoom 救 —— 救的时候字会变小，但
            //       「小」总比「被裁掉看不见」强。
            + "var oh=getComputedStyle(d).overflowX,ob=getComputedStyle(b).overflowX;"
            + "var hiddenX=(oh==='hidden'||oh==='clip'||ob==='hidden'||ob==='clip');"
            + "if(!hiddenX)return;"
            // ① 要不要动：这里用 max(d,b) —— **改动之前**两个数都是真的
            //    （body 报它自己坐标系里的宽度，html 报视口滚动宽度）。
            //    取 max 是为了连「html 写了 overflow-x:hidden」那种页面也认出来。
            + "var w0=Math.max(d.scrollWidth||0,b.scrollWidth||0);"
            // 装得下就别动：响应式页面（登录页、公告）走这条
            + "if(!vis||!w0||w0<=vis*1.12)return;"
            // 决定要动了，先记账 —— 记在**改之前**，失败了也不重试
            // （宁可少缩一次，也别越缩越小）。
            + "d.setAttribute('data-hyt-fit','1');"
            + "var k=Math.max(vis/w0,0.2);"
            // ② 动了之后「装下了没有」：**只看 documentElement.scrollWidth**。
            //    ⚠️ 这把尺子和上面的 w0 不是同一把，别合并：
            //       - `body.scrollWidth` 在 body 被 zoom 之后**仍然是 1200**
            //         （它自己坐标系里的宽度）⇒ 拿它判永远「没装下」；
            //       - `body.getBoundingClientRect().width` 在**缩放前**就已经是
            //         411（body 是块级元素，宽度=视口；1200 宽的是它的子元素）
            //         ⇒ 拿它判永远「装下了」，底下两层一次都不会跑；
            //       - 只有 `documentElement.scrollWidth` 跟着缩放变（1200 → 411）。
            //    2026-10-28 我用的是前两个取 max ⇒ 永远判失败 ⇒ 0.19.1 里每次
            //    `onPageFinished` 都去 reload ⇒ **无限重载、进度条反复横跳**。
            + "function ok(){return (d.scrollWidth||0)<=vis*1.05;}"
            // 三层兜底，一层比一层更「只是视觉」：
            + "b.style.zoom=k;if(ok())return;"                    // ① body
            + "b.style.zoom='';d.style.zoom=k;if(ok())return;"    // ② html（不能同时留着，会叠乘）
            // ③ transform：纯视觉缩放，不改布局，更不触发任何加载。
            //    🔴 这里**不是** `setInitialScale`+`reload()`：CAS 的票是一次性的，
            //       reload = 拿用过的票再敲一次门 ⇒ 被拒 ⇒ 跳登录 ⇒ 又跳回来 ⇒ 环。
            + "d.style.zoom='';"
            + "b.style.transformOrigin='0 0';"
            + "b.style.transform='scale('+k+')';"
            + "b.style.width=Math.round(w0)+'px';"
            + "d.style.overflowX='hidden';"
            + "var hh=0;try{hh=b.scrollHeight;}catch(e6){}"
            + "if(hh>0)d.style.height=Math.round(hh*k)+'px';"
            + "}catch(e){}})()";

    /** 自检：跑完 `FIT_JS` 约 450ms 后读一次，回答「到底装下了没有」。
     *
     *  🔴 为什么非要自检：`FIT_JS` 的每一条路都可能**静默失效** ——
     *    改 `meta viewport` 在多数 WebView 上不会重新布局，`zoom` 在老内核上
     *    赋值不报错也不生效。JS 侧看不出来，只能从外面量。
     *
     *  🔴🔴 用哪个数当判据，是这个功能里最容易错的一步，而且错了不报错：
     *    - `documentElement.scrollWidth`：**会**跟着 zoom 变（1200 → 411）⇒ 用它；
     *    - `body.scrollWidth`：**永远**是 1200（body 自己坐标系里的宽度）⇒ 用它会
     *      得出「怎么缩都没用」；
     *    - `body.getBoundingClientRect().width`：缩放前就已经是 411 ⇒ 用它会得出
     *      「一缩就好」，假的。
     *    2026-10-28 我用的正是前两个取 `Math.max` ⇒ 永远判失败 ⇒ 0.19.1 里
     *    每次 `onPageFinished` 都去 `reload()` ⇒ **无限重载、进度条反复横跳**。
     *
     *  返回 JSON 字符串（`evaluateJavascript` 会把整串再包一层引号，Java 侧要解两次）。 */
    static final String FIT_CHECK_JS =
            "(function(){try{"
            + "var d=document.documentElement,b=document.body||d;"
            + "var vv=window.visualViewport||null;"
            + "var vis=(vv&&vv.width)||d.clientWidth||0;"
            // 🔴 只认 `documentElement.scrollWidth`（它是唯一跟着缩放变的那个，
            //    1200 → 411）。理由和「另外两个为什么不能用」写在 `FIT_JS` 的 ok() 那里。
            + "var w=d.scrollWidth||0;"
            + "var z=String((d.style&&d.style.zoom)||(b.style&&b.style.zoom)||'');"
            + "var tf=String((b.style&&b.style.transform)||'');"
            // UA 里带着 WebView 的 Chrome 版本 —— 判断「是不是内核太老」的唯一硬证据。
            // 只留 Chrome/xxx 那一段，整串太长，塞不进 toast。
            + "var ua=String(navigator.userAgent||'');"
            + "var cm=/Chrome\\/(\\d+)/.exec(ua);"
            + "var ver=cm?cm[1]:(/Version\\/(\\d+)/.exec(ua)||[0,'?'])[1];"
            + "return JSON.stringify({vis:Math.round(vis),w:Math.round(w),"
            + "zoom:z,tf:tf,fit:!!d.getAttribute('data-hyt-fit'),chrome:ver,"
            + "ok:(vis>0&&w>0&&w<=vis*1.05)});"
            + "}catch(e){return JSON.stringify({err:String(e&&e.message||e)});}})()";

    /** 页面里那根「左栏」收没收起来。
     *
     *  ================================================================
     *  为什么需要它（2026-10-28，用户第 7 次说「比例还是很奇怪」）
     *  ================================================================
     *  三张截图（19:20 手机版两张、19:58 电脑版一张）里，左右分栏的边界
     *  **逐像素相同**（1020 / 1068 / 1392）。也就是说换 UA、换排版宽度，
     *  这个 70.8% / 29.2% 一点没动 —— 结论只有一个：**那根左栏是按百分比写的**，
     *  换多宽的视口它都占七成。这也解释了 0.20.0 的「电脑版」为什么白做。
     *
     *  百分比左栏没法靠「加宽视口」救，只能动 DOM：把左栏收起来，
     *  内容区就拿到整条宽度。这条路对固定 px、flex、table 三种写法都成立。
     *
     *  🔴 但动别人的 DOM 是危险的，所以这里有两道闸 + 一道自检：
     *     ① 左栏必须占版面 58%~92%（再宽就不是「左栏」，是整页）；
     *     ② 内容区必须**已经被挤扁**（≤45%）—— 本来就好好的页面不碰；
     *     ③ 收完必须真的变宽 1.15 倍以上，否则**原样还回去**。
     *  三道全过才动手。任一道不过就什么都不做（并记 `data-hyt-side=0`，
     *  同一个文档只试一次，别反复量）。
     *
     *  ⚠️ 量尺寸一律用 `offsetWidth/offsetHeight/offsetLeft`，不用
     *     `getBoundingClientRect()` —— 判据 [9] 钉着「适配逻辑里不许出现
     *     getBoundingClientRect」，那条是因为拿 body 的 rect 当尺子是错的
     *     （见 FIT_CHECK_JS 上面那张表）。这里量的是别的元素的盒子，
     *     但既然 offset* 够用，就别去碰那条红线。
     */
    static final String SIDE_JS =
            "(function(){try{"
            + "var d=document.documentElement,b=document.body;"
            + "if(!d||!b)return 'skip';"
            // 🔴🔴 只认 '1'（已收），**绝不记 '0'（没有左栏）**。
            //    0.21.0 记了 '0'，结果这一版对办事系统完全没用 —— 那是个 SPA：
            //    `onPageFinished` 那一刻 body 里只有一张 page-loader.gif
            //    （实测 8 个元素），扫不到左栏 ⇒ 记 '0' ⇒ 等 index.js（9.4 MB）
            //    把界面画出来，这个文档已经「结案」了，永远不再看。
            //    「现在没扫到」和「这页没有」是两件事（红线 58）。
            + "if(d.getAttribute('data-hyt-side')==='1'){"
            + "var s0=window.__hytSide;"
            // 收着的那个节点还在 ⇒ 真的收好了，可以跳过
            + "if(s0&&d.contains(s0))return 'collapsed';"
            // SPA 换路由会整片重建 DOM，之前收起来的节点已经不在了 ⇒ 重新判。
            // 顺手把「上一次看到的元素数」清零：新页面的元素数可能跟旧页面
            // 巧合相同，那样会被误判成「已经稳定」，跳过等待直接扫 —— 扫出来
            // 也对，但就失去了「等它画完」的保护。
            + "d.removeAttribute('data-hyt-side');window.__hytN=0;}"
            + "var lw=d.clientWidth||0,vh=window.innerHeight||0;"
            + "if(!lw||!vh)return 'skip';"
            + "var all=b.getElementsByTagName('*'),cand=[],i,el;"
            // 🔴🔴 2026-10-29 性能修复。原来每 600ms 就 `for` 一遍全部元素，
            //    每个元素读 3 个 `offset*` —— 读这些属性会**强制同步重排**，
            //    3000 个元素就是 3000 次重排、几十毫秒。20 次重试 = 12 秒里
            //    一直在打断主线程 ⇒ 用户说的「校园页面打开都非常缓慢」。
            //
            //    改法：**先只读 `all.length`（几乎零成本），元素数还在变就直接
            //    返回 'pending'，根本不做全量扫描。** 界面画完了元素数自然稳定，
            //    那时候扫一次就够了。
            //    「元素数稳定」也是比「数够不够 40 个」更准的「画完了没」判据：
            //    SPA 空壳稳定在 8 个元素上，等 index.js 画完才会变。
            + "var n=all.length;"
            + "if(n!==window.__hytN){window.__hytN=n;return 'pending';}"
            // 稳定但只有零星几个元素 ⇒ 还是空壳（实测 page-loader 阶段 8 个）
            + "if(n<8)return 'pending';"
            // 超大页面设上限：扫前 4000 个足够覆盖任何正常布局，
            // 再多的部分是长列表，左栏不可能藏在第 5000 个上
            + "var lim=n>4000?4000:n;"
            + "for(i=0;i<lim;i++){"
            + "el=all[i];"
            + "if(el.offsetWidth<lw*0.58||el.offsetWidth>lw*0.92)continue;"
            + "if(el.offsetHeight<vh*0.45)continue;"
            + "if(el.offsetLeft>12)continue;"
            + "cand.push(el);}"
            // 到这里说明元素数已经稳定（界面画完了）⇒ 扫不到就是真的没有。
            // ⚠️ 不再用「元素数够不够 40」来判 —— 那个阈值只能猜「画完了没」，
            //    而「元素数稳定」是直接观察到的事实。
            + "if(!cand.length)return 'none';"
            // 只留最外层：内层那个是左栏里的菜单列表，收它没用
            + "var outer=[],j,p,nest;"
            + "for(j=0;j<cand.length;j++){"
            + "p=cand[j].parentElement;nest=false;"
            + "while(p&&p!==b){if(cand.indexOf(p)>=0){nest=true;break;}p=p.parentElement;}"
            + "if(!nest)outer.push(cand[j]);}"
            + "if(!outer.length)return 'none';"
            + "var side=outer[0],main=side.nextElementSibling;"
            + "if(!main)return 'none';"
            // 闸②：内容区没被挤扁就别动它
            + "if(main.offsetWidth>lw*0.45)return 'none';"
            + "var w0=main.offsetWidth;"
            + "window.__hytSide=side;window.__hytMain=main;"
            // 先把内容区原来的内联样式存下来 —— 自检不过时要一字不差地还回去
            + "main.__hytW=main.style.width;main.__hytM=main.style.marginLeft;"
            + "main.__hytF=main.style.flex;main.__hytN=main.style.minWidth;"
            + "side.style.display='none';"
            + "main.style.width='100%';main.style.marginLeft='0';"
            + "main.style.flex='1 1 auto';main.style.minWidth='0';"
            + "var w1=main.offsetWidth;"
            // 收成功了。顺手把 `FIT_JS` 的记账清掉 —— 万一这页先前已经按
            // 「收之前」的宽度缩过一次，那个缩放是偏小的（页面比现在窄），
            // 不清掉的话重新适配会被 `data-hyt-fit` 拦下，字就一直偏小。
            + "if(w1>w0*1.15){d.setAttribute('data-hyt-side','1');"
            + "d.removeAttribute('data-hyt-fit');return 'collapsed';}"
            // 闸③：没变宽 ⇒ 这条布局不吃「收左栏」这一招，原样还回去
            + "side.style.display='';main.style.width=main.__hytW;"
            + "main.style.marginLeft=main.__hytM;main.style.flex=main.__hytF;"
            + "main.style.minWidth=main.__hytN;"
            + "window.__hytSide=null;window.__hytMain=null;"
            + "return 'none';"
            + "}catch(e){return 'err';}})()";

    /** 把左栏调出来（用户点「菜单」）。顺带把内容区的宽度还回去 ——
     *  只把左栏显示出来、内容区还写着 `width:100%` 的话，两块会叠在一起。 */
    static final String SIDE_SHOW_JS =
            "(function(){try{"
            + "var s=window.__hytSide,m=window.__hytMain;"
            + "if(!s)return 'none';"
            + "s.style.display='';"
            + "if(m){m.style.width=m.__hytW||'';m.style.marginLeft=m.__hytM||'';"
            + "m.style.flex=m.__hytF||'';m.style.minWidth=m.__hytN||'';}"
            + "return 'shown';}catch(e){return 'err';}})()";

    /** 再收起来（用户点「收栏」）。 */
    static final String SIDE_HIDE_JS =
            "(function(){try{"
            + "var s=window.__hytSide,m=window.__hytMain;"
            + "if(!s)return 'none';"
            + "s.style.display='none';"
            + "if(m){m.__hytW=m.style.width;m.__hytM=m.style.marginLeft;"
            + "m.__hytF=m.style.flex;m.__hytN=m.style.minWidth;"
            + "m.style.width='100%';m.style.marginLeft='0';"
            + "m.style.flex='1 1 auto';m.style.minWidth='0';}"
            + "return 'hidden';}catch(e){return 'err';}})()";

    /**
     * 夜间模式：整页反色 + 回转色相，图片/视频再反一次拿回原色。
     *
     * 「反色 + 180° 色相」是移动端浏览器十几年来的通行做法：不用认识页面的
     * 任何样式，白底变黑底、黑字变白字，而蓝色链接仍然是蓝色。
     * 🔴 只挂 `<style>`，不碰任何元素属性 —— 退出时 `remove()` 就干净了。
     * 🔴 用 id 判重：`onPageFinished` 会补一次，换页时若已存在就跳过，
     *    否则连点几次会在 `<head>` 里叠好几份同样的规则。
     */
    static final String NIGHT_ON_JS =
            "(function(){try{"
            + "var h=document.documentElement;"
            // 🔴 主开关走**行内样式**，不走 `<style>`：有些站（含学校几个新站）
            //    带 `Content-Security-Policy: style-src 'self'`，插进去的 `<style>`
            //    会被直接丢掉 —— 表现是「点了夜间，页面一动不动」，而且控制台
            //    只有一行 CSP 报警，用户永远看不到。行内 `style` 属性是 JS 设的，
            //    CSP 不管。
            + "h.style.filter='invert(1) hue-rotate(180deg)';"
            // 🔴 底色写**白**，不能写深色。这一层的 invert 会把自己声明的背景色
            //    也反一遍 —— 写深色，反出来是一片浅灰，而字（原来黑的）反成白色
            //    ⇒ 白字压浅灰，几乎看不见（2026-11-18 真机截图踩到的）。
            + "h.style.background='#fff';"
            + "if(document.getElementById('hyt-night'))return 'on';"
            + "var s=document.createElement('style');s.id='hyt-night';"
            + "s.textContent='img,video,canvas,svg{filter:invert(1) hue-rotate(180deg) !important}';"
            + "try{(document.head||h).appendChild(s)}catch(e){}"
            + "return 'on';}catch(e){return 'err';}})()";

    static final String NIGHT_OFF_JS =
            "(function(){try{var h=document.documentElement;"
            + "h.style.filter='';h.style.background='';"
            + "var e=document.getElementById('hyt-night');if(e)e.remove();"
            + "return 'off';}catch(x){return 'err';}})()";

    private WebView web;
    private View backBtn;
    /** 顶栏标题下面那行小字：当前页的地址（2026-11-29）。
     *
     *  <p>用户原话：「在 APP 里打开网页界面时，可以在标题底下显示链接，用小字，
     *  不耽误阅读，不影响用户注意力」—— 学校好几个系统都叫「办事大厅」之类的
     *  名字，光看标题分不出自己在哪个站点、点进去的是哪一页。
     *
     *  <p>🔴 只显示 **主机名 + 路径**，不带 query：# 后面的和 `?token=...` 这类
     *  东西既超长又可能带票据，摆在屏幕上没有任何好处。
     *  <p>🔴 拿不到就不显示（`View.GONE`），不留一行空的把标题挤上去。
     */
    private TextView urlView;
    private ProgressBar prog;
    /** 网页里 `<input type=file>` 点了之后，结果要回到这里。**必须且只能回调一次**，
     *  否则那个 file input 会一直挂在「选择中」，用户再点也没用。 */
    private ValueCallback<Uri[]> fileCb;
    /** 这次往 WebView 罐子里写了几条 cookie、拿哪个地址去验「写进去了」。
     *  见 `loadWhenCookiesReady`：`setCookie` 不保证返回时已生效，
     *  所以要靠「读回来」确认，而不是睡一觉赌它写完。 */
    private int injectedCount = 0;
    private String injectedProbe = "";
    /** 已经弹过「适配失败」提示的 URL。
     *
     *  🔴 这里**故意没有** `fitReloaded` 那种「兜底重载」状态 —— 见 `checkFit`
     *     上面那段：reload 在 CAS 保护下的页面里是毒药，会打成重定向环。
     */
    private String fitWarnedUrl = "";

    /** 顶栏右侧的「刷新」。 */
    private View refreshBtn;
    /** 顶栏最右的「⋮」。
     *
     *  「收起侧栏」和「电脑版」原来是两颗**常驻文字按钮**，2026-11-14 收进这里。
     *  它们都是「页面排版坏了才用一次」的工具，却和刷新一样占着顶栏 ——
     *  360dp 的屏上四个文字按钮一挤，标题只剩三四个字（用户原话：
     *  「顶部的UI也美化一下，现在的就是纯文字，很丑」）。
     *
     *  🔴 菜单项的字在**打开时**现算，不存副本：以前两个 TextView 各记一份
     *     状态，`updateModeLabel` 和 `updateSideLabel` 得跟着每一处调用点走，
     *     漏一处就显示反了（比如侧栏已经收起来，按钮还写着「收栏」）。 */
    private View moreBtn;
    /** 左栏当前是不是被收起来了（决定按钮写「菜单」还是「收栏」）。 */
    private boolean sideHidden = false;
    /** 「收左栏」重试的代数：每次 `onPageFinished` +1。
     *
     *  🔴 为什么需要它：办事系统（学生信息管理、请假、打印中心…）是 **SPA**，
     *     `onPageFinished` 触发时 body 里只有一张 `page-loader.gif`，
     *     真正的界面要等 `index.js`（实测 9.4 MB）跑起来才画出来。
     *     所以「扫一次」必然扫空 —— 必须等一会儿再看（见 `trySide`）。
     *     用户中途跳到下一页时，上一页排队的重试要**自己停**，
     *     否则它会在新页面上接着扫，把新页面也收掉。
     */
    private int sideGen = 0;
    /** 「左栏太宽已经收起来」这句提示只弹一次。每次加载都弹会烦死人，
     *  但一次都不弹的话，用户会以为学校的页面少了半边。 */
    private boolean sideToastShown = false;
    /** 电脑版模式：桌面 UA + 桌面排版，**不跑 `FIT_JS`**（理由见 `applyMode`）。 */
    private boolean desktopMode = false;
    /** 进这个窗口时的手机 UA。切回手机版要用**它**，不能拿当前 UA 去改
     *  —— 那样来回切几次，UA 后面会叠一长串版本标记。 */
    private String mobileUA = "";
    /** 进窗口时那个地址。默认模式、以及「按站点记住用户的选择」都按它算 ——
     *  站内跳转不改变这个值（在教务里翻了十页，仍然算「教务」）。 */
    private String startUrl = "";
    /**
     * 进来时地址里 `#` 后面那段（不含 `#`），比如 `/sm-holiday/student/index`。
     * 空 = 这个地址没有 hash 路由，一句都不用管。
     *
     * ================================================================
     * 为什么需要它（2026-11-20 用户：「点请假进入的界面还是不对」）
     * ================================================================
     * 学工那套（`xssq.zua.edu.cn/ydxg`）是 hash 路由的 SPA，而 **`#` 后面的
     * 东西浏览器根本不发给服务器**。实测（`_lab/out/_v36_leave_probe.py`）
     * 打开 `.../ydxg/#/sm-holiday/student/index`，服务器只收到 `/ydxg/`，
     * 然后 shiro 把它 302 到：
     *
     *     https://sfrz.zua.edu.cn/lyuapServer/login?service=
     *         https://xssq.zua.edu.cn/ydxg/shiro-cas?p1=1d78a8ac-...
     *
     * `service` 里**没有 hash**。所以不管是「没登录走一遍 CAS」还是
     * 「登录着但 shiro 仍要过一道票据旁路」，回到 `/ydxg/` 时 hash 都是空的
     * ⇒ SPA 落默认首页/工作台。用户点「请假」，看到的是首页。
     *
     * 光把地址给对没用，得在**回到那一页之后**把 hash 补回去 —— 见
     * {@link #restoreHash}。这是唯一一处「我们比页面自己更清楚用户想去哪」。
     */
    private String startHash = "";
    /** 补 hash 补过几次。上限 4 次：防止「补了又被 302 打掉」来回拉锯。 */
    private int hashTry = 0;
    /** 用户在这一页上动过手指没有。
     *
     * <p>2026-11-21 加的。`restoreHash` 原来判断「人是不是自己翻走了」看的是
     * **hash 长什么样**（非空 `/` 就当成人的选择），可 SPA 自己也会把空 hash
     * 换成默认首页 —— 两种「hash 变了」长得一模一样，分不出来。结果：
     *
     *   1. 人点请假 → 302 吃掉 hash → 我们的第一发补上 → 100ms 后 SPA 挂载、
     *      按自己启动时的空 hash 又 replace 回 `#/workplace`；
     *   2. 550ms 的第二发看到 hash 是 `/workplace`（非空），以为是**人**翻走的，
     *      收手 —— 人停在主页。
     *
     * 而「登录过但这次刚连上门户」正好是唯一会走完 302 的一次（下一回罐子里
     * 有票，不再 302），所以症状是「第一次进主页、第二次才对」。
     *
     * <p>现在改用**人的动作**当判据：手指没碰过屏幕，hash 怎么变都是 SPA 干的，
     * 该补就补；碰过之后就不再拽他（那时他真在看别的东西）。
     */
    private boolean userTouched = false;
    /** 最后**加载完**的那个地址。只在渲染进程被杀之后用得上 ——
     *  那一刻 `web.getUrl()` 已经不可靠，得靠这份把用户放回原地。 */
    private String lastUrl = "";

    // ------------------------------------------------ 打不开时重试（2026-11-21）
    /** 这次加载是「绕过缓存」的（工具箱里的「刷新」置上，加载完清掉）。 */
    private boolean noCacheOnce = false;

    /**
     * 打不开时的重试阶梯（毫秒）。
     *
     * <p>为什么要**三次、而且间隔越来越长**（2026-11-21 量出来的）：
     * 郑航百科（{@code wiki.zua.fan}）挂在阿里云 ESA 上，7 个边缘节点里每个都有
     * 一成到两成概率在 TLS 握手时**直接 RST**（实测 7 节点 × 8 次，最好 8/8、
     * 最差 6/8；浏览器一页要并发五六条连接，所以整页一次打开只有 70%）。
     * 这种断开是随机的，跟这台手机没关系 —— 重试一次就把概率压到 91%，
     * 三次 97%。而系统 WebView 碰到一次就停在英文错误页，用户在 Via 和本应用里
     * 看到的就是「一直打不开」，QQ 浏览器因为自己会重试才显得「它行」。
     *
     * <p>间隔递增是有用的：Chromium 对**失败**的地址不缓存，重试会重新解析，
     * 有机会落到另一个节点；连着猛敲反而会撞上边缘的频次限制（实测同一节点
     * 0.15 秒一次地打，RST 会从一成涨到八九成）。
     */
    private static final int[] RETRY_MS = { 1500, 4000, 9000 };
    /** 这一轮已经重试到第几步（0 = 还没试过）。 */
    private int retryN = 0;
    /** 这一轮是给哪个地址重试的（换地址就重新计数）。 */
    private String retryUrl = "";
    /** 这一轮最后一次失败的时间（太久之前的不算一轮）。 */
    private long retryAt = 0;
    /** 排队中的那次重试（换页 / 成功 / 用户手动刷新都要撤掉它）。 */
    private Runnable retryTask = null;
    /** 这一次加载失败了（onPageFinished 据此不把错误层收掉）。 */
    private boolean loadFailed = false;

    /**
     * wiki 是不是改走「自带请求层」了（见 {@link WikiFetch}）。
     *
     * <p>起因是 2026-11-21 在真机上量出来的事实：这个网络**按域名**掐
     * `wiki.zua.fan`（10 个边缘 IP 全试、HTTP 和 HTTPS 都试，全是 Connection reset），
     * 但同一个 IP 换成别的 SNI 就通、换成大写 {@code WIKI.ZUA.FAN} 也通。
     * 这种情况下重试是白重试 —— 所以第一次撞上就直接翻到这一层，不再走重试阶梯。
     *
     * <p>**静态**：同一个进程里所有网页窗口共用这一个判断。用户如果在外面换了
     * 网络（比如连上 Wi-Fi），这个值会一直留着，代价只是 wiki 多绕一层自己发的
     * 请求（慢一点，但内容一样），不会出错 —— 比每次重开都先失败一遍好。
     */
    private static boolean wikiBypass = false;
    /** 打不开时盖在网页上的那一层（见 buildErrBox）。 */
    private View errBox = null;
    private TextView errHint = null;
    private TextView errAgain = null;

    /** 顶栏要用的两个颜色（浅色/深色两套在 onCreate 里定，值照抄 app.css）。 */
    private int colSub = 0xff5a6b85;
    private int colAccent = 0xff2f6bee;
    /** 进窗口那一刻的「浅色/深色」。用来判断后来系统主题是不是被换了 ——
     *  清单里写了 `uiMode` 就等于「**不重建**，你自己处理」。 */
    private int uiModeAt = 0;

    // ------------------------------------------------ 工具箱（2026-11-18）
    /**
     * 顶栏「⋮」左边那颗工具箱，以及它拉下来的那块面板。
     *
     * ================================================================
     * 为什么是「自己实现一堆工具」而不是真装浏览器扩展
     * ================================================================
     * 用户问：「咱们APP是套壳浏览器，那是不是也能加浏览器插件，比如导出为PDF」。
     * 结论是**不能直接装**：Chromium 的扩展体系（`chrome-extension://`、`manifest.json`、
     * 后台页、content script）只有完整版 Chrome 有；Android 的 `WebView` 是嵌进别人
     * App 里的渲染组件，**没有扩展加载入口**，也没有 `chrome.runtime`。
     * 想在 WebView 里跑油猴脚本，得自己实现一个注入引擎（EinkBro / Median 都是这么干的），
     * 那是另一个产品的量级。
     *
     * 但「插件」真正值钱的是**能力**，不是那个 `.crx` 包装。下面这七件事都是
     * 成熟浏览器（Via / EinkBro / Chrome）的常驻能力，全都不需要扩展：
     *
     *   导出 PDF   —— `PrintManager` + `WebView.createPrintDocumentAdapter()`（系统打印里有「另存为 PDF」）
     *   页内查找   —— `findAllAsync` / `findNext`
     *   字号       —— `WebSettings.setTextZoom`
     *   夜间       —— 注入一段 `filter: invert()` 的 CSS
     *   复制链接   —— `ClipboardManager`
     *   外部打开   —— `ACTION_VIEW`（页面在 WebView 里坏掉时的逃生口）
     *   阅读模式   —— 注入一段挑正文的 JS（公告 / 新闻用得上）
     *
     * 🔴 为什么这些**不放**进「⋮」：那个菜单里现在是两个「给坏页面擦屁股」的
     *    开关（收侧栏 / 电脑版），日常根本不用。而这里是七件日常会用的东西 ——
     *    混在一起，用户每次都得在一堆里挑。所以单开一颗图标 + 一块面板。
     */
    private View toolBtn;
    /** 面板底下那层半透明遮罩：点了就收起，也顺手挡住「面板开着还能点网页」。 */
    private View toolScrim;
    /** 从顶栏底下滑下来的面板本体。 */
    private LinearLayout toolPanel;
    private boolean toolOpen = false;
    /** 面板已经量过高了（用来算「从多高滑下来」）。高度随字号变，每次开都重量。 */
    private int toolPanelH = 0;

    /** 页内查找那一条（也是浮层，不上推页面 —— 上推会让整页重排，正找着字就跑了）。 */
    private LinearLayout findBar;
    private EditText findInput;
    private TextView findCount;
    /** 当前页找到几处 / 正在第几处。`findAllAsync` 是异步的，回调里才拿得到。 */
    private int findTotal = 0, findIndex = 0;
    /** 这一轮查询有没有「自动跳过第一处」。见 FindListener 里那段说明。 */
    private boolean findJumped = false;

    /** 夜间模式开着没有。**不落盘**：它是「这一刻看着舒不舒服」，
     *  不是「这个站以后都要这样」—— 记到下次进来，用户会忘了自己开过，
     *  然后以为是网页坏了。 */
    private boolean nightOn = false;
    /** 字号档位下标（见 `TEXT_ZOOMS`）。这个**要**落盘：调大字号的人，
     *  下次进来还得再调一遍就太烦了。 */
    private int zoomStep = 0;
    private static final int[] TEXT_ZOOMS = { 100, 115, 130, 150 };
    private static final String PREF_ZOOM = "textZoomStep";

    /** 最近几次「开始加载」的地址（和时刻），用来认重定向环。见 `noteLoad`。 */
    private final java.util.ArrayList<String> loadTrail = new java.util.ArrayList<String>();
    private final java.util.ArrayList<Long> loadTimes = new java.util.ArrayList<Long>();
    /** 已经因为「在原地打转」中断过的地址 —— 别反复弹同一个框。 */
    private String loopBrokenFor = "";

    /** 电脑版用的 UA。抄一个普通 Windows Chrome，**不带 Mobile / Android** ——
     *  学校那几个系统（教务、请假、学生信息）就是靠这个决定给不给桌面排版。 */
    private static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    /** 记住用户手动选过的模式。`-1` = 没选过（按页面类型给默认值），0 = 手机版，1 = 电脑版。 */
    private static final String PREF = "hyt_web";
    private static final String PREF_MODE = "mode";

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        String url = "";
        String title = "";
        boolean warn = true;
        Intent it = getIntent();
        if (it != null) {
            String u = it.getStringExtra(EXTRA_URL);
            String t = it.getStringExtra(EXTRA_TITLE);
            if (u != null) url = u.trim();
            if (t != null) title = t.trim();
            // 没带这个 extra 时 getBooleanExtra 回 false，所以默认值要写 true
            warn = it.getBooleanExtra(EXTRA_WARN, true);
            goalEams = GOAL_EAMS.equals(it.getStringExtra(EXTRA_GOAL));
        }
        // 只放行 http/https。别的 scheme（file: / intent: / javascript:）一律不接 ——
        // 这个 Activity 的入口是「门户返回的一串 URL」，那串东西不是我们能控制的。
        if (!(url.startsWith("http://") || url.startsWith("https://"))) {
            finish();
            return;
        }

        startUrl = url;
        lastUrl = url;
        // `#` 后面那段（不含 #）。学工那套是 hash 路由，进去会被 shiro 的
        // 一次 302 把 hash 打掉，回来得靠这个补（见 startHash 的注释）。
        int hashAt = url.indexOf('#');
        startHash = hashAt < 0 ? "" : url.substring(hashAt + 1);
        uiModeAt = getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;

        boolean dark = isDark();
        // 🔴 这五个颜色**照抄 app.css**（浅色 :root / html[data-theme="dark"]），
        //    不是我们自己配的一套。2026-11-27 之前这里是另一套中性灰
        //    （#f4f5f7 / #14161a / #5f646d / #e8eaee），和网页只差一点点，
        //    可标题、查找条、工具箱就压在同一块屏幕上 —— 差一点点就是
        //    「上面是另一个 App」。强调色更明显：原生一直用 Apple 蓝 #007aff，
        //    而页面 2026-11-01 起是 #2f6bee（偏紫），同一屏两个蓝。
        //    判据 check_native_palette.py 逐项和 app.css 对。
        int cBg = Color.parseColor(dark ? "#0b1322" : "#edf6ff");
        int cCard = Color.parseColor(dark ? "#16223a" : "#ffffff");
        int cText = Color.parseColor(dark ? "#f2f6ff" : "#0e1522");
        // 🔴 2026-12-02 对齐 app.css 的深色 --sub：原来这里写 #97a9c2，
        //    网页早就改成 #a7bbd4 了（判据 check_native_palette 一直红着这一条）。
        //    顶栏那排字比页面正文的次要色暗一档，深色底下读着发灰。
        int cSub = Color.parseColor(dark ? "#a7bbd4" : "#5a6b85");
        // --line 在两套里都是半透明白/黑（.10），压在卡面上等于这两个实色。
        int cLine = Color.parseColor(dark ? "#2d384e" : "#e7e8e9");
        colSub = cSub;
        // 一个强调色，只上两处（DESIGN.md 第 2 条）。这里用在「电脑版已开启」
        // 这一个控件上 —— 不然用户看不出当前是哪种模式。
        colAccent = Color.parseColor(dark ? "#5a8cff" : "#2f6bee");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(cBg);

        // ---------------- 顶栏：返回箭头 + 标题 + 刷新 + ⋮ ----------------
        // 为什么自己搭一条而不是用 ActionBar：整个 App 没引 appcompat，
        // 主题是 NoActionBar。为了这一条顶栏去引一整个支持库不值得。
        //
        // 2026-11-14（0.52.3 v6）用户：「在 APP 里打开网页时，顶部的 UI 也美化
        // 一下，现在的就是纯文字，很丑」。
        // 原来是一排四个纯文字按钮（关闭 / 菜单 / 电脑版 / 刷新），360dp 屏上
        // 光按钮就吃掉 200dp 上下，标题被挤成三四个字。现在：
        //   · 返回用箭头 —— 这个符号人人认识，不必写「关闭」两个字；
        //   · 「收起侧栏」「电脑版」是给坏页面擦屁股的工具，一年用不了几次，
        //     收进 ⋮；标题这才有地方站。
        int barH = dp(48);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(cCard);
        bar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, barH));

        backBtn = new Glyph(this, Glyph.BACK, cText);
        backBtn.setContentDescription("返回");
        // 48dp 宽 × 48dp 高，远超 44dp 的触控下限
        backBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(48), barH));
        backBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 和硬件返回键同一个行为，别让两条路走出两种结果
                goBackOrClose();
            }
        });
        bar.addView(backBtn);

        // 返回箭头右边那颗叉：一次关掉整个网页窗口。
        // 为什么要它：办事系统里从列表点进详情再点进表单，返回要一层层退；
        // 用户想「我不看了」的时候，连点七八下才出得去（而且中途容易点错）。
        // 2026-11-17 用户原话：「返回图标右边再放个关闭按键，图标为叉」。
        View closeBtn = new Glyph(this, Glyph.CLOSE, cSub);
        closeBtn.setContentDescription("关闭");
        closeBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(40), barH));
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(closeBtn);

        // 标题 + 地址（2026-11-29）：一个竖排的小栏，标题 17 在上面，
        // 地址 10 在下面。原来这里只有一个 TextView，标题占满整条。
        // 48dp 够装：17sp 那行约 23dp、10sp 那行约 14dp，加一起 37dp。
        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setGravity(Gravity.CENTER_VERTICAL);
        titleCol.setPadding(dp(4), 0, dp(8), 0);
        titleCol.setLayoutParams(new LinearLayout.LayoutParams(0, barH, 1f));

        TextView tv = new TextView(this);
        tv.setText(title.isEmpty() ? "学校应用" : title);
        tv.setTextSize(17);
        tv.setTextColor(cText);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setGravity(Gravity.CENTER_VERTICAL);
        tv.setPadding(0, 0, 0, 0);
        titleCol.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        urlView = new TextView(this);
        urlView.setTextSize(10);
        urlView.setTextColor(cSub);
        urlView.setSingleLine(true);
        urlView.setEllipsize(TextUtils.TruncateAt.END);
        urlView.setPadding(0, 0, 0, 0);
        urlView.setVisibility(View.GONE);     // 还没加载出页面：不留空行
        titleCol.addView(urlView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        bar.addView(titleCol);
        // 进来时手上就有地址（Intent 带的那个），先摆上；页面加载完再换成真实的
        showUrl(url);

        // ---------------- 顶栏右侧：刷新 + 更多 ----------------
        // 用户 2026-10-28 要的：教务那几页「比例很奇怪」—— 左边导航撑满屏、
        // 右边内容被挤成一条竖排文字的缝。三张截图量下来，换 UA、换排版宽度
        // 分栏边界**一个像素都没动** ⇒ 那根左栏是按百分比写的，加宽视口没用。
        // 只能动 DOM 把它收起来（`SIDE_JS`），这就是 ⋮ 里的「收起侧栏」。
        refreshBtn = new Glyph(this, Glyph.REFRESH, cSub);
        refreshBtn.setContentDescription("刷新");
        refreshBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(44), barH));
        refreshBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 人主动刷新 = 重开一轮：把「没连上」那层先收掉、计数清零，
                // 不然它会一直盖在刚加载出来的页面上（那一层比网页更靠上）。
                hideErr();
                resetRetry();
                loadFailed = false;
                refreshPage();
            }
        });
        bar.addView(refreshBtn);

        // 工具箱：⋮ 左边一颗。用户 2026-11-18 原话：「打开网页时右上角三个点左边
        // 加个工具箱图标，点击后在顶部出现个类似抽屉的界面，里面是浏览器工具」。
        // 放在刷新和 ⋮ 之间 —— 右起依次是「日常（工具）→ 偶尔（刷新）→ 修页面（⋮）」。
        toolBtn = new Glyph(this, Glyph.TOOL, cText);
        toolBtn.setContentDescription("工具箱");
        toolBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(44), barH));
        toolBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleTools();
            }
        });
        bar.addView(toolBtn);

        moreBtn = new Glyph(this, Glyph.MORE, cText);
        moreBtn.setContentDescription("更多");
        moreBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(44), barH));
        moreBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showOverflow(v);
            }
        });
        bar.addView(moreBtn);
        root.addView(bar);

        // 1px 分隔线。卡片靠边框分层、不用投影，这是 DESIGN.md 的第 2 条。
        View line = new View(this);
        line.setBackgroundColor(cLine);
        line.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        root.addView(line);

        // ---------------- 细进度条 ----------------
        // 学校服务器有时候要等三四秒，没有这条线的话用户不知道是在加载还是点坏了。
        prog = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        prog.setIndeterminate(false);
        prog.setMax(100);
        prog.setProgress(0);
        prog.setVisibility(View.GONE);
        prog.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(2)));
        root.addView(prog);

        // ---------------- WebView ----------------
        web = new WebView(this);
        // 🔴 背景色**固定白**，不跟我们的深色主题走（2026-11-18 真机撞到的）。
        //    原来写的是 `cBg`（深色主题下 #0f1013）。可学校的站一个都没设
        //    body 背景（computed 是 `rgba(0,0,0,0)`），字是黑的 ⇒ 系统切深色后
        //    变成**黑字压 #0f1013**，正文几乎读不出来（截图 th_dark2.png）。
        //    这一层是「页面还没画出东西时露出来的底」，只能按**页面**的假设给：
        //    绝大多数站假设白底。想深色读网页用工具箱里的「夜间模式」。
        web.setBackgroundColor(Color.WHITE);
        // 记「人碰过这一页没有」——`restoreHash` 靠它区分「SPA 自己跳默认首页」
        // 和「人自己翻走了」（见 `userTouched` 那段）。
        // 🔴 返回 false：**不消费**事件，网页该怎么滚怎么滚、该怎么点怎么点。
        web.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (e != null && e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    userTouched = true;
                }
                return false;
            }
        });
        // 🔴 2026-11-18 起这一层套了个 FrameLayout：工具箱面板和页内查找条都是
        //    **浮在网页上**的。原来直接把 web 塞进竖向 LinearLayout，想浮一层
        //    就只能让它占掉真正的高度（页面被上推、正在看的字会跳走）。
        web.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // 不少办事系统把 token 放 localStorage
        s.setDatabaseEnabled(true);
        s.setUseWideViewPort(true);            // 这是别人的站，别替它决定缩放
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);       // 不要那两个丑按钮，双指缩放就够
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setSaveFormData(false);
        // window.open 要能接住，见下面的 onCreateWindow。
        // 🔴 默认是 false，而且**失效时一声不响**：页面里 `window.open(...)`
        //    什么都不做，用户看到的就是「这个按钮点了没反应」。
        s.setSupportMultipleWindows(true);
        // 网页定位（请销假填「当前所在地」、活动签到）。默认虽然是开的，
        // 但个别 ROM 的 WebView 实现会关掉它 —— 显式打开不吃亏。
        // 真正决定「能不能拿到点」的是 onGeolocationPermissionsShowPrompt。
        s.setGeolocationEnabled(true);
        // 学校有些站还是 http，里面又引了 https 的资源，或者反过来。
        // 用 COMPATIBILITY 而不是 NEVER_ALLOW：后者会让这些页面白屏。
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setUserAgentString(s.getUserAgentString() + MainActivity.UA_TAG);
        // 🔴 别让系统替这些站「自动转深色」（2026-11-18 真机截图撞到的）。
        //    targetSdk 33 + Android 13 起，WebView 会跟着系统深色模式对**所有**
        //    站点套一层算法反色。学校的站一个都没做 `prefers-color-scheme`，
        //    结果是一半深一半浅：example.com 上实测正文变成深灰压深灰，
        //    **几乎读不出字**；表格式页面更糟（边框消失、白底图片变成黑块）。
        //    这里关掉 —— 页面保持它本来的样子，顶栏跟着系统走。想深色读网页
        //    用工具箱里的「夜间模式」（那是我们自己控制的 invert，图片会转回来）。
        //    API 33 有新名字，29~32 只有废弃的 setForceDark；两条都要守版本，
        //    否则在 6.x/7.x 上会 NoSuchMethodError。
        if (Build.VERSION.SDK_INT >= 33) {
            s.setAlgorithmicDarkeningAllowed(false);
        } else if (Build.VERSION.SDK_INT >= 29) {
            s.setForceDark(WebSettings.FORCE_DARK_OFF);
        }
        // 手机版 UA 留一份：切模式时用它改回来（理由见 mobileUA 的注释）。
        mobileUA = s.getUserAgentString();
        // 默认给哪种模式：
        //   - 用户手动选过 ⇒ 听用户的（`PREF_MODE`，-1 表示没选过）；
        //   - 没选过 ⇒ 「要登录的办事系统」给**电脑版**（教务/请假/学生信息
        //     本来就是桌面布局，手机版下右栏被挤成一条缝）；
        //     学习通和公开站（公告正文、百科，`warn == false`）给**手机版**
        //     —— 它们本来就是给手机做的，硬上桌面版只会字更小。
        int saved = getSharedPreferences(PREF, MODE_PRIVATE).getInt(prefModeKey(url), -1);
        applyMode(saved == 1 || (saved == -1 && defaultDesktop(url)), false);

        // 🔴 顺序不能反：先开、再灌。反了的话 setCookie 静默丢弃，
        //    表现是「网页照样弹登录页」，看起来像身份证过期。
        CookieManager wc = CookieManager.getInstance();
        wc.setAcceptCookie(true);
        wc.setAcceptThirdPartyCookies(web, true);
        boolean hasId = injectCookies(wc, url);
        if (!hasId && warn) {
            // 没有登录态 ⇒ 进去要重新登一次。提前说，别让人以为是 App 坏了。
            // 🔴 只在 `warn` 时才说。以前不管打开什么都提示一句，那会儿这个窗口
            //    只用来开办事系统，所以没露馅。现在公告正文（www/jwc/tuanwei
            //    这些**公开**新闻站）和郑航百科（wiki.zua.fan）也走这里了，
            //    对它们说「登录已过期」就是假消息 —— 用户会以为看个公告还得
            //    重连门户，然后白跑一趟。
            // 🔴 文案要分家：学习通和学习门户是两套账号，说错了比不说更糟 ——
            //    用户会跑去重登门户，而真正要重登的是学习通。
            Toast.makeText(this, isChaoxing(url)
                            ? "学习通登录已过期，进去要重新登一次"
                            : "门户登录已过期，进去要重新登一次",
                    Toast.LENGTH_LONG).show();
        }

        web.setWebViewClient(new WebViewClient() {
            /**
             * 渲染进程被系统回收 —— 必须接管，否则**整个 App 会被连坐杀掉**。
             *
             * <p>🔴 2026-11-18 体检发现的缺口（`MainActivity` 同一处）。系统内存
             * 吃紧时 LMK 会直接杀掉 WebView 的渲染进程；客户端不接管的话，
             * 框架会把宿主进程一起杀掉 ⇒ 用户看到「用着用着突然闪退」，
             * logcat 里只有一行 `Render process gone`，没有 Java 异常。
             *
             * <p>这里比主界面多做一步：把**当前这一页**写回 intent 再重建，
             * 用户回到原来那一页，而不是被弹回「去缴费」的首页。表单里填了
             * 一半的东西找不回来（进程都死了），但至少不是白走一趟。
             *
             * <p>⚠️ 这个回调 API 26 才有，见 `MainActivity` 同一处的说明。
             */
            @Override
            public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                try {
                    String u = lastUrl;
                    if (u != null && (u.startsWith("http://") || u.startsWith("https://"))) {
                        getIntent().putExtra(EXTRA_URL, u);
                    }
                } catch (Throwable ignored) { }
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
            public void onPageStarted(WebView v, String u, Bitmap fav) {
                prog.setVisibility(View.VISIBLE);
                prog.setProgress(0);
                // 新的一轮加载开始了：先当它没事，真失败会在 onReceivedError 里翻牌。
                // （失败那一版也会走到 onPageFinished，靠这个旗子区分「页面出来了」
                //  和「出来的是错误页」—— 不分的话错误层刚亮就被自己收掉。）
                loadFailed = false;
                noteLoad(v, u);
            }

            @Override
            public void onPageFinished(WebView v, String u) {
                prog.setVisibility(View.GONE);
                // 这一轮真的出来了 ⇒ 收掉「没连上」那一层，并把重试计数清零
                // （下一次打不开重新从 1.5 秒起步）。
                if (!loadFailed) {
                    hideErr();
                    resetRetry();
                }
                // 「刷新」那一次绕过了缓存，加载完就还回去 —— 一直 LOAD_NO_CACHE
                // 的话，接下来每张图、每个脚本都要重新下，流量白烧。
                if (noCacheOnce) {
                    noCacheOnce = false;
                    try { v.getSettings().setCacheMode(WebSettings.LOAD_DEFAULT); }
                    catch (Throwable ignored) { }
                }
                // 记下「真正加载完的那一页」。渲染进程被杀时 `web.getUrl()` 已经
                // 不可靠（进程都没了），只能靠这份把用户放回原地。
                if (u != null && (u.startsWith("http://") || u.startsWith("https://"))) {
                    lastUrl = u;
                }
                // 标题下面那行小字跟着这一页走（2026-11-29）。放在这里而不是
                // onPageStarted：重定向时 started 会来好几次，中间那些地址
                // 一闪而过，标题栏会像跑马灯一样抽。
                showUrl(lastUrl);
                // ① 先看左栏是不是占了七成（是就收起来，见 SIDE_JS）；
                // ② 手机版再按「收完之后」的宽度做整页适配（见 FIT_JS）。
                // 顺序不能反：`FIT_JS` 会按当下的宽度算缩放，先缩再收的话
                // 那个缩放是照「收之前」算的，收完页面变窄 ⇒ 字比该有的更小。
                // 所以 ② 挂在 ① 的回调里，不在这一行直接调（见 applySide）。
                // ⚠️ 放在 onPageFinished 而不是 onPageStarted：那时候还没有布局，
                //    量不到 offsetWidth / scrollWidth，会静默判成「不用管」。
                applySide(v);
                // 夜间模式是**注入**进去的，换一页就没了 ⇒ 每次加载完补一次。
                // 不补的话：开着夜间点了个链接，新页唰地变白，眼睛正好被闪一下。
                if (nightOn) {
                    try { v.evaluateJavascript(NIGHT_ON_JS, null); } catch (Throwable ignored) { }
                }
                // 网页自己 Set-Cookie 拿到的东西（比如 CAS 换出来的会话）要落盘，
                // 不然关掉窗口就丢了。
                try { CookieManager.getInstance().flush(); } catch (Throwable ignored) { }
                // 🔴 顺手搬回 java.net 罐子。用户在 WebView 里登录学习通、
                //    或者 CAS 在这里换了新票据，主界面都得能看见 ——
                //    否则「我明明登录了」和「还没登录」会同时成立。
                persistBack(u);
                // 学工那套是 hash 路由，进去被 shiro 的一次 302 把 `#/…` 打掉了
                // ⇒ 这里补回来，不然点「请假」看到的是首页（见 restoreHash）。
                restoreHash(v, u);
                // 🔴 补一次不够：SPA 挂载时用的是**它启动那一刻**的 location，
                //    我们都补完了它还会按空 hash 再 replace 一次默认路由 ——
                //    所以要在它挂载之后再补几次（`HASH_RETRY_MS`）。
                //    restoreHash 自己幂等（到位就 return / 人碰过屏幕就收手），
                //    多叫几次不会打转。
                final WebView hv = v;
                for (int i = 0; i < HASH_RETRY_MS.length; i++) {
                    try {
                        v.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                try { restoreHash(hv, hv.getUrl()); } catch (Throwable ignored) { }
                            }
                        }, HASH_RETRY_MS[i]);
                    } catch (Throwable ignored) { }
                }
                refreshBackLabel();
                // 网页登录兜底：一旦落进教务首页，就说明用户已经登上了 ——
                // 关窗口、把「成了」回给主界面（见 EXTRA_GOAL / onActivityResult）。
                // 放在 persistBack 之后：会话得先搬进 java.net 罐子，主界面接着
                // 同步时用的是那个罐子，搬晚一步就是「刚登上又说没登录」。
                if (goalEams && isEamsHome(u)) {
                    try { setResult(RESULT_OK); } catch (Throwable ignored) { }
                    finish();
                }
            }

            /**
             * 主框架加载失败（DNS 没解析、连接被重置、证书出错……）。
             *
             * <p>用户报的「zuawiki 有概率打不开，过几分钟刷新又好了」就是这一档：
             * 站点那几天在抽风，而 WebView 会把上一次那份缓存接着用，于是
             * 「刷新」看起来毫无变化。这里清一次磁盘缓存再加载一次 ——
             * 抽风本来就是几十秒的事，自己重试一次就过去了，比让人手动刷新强。
             *
             * <p>🔴 闸门：同一个地址 30 秒内只自愈一次，而且 `-3`（ERR_ABORTED，
             * 用户自己点了别的链接 / 被 302 打断）不算失败。少了这条闸门，
             * 站点真的挂掉时就会变成无限重载 —— 2026-10-28 在 `onPageFinished`
             * 里 reload 踩过一次，进度条来回横跳。
             */
            @Override
            public void onReceivedError(WebView v, WebResourceRequest req,
                                        WebResourceError err) {
                if (req == null || !req.isForMainFrame()) return;
                int code = (err == null) ? 0 : err.getErrorCode();
                // -3 是 Chromium 的 ERR_ABORTED（用户自己点了别的链接、或被 302
                // 打断）。那不是「打不开」，重试只会多一次请求。
                if (code == -3) return;
                String u = (req.getUrl() == null) ? "" : req.getUrl().toString();
                loadFailed = true;
                // wiki 撞上「连不上」就直接翻到自带请求层，不再走重试阶梯。
                //
                // 为什么不认错误码：`WebResourceError.getErrorCode()` 给的是
                // **WebView 自己的**那一套（-6 CONNECT / -11 SSL …），不是底层
                // 的 net_error（-101 ERR_CONNECTION_RESET）—— 想按 -101 判断
                // 永远对不上。而这个网络对 wiki 的封锁是「连哪个 IP 都 reset」，
                // 重试本来也救不回来（实测 10 个 IP × 2 次，20 次全挂），
                // 所以只要这个域名失败一次，就直接换那一层取。
                if (WikiFetch.owns(u) && !wikiBypass) {
                    wikiBypass = true;
                    loadFailed = false;
                    reloadNoCache();
                    return;
                }
                failOnce(u, true);
            }

            /**
             * wiki 走自带请求层时，所有资源都从这儿过（见 {@link WikiFetch}）。
             *
             * <p>这个方法在**后台线程**跑，可以阻塞 —— 所以里面直接建 TLS 没问题，
             * 但绝不能碰界面。
             *
             * <p>只有 {@link #wikiBypass} 打开、且地址确实属于 wiki 时才接管；
             * 其余一律返回 null，等于没这一层（别的站点一个字节都不经过这里）。
             */
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v,
                                                              WebResourceRequest req) {
                if (!wikiBypass || req == null || req.getUrl() == null) return null;
                if (!WikiFetch.owns(req.getUrl().toString())) return null;
                return WikiFetch.fetch(req);
            }

            /**
             * 证书不被信任（`onReceivedSslError` 的默认动作就是「取消」）。
             *
             * <p>这里**只换一层说明，不改成 proceed**：`handler.proceed()` 等于对
             * 所有站点关掉证书校验，那是拿整个应用的安全换一次能打开，不做。
             * 但默认的灰色英文错误页对这种情形一个字都没解释，用户只会以为
             * 「应用坏了」—— 所以换成我们自己那句，并退出自动重试（重试也不会好）。
             */
            @Override
            public void onReceivedSslError(WebView v, android.webkit.SslErrorHandler handler,
                                           SslError e) {
                handler.cancel();
                String u = (v == null || v.getUrl() == null) ? "" : v.getUrl();
                loadFailed = true;
                failOnce(u, false);
            }

            /**
             * 主框架回了 5xx（阿里云抽风时最常见的就是 502/504）。
             *
             * <p>这一档不算「加载失败」—— WebView 会把服务端那张错误页正常显示出来，
             * 用户看到的是「502 Bad Gateway」。等 800ms 再拉一次：抽风往往几十秒，
             * 一次重试经常就过去了。
             */
            @Override
            public void onReceivedHttpError(WebView v, WebResourceRequest req,
                                            WebResourceResponse resp) {
                if (req == null || !req.isForMainFrame() || resp == null) return;
                if (resp.getStatusCode() < 500) return;
                final String u = (req.getUrl() == null) ? "" : req.getUrl().toString();
                loadFailed = true;
                failOnce(u, true);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                return handleUrl(req.getUrl().toString());
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView v, int p) {
                prog.setProgress(p);
                if (p >= 100) prog.setVisibility(View.GONE);
            }

            /**
             * 页面要定位（2026-11-23）。
             *
             * 请销假填「当前所在地」、第二课堂活动按定位签到，走的都是浏览器的
             * `navigator.geolocation`。**不写这个回调，WebView 一律直接拒绝**，
             * 页面那边只看到 `PositionUnavailableError` —— 界面上就是一句
             * 「无法定位」，不报错、不提示，用户完全猜不到是 App 少了一条权限。
             *
             * 🔴 只在页面真的问的时候才申请系统权限。启动时就要定位的 App，
             *    用户会直接点「拒绝」，而且之后系统不再弹框 —— 一辈子用不了。
             * 🔴 允许之后 `retain=true`：同一个站再问就不再打扰。定位是
             *    「允许一次、这个网站一直能用」，每次弹一遍比不给还烦人。
             */
            @Override
            public void onGeolocationPermissionsShowPrompt(final String origin,
                                                          final GeolocationPermissions.Callback cb) {
                if (cb == null) return;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        // 🔴 「大致位置」也算给了（Android 12 起系统允许只勾这一档，
                        //    而且用户常常只给这一档）。只看 FINE 的话，这种人每次
                        //    进页面都会被再要一遍权限 —— 看着像「App 老是问」。
                        boolean ok = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                                == PackageManager.PERMISSION_GRANTED;
                        if (!ok) {
                            ok = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                                    == PackageManager.PERMISSION_GRANTED;
                        }
                        if (ok) {
                            cb.invoke(origin, true, true);
                            return;
                        }
                        // 一条没答完又来一条：旧的回调已经没人等，先了结掉。
                        if (geoCb != null) {
                            try { geoCb.invoke(geoOrigin, false, false); } catch (Throwable ignored) { }
                        }
                        geoOrigin = origin;
                        geoCb = cb;
                        try {
                            requestPermissions(new String[]{
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_GEO);
                        } catch (Throwable t) {
                            // 申请都起不来（极少数 ROM）⇒ 明说，别让页面干等。
                            geoCb = null;
                            geoOrigin = null;
                            try { cb.invoke(origin, false, false); } catch (Throwable ignored) { }
                            Toast.makeText(WebActivity.this,
                                    "这台手机没让网页用定位，位置要自己填",
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }

            /**
             * 页面里 `alert(...)`（0.57.1）。
             *
             * 🔴 不接这个方法的话，WebView 把 `alert` **静默吞掉** ——
             *    不弹、不报错、页面也不往下走一步。郑航体育的预约表单
             *    整条校验都在 alert 上：手机号格式、姓名、学号、验证码错、
             *    「这个时段已经被别人预约」。吞掉的效果就是用户点了「提交」
             *    什么都没发生，而真正的原因一个字都看不到。
             *
             * 🔴 `result` **必须恰好回一次**：`confirm()` 之后页面才继续跑
             *    （预约成功那条要靠它跳 result.aspx）。漏了就一直卡在那里。
             */
            @Override
            public boolean onJsAlert(WebView v, String url, String message,
                                     final JsResult result) {
                if (result == null) return true;
                try {
                    new AlertDialog.Builder(darkCtx(WebActivity.this))
                            .setMessage(message == null ? "" : message)
                            .setPositiveButton("知道了", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface d, int w) {
                                    try { result.confirm(); } catch (Throwable ignored) { }
                                }
                            })
                            // 返回键 / 点外面关掉：也要给页面一个答复，
                            // 否则那个 alert 永远「没结束」。
                            .setOnCancelListener(new DialogInterface.OnCancelListener() {
                                @Override
                                public void onCancel(DialogInterface d) {
                                    try { result.cancel(); } catch (Throwable ignored) { }
                                }
                            })
                            .show();
                } catch (Throwable t) {
                    // 弹不出来就退回 toast：宁可只看到一句话，也别一片安静。
                    try {
                        Toast.makeText(WebActivity.this, message, Toast.LENGTH_LONG).show();
                        result.confirm();
                    } catch (Throwable ignored) { }
                }
                return true;
            }

            /**
             * 网页里 `<input type=file>` 被点了。
             *
             * 🔴 不接这个方法的话，WebView **什么都不做**（不是报错，是没反应）——
             *    请假单要传病历、报销要传发票，用户会以为按钮坏了。
             * 🔴 `createIntent()` 会把页面自己写的 accept / multiple 带上，
             *    所以别自己 new 一个 ACTION_GET_CONTENT 丢掉这些条件。
             * 🔴 `fileCb` 必须**恰好回调一次**（见 onActivityResult / onDestroy），
             *    漏了那个 file input 会一直停在「选择中」。
             *
             * ⚠️ 真机上万一上传失败，第一个该怀疑的是上面那句
             *    `setAllowContentAccess(false)` —— 它拦的是 WebView 读
             *    `content://`。先改这一处再查别的。
             */
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb,
                                             FileChooserParams params) {
                // 上一次的还没回（用户连着点两次）⇒ 先把旧的按「取消」了结，
                // 不然那个 input 永远等不到答案。
                if (fileCb != null) {
                    try { fileCb.onReceiveValue(null); } catch (Throwable ignored) { }
                    fileCb = null;
                }
                fileCb = cb;
                try {
                    startActivityForResult(params.createIntent(), REQ_FILE);
                    return true;
                } catch (Throwable t) {
                    // 没有文件选择器（极简 ROM / 被禁用）⇒ 如实回失败。
                    // 不能返回 true 又什么都不做 —— 那就是「点了没反应」。
                    fileCb = null;
                    Toast.makeText(WebActivity.this, "这台手机没有可用的文件选择器",
                            Toast.LENGTH_LONG).show();
                    return false;
                }
            }

            /**
             * 页面里 `window.open(...)`。
             *
             * 办事系统里开新窗口的地方不少（打印预览、报销单）。
             * 默认 `setSupportMultipleWindows(false)` ⇒ 这个回调根本不会来，
             * `window.open` 静默失效。打开之后我们**不真的开第二个窗口**，
             * 而是把目标地址接回现在这一个 —— 手机上多窗口只会让人找不到回来的路。
             */
            @Override
            public boolean onCreateWindow(WebView v, boolean isDialog,
                                          boolean isUserGesture, Message resultMsg) {
                if (resultMsg == null || resultMsg.obj == null) return false;
                final WebView tmp = new WebView(WebActivity.this);
                tmp.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView tv, WebResourceRequest req) {
                        String u = req.getUrl() == null ? "" : req.getUrl().toString();
                        if (u.isEmpty()) return true;
                        if (!handleUrl(u) && web != null) web.loadUrl(u);
                        // 这个临时 WebView 一次都没上过屏，地址拿到就可以扔。
                        // 延后一点再 destroy：在它自己的回调里直接 destroy 会崩。
                        tv.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                try { tv.destroy(); } catch (Throwable ignored) { }
                            }
                        }, 1000);
                        return true;
                    }
                });
                try {
                    ((WebView.WebViewTransport) resultMsg.obj).setWebView(tmp);
                } catch (Throwable t) {
                    return false;                 // 接不住就让 WebView 按默认来
                }
                resultMsg.sendToTarget();
                return true;
            }
        });

        /**
         * 页面里的下载链接（公告附件 PDF/DOC、导出的表格）。
         *
         * 🔴 不接 `DownloadListener` 的话，点 `.pdf` **什么都不会发生**。
         * 🔴 也不能简单地丢给系统浏览器：要登录才给下的附件，浏览器那边是
         *    第三个 cookie 罐子，下下来只会是登录页。所以走系统 DownloadManager，
         *    **把 WebView 罐子里的 cookie 和 UA 一起带过去** —— 学校服务器认的是这个。
         * 🔴 存到 App 自己的外部目录：不用申请存储权限（API 19 起），
         *    下完点通知栏那条就能打开（DownloadManager 自带 content provider）。
         */
        web.setDownloadListener(new android.webkit.DownloadListener() {
            @Override
            public void onDownloadStart(String u, String ua, String cd, String mime, long len) {
                if (u == null || !(u.startsWith("http://") || u.startsWith("https://"))) {
                    return;
                }
                try {
                    String name = URLUtil.guessFileName(u, cd, mime);
                    DownloadManager.Request req = new DownloadManager.Request(Uri.parse(u));
                    String ck = CookieManager.getInstance().getCookie(u);
                    if (ck != null && !ck.isEmpty()) req.addRequestHeader("Cookie", ck);
                    if (ua != null && !ua.isEmpty()) req.addRequestHeader("User-Agent", ua);
                    if (mime != null && !mime.isEmpty()) req.setMimeType(mime);
                    req.setTitle(name);
                    req.setNotificationVisibility(
                            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    req.setDestinationInExternalFilesDir(WebActivity.this,
                            Environment.DIRECTORY_DOWNLOADS, name);
                    DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                    if (dm == null) throw new IllegalStateException("没有下载服务");
                    dm.enqueue(req);
                    Toast.makeText(WebActivity.this,
                            "开始下载，完成后在通知栏点击打开",
                            Toast.LENGTH_LONG).show();
                } catch (Throwable t) {
                    // 下载起不来：至少别让人以为点了没反应，并且给出能自救的路
                    Toast.makeText(WebActivity.this,
                            "下载没起来，可以长按这个链接复制到浏览器里下",
                            Toast.LENGTH_LONG).show();
                }
            }
        });

        // 🔴🔴 这里**故意不挂任何 JavascriptInterface**（2026-11-10 移除）。
        //
        // 这个窗口装的是**别人写的网页**：办事大厅、一卡通、图书馆、教务……
        // 挂了 `Android` 就等于把 NativeBridge 上那三十来个方法交给它们，
        // 其中 `loadCred()` / `loadPortalCred()` / `loadCxPwd()` / `cxDumpCookies()`
        // / `webCookieAll(url)` 全是**直接吐明文账号密码和整站 cookie** 的。
        // 页面里只要有一句我们不认识的脚本（站点被挂马、广告位、统计 SDK、
        // 或者干脆是 http:// 被中间人改过），学号和密码就出去了 —— 而这条链路
        // 上没有任何一句代码需要这些能力，纯属白送。
        //
        // 留下来的两条路都够用：cookie 靠 CookieManager 注入（见下方
        // loadWhenCookiesReady），下载靠下面那个 DownloadListener（系统下载器）。
        // ⇒ 以后想在这里加桥，先问一句「这个页面是不是我们自己写的」；
        //    不是自己写的，就一个方法都别给。

        // 页内查找的结果回调。`findAllAsync` 找到几处、当前第几处只在这里给。
        web.setFindListener(new WebView.FindListener() {
            @Override
            public void onFindResultReceived(int activeMatchOrdinal, int numberOfMatches,
                                             boolean isDoneCounting) {
                findTotal = numberOfMatches;
                // activeMatchOrdinal 是 **1 起**的序号；0 表示「还没定位到」。
                findIndex = activeMatchOrdinal;
                paintFindCount();
                // 🔴 找到却不跳，是 WebView 的默认行为：`findAllAsync` 只把匹配
                //    高亮出来，`activeMatchOrdinal` 停在 0 —— 真机上是「打了字，
                //    屏幕上是 0/2，而且看不到任何一处被选中」。Chrome 的做法是
                //    数完自动跳第一处，这里照做。
                if (isDoneCounting && findTotal > 0 && findIndex == 0 && !findJumped) {
                    findAutoJump();
                }
            }
        });

        // 字号：进窗口就按上次那档铺上（`TEXT_ZOOMS`，默认 100%）。
        try {
            zoomStep = Math.max(0, Math.min(TEXT_ZOOMS.length - 1,
                    getSharedPreferences(PREF, MODE_PRIVATE).getInt(PREF_ZOOM, 0)));
        } catch (Throwable ignored) {
            zoomStep = 0;
        }
        web.getSettings().setTextZoom(TEXT_ZOOMS[zoomStep]);

        // 🔴🔴 这一行漏过一次，症状极有迷惑性：顶栏照常显示（标题是 JS 传进来的
        //      EXTRA_TITLE，不是页面自己的 <title>），下面却是一整片空灰。
        //      看起来像「网页加载失败 / 白屏」，实际是 **WebView 根本没挂到布局上**，
        //      它照样在后台把页面加载完了，只是没人画出来。
        //      ⇒ 以后加视图，记得 root.addView；别把「空屏」当成网络问题去查。
        //
        // 2026-11-18：这一层改成 FrameLayout（`stage`），因为工具箱面板和查找条
        // 要浮在网页上方。顺序就是叠放顺序：网页在最下面，查找条、遮罩、面板依次往上。
        FrameLayout stage = new FrameLayout(this);
        stage.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        stage.addView(web);
        stage.addView(buildFindBar(cCard, cText, cSub, cLine));
        stage.addView(buildToolScrim());
        stage.addView(buildToolPanel(cCard, cText, cSub, cLine, dark));
        // 打不开时的说明层放**最上面**：它要盖住 WebView 自己那张英文错误页，
        // 也要盖住「正在重试」期间底下可能已经画了一半的页面。
        stage.addView(buildErrBox(cCard, cText, cSub, cLine));
        root.addView(stage);

        setContentView(root);
        applySystemBars(dark);
        loadWhenCookiesReady(url);
    }

    // ================================================================
    // 工具箱：面板 / 七个工具 / 页内查找条
    // ================================================================

    /** 面板底下那层遮罩。它有两个作用：点一下收起，以及**挡住面板开着时点网页**
     *  —— 不然「点工具」和「点网页」会同时发生，用户不知道自己在操作哪一层。 */
    private View buildToolScrim() {
        View v = new View(this);
        // 0x55：能看出「底下那层被压住了」，又不至于把网页盖成一片黑
        // （原来 0x66，配上面板的白底，顶栏以下像被蒙住了一层灰纱）。
        v.setBackgroundColor(0x55000000);
        v.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        v.setVisibility(View.GONE);
        v.setAlpha(0f);
        v.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View x) {
                closeTools();
            }
        });
        toolScrim = v;
        return v;
    }

    /**
     * 从顶栏底下滑下来的那块面板。
     *
     * 交互参照 Via 的「工具箱」：七个小方块，一格一个动作，点完就收。
     * 🔴 只做位移 + 透明度，**不做 scale**：这个项目里 scale 把 44.63px
     *    的按钮量成过 43.96，判据当场红（见 DESIGN.md 与 check_page_motion）。
     */
    private LinearLayout buildToolPanel(int cCard, int cText, int cSub, int cLine, boolean dark) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        // 面板做成**浮在网页上的卡片**（2026-11-20 美化）：
        //  · 四面圆角 —— 原来只有下两角圆、上边通栏贴着顶栏，看着像「顶栏变高了」；
        //  · 左右留 10dp —— 卡片得能看见边，人才知道这是压上来的一层；
        //  · 顶上也留 6dp，不和顶栏那条分隔线粘在一起。
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cCard);
        bg.setCornerRadius(dp(22));
        box.setBackground(bg);
        box.setPadding(dp(6), dp(4), dp(6), dp(8));
        // 投影：面板浮在网页上，没有投影会分不清是「浮层」还是「网页的一部分」。
        box.setElevation(dp(12));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP;
        lp.setMargins(dp(10), dp(6), dp(10), 0);
        box.setLayoutParams(lp);
        box.setVisibility(View.GONE);
        box.setAlpha(0f);

        // 标题行：左边名词、右边一句说明 —— 和 App 里每张卡同一条规矩
        // （DESIGN.md：名词标题 + 一句说明，不写「点击下方」这种废话）。
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(10), dp(6), dp(10), dp(4));
        TextView hTitle = new TextView(this);
        hTitle.setText("工具");
        hTitle.setTextSize(13);
        hTitle.setTextColor(cText);
        hTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        head.addView(hTitle, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView hNote = new TextView(this);
        hNote.setText("用完自动收起");
        hNote.setTextSize(11);
        hNote.setTextColor(cSub);
        head.addView(hNote);
        box.addView(head);

        // 一排四个：360dp 屏上每格 84dp 左右，比 44dp 的触控下限宽一倍。
        // 两排之间加一条细线 —— 八个格子平铺时找不到边界，分组后才看得清
        // 「上面是看这一页的，下面是把页面拿出去的」。
        // 2026-11-21：「刷新」补进来（用户说「刷新也看不出来效果」），正好凑成 4+4。
        int[][] rows = { { TOOL_PDF, TOOL_FIND, TOOL_FONT, TOOL_NIGHT },
                         { TOOL_RELOAD, TOOL_COPY, TOOL_READ, TOOL_OPEN } };
        for (int ri = 0; ri < rows.length; ri++) {
            if (ri > 0) box.addView(buildToolDivider(cLine));
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            // 第二排只有三格：左右各补半个空位，让它居中。
            // 不补的话三格会被拉成 1/3 宽、和上一排的竖线全错开，看着像两套网格。
            if (rows[ri].length < 4) line.addView(buildToolGap(0.5f));
            for (int id : rows[ri]) line.addView(buildToolItem(id, cText, cSub, cLine));
            if (rows[ri].length < 4) line.addView(buildToolGap(0.5f));
            box.addView(line);
        }
        toolPanel = box;
        return box;
    }

    /** 补齐用的空位（只占宽度，不画东西）。
     *
     *  🔴 高度必须写死 1dp，**不能 WRAP_CONTENT**：空 `View` 在 AT_MOST 的
     *     测量下会取「可用高度」（`View.getDefaultSize` 的默认行为），
     *     于是这半格把整行撑到屏幕底 —— 2026-11-20 第一版就是这么翻车的：
     *     面板变成一张从顶栏铺到屏幕底的白纸。 */
    private View buildToolGap(float weight) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(0, dp(1), weight));
        return v;
    }

    /** 两排之间那条细线。左右缩进 12dp，不顶到卡片边 —— 顶到边就成了「两张卡」。 */
    private View buildToolDivider(int cLine) {
        View v = new View(this);
        v.setBackgroundColor(cLine);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lp.setMargins(dp(12), dp(3), dp(12), dp(3));
        v.setLayoutParams(lp);
        return v;
    }

    /** 面板里的一格：上面一个图标，下面一行字。 */
    private View buildToolItem(final int id, int cText, int cSub, int cLine) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(dp(2), dp(9), dp(2), dp(9));
        // 高度下限：字号那一格只有两个字，别的格是三四个字 ——
        // 不兜住的话第二排会比第一排矮一截，边界看着是斜的。
        cell.setMinimumHeight(dp(62));
        // 标在格子上：刷新文字时按这个认，不按下标。
        // （加了标题行之后，`i==0` 已经是标题了 —— 还按行号算会全体错一位。）
        cell.setTag(Integer.valueOf(id));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cell.setLayoutParams(lp);
        // 水波纹铺在整格上，而不是只在图标上 —— 手指落点大多在字上。
        cell.setBackground(new RippleDrawable(
                ColorStateList.valueOf(0x1f808080), null, null));
        cell.setClickable(true);

        ToolIcon icon = new ToolIcon(this, id, cText);
        cell.addView(icon, new LinearLayout.LayoutParams(dp(28), dp(28)));

        TextView tv = new TextView(this);
        tv.setText(toolLabel(id));
        tv.setTextSize(13);
        // 面板里的字是**主要信息**，不是注释：原来用 cSub 灰着，
        // 和「用完自动收起」那句说明一个颜色，主次分不出来。
        tv.setTextColor(cText);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setPadding(0, dp(6), 0, 0);
        cell.addView(tv);

        cell.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runTool(id);
            }
        });
        return cell;
    }

    private static final int TOOL_PDF = 0, TOOL_FIND = 1, TOOL_FONT = 2, TOOL_NIGHT = 3,
            TOOL_RELOAD = 4, TOOL_COPY = 5, TOOL_READ = 6, TOOL_OPEN = 7;

    /** 格子上的字。**动词开头**，一眼看出点了会发生什么（和 ⋮ 里那两条同一套规矩）。 */
    private String toolLabel(int id) {
        switch (id) {
            case TOOL_PDF:   return "导出 PDF";
            case TOOL_FIND:  return "页内查找";
            // 字号那格把当前档位写在字里，不然点了几次都不知道到哪儿了。
            case TOOL_FONT:  return TEXT_ZOOMS[zoomStep] == 100 ? "字号"
                                    : "字号 " + TEXT_ZOOMS[zoomStep] + "%";
            case TOOL_NIGHT: return nightOn ? "关夜间" : "夜间模式";
            // 「刷新」不是普通刷新：这一次加载**绕过缓存**（见 reloadNoCache）。
            // 文案里写「强制」就是让人知道「和网页里下拉刷新不是一回事」。
            case TOOL_RELOAD: return "强制刷新";
            case TOOL_COPY:  return "复制链接";
            case TOOL_READ:  return "阅读模式";
            default:         return "外部打开";
        }
    }

    private void toggleTools() {
        if (toolOpen) closeTools();
        else openTools();
    }

    private void openTools() {
        if (toolOpen || toolPanel == null) return;
        toolOpen = true;
        hideFindBar();                       // 两个浮层别叠在一起
        toolScrim.setVisibility(View.VISIBLE);
        toolPanel.setVisibility(View.VISIBLE);
        // 高度每次重量：字号档位会让「字号 150%」那行变宽，行高也跟着变。
        toolPanel.post(new Runnable() {
            @Override
            public void run() {
                toolPanelH = toolPanel.getHeight();
                // 兜底值跟着面板长：标题行 + 两排 62dp 的格子，量不到时按这个滑。
                if (toolPanelH <= 0) toolPanelH = dp(196);
                // 从「顶栏上面」滑下来：起点是负的高度。
                toolPanel.setTranslationY(-toolPanelH);
                toolPanel.animate().translationY(0f).alpha(1f)
                        .setDuration(190).start();
                toolScrim.animate().alpha(1f).setDuration(190).start();
            }
        });
    }

    private void closeTools() {
        if (!toolOpen) return;
        toolOpen = false;
        int h = toolPanelH > 0 ? toolPanelH : dp(196);
        toolPanel.animate().translationY(-h).alpha(0f).setDuration(160)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (!toolOpen) toolPanel.setVisibility(View.GONE);
                    }
                }).start();
        toolScrim.animate().alpha(0f).setDuration(160)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (!toolOpen) toolScrim.setVisibility(View.GONE);
                    }
                }).start();
    }

    /** 点了某一格之后干什么。除了「页内查找」会把面板收起来并弹出输入条，
     *  其余都是「做完就收」—— 工具箱不是常驻面板。 */
    private void runTool(int id) {
        switch (id) {
            case TOOL_PDF:
                closeTools();
                exportPdf();
                break;
            case TOOL_FIND:
                closeTools();
                openFindBar();
                break;
            case TOOL_FONT:
                // 字号是唯一**不收面板**的一个：点一下页面就变，得能看着效果再点。
                zoomStep = (zoomStep + 1) % TEXT_ZOOMS.length;
                web.getSettings().setTextZoom(TEXT_ZOOMS[zoomStep]);
                getSharedPreferences(PREF, MODE_PRIVATE).edit()
                        .putInt(PREF_ZOOM, zoomStep).apply();
                // 字变了，格子上的「字号 130%」也要跟着变。
                refreshToolLabels();
                break;
            case TOOL_NIGHT:
                closeTools();
                setNight(!nightOn);
                break;
            case TOOL_RELOAD:
                // 这一格**绕过缓存**：站点更新了、或者上次存下了坏页面时，
                // 普通刷新还是那一份 —— 用户说的「刷新也看不出来效果」。
                closeTools();
                reloadNoCache();
                break;
            case TOOL_COPY:
                closeTools();
                copyLink();
                break;
            case TOOL_READ:
                closeTools();
                readerMode();
                break;
            case TOOL_OPEN:
            default:
                closeTools();
                openExternal();
                break;
        }
    }

    /** 面板开着时改了状态（字号 / 夜间），格子上那些字得重画。 */
    private void refreshToolLabels() {
        if (toolPanel == null) return;
        for (int i = 0; i < toolPanel.getChildCount(); i++) {
            View row = toolPanel.getChildAt(i);
            if (!(row instanceof LinearLayout)) continue;
            LinearLayout line = (LinearLayout) row;
            for (int j = 0; j < line.getChildCount(); j++) {
                View cell = line.getChildAt(j);
                // 🔴 认格子上的 tag，不认行号/列号。2026-11-20 面板头部加了
                //    「工具 / 用完自动收起」那一行，它也是 LinearLayout，按行号算
                //    会把整排文字错一位（点头像那格写的却是「复制链接」）。
                if (!(cell instanceof LinearLayout) || cell.getTag() == null) continue;
                int idx = ((Integer) cell.getTag()).intValue();
                LinearLayout c = (LinearLayout) cell;
                if (c.getChildCount() < 2) continue;
                View last = c.getChildAt(1);
                if (!(last instanceof TextView)) continue;
                ((TextView) last).setText(toolLabel(idx));
            }
        }
    }

    // ---------------------------------------------------------------- 顶栏地址

    /** 顶栏标题下面那行小字：当前页在哪个站点、哪一页（见 `urlView` 的注释）。 */
    private void showUrl(String u) {
        if (urlView == null) return;
        String s = shortUrl(u);
        if (s.isEmpty()) {
            urlView.setVisibility(View.GONE);
            return;
        }
        urlView.setText(s);
        urlView.setVisibility(View.VISIBLE);
    }

    /** 把地址收成「主机 + 路径」，一行放得下。
     *
     *  <p>`https://jwgl.zua.edu.cn/jwglxt/xtgl/index_initMenu.html?a=1#x`
     *  → `jwgl.zua.edu.cn/jwglxt/xtgl/index_initMenu.html`
     *
     *  <p>🔴 去掉 query / fragment：学校的系统常常把 ticket、token、学号塞在
     *  query 里（CAS 回跳尤其多），摆在标题栏下面等于把票据亮给旁边的人看；
     *  而且那串东西又长又乱，一行根本放不下，剩下的全是省略号。
     *  <p>🔴 路径里的中文是百分号编码（`%E6%8B%9B%E7%94%9F`），照原样显示
     *  等于没显示 —— 解回中文。
     */
    static String shortUrl(String u) {
        if (u == null) return "";
        String s = u.trim();
        int cut = s.indexOf('#');
        if (cut >= 0) s = s.substring(0, cut);
        cut = s.indexOf('?');
        if (cut >= 0) s = s.substring(0, cut);
        if (s.startsWith("https://")) s = s.substring(8);
        else if (s.startsWith("http://")) s = s.substring(7);
        if (s.startsWith("www.")) s = s.substring(4);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        try {
            s = java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Throwable ignored) { }
        if (s.length() > 64) s = s.substring(0, 64) + "…";
        return s;
    }

    // ---------------------------------------------------------------- 导出 PDF

    /**
     * 导出 PDF：走系统打印。
     *
     * 🔴 为什么不是「直接写一个 pdf 文件到下载目录」：Android 没有公开的
     *    「WebView → PDF 文件」接口。`PrintDocumentAdapter` 那套是为打印队列
     *    设计的，自己驱动它（onStart → onLayout → onWrite）能落盘，但要自己
     *    处理 `ParcelFileDescriptor`、取消、以及「WebView 还没画完」的竞态 ——
     *    为了省掉用户点一次「保存」，换来一堆会静默出白页的分支，不划算。
     *    系统这套的落点里就有「另存为 PDF」，用户选它就存进「下载」。
     * 🔴 也要说清楚：这一步不联网、不上传。页面在本地渲染成 PDF。
     */
    private void exportPdf() {
        try {
            String name = web.getTitle();
            if (TextUtils.isEmpty(name)) name = "网页";
            name = name.replaceAll("[\\\\/:*?\"<>|]", " ").trim();
            if (name.length() > 40) name = name.substring(0, 40);
            PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
            if (pm == null) throw new IllegalStateException("没有打印服务");
            PrintDocumentAdapter ad = web.createPrintDocumentAdapter(name);
            // A4 竖版：学校那些表格式页面按 A4 排最接近它本来的样子。
            // 🔴 不要设 `NO_MARGINS`：没有页边距时，页面的内容宽度按整张纸算，
            //    排版稍宽一点就被挤到第二页，真机上是「一页短公告打印出两页，
            //    第二页只有一行 Learn more」。留给系统默认边距。
            PrintAttributes attrs = new PrintAttributes.Builder()
                    .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                    .build();
            pm.print(name, ad, attrs);
            // 系统打印面板里默认那台打印机就是「另存为 PDF」；这句话只是让人
            // 知道接下来该点哪儿，不是「已经存好了」。
            Toast.makeText(this, "在打印面板里选「另存为 PDF」", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Toast.makeText(this, "这台手机没有可用的打印服务", Toast.LENGTH_LONG).show();
        }
    }

    // ---------------------------------------------------------------- 页内查找

    private View buildFindBar(int cCard, int cText, int cSub, int cLine) {
        LinearLayout bar2 = new LinearLayout(this);
        bar2.setOrientation(LinearLayout.HORIZONTAL);
        bar2.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cCard);
        // 和工具箱面板同一套：四面圆角 + 左右留边，浮在网页上。
        // （原来是通栏 + 只圆下面两角，和面板摆在一起像两种风格。）
        bg.setCornerRadius(dp(14));
        bar2.setBackground(bg);
        bar2.setElevation(dp(8));
        bar2.setPadding(dp(10), dp(6), dp(6), dp(6));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP;
        lp.setMargins(dp(10), dp(8), dp(10), 0);
        bar2.setLayoutParams(lp);
        bar2.setVisibility(View.GONE);

        findInput = new EditText(this);
        findInput.setSingleLine(true);
        findInput.setTextSize(15);
        findInput.setTextColor(cText);
        findInput.setHint("在这一页里找");
        findInput.setHintTextColor(cSub);
        findInput.setBackground(null);
        findInput.setInputType(InputType.TYPE_CLASS_TEXT);
        findInput.setPadding(dp(4), 0, dp(4), 0);
        findInput.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        findInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(android.text.Editable e) {
                String q = e.toString();
                findJumped = false;          // 换了词，允许再自动跳一次
                if (q.isEmpty()) {
                    findTotal = findIndex = 0;
                    paintFindCount();
                    return;
                }
                // `findAllAsync` 每次都从页首重来，这正是「边打边搜」想要的。
                web.findAllAsync(q);
            }
        });
        bar2.addView(findInput);

        findCount = new TextView(this);
        findCount.setTextSize(13);
        findCount.setTextColor(cSub);
        findCount.setGravity(Gravity.CENTER);
        findCount.setMinWidth(dp(44));
        findCount.setPadding(dp(4), 0, dp(4), 0);
        bar2.addView(findCount);

        View prev = new Glyph(this, Glyph.UP, cText);
        prev.setContentDescription("上一处");
        prev.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        prev.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { web.findNext(false); }
        });
        bar2.addView(prev);

        View next = new Glyph(this, Glyph.DOWN, cText);
        next.setContentDescription("下一处");
        next.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        next.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { web.findNext(true); }
        });
        bar2.addView(next);

        View shut = new Glyph(this, Glyph.CLOSE, cSub);
        shut.setContentDescription("关闭查找");
        shut.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
        shut.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { hideFindBar(); }
        });
        bar2.addView(shut);

        findBar = bar2;
        return bar2;
    }

    private void openFindBar() {
        if (findBar == null) return;
        findBar.setVisibility(View.VISIBLE);
        findBar.setAlpha(0f);
        findBar.setTranslationY(-dp(10));
        findBar.animate().alpha(1f).translationY(0f).setDuration(150).start();
        findInput.requestFocus();
        try {
            InputMethodManager im = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (im != null) im.showSoftInput(findInput, InputMethodManager.SHOW_IMPLICIT);
        } catch (Throwable ignored) { }
    }

    private void hideFindBar() {
        if (findBar == null || findBar.getVisibility() != View.VISIBLE) return;
        try { web.clearMatches(); } catch (Throwable ignored) { }
        try {
            InputMethodManager im = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (im != null) im.hideSoftInputFromWindow(findInput.getWindowToken(), 0);
        } catch (Throwable ignored) { }
        findBar.animate().alpha(0f).translationY(-dp(10)).setDuration(130)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        findBar.setVisibility(View.GONE);
                        if (findInput != null) findInput.setText("");
                    }
                }).start();
    }

    /**
     * 数完自动跳到第一处。**只跳一次** —— `findNext` 自己也会回调
     * `onFindResultReceived`，不设闸的话用户之后手动上下翻会被反复拽回第一处。
     * 单独抽成方法不只是为了好读：判据要能咬住「这里到底有没有真的跳」。
     */
    private void findAutoJump() {
        findJumped = true;
        try { web.findNext(true); } catch (Throwable ignored) { }
    }

    private void paintFindCount() {        if (findCount == null) return;
        if (findTotal <= 0) {
            // 🔴 没找到就写「没有」，别写「0/0」—— 后者看着像还没开始搜。
            findCount.setText(findInput != null && findInput.length() > 0 ? "没有" : "");
        } else {
            findCount.setText(findIndex + "/" + findTotal);
        }
    }

    // ---------------------------------------------------------------- 夜间 / 阅读 / 复制 / 外部

    /**
     * 夜间模式：给整页套一层「反色 + 回转色相」。
     *
     * 这是移动浏览器里最通行的做法（Via / EinkBro 都这么干），优点是**不用改
     * 页面的任何样式**，学校那些后台页面也照样变暗。二次反转图片/视频，
     * 让它们保持原色（否则照片会变成底片）。
     * 🔴 不落盘：见字段 `nightOn` 上面的说明。
     */
    private void setNight(boolean on) {
        nightOn = on;
        try { web.evaluateJavascript(on ? NIGHT_ON_JS : NIGHT_OFF_JS, null); }
        catch (Throwable ignored) { }
        Toast.makeText(this, on ? "夜间模式已开" : "夜间模式已关", Toast.LENGTH_SHORT).show();
        refreshToolLabels();
    }

    /**
     * 阅读模式：把正文挑出来，其余（导航 / 侧栏 / 页脚 / 广告位）藏掉。
     *
     * 🔴 这是个**启发式**，不是 Readability 那种完整算法：按「容器里 `<p>`
     *    的纯文本总长」排序，取最长的那块。对公告 / 新闻够用；对表单页
     *    （请假单、报销单）会挑错 —— 所以有门槛：正文不到 200 字就拒绝，
     *    并明说「这一页没有可读的正文」，而不是把页面弄成一团乱。
     * 🔴 退出方式就是「刷新」（`location.reload()`）：不动原页面 DOM 的备份，
     *    省一套「还原」状态机 —— 还原不干净比不给还原更糟。
     */
    private void readerMode() {
        String js = "(function(){try{"
                // 候选容器：**body 也算一个**。很多老页面（学校的公告模板就是）
                // 结构是 body 下面直接排 h1/p，中间没有 article/main/div 包着 ——
                // 只挑 div 的话一个候选都挑不到，然后就永远「没有正文」。
                + "var all=[document.body].concat([].slice.call("
                + "document.querySelectorAll('article,main,section,div')));"
                + "var best=null,bs=0;"
                + "for(var i=0;i<all.length;i++){var el=all[i];"
                + "var ps=el.getElementsByTagName('p');var n=0;"
                + "for(var j=0;j<ps.length;j++){n+=(ps[j].innerText||'').length}"
                + "if(n>bs){bs=n;best=el}}"
                + "if(!best||bs<200)return 'short:'+bs;"
                + "var b=document.body;"
                + "var face=\"max-width:720px;margin:0 auto;padding:20px 18px 60px;"
                + "font-size:19px;line-height:1.75;color:#1b1d21;background:#fff\";"
                // 正文就是 body（没有包裹层）⇒ 不能剥子节点，剥完什么都不剩。
                // 这种情况只调排版：宽度、字号、行高。
                + "if(best===b){b.style.cssText+=';'+face;return 'ok:body:'+bs}"
                + "var keep=[];var p=best;while(p&&p!==b){keep.push(p);p=p.parentElement}"
                // 留一层最外层（body 的父节点一般就是 html），不然整页宽度基准会变
                + "if(b.parentElement)b.parentElement.style.overflow='hidden';"
                + "try{while(b.firstChild){var f=b.firstChild;b.removeChild(f)}}catch(e){}"
                + "for(var k=keep.length-1;k>=0;k--){b.appendChild(keep[k])}"
                + "best.style.cssText+=';'+face;"
                + "var t=document.querySelectorAll('h1,h2,h3,p,li');"
                + "for(var q=0;q<t.length;q++){t[q].style.color='inherit'}"
                + "return 'ok:'+bs;}catch(e){return 'err:'+e.message}})()";
        web.evaluateJavascript(js, new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String v) {
                // 返回值带引号（JSON 字符串），`subtract` 掉再判。
                String r = v == null ? "" : v.replace("\"", "");
                if (r.startsWith("short")) {
                    Toast.makeText(WebActivity.this, "这一页没有成段的正文，阅读模式用不上",
                            Toast.LENGTH_LONG).show();
                } else if (r.startsWith("err")) {
                    Toast.makeText(WebActivity.this, "这一页没有成段的正文",
                            Toast.LENGTH_SHORT).show();
                } else if (r.startsWith("ok")) {
                    Toast.makeText(WebActivity.this, "已只留正文，刷新可还原",
                            Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    private void copyLink() {
        String u = web.getUrl();
        if (TextUtils.isEmpty(u)) return;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm == null) throw new IllegalStateException("没有剪贴板");
            cm.setPrimaryClip(ClipData.newPlainText("链接", u));
            Toast.makeText(this, "链接已复制", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "复制失败，可以长按页面地址自己选", Toast.LENGTH_LONG).show();
        }
    }

    /** 逃生口：这一页在 WebView 里排版坏了 / 只能用某个插件时才走。
     *  ⚠️ 系统浏览器是另一个 cookie 罐子 —— 要登录的页面会再登一次。 */
    private void openExternal() {
        String u = web.getUrl();
        // 错误页上 `getUrl()` 一般还留着那个地址，但渲染进程刚崩过时会是空串
        // （或者 `about:blank`）—— 退回到这一轮记下的地址，别让按钮点了没反应。
        if (TextUtils.isEmpty(u) || !(u.startsWith("http://") || u.startsWith("https://"))) {
            u = retryUrl;
        }
        if (TextUtils.isEmpty(u)) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(u)));
        } catch (Throwable t) {
            Toast.makeText(this, "这台手机没有可用的浏览器", Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------ 模式 / 刷新

    /** 这个站默认给哪种排版（没手动选过时用）。
     *
     *  2026-11-17 用户：「点去缴费时还是那个超级老的界面……打开这个缴费界面时
     *  默认是电脑端浏览器标识打开，所以界面非常老，但手机端却是新界面」，
     *  并要求「缴费界面默认手机版打开，其他界面默认电脑版打开」。
     *
     *  🔴 原来是一刀切：`warn && !isChaoxing(url)` ⇒ 电脑版。缴费平台也带
     *     `warn=false` 进来，于是吃到桌面 UA，拿到的是 2016 年那套 PC 布局
     *     （左下角一大块空白、控件是没样式的原生输入框）。
     *     它自己的 `aAppPage/index.aspx` 是**响应式**的，手机 UA 下面是新版界面。
     */
    private static boolean defaultDesktop(String url) {
        String u = url == null ? "" : url.toLowerCase(java.util.Locale.ROOT);
        // 🔴 2026-11-29 用户：「在 APP 打开学习通作业时默认是打开题号列表」。
        //    两个原因叠在一起，这是第一个：**这个方法漏了一条学习通**（上面
        //    那段注释一直写着「学习通给手机版」，代码里却没有对应的 return），
        //    于是作业页按桌面排版打开 —— 左题目 70.8% + 右答题卡 29.2%。
        //    学习通整站本来就是给手机做的（它自己都有 App），给它桌面 UA
        //    只会拿到窄栏、小字、要左右滑的版面。
        //    ⚠️ 判据 `check_webview_fit` [11b] 只咬「有个站点返回 false」，
        //    加这一条不会让它变绿得更假 —— 它是**真的**多了一个站点。
        if (u.contains("chaoxing.com")) return false;
        // 统一支付平台（缴费 / 电费充值）：手机版是新的，电脑版是老的
        if (u.contains("cwcfw.zua.edu.cn")) return false;
        // 学校自己做的那些 H5（学工 ydxg、第二课堂 dektydd、签到管家 qdgj、
        // 电子签章 dzqz）：它们**按 UA 分设备**，给电脑版 UA 就进桌面路由。
        // 🔴 2026-11-19 实测（同一张 cookie，只换 UA）：
        //    · 签到管家 —— 桌面 UA 跳 `#/403`「抱歉，您无权访问该页面」，安卓 UA
        //      正常出签到列表。所以这不是权限、不是过期，是**我们把 UA 给错了**。
        //    · 电子签章 —— 桌面 UA 跳 `main-index-web`（电脑版，手机里要左右滑），
        //      手机 UA 是 `main-index-h5`，一屏装下。
        //    · 学工那六页两种 UA 都能开，但手机 UA 才是它本来的排版（393 宽，
        //      桌面 UA 下是 1280 的桌面布局挤在一格里）。
        //    判据只认这两个站，不认「zua.edu.cn + #/」那种猜法：教务
        //    （/jsxsd/…jsp）、缴费（cwcfw）、办事大厅都不是这个形状。
        if (u.contains("xssq.zua.edu.cn")) return false;
        if (u.contains("dzqz.zua.edu.cn")) return false;
        // 其余（教务、请假、学生信息、办事大厅…）本来就是桌面布局
        return true;
    }

    /** 「用户在这类页面上选过手机版还是电脑版」的键 —— 按**站点**分别记。
     *
     *  🔴 2026-11-17 用户：「右上角菜单里那个手机版显示也有问题，一会显示
     *     手机版显示一会显示电脑版显示」。两个原因叠在一起：
     *     ① 文案是 `desktopMode ? "手机版显示" : "电脑版显示"`，跟着状态跳；
     *     ② 模式存的是**全局一份**，在缴费页切成手机版之后，教务页也跟着变。
     *     ⇒ 文案固定写「电脑版显示」（勾选表示现在就是），记忆按 host 分开。
     */
    private String prefModeKey(String url) {
        String host = "";
        try { host = String.valueOf(new java.net.URI(url).getHost()); }
        catch (Throwable ignored) { }
        if ("null".equals(host)) host = "";
        return PREF_MODE + "|" + host;
    }

    /**
     * 切「手机版 / 电脑版」。`userAction = true` 时才落盘 + 重新加载。
     *
     * ================================================================
     * 为什么需要「电脑版」（2026-10-28 用户要的）
     * ================================================================
     * 教务那几页（学生信息管理、请假管理）在手机版下是「左边导航撑满屏、
     * 右边内容被挤成一条竖排文字的缝」。
     *
     * 🔴 0.20.0 的第一版做错了，值得记下来：当时以为「给它桌面 UA + 宽视口
     *    + overview 缩放」就能救（浏览器里勾「请求桌面网站」那一套）。
     *    用户第二天回来说「手机版电脑版都这样」。三张截图一量，左右分栏边界
     *    **逐像素相同**（1020 / 1068 / 1392）—— 换 UA 和换排版宽度对这个
     *    70.8% 一点影响都没有。真正的原因是那根左栏**按百分比写死**，
     *    再宽的视口它也占七成。
     *    ⇒ 真正的解法在 `SIDE_JS`（把左栏收起来），不是换 UA。
     *
     * 两种模式各自的分工：
     *   电脑版 —— 桌面 UA + **不缩放**（原大 100%，宽出去的部分左右滑）。
     *             overview 缩放会把 1260 宽的页面压成 0.28 倍，字只剩 4 像素，
     *             那不是「电脑版」，那是「看不清版」。
     *   手机版 —— 保留 overview + `FIT_JS`：整页缩进屏幕，看结构用。
     *
     * 🔴 电脑版下仍然**不跑 `FIT_JS`**：它是「检测到溢出就整体缩」，
     *    和「原大 + 左右滑」是相反的两种做法，一起上只会互相抵消。
     */
    private void applyMode(boolean desktop, boolean userAction) {
        desktopMode = desktop;
        try {
            WebSettings st = web.getSettings();
            // 🔴 手机版要还原成**进窗口时那一份** UA，不能用「当前 UA + 标记」，
            //    否则来回切几次，UA 后面会叠一长串版本号。
            st.setUserAgentString(desktop ? (DESKTOP_UA + MainActivity.UA_TAG) : mobileUA);
            st.setUseWideViewPort(true);
            // 🔴 2026-10-29：**两个模式都不缩了**。原来手机版是 overview=true
            //    （「整页塞进屏幕」），那是「比例奇怪」的头号来源，实测如下。
            //
            //    教务系统 body{font-size:13px; min-width:1260px}，且**没有**
            //    <meta viewport> ⇒ WebView 按 980 排版，overview 再把它压到
            //    480/980 = 0.49 ⇒ 字 6.4dp。然后 `FIT_JS` 又按「内容 1260 比
            //    视口 480 宽」zoom 0.38 ⇒ **两个缩放叠乘**，字只剩 2.4dp，
            //    糊成一团（对照截图 shots/cmp_A_*.png vs cmp_B_*.png，
            //    同一页字高 9.5px vs 39px，差 4 倍）。
            //
            //    改成 overview=false 后：initial-scale=1，字 13dp 正常大小，
            //    页面按 980 排版，右边超出屏幕的部分**左右滑**看。
            //    代价是要滑，但「要滑」比「看不清」好 —— 看不清是没法用的。
            //    再配合下面的双指缩放，用户想放大自己捏。
            st.setLoadWithOverviewMode(false);
            // 双指缩放：这类桌面页塞进手机，无论怎么定初始缩放都有人嫌大嫌小。
            // 与其猜，不如把决定权交出去。`setDisplayZoomControls(false)` 是
            // 去掉老安卓那个 +/− 浮动按钮 —— 它挡内容，而且双指本来就够用。
            st.setSupportZoom(true);
            st.setBuiltInZoomControls(true);
            st.setDisplayZoomControls(false);
        } catch (Throwable ignored) {
            // 改设置失败不影响页面能看，按钮点了没反应比崩了强
        }
        if (!userAction) return;
        try {
            getSharedPreferences(PREF, MODE_PRIVATE).edit()
                    .putInt(prefModeKey(startUrl), desktop ? 1 : 0).apply();
        } catch (Throwable ignored) { }
        // 换 UA 只对**之后**的请求生效 ⇒ 必须重新加载一次才看得出区别。
        refreshPage();
    }

    /** 顶栏「⋮」。
     *
     *  里面是两颗**给坏页面擦屁股**的工具，不是日常操作：
     *    · 收起侧栏 / 调出侧栏 —— 教务、办事系统那种「左栏占七成」的页面（见 `SIDE_JS`）；
     *    · 电脑版 / 手机版 —— 桌面排版更完整的页面。
     *
     *  菜单项文案**现算**：`sideHidden` / `desktopMode` 是唯一的状态来源，
     *  这里只把它们翻译成「点了会发生什么」。所以不存在「按钮写着收栏、
     *  其实已经收起来了」这种两份状态对不上的情况。
     */
    private void showOverflow(View anchor) {
        // 菜单的底色来自「构造时那个 Context 的主题」，不跟清单里的 AppTheme 走。
        // AppTheme 只有 Light 一套，所以深色模式下这里原来弹的是**一块白板**。
        // 判据 check_native_palette.py 咬这一行的 Context 选择。
        PopupMenu m = new PopupMenu(darkCtx(this), anchor);
        // 文案 = **下一个动作**，不是当前状态（和以前那两颗按钮同一套规矩：
        // 只写「电脑版」的话，用户看不出自己现在是哪种）
        m.getMenu().add(0, 1, 0, sideHidden ? "调出侧栏" : "收起侧栏");
        // 🔴 文案**固定写「电脑版显示」**，不再随当前模式跳成「手机版显示」。
        //    2026-11-17 用户：「菜单里那个手机版显示也有问题，一会显示手机版显示
        //    一会显示电脑版显示」—— 同一颗菜单项在两屏之间换名字，看着像出了鬼。
        //    现在它就是一个开关：勾上 = 现在按电脑版排，取消勾 = 回到手机版。
        MenuItem it = m.getMenu().add(0, 2, 1, "电脑版显示");
        it.setCheckable(true);
        it.setChecked(desktopMode);
        m.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                if (item.getItemId() == 1) {
                    toggleSide();
                } else {
                    applyMode(!desktopMode, true);
                }
                return true;
            }
        });
        m.show();
    }

    /**
     * 顶栏图标。笔画 2dp、圆头圆角，和系统那套图标同一组参数。
     *
     *  🔴 为什么不放 drawable / 不引 appcompat：整个 App 只有这一条顶栏、
     *     三个图标。为了它们引一整个支持库（连带把主题、控件全换一遍）
     *     是拿架构换一张图；而 `res/drawable` 里塞三份 XML 又要多维护三个文件。
     */
    private final class Glyph extends View {
        static final int BACK = 0, REFRESH = 1, MORE = 2, CLOSE = 3, TOOL = 4, UP = 5, DOWN = 6;
        private final int kind;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        Glyph(android.content.Context c, int kind, int color) {
            super(c);
            this.kind = kind;
            p.setColor(color);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(2));
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            // 按下得看得见。没有 appcompat 就没有 ?attr/selectableItemBackground，
            // 这里直接铺一层水波纹（API 21 起，本项目 minSdk 23）。
            setBackground(new RippleDrawable(
                    ColorStateList.valueOf(0x1a808080), null, null));
        }

        @Override
        protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f;
            if (kind == BACK) {
                // 🔴 2026-11-17 用户：「左上角的返回图标直接套用 via 的返回图标吧」。
                //    原来是「<」那种折线（四dp 宽、跨半屏高），粗看像播放器的快退。
                //    Via 那种是**带横杆的箭头**（←）：一根杆 + 两条短斜线，
                //    一眼就知道是「回去」，不是「上一个」。
                Path path = new Path();
                path.moveTo(cx + dp(7), cy);
                path.lineTo(cx - dp(7), cy);
                path.moveTo(cx - dp(7), cy);
                path.lineTo(cx - dp(2), cy - dp(5));
                path.moveTo(cx - dp(7), cy);
                path.lineTo(cx - dp(2), cy + dp(5));
                cv.drawPath(path, p);
            } else if (kind == CLOSE) {
                // 一个叉。和返回并排放在左边：页面里翻了几层之后，返回是一层层退，
                // 想直接回主界面就得连点七八下 —— 这颗是一次关掉。
                float r = dp(5);
                Path path = new Path();
                path.moveTo(cx - r, cy - r);
                path.lineTo(cx + r, cy + r);
                path.moveTo(cx + r, cy - r);
                path.lineTo(cx - r, cy + r);
                cv.drawPath(path, p);
            } else if (kind == REFRESH) {
                // 圆环 + 一个**沿切线**的实心箭头。
                //
                // 🔴 2026-11-15 用户：「右上角刷新图标太奇怪了」。旧画法是
                //    `drawArc(-62, 288)` 配两条手搭的短线拼出来的「⌃」——
                //    那两条线的角度是试出来的，跟圆弧在 −62° 处的切线差着十几度，
                //    缩到二十来 dp 就成了一根斜棍挑着个钩子（见改动前的截图）。
                //    现在箭头的位置和朝向都由同一个 θ 算出来：圆弧怎么改，箭头跟着走。
                float r = dp(7);
                // 从右下往上绕：330° 起顺时针 300° ⇒ 终点正好 270°（正上方），
                // 缺口落在右上 60°。这是刷新图标的老写法（Material / Feather 都这么开）。
                cv.drawArc(new RectF(cx - r, cy - r, cx + r, cy + r), 330, 300, false, p);
                double th = Math.toRadians(330 + 300);
                float px = cx + r * (float) Math.cos(th);
                float py = cy + r * (float) Math.sin(th);
                // 顺时针方向的切线 = (−sinθ, cosθ)；法线 = (cosθ, sinθ)。
                // θ=270° 时切线正好是 (1,0) —— 箭头是水平的，指着右边（顺时针）。
                float tx = (float) -Math.sin(th), ty = (float) Math.cos(th);
                float nx = (float) Math.cos(th), ny = (float) Math.sin(th);
                float len = dpf(5.8f);      // 箭头长（沿切线）
                float hw = dpf(3.1f);       // 箭头根部半宽（沿法线）
                Path head = new Path();
                head.moveTo(px + tx * len * 0.62f, py + ty * len * 0.62f);
                head.lineTo(px - tx * len * 0.38f + nx * hw,
                            py - ty * len * 0.38f + ny * hw);
                head.lineTo(px - tx * len * 0.38f - nx * hw,
                            py - ty * len * 0.38f - ny * hw);
                head.close();
                // 箭头是实心的、圆弧是描边的，所以另起一支 FILL 的笔；
                // 颜色从 p 拷过来，换主题色时两截一起跟着变。
                Paint solid = new Paint(p);
                solid.setStyle(Paint.Style.FILL);
                cv.drawPath(head, solid);
            } else if (kind == TOOL) {
                // 工具箱：四个小方块（2×2）。它和 ⋮ 挨着，所以形状必须一眼能分开 ——
                // 三个点是「竖向排列的细圆」，这个是「四块方方正正的格子」。
                float sq = dpf(5.2f), gap = dpf(2.4f), rr2 = dpf(1.4f);
                for (int row = 0; row < 2; row++) {
                    for (int col = 0; col < 2; col++) {
                        float l = cx - sq - gap / 2f + col * (sq + gap);
                        float t = cy - sq - gap / 2f + row * (sq + gap);
                        cv.drawRoundRect(new RectF(l, t, l + sq, t + sq), rr2, rr2, p);
                    }
                }
            } else if (kind == UP || kind == DOWN) {
                // 查找条上的「上一处 / 下一处」：一个 chevron，不是三角。
                // 三角在这么小的尺寸上看着像播放键，chevron 才是「翻一个」。
                float s = dpf(3.6f);
                float dir = (kind == UP) ? -1f : 1f;
                Path path = new Path();
                path.moveTo(cx - s, cy - dir * s / 2f);
                path.lineTo(cx, cy + dir * s / 2f);
                path.lineTo(cx + s, cy - dir * s / 2f);
                cv.drawPath(path, p);
            } else {
                Paint f = new Paint(Paint.ANTI_ALIAS_FLAG);
                f.setColor(p.getColor());
                f.setStyle(Paint.Style.FILL);
                float rr = dpf(1.7f);
                cv.drawCircle(cx, cy - dpf(6.5f), rr, f);
                cv.drawCircle(cx, cy, rr, f);
                cv.drawCircle(cx, cy + dpf(6.5f), rr, f);
            }
        }
    }

    /**
     * 工具箱面板里的图标（每格一个，30dp）。
     *
     * 和顶栏的 `Glyph` 分开：那套是 2dp 描边、给 48dp 的按钮用的；这七个要
     * 在 30dp 里表达「PDF / 放大镜 / A / 月亮 / 复制 / 文章 / 外链」，笔画
     * 得细一点（1.6dp），否则小图里糊成一块。
     * 🔴 一律**描边**、不用填充色块：七个图标如果各自带色，面板会花；
     *    统一单色描边才像一套。
     */
    private final class ToolIcon extends View {
        private final int kind;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        ToolIcon(android.content.Context c, int kind, int color) {
            super(c);
            this.kind = kind;
            p.setColor(color);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dpf(1.6f));
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f;
            // 图标本身按 22dp 画（外面 30dp 是留白），小屏上不至于顶到格子边。
            float u = Math.min(w, h) / 30f;      // 一个「设计单位」≈ 1dp
            float r = 7f * u;

            if (kind == TOOL_PDF) {
                // 一张纸 + 下面一支向下的箭头：纸是「这一页」，箭头是「存下来」。
                // 🔴 箭头原来画在纸**里面**，30dp 下看着像手机屏幕上的一个下箭头
                //    （真机截图上看成了「下载到手机」）。箭头挪到纸下面，
                //    纸里补两条横线当文字，"文档"的形状才立得住。
                float pw = 11f * u;
                cv.drawRoundRect(new RectF(cx - pw / 2, cy - 9f * u,
                        cx + pw / 2, cy + 1.5f * u), 2f * u, 2f * u, p);
                for (int i = 0; i < 2; i++) {
                    float y = cy - 5.5f * u + i * 2.6f * u;
                    Path ln = new Path();
                    ln.moveTo(cx - 2.6f * u, y);
                    ln.lineTo(cx + 2.6f * u, y);
                    cv.drawPath(ln, p);
                }
                Path a = new Path();
                a.moveTo(cx, cy + 4f * u);
                a.lineTo(cx, cy + 8.6f * u);
                a.moveTo(cx - 2.4f * u, cy + 6.2f * u);
                a.lineTo(cx, cy + 8.8f * u);
                a.moveTo(cx + 2.4f * u, cy + 6.2f * u);
                a.lineTo(cx, cy + 8.8f * u);
                cv.drawPath(a, p);
            } else if (kind == TOOL_FIND) {
                // 放大镜：圆 + 一根四十五度的手柄。
                cv.drawCircle(cx - 1.2f * u, cy - 1.2f * u, r * 0.78f, p);
                Path a = new Path();
                a.moveTo(cx - 1.2f * u + r * 0.55f, cy - 1.2f * u + r * 0.55f);
                a.lineTo(cx + r * 0.95f, cy + r * 0.95f);
                cv.drawPath(a, p);
            } else if (kind == TOOL_FONT) {
                // 一个「A」：字号这件事，字母 A 是最短的说明。
                Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
                t.setColor(p.getColor());
                t.setStyle(Paint.Style.FILL);
                t.setTextSize(17f * u);
                t.setTextAlign(Paint.Align.CENTER);
                Paint.FontMetrics fm = t.getFontMetrics();
                cv.drawText("A", cx, cy - (fm.ascent + fm.descent) / 2f, t);
            } else if (kind == TOOL_NIGHT) {
                // 月牙 = 大圆挖掉一个偏右上的小圆。
                // 🔴 原来是用两段圆弧拼的（`addArc` + `close`），角度稍差一点就
                //    连不成个月牙 —— 真机截图上看成了一颗「带斜杠的圆」，像禁止符号。
                //    用 `Path.op(DIFFERENCE)` 直接做减法，形状由两个圆心决定，
                //    不依赖任何角度参数。API 19 起就有（本项目 minSdk 23）。
                float rr = r * 1.02f;
                Path big = new Path();
                big.addCircle(cx, cy, rr, Path.Direction.CW);
                Path small = new Path();
                small.addCircle(cx + rr * 0.62f, cy - rr * 0.30f, rr * 0.92f, Path.Direction.CW);
                if (big.op(small, Path.Op.DIFFERENCE)) {
                    cv.drawPath(big, p);
                } else {
                    cv.drawCircle(cx, cy, rr, p);   // op 不支持时至少别画成空白
                }
            } else if (kind == TOOL_COPY) {
                // 两张叠起来的纸：这是「复制」的通用画法（比锁链好认）。
                float pw = 10f * u;
                cv.drawRoundRect(new RectF(cx - pw * 0.75f, cy - pw * 0.6f,
                        cx + pw * 0.25f, cy + pw * 0.85f), 2f * u, 2f * u, p);
                cv.drawRoundRect(new RectF(cx - pw * 0.25f, cy - pw * 0.85f,
                        cx + pw * 0.75f, cy + pw * 0.6f), 2f * u, 2f * u, p);
            } else if (kind == TOOL_READ) {
                // 四行字，最后一行短 —— 「文章」这件事不用画书，画版面更快。
                for (int i = 0; i < 4; i++) {
                    float y = cy - 6.5f * u + i * 4.2f * u;
                    float half = (i == 3) ? 4f * u : 7.5f * u;
                    Path a = new Path();
                    a.moveTo(cx - 7.5f * u, y);
                    a.lineTo(cx - 7.5f * u + half * 2f, y);
                    cv.drawPath(a, p);
                }
            } else if (kind == TOOL_RELOAD) {
                // 一个开口的圆 + 箭头：浏览器里「刷新」的通用画法。
                // 圆环用 addArc 画（不是两段 drawArc 拼），角度只影响缺口位置，
                // 不影响形状 —— 缺的那一块正好放箭头。
                float rr = r * 1.02f;
                RectF box = new RectF(cx - rr, cy - rr, cx + rr, cy + rr);
                Path arc = new Path();
                arc.addArc(box, -55f, 300f);          // 从右上绕一圈，缺口在右上
                cv.drawPath(arc, p);
                // 箭头落在圆弧的起点（右上），朝顺时针方向偏一点。
                double st = Math.toRadians(-55);
                float ex = cx + (float) Math.cos(st) * rr;
                float ey = cy + (float) Math.sin(st) * rr;
                Path head = new Path();
                head.moveTo(ex - 3.1f * u, ey - 1.6f * u);
                head.lineTo(ex, ey);
                head.lineTo(ex - 0.4f * u, ey - 3.4f * u);
                cv.drawPath(head, p);
            } else {
                // 外部打开：一个方框 + 一支从框里射向右上角的箭头。
                float s = 7.5f * u;
                Path b = new Path();
                b.moveTo(cx - s, cy - s * 0.35f);
                b.lineTo(cx - s, cy + s);
                b.lineTo(cx + s * 0.35f, cy + s);
                b.lineTo(cx + s * 0.35f, cy + s * 0.35f);
                cv.drawPath(b, p);
                Path a = new Path();
                a.moveTo(cx + 0.5f * u, cy + 1.5f * u);
                a.lineTo(cx + s, cy - s);
                a.moveTo(cx + s * 0.35f, cy - s);
                a.lineTo(cx + s, cy - s);
                a.lineTo(cx + s, cy - s * 0.35f);
                cv.drawPath(a, p);
            }
        }
    }

    /**
     * 页面加载完，先看看「左栏是不是占了七成」，是的话收起来。
     *
     * 判据全在 `SIDE_JS` 里（三道闸 + 一次自检，见那个常量的注释）。
     * Java 这边只做三件事：把结果落到 `sideHidden`、更新按钮、第一次收起来时
     * 说一句话。
     *
     * ⚠️ 收完还要不要跑 `FIT_JS`，**必须等这一步有结果再决定**：
     *    `FIT_JS` 按「收之前」的宽度算缩放的话，收完页面变窄，那个缩放就偏小了
     *    （字比该有的更小）。所以手机版的适配放在这个回调里，不放在外面。
     */
    /** 「收左栏」最多试几次、隔多久。
     *
     *  🔴 为什么要试很多次而不是一次：办事系统（学生信息管理 / 请假管理 /
     *     打印中心…）是 **SPA** —— `onPageFinished` 那一刻 body 里只有一张
     *     `page-loader.gif`（实测 8 个元素），真正的界面要等 `index.js`
     *     （实测 9.4 MB）跑起来才画出来。0.21.0 只扫一次，对这类页面
     *     **必然扫空**，这就是用户说「一点没改善」的原因。
     *     20 × 600ms ≈ 12 秒。为什么留这么长：那 9.4 MB 的 index.js 在手机上
     *     首次要解析 + 执行，慢的机器三到五秒很正常，七秒不够保险。
     *     代价几乎为零 —— 只有 `pending`（元素还不到 40 个）才继续等，
     *     界面一画出来立刻就能判出 `none` / `collapsed` 并停手。
     */
    private static final int SIDE_RETRY_MAX = 20;
    private static final long SIDE_RETRY_MS = 600;

    private void applySide(WebView v) {
        if (v == null) return;
        final int gen = ++sideGen;      // 作废上一页排队中的重试
        sideHidden = false;
        // 🔴 2026-11-29 第二个原因（用户：「打开学习通作业时默认是打开题号列表」）：
        //    学习通作业页在**桌面排版**下是「左题目 70.8% / 右答题卡 29.2%」，
        //    正好落进 `SIDE_JS` 的三道闸（左栏 58%~92% 宽、内容区 < 45% 宽）
        //    ⇒ 被收掉的是**题目正文**，右边那排题号再被拉到 100% 宽，
        //    一进作业页看到的就是一整屏题号。
        //    学习通没有「左栏导航占七成」这种布局（那是教务/办事系统的桌面页），
        //    这个工具对它只有副作用，整站跳过。
        //    ⚠️ 手机版的整页适配要照做 —— 原来它挂在 `SIDE_JS` 返回 'none'
        //    的那个分支里，跳过之后不补就会少一次适配。
        String u = "";
        try { u = v.getUrl(); } catch (Throwable ignored) { }
        if (isChaoxing(u)) {
            if (!desktopMode) fitToScreen(v);
            return;
        }
        trySide(v, gen, 0);
    }

    /** 试一次「收左栏」；没成就在 `SIDE_RETRY_MS` 后再试，最多 `SIDE_RETRY_MAX` 次。
     *
     *  幂等：`SIDE_JS` 自己认「已经收好了」（`data-hyt-side='1'` 且节点还在），
     *  重复调用不会重复动 DOM。
     */
    private void trySide(final WebView v, final int gen, final int attempt) {
        if (v == null || gen != sideGen) return;   // 已经翻页，别在新页面上乱动
        try {
            v.evaluateJavascript(SIDE_JS, new ValueCallback<String>() {
                @Override
                public void onReceiveValue(String r) {
                    if (gen != sideGen) return;
                    if (r != null && r.indexOf("collapsed") >= 0) {
                        sideHidden = true;
                        if (!sideToastShown) {
                            sideToastShown = true;
                            Toast.makeText(WebActivity.this,
                                    "左栏占了七成屏，已经收起来。点右上角「更多」可以调出来",
                                    Toast.LENGTH_LONG).show();
                        }
                        // 手机版才做「整页缩进屏幕」，且必须在收完之后（理由见上）
                        if (!desktopMode) fitToScreen(v);
                        return;                 // 收好了，不用再试
                    }
                    // 🔴 只有 'pending'（界面还没画出来）才值得等。
                    //    'none' 说明页面上元素已经够多了、这页确实没有左栏 ⇒
                    //    **立刻**做手机版适配，别让正常页面白等七秒
                    //    （那会让所有页面都比 0.21.0 更迟钝，得不偿失）。
                    boolean pending = r != null && r.indexOf("pending") >= 0;
                    if (pending && attempt < SIDE_RETRY_MAX) {
                        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                            @Override
                            public void run() { trySide(v, gen, attempt + 1); }
                        }, SIDE_RETRY_MS);
                        return;
                    }
                    // 收工：要么这页没有左栏，要么等够久还是没画出来，正常适配
                    if (!desktopMode) fitToScreen(v);
                }
            });
        } catch (Throwable ignored) {
            // JS 关掉/页面崩了也要保证手机版的适配照常跑，别因为这一步卡住
            if (!desktopMode) fitToScreen(v);
        }
    }

    /** 用户点「菜单 / 收栏」：把左栏调出来或者再收起来。
     *
     *  🔴 没有可收的左栏时**要说话**（toast），不能点了没反应 ——
     *     「点了没反应」是用户最难自己判断的一种故障。 */
    private void toggleSide() {
        if (web == null) return;
        String js = sideHidden ? SIDE_SHOW_JS : SIDE_HIDE_JS;
        try {
            web.evaluateJavascript(js, new ValueCallback<String>() {
                @Override
                public void onReceiveValue(String r) {
                    if (r == null || r.indexOf("none") >= 0) {
                        Toast.makeText(WebActivity.this,
                                "这个页面没有可收起的左栏", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    sideHidden = r.indexOf("hidden") >= 0;
                }
            });
        } catch (Throwable ignored) {
            Toast.makeText(this, "这个页面没有可收起的左栏", Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * 用户点了「刷新」（工具箱里的「刷新」也走这里）。
     *
     * 🔴🔴 **`reload(` 只允许出现在这一个方法体里。** 2026-10-28 我在 `checkFit`
     *     里自动 reload 过一次，结果 CAS 的一次性票据被反复敲门，打成重定向环
     *     （整页白屏、进度条反复横跳、2.4 MB/s 一直跑）。自动路径里重新加载 =
     *     拿用过的票再敲门；用户主动点一下 = 和浏览器里按 F5 一样，票是当场换的。
     *
     * 2026-11-21 补充：**「加载失败」那一档也要重试**（用户报「zuawiki 打不开，
     * 刷新也看不出效果」）。但那一档不走这里直接 reload，而是走
     * {@link #reloadNoCache}，按 `RETRY_MS` 的阶梯最多三次（见 failOnce）。
     * 也就是说：允许重试，但不允许**循环** —— 判据 `check_webview_fit` 的 [9]
     * 仍然钉着「`reload(` 只在这个方法里」。
     */
    private void refreshPage() {
        if (web == null) return;
        // 先清「原地打转」的记账：不然用户连点四次刷新，会被自己的环检测
        // 拦下来还弹一个吓人的框。
        clearLoopGuard();
        // 刷新 = 重来一轮：hash 的补丁次数和「人碰过屏幕」都归零。
        // 不归零的话，刷新时 hash 又被 302 打掉（这一次会重新发请求），
        // 而 `userTouched` 还留着上一轮的值 ⇒ 一个人都补不回来，停在主页。
        hashTry = 0;
        userTouched = false;
        try { web.reload(); } catch (Throwable ignored) { }
    }

    /** 绕过缓存重新加载一次（工具箱「刷新」和「打不开时自愈」共用）。
     *
     *  ⚠️ 为什么需要它：WebView 默认会用磁盘缓存，站点更新了、或者上次存下了
     *  一份坏页面，普通 reload 还是那份 —— 用户说的「刷新也看不出来效果」。
     *  `LOAD_NO_CACHE` 只对**这一次**加载生效，`onPageFinished` 会还回 DEFAULT，
     *  不然接下来每张图都要重新下，流量白烧。
     */
    private void reloadNoCache() {
        if (web == null) return;
        try { web.getSettings().setCacheMode(WebSettings.LOAD_NO_CACHE); }
        catch (Throwable ignored) { }
        noCacheOnce = true;
        refreshPage();
    }

    /**
     * 这一次打不开：盖上说明层，并按 {@link #RETRY_MS} 排下一次重试。
     *
     * <p>闸门就是这条阶梯本身：同一个地址最多自动重试三次，三次用完就停在
     * 「稍后再试」+ 两颗按钮上，**不会无限重载**（2026-10-28 在 onPageFinished
     * 里 reload 踩过一起进度条永远在跑的环）。换地址、或者隔了一分钟以上再失败，
     * 都算新的一轮，计数从头开始。
     *
     * @param canRetry 证书那种错重试也没用，传 false 就只盖说明层不重排
     */
    private void failOnce(String url, boolean canRetry) {
        if (web == null) return;
        long now = System.currentTimeMillis();
        if (!url.equals(retryUrl) || now - retryAt > 60000) {
            retryUrl = url;
            retryN = 0;
        }
        retryAt = now;
        cancelRetry();
        if (!canRetry || retryN >= RETRY_MS.length) {
            showErr(false);
            return;
        }
        final int wait = RETRY_MS[retryN];
        retryN++;
        showErr(true);
        retryTask = new Runnable() {
            @Override public void run() {
                retryTask = null;
                if (web == null) return;
                // 等的这几秒里人可能已经退出去、点了别的链接 —— 那就别把他拽回来。
                if (!url.equals(web.getUrl())) return;
                reloadNoCache();
            }
        };
        try { web.postDelayed(retryTask, wait); } catch (Throwable ignored) { }
    }

    private void cancelRetry() {
        if (retryTask == null || web == null) return;
        try { web.removeCallbacks(retryTask); } catch (Throwable ignored) { }
        retryTask = null;
    }

    private void resetRetry() {
        retryN = 0;
        retryUrl = "";
        retryAt = 0;
    }

    /** 盖 / 收「没连上」那一层。`retrying` 用于区分「正在自动重试」和「试完了」。 */
    private void showErr(boolean retrying) {
        if (errBox == null) return;
        errBox.setVisibility(View.VISIBLE);
        if (errHint != null) {
            errHint.setText(retrying ? "正在重试，请稍候。" : "这个网站有时连不上，稍后再试。");
        }
        if (errAgain != null) {
            errAgain.setEnabled(!retrying);
            errAgain.setAlpha(retrying ? 0.45f : 1f);
        }
    }

    private void hideErr() {
        if (errBox != null) errBox.setVisibility(View.GONE);
    }

    /** 那一层说明：一句话 + 两颗按钮。
     *
     *  <p>为什么不直接用 WebView 自己的错误页：它是英文的、而且只有一句
     *  「Webpage not available」。用户报「打不开」时，看到的其实就是这一屏 ——
     *  既不知道等一等会不会好，也不知道还有别的办法。这里把两件事都写清楚：
     *  正在重试（等它）、以及「用浏览器打开」（换一条路）。
     */
    private View buildErrBox(int cCard, int cText, int cSub, int cLine) {
        FrameLayout wrap = new FrameLayout(this);
        wrap.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // 和网页同一块底色：错误页也是「这一页的内容」，不该露出别的层次
        wrap.setBackgroundColor(cCard);
        wrap.setVisibility(View.GONE);
        // 挡住底下那层：否则重试期间手指一滑、点在看不见的网页上又触发一次跳转
        wrap.setClickable(true);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.CENTER;
        blp.leftMargin = dp(32);
        blp.rightMargin = dp(32);
        box.setLayoutParams(blp);

        TextView title = new TextView(this);
        title.setText("这个网站暂时没连上");
        title.setTextSize(17);
        title.setTextColor(cText);
        title.setGravity(Gravity.CENTER);
        box.addView(title);

        errHint = new TextView(this);
        errHint.setTextSize(13);
        errHint.setTextColor(cSub);
        errHint.setGravity(Gravity.CENTER);
        errHint.setPadding(0, dp(8), 0, dp(22));
        box.addView(errHint);

        errAgain = new TextView(this);
        errAgain.setText("再试一次");
        errAgain.setTextSize(15);
        // 跟着 colAccent 走（浅 #2f6bee / 深 #5a8cff），别在这里再写一份色值 ——
        // 之前写死 #007aff，深色下这颗按钮是浅底上那种蓝，落在墨蓝页面上发灰。
        errAgain.setTextColor(colAccent);
        errAgain.setGravity(Gravity.CENTER);
        errAgain.setPadding(0, dp(12), 0, dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor((colAccent & 0x00ffffff) | 0x14000000);   // 8% 的主色：看得出是按钮，不抢眼
        bg.setCornerRadius(dp(22));
        bg.setStroke(1, (colAccent & 0x00ffffff) | 0x33000000);
        errAgain.setBackground(bg);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        errAgain.setLayoutParams(alp);
        errAgain.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                // 人主动点 = 不计入自动重试的额度，也不会被「同址太频繁」卡住
                resetRetry();
                loadFailed = false;
                showErr(true);
                reloadNoCache();
            }
        });
        box.addView(errAgain);

        TextView open = new TextView(this);
        open.setText("用浏览器打开");
        open.setTextSize(15);
        open.setTextColor(cSub);
        open.setGravity(Gravity.CENTER);
        open.setPadding(0, dp(16), 0, dp(6));
        open.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openExternal(); }
        });
        box.addView(open);

        wrap.addView(box);
        errBox = wrap;
        return wrap;
    }

    /** 清掉环检测的记账（用户主动操作时用，见 `refreshPage`）。 */
    private void clearLoopGuard() {
        loadTrail.clear();
        loadTimes.clear();
        loopBrokenFor = "";
    }

    /**
     * 记一笔「又开始加载了」，顺便判断是不是在原地打转。
     *
     * ================================================================
     * 为什么 App 自己要认这件事（2026-10-28）
     * ================================================================
     * 用户连着报了四次「校园页面无限加载、进度条反复横跳」，而我手上只有
     * 一张白屏截图和状态栏上那个「2.40 MB/s」—— **一个地址都没有**。
     * 于是只能一轮轮猜（cookie 罐子、内核版本、缩放比例），猜了四轮。
     *
     * 环到底在哪几个地址之间转，只有手机上知道。与其继续猜，不如让 App
     * 自己认出来并**当场说出来**：同一个地址在 8 秒内出现 4 次，那不可能是
     * 正常导航（正常的一次 CAS 往返是 `A → sfrz/login → A?ticket=...`，
     * 三个地址互不相同，不会误判）。
     *
     * 认出来之后做两件事：
     *   ① `stopLoading()` —— 一个转不完的圈没有任何价值，停掉比让它转着好；
     *   ② 弹一个框，把转的那串地址列出来 —— 用户截图发过来，我就能直接定位。
     *
     * ⚠️ 阈值放宽到「4 次 / 8 秒」，且只统计**完全相同**的地址：
     *    宁可漏判（那就退回「一直转圈」），也不要误判正常页面。
     */
    private void noteLoad(WebView v, String u) {
        try {
            if (v == null || u == null || u.isEmpty()) return;
            long now = System.currentTimeMillis();
            while (!loadTimes.isEmpty() && now - loadTimes.get(0) > 8000) {
                loadTimes.remove(0);
                loadTrail.remove(0);
            }
            loadTrail.add(u);
            loadTimes.add(now);
            int same = 0;
            for (int i = 0; i < loadTrail.size(); i++) {
                if (loadTrail.get(i).equals(u)) same++;
            }
            if (same < 4) return;
            if (u.equals(loopBrokenFor)) return;      // 已经断过一次，别再弹
            loopBrokenFor = u;
            try { v.stopLoading(); } catch (Throwable ignored) { }
            showLoop(same);
        } catch (Throwable ignored) {
            // 诊断/兜底功能不许把主功能拖垮
        }
    }

    /** 把环的形状摆给用户看 —— 这一屏就是我要的证据。 */
    private void showLoop(int times) {
        if (isFinishing()) return;
        StringBuilder sb = new StringBuilder();
        sb.append("这个页面在 8 秒里 ").append(times).append(" 次回到同一个地址，")
          .append("已经停止加载 —— 再等也不会有结果。\n\n");
        java.util.LinkedHashSet<String> uniq =
                new java.util.LinkedHashSet<String>(loadTrail);
        int i = 0;
        for (String s : uniq) {
            if (i++ >= 6) { sb.append("…（还有更多）\n"); break; }
            sb.append(i).append(". ").append(s).append('\n');
        }
        sb.append("\n请把这一屏截图发给开发者，就能定位到是哪一步在打转。");
        try {
            new AlertDialog.Builder(darkCtx(this))
                    .setTitle("页面在来回跳")
                    .setMessage(sb.toString())
                    .setPositiveButton("知道了", null)
                    .show();
        } catch (Throwable t) {
            // 弹不出来就退回 toast（框起不来不能连消息都没有）
            try {
                Toast.makeText(this, "页面在来回跳，已停止加载", Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) { }
        }
    }

    /**
     * 跑一遍 `FIT_JS`，450ms 后**回读自检**；装不下就报出来，**不动页面**。
     *
     * 🔴 2026-10-28 改：原来这里只「叫它一声」，注释还写着「别指望判断有没有生效」——
     *    那句话是错的。`FIT_JS` 的每一条路都可能**静默失效**：改 `meta viewport`
     *    在多数 WebView 上不会重新布局，`zoom` 在部分内核上赋值不报错也不生效。
     *    而我看不见，就等于没发生 —— 用户连报四次「页面还是加载不出来」，
     *    就是因为我一直在 Playwright 里自证，从没在真机上量过一次。
     *
     * 三段：
     *   ① 叫 JS 去缩（viewport → body.zoom → html.zoom → transform，全在页面内）；
     *   ② 450ms 后回读 `FIT_CHECK_JS`，拿真实的 vis / w / zoom / chrome；
     *   ③ 还没装下 ⇒ **弹一行数字**（vis/w/chrome/zoom），绝不再动导航。
     *
     * 🔴🔴 第 ③ 步原来写的是 `setInitialScale` + `reload()`。那是错的，而且很严重：
     *    用户从「页面被挤成一条缝」变成「整页白屏 + 进度条反复横跳 + 2.4 MB/s」。
     *    CAS 的票是一次性的，reload = 拿用过的票再敲一次门 ⇒ 被拒 ⇒ 跳登录 ⇒
     *    又跳回来 ⇒ 环。而 `onPageStarted` 每次因 URL 变化把标志重置，reload 停不下来。
     *    ⇒ 页面适配**只能做不改导航的动作**；做不到就如实报数，别赌一次重载。
     */
    private void fitToScreen(WebView v) {
        if (v == null) return;
        try {
            v.evaluateJavascript(FIT_JS, null);
        } catch (Throwable ignored) {
            // 适配失败不影响页面能看（大不了右边要横向滚），
            // 不能因为这一句把整页拖垮。
        }
        // 450ms 后量一次：装下了就什么都不做；没装下就**报出来**（toast）。
        // ⚠️ 这里**不做任何会触发重新加载的动作** —— 理由见 `checkFit` 上面那段。
        v.postDelayed(new Runnable() {
            @Override public void run() { checkFit(v); }
        }, 450);
    }

    /** `fitToScreen` 的第二段：量一次，装不下就报出来。
     *
     *  🔴🔴 **绝对不许在这里 `reload()`。** 2026-10-28 我加过「`setInitialScale`
     *     + `reload()`」的原生兜底，结果用户从「页面被挤成一条缝」变成
     *     「整页白屏、进度条反复横跳、2.4 MB/s 一直跑」——
     *     因为 CAS 的票是**一次性**的：reload 等于拿用过的票再敲一次门，
     *     被拒 → 跳登录 → 又跳回来 → 成环。而 `onPageStarted` 每次都因 URL
     *     变了把「已经兜过底」的标志重置，于是 reload 停不下来。
     *    ⇒ 页面适配这件事，**只能做「不改导航」的动作**（CSS zoom / transform）。
     *      做不成就如实说，让用户截图，而不是赌一次重载。
     */
    private void checkFit(final WebView v) {
        if (v == null) return;
        try {
            v.evaluateJavascript(FIT_CHECK_JS, new ValueCallback<String>() {
                @Override public void onReceiveValue(String raw) {
                    String[] m = parseFit(raw);   // {vis, w, chrome, zoom, tf, fit}
                    if (m == null) return;
                    int vis, w;
                    try { vis = Integer.parseInt(m[0]); w = Integer.parseInt(m[1]); }
                    catch (Throwable e) { return; }
                    if (vis <= 0 || w <= 0) return;
                    if (w <= vis * 1.05) return;          // 装下了，收工
                    // 🔴🔴 2026-11-29：**没动过这一页就别报**。
                    //
                    //    这条自检的语义是「我叫它缩，它缩了没有」，不是
                    //    「这一页比屏幕宽不宽」。两者只在「`FIT_JS` 决定动手」
                    //    时才等价 —— 而它在动手之前有两条**主动放弃**的路
                    //    （见 `FIT_JS` 里的三道纪律）：
                    //      ① 页面自己能横向滚（`overflow-x` 不是 hidden）
                    //         ⇒ 交给浏览器原生滚动，不接管；
                    //      ② 浏览器自己已经缩过了（`visualViewport.scale != 1`）
                    //         ⇒ 再缩就是叠乘。
                    //    这两条都是「我**选择**不动」，不是「我动了但没成功」。
                    //    原来两种都报，于是：
                    //
                    //    学习通作业页（手机版）真机数据 `vis=360 w=1200
                    //    zoom=无 tf=无` —— 可见内容明明按 360 正常排版（题干
                    //    正常换行、四个选项都在屏内），只是某个元素把
                    //    `documentElement.scrollWidth` 撑到了 1200。
                    //    `FIT_JS` 按纪律没动它，`checkFit` 却照着 1200 判
                    //    「适配失败」，于是每进一次作业页就弹一行数字
                    //    （用户报的「默认不展开侧栏了，但会提示这个」）。
                    //
                    //    `data-hyt-fit` 正是「我决定动手了」的记号（它记在
                    //    **改之前**，失败了也不重试）。只认它是唯一准确的分界。
                    if (!"1".equals(m[5])) return;
                    // 没装下 ⇒ 三条 JS 路都没成功。**只报，不动页面。**
                    // 同一个 URL 只报一次，否则 CAS 重定向会让它连弹好几遍。
                    String u = "";
                    try { u = String.valueOf(v.getUrl()); } catch (Throwable ignored) { }
                    if (u.equals(fitWarnedUrl)) return;
                    fitWarnedUrl = u;
                    String tip = "这一页装不进屏幕，可以双指缩小看 vis=" + vis + " w=" + w
                            + " chrome=" + m[2] + " zoom=" + (m[3].isEmpty() ? "无" : m[3])
                            + " tf=" + (m[4].isEmpty() ? "无" : m[4]);
                    try {
                        Toast.makeText(WebActivity.this, tip, Toast.LENGTH_LONG).show();
                    } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable ignored) { }
    }

    /** 解 `evaluateJavascript` 的回读值。它会把 JS 的返回值**再包一层引号并转义**，
     *  所以要先解一层 JSON 拿到里面的字符串，再解第二层拿到对象。
     *  返回 `{vis, w, chrome, zoom, tf, fit}` 六个字符串；解不出来返回 null。
     *  `fit` 是 `data-hyt-fit`（`"1"` = `FIT_JS` 真的动过这一页），判「要不要报警」靠它。 */
    private static String[] parseFit(String raw) {
        if (raw == null) return null;
        try {
            Object outer = new JSONTokener(raw).nextValue();
            if (!(outer instanceof String)) return null;
            JSONObject j = new JSONObject((String) outer);
            return new String[]{
                    String.valueOf(j.optInt("vis", 0)),
                    String.valueOf(j.optInt("w", 0)),
                    j.optString("chrome", "?"),
                    j.optString("zoom", ""),
                    j.optString("tf", ""),
                    j.optBoolean("fit", false) ? "1" : "",
            };
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 等 cookie 真的进了 WebView 的罐子，再 loadUrl。
     *
     * ================================================================
     * 这是「点一下直接进」最隐蔽的失败方式（2026-10-27 补）
     * ================================================================
     * `CookieManager.setCookie()` 不保证在调用返回时就已落到 WebView 的存储里，
     * `flush()` 更是「排到磁盘」的异步动作。紧跟其后 `loadUrl()`，页面请求很可能
     * 跑在写 cookie 之前 —— CAS 收不到 CASTGC，老老实实弹登录页。
     *
     * 要命的是它的**表现和「身份证真的过期了」一模一样**：不报错、日志干净、
     * 网页就是让你登一次。于是被当成「本来就要重登」放过 —— 用户的原话正是
     * 「跳转完还需要再次登录」。
     *
     * ================================================================
     * 为什么不是 `flush(回调)`
     * ================================================================
     * `CookieManager` 只有无参的 `flush()`；带回调的是 `removeAllCookies` 那些。
     * 所以「等落盘完成」这条路走不通，只能**自己读回来验**：
     * 拿刚写进去的那个地址去 `getCookie()`，读得到就说明生效了。
     *
     * 这比「睡 200 毫秒赌它写完」强的地方在于：它是**可观测的**。
     * 慢的机器上多轮询几次，快的机器上第一次就过 —— 不靠猜一个固定的数。
     *
     * 兜底：最多等 800ms。等不到也得开 —— 宁可进去自己登一次，
     * 也不能让用户对着白屏。
     */
    private void loadWhenCookiesReady(final String url) {
        // 这次一条 cookie 都没写（公开站）⇒ 没什么可等的，直接开。
        if (injectedCount <= 0 || injectedProbe.isEmpty()) {
            web.loadUrl(url);
            return;
        }
        final long deadline = System.currentTimeMillis() + 800;
        final Runnable poll = new Runnable() {
            @Override
            public void run() {
                boolean ready = false;
                try {
                    String ck = CookieManager.getInstance().getCookie(injectedProbe);
                    ready = ck != null && !ck.isEmpty();
                } catch (Throwable ignored) {
                    // 读不出来就当没生效，按超时处理
                }
                if (!ready && System.currentTimeMillis() < deadline) {
                    web.postDelayed(this, 40);      // 40ms 一轮，最多 20 轮
                    return;
                }
                if (web != null) web.loadUrl(url);
            }
        };
        web.post(poll);
    }

    // ------------------------------------------------------------ cookie 搬运

    /**
     * 把 HttpURLConnection 那个罐子里的 cookie 全部倒进 WebView 的罐子。
     *
     * 返回：罐子里**有没有这次要用的那张「身份证」**（不是「倒了几条」）。
     *
     * 🔴 两种身份不能混判：
     *    - 学习门户认 `CASTGC`（在 `sfrz.zua.edu.cn` 上）。用户点的应用在
     *      `xssq.zua.edu.cn` 上 —— 按「目标域名有没有 cookie」判断会永远是 0，
     *      但免登录其实是能成的。
     *    - 学习通认 `.chaoxing.com` 域下的 `UID` / `_uid`。拿 CASTGC 去判断
     *      学习通，会在「门户登着、学习通没登」时给出「已过期」的假提示；
     *      反过来「学习通登着、门户没登」时又什么都不说，用户点进去撞登录页。
     *
     * 具体的「一条 cookie 该写成哪一行」在 CookieJar 里 —— 那段逻辑不碰
     * android.*，所以在电脑上能真跑测试（_lab/portal/CookieJarTest.java）。
     */
    private boolean injectCookies(CookieManager wc, String targetUrl) {
        boolean hasId = false;
        boolean cx = isChaoxing(targetUrl);
        try {
            java.net.CookieHandler h = java.net.CookieHandler.getDefault();
            if (!(h instanceof java.net.CookieManager)) return false;
            java.util.List<CookieJar.Pair> pairs =
                    CookieJar.toPairs(((java.net.CookieManager) h).getCookieStore());
            hasId = cx
                    ? (CookieJar.has(pairs, "UID") || CookieJar.has(pairs, "_uid"))
                    : CookieJar.has(pairs, "CASTGC");
            for (CookieJar.Pair p : pairs) {
                try {
                    wc.setCookie(p.url, p.line);
                    injectedCount++;
                    // 第一条的地址留着当「验生效」的探针（见 loadWhenCookiesReady）
                    if (injectedProbe.isEmpty()) injectedProbe = p.url;
                } catch (Throwable ignored) { }
            }
            wc.flush();
        } catch (Throwable ignored) {
            // 搬运失败就当没有登录态：界面会提示「进去要重新登一次」，
            // 不影响窗口本身能打开。宁可降级，也别白屏。
        }
        return hasId;
    }

    /** 这个地址是不是学习通的。域名判断放宽到子域（mooc1./passport2./mobilelearn. 都算）。 */
    private static boolean isChaoxing(String url) {
        return CxCookies.isChaoxing(url);
    }

    /**
     * 把 **WebView 罐子**里的 cookie 搬回 **java.net 罐子**（回灌）。
     *
     * ================================================================
     * 为什么必须补这一步（2026-10-25 用户报的 bug）
     * ================================================================
     * 症状原话：「明明已经登录了学习通，点重新检查的时候还是说学习通未登录」。
     *
     * 路径是这样的：
     *   1. 学习页有个「打开学习通」按钮 → NativeApi.openWeb → 这个 Activity。
     *   2. 进去时罐子里没有 UID，所以先弹「学习通登录已过期，进去要重新登一次」。
     *   3. 用户在**这个 WebView 里**登录了。cookie 落在
     *      `android.webkit.CookieManager` —— 那是另一个罐子。
     *   4. 回到主界面点「重新检查」→ `Android.cxHasLogin()` 读的是
     *      `java.net.CookieManager`，那里一条都没有 ⇒ 说「还没登录学习通」。
     *
     * 用户看到的是「我明明登录了」，App 看到的是「没登录」。两边都没错，
     * 错的是**中间那趟搬运只做了单向**。
     *
     * ================================================================
     * 为什么可以「猜」着写回去
     * ================================================================
     * 原来这里写着「不回灌」，理由是 webkit 的 `getCookie()` 只给
     * `a=1; b=2`，拿不到 Domain / Path / 过期时间，硬猜容易写坏。
     *
     * 那个顾虑对**跨子域**的 cookie 成立，但有一个不需要猜的办法：
     * **按 host 逐个问、问到哪条就按那个 host 原样写回**。
     * 同一张 UID 在 mooc1 / mooc1-api / mooc2-ans 上都会被问出来，
     * 于是每个 host 各得一份「仅此域名」的副本 —— 对「发请求时带不带上」
     * 这件事来说，和一张 `.chaoxing.com` 的域 cookie 效果相同。
     *
     * ⚠️ 必须 `setDomain(host)` 显式写上：不写的话 `dumpCookies()` 导出成
     *    `domain: ""`，而 `CxNet.loadCookies()` 对空 domain 是**直接丢掉**的
     *    （`if (host.isEmpty()) continue;`）⇒ 重启一次又白干。
     *
     * @return 搬回来几条（0 = 这个罐子里本来就没有）。
     */
    private int syncBackCookies(String url) {
        // 实现搬到 CxCookies（2026-11-19）：扫描在判定「登录过期」之前也要
        // 走同一条搬运，两处各写一份必然走岔。
        return CxCookies.syncBack(url);
    }

    /**
     * 补 hash 的第二次机会在什么时候（毫秒，从 onPageFinished 起算）。
     *
     * <p>为什么要三次：SPA 的挂载是异步的，快的 200ms、慢的（真站那个一两兆的
     * 包）要一两秒。补早了，它挂载时按启动那一刻的空 hash 又 replace 回默认
     * 首页；补晚了，人已经盯着主页看了两秒。三次阶梯覆盖两头。
     *
     * <p>次数由 {@link #hashTry} 单独封顶（4 次），这里多排几次不会变成拉锯：
     * 到位就 return、人碰过屏幕就收手。
     */
    private static final long[] HASH_RETRY_MS = { 550, 1600, 3200 };

    /**
     * 把进窗口时的 hash 补回去（只有 `startHash` 非空才管）。
     *
     * <p>四条闸门，缺一条就会捣乱：
     * <ol>
     *   <li><b>主机必须相同</b> —— 还在 `sfrz.zua.edu.cn` 的登录页上补 hash 没有意义，
     *       那一页根本不认我们的路由。</li>
     *   <li><b>得在同一个应用下</b>（path 前缀），别把别的站的路由塞进来。</li>
     *   <li><b>跳过 `shiro-cas` 那一跳</b> —— 那会儿前端正在拿票据换会话，
     *       这时候改 hash 会被它随后的跳转覆盖掉，白补还多记一次次数。</li>
     *   <li><b>hash 闸门分两档</b>（见下面那段）。</li>
     * </ol>
     *
     * <p>用 `location.hash = …` 而不是 `loadUrl(startUrl)`：后者会**再发一次网络请求**，
     * 又吃一遍 shiro 的 302，hash 再丢一次，于是无限循环。
     *
     * ================================================================
     * 🔴 2026-11-20 第二次修：闸门 4 原来是「hash 必须为空 / `#/`」——
     *    这个条件在真站上**永远不成立**，所以 v36 加的这一整段从来没生效过。
     * ================================================================
     * 用 `_lab/out/_fake_sch.py`（一比一模仿 shiro 302 + umi 默认路由）量到的：
     *
     *     点请假 → …/lyuapServer/login?service=…shiro-cas?p1=…#/sm-holiday/student/index
     *     登录后 → …/ydxg/#/workplace          ← hash 变成了 `#/workplace`
     *
     * 也就是说：人根本没机会「自己翻走」—— **是 SPA 自己** 把空 hash 换成了
     * 默认首页（umi 的 redirect）。老代码把这一下当成「用户自己翻到详情页了，
     * 别抢」，于是永远停在 `#/workplace`，人看到的就是主页。
     *
     * 现在改成：**第一次到我方站点时无条件补**（`hashTry == 0`），
     * 之后就退回严格档（只补空 / `#/`）—— 人真的自己翻走了就不再拽他。
     * 这样最多补 3 次就收手，不会变成新的来回跳。
     */
    private void restoreHash(WebView v, String u) {
        if (startHash.isEmpty() || u == null || hashTry >= 4) return;
        Uri cur = Uri.parse(u);
        Uri st = Uri.parse(startUrl);
        String ch = cur.getHost();
        String sh = st.getHost();
        if (ch == null || sh == null || !ch.equalsIgnoreCase(sh)) return;
        String cp = cur.getPath() == null ? "" : cur.getPath();
        String sp = st.getPath() == null ? "" : st.getPath();
        if (sp.endsWith("/")) sp = sp.substring(0, sp.length() - 1);
        if (!sp.isEmpty() && !cp.startsWith(sp)) return;
        if (cp.contains("shiro-cas")) return;
        String cf = cur.getFragment() == null ? "" : cur.getFragment();
        if (cf.equals(startHash)) return;                 // 已经到位
        // 第一档：进门后的第一次，不管当前 hash 是什么都补（SPA 自己跳的默认首页也算）。
        // 第二档：补过一次之后，只有**人自己动过屏幕**才收手。看 hash 长什么样
        //   不行 —— SPA 的默认路由也是非空的 `/workplace`，和人翻走的详情页
        //   长得一样（见 `userTouched` 那段）。
        if (hashTry > 0 && userTouched) return;
        hashTry++;
        String lit = "\"" + startHash.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        try {
            v.evaluateJavascript(
                    "(function(){try{var t=\"#\"+" + lit + ";"
                    + "if(location.hash===t)return 2;"
                    + "location.hash=t;return 1}catch(e){return -1}})()", null);
        } catch (Throwable ignored) { }
    }

    /**
     * 这一页是不是「已经进了教务系统首页」。
     *
     * <p>认的是 `homeExt`：正方教务登录成功后就 302 到这里
     * （`/eams/homeExt.action`），没登上时停在 `loginExt.action`。
     * 只看主机名会被「登录页本身就在这个域下」骗过去 —— 必须同时认路径。
     *
     * <p>⚠️ 别把它写成「没有 password 输入框就算登上了」：密码错误的提示页
     * 也可能不再渲染那个框，于是错密码被当成成功，主界面接着同步一次、
     * 失败，用户看到的还是原来那句错。宁可漏判（用户自己按返回），不要误判。
     */
    private static boolean isEamsHome(String u) {
        if (u == null || u.isEmpty()) return false;
        String s = u.toLowerCase(java.util.Locale.ROOT);
        return s.indexOf("jwglxt.zua.edu.cn") >= 0 && s.indexOf("homeext") >= 0;
    }

    // ------------------------------------------------------------ 导航

    /** true = 我拦下了，别让 WebView 自己加载。 */
    private boolean handleUrl(String u) {
        if (u == null || u.isEmpty()) return true;
        if (u.startsWith("http://") || u.startsWith("https://")) return false;
        // tel: / mailto: / intent: 这些交给系统 —— 学校页面上的「打电话给辅导员」
        // 之类，WebView 自己是不认的，点了没反应会让人以为坏了。
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(u));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable ignored) { }
        return true;
    }

    private void goBackOrClose() {
        if (web != null && web.canGoBack()) {
            web.goBack();
            refreshBackLabel();
        } else {
            finish();
        }
    }

    /** 能往回退叫「返回」，退无可退叫「关闭」—— 两个词对应两种真实结果。
     *
     *  2026-11-14（0.52.3 v6）：这个按钮从一个文字按钮改成了箭头图标，
     *  所以这里不改字、只改**读屏念的那句话**。视觉上箭头在两种情况下
     *  长得一样（这是图标按钮的通病，系统浏览器也一样）：用户点下去，
     *  有上一页就退、没有就关，两种结果都符合「往回走」的预期。 */
    private void refreshBackLabel() {
        if (backBtn == null || web == null) return;
        backBtn.setContentDescription(web.canGoBack() ? "返回" : "关闭");
    }

    /**
     * 回灌 + 落盘。`onPageFinished` 和 `onPause` 都会调，所以必须幂等。
     *
     * 🔴 为什么还要落盘：回灌只改**内存里的** java.net 罐子，App 一退出就没了。
     *    而 `CredStore` 里那份是 native.js 在 `/api/cx/login` 时写的 ——
     *    用户要是在 WebView 里登的，那份从来没被更新过。
     *    不补这一步，表现是「这次能用，下次开 App 又变未登录」。
     */
    private void persistBack(String url) {
        try {
            int n = syncBackCookies(url);
            if (n <= 0) return;
            if (isChaoxing(url) && CxNet.hasLogin()) {
                CredStore.saveCx(CxNet.dumpCookies());
            }
        } catch (Throwable ignored) {
            // 落盘失败不影响本次使用，下次重登一次而已
        }
    }

    /**
     * 系统主题被换了（深色 ⇄ 浅色）—— 自己重建一次。
     *
     * <p>🔴 2026-11-18 体检发现的缺口。清单里写了 `uiMode`，意思是「**别重建，
     * 你自己处理**」。可这个 Activity 一行都没处理：顶栏的六个颜色、返回箭头、
     * 进度条、面板底色全是 onCreate 里算好后塞进 View 的，主题变了它们不会动。
     * 症状是「在系统里切了深色，进网页还是一整条浅灰顶栏」—— 看着像没跟上系统，
     * 退出重进又好了，所以很容易被当成偶发。
     *
     * <p>重建最省事也最不会漏：颜色、图标、模式记忆全部按新主题重算一遍。
     * 代价是网页重新加载一次；把当前地址写回 intent，用户还停在原来那一页。
     */
    @Override
    public void onConfigurationChanged(Configuration cfg) {
        super.onConfigurationChanged(cfg);
        int now = cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (now == uiModeAt) return;
        uiModeAt = now;
        try {
            if (lastUrl != null && (lastUrl.startsWith("http://")
                    || lastUrl.startsWith("https://"))) {
                getIntent().putExtra(EXTRA_URL, lastUrl);
            }
        } catch (Throwable ignored) { }
        recreate();
    }

    @Override
    protected void onPause() {
        // 用户可能登录完直接按 Home / 返回键走人，onPageFinished 之后
        // 还有可能再发生跳转 ⇒ 这里再搬一次。幂等，重复搬不会写坏。
        try {
            if (web != null) persistBack(web.getUrl());
        } catch (Throwable ignored) { }
        super.onPause();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        // 浮层先收：面板开着时按返回，用户想的是「关掉这个抽屉」，
        // 不是「退回上一页」（退了他还得再点一次返回才关得掉抽屉）。
        if (toolOpen) {
            closeTools();
            return;
        }
        if (findBar != null && findBar.getVisibility() == View.VISIBLE) {
            hideFindBar();
            return;
        }
        goBackOrClose();
    }

    /**
     * 文件选择器回来了。
     *
     * 🔴 三条铁律：
     *   1. `fileCb` 必须回调**恰好一次**，不管用户是选了、取消了、还是没选就返回。
     *      不回调 = 网页那个 file input 永远停在「选择中」，再点没反应。
     *   2. 取消要回 `null`（不是空数组）—— 空数组会被当成「选了 0 个文件」，
     *      有些表单会因此把已上传的附件清掉。
     *   3. 多选要按 `ClipData` 逐个取；只取 `getData()` 会丢掉除第一个以外的。
     */
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req != REQ_FILE) {
            super.onActivityResult(req, res, data);
            return;
        }
        if (fileCb == null) return;                // 已经被别处了结过，别再回调第二次
        Uri[] out = null;
        if (res == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int n = data.getClipData().getItemCount();
                java.util.ArrayList<Uri> list = new java.util.ArrayList<Uri>();
                for (int i = 0; i < n; i++) {
                    Uri u = data.getClipData().getItemAt(i).getUri();
                    if (u != null) list.add(u);
                }
                if (!list.isEmpty()) out = list.toArray(new Uri[0]);
            } else if (data.getData() != null) {
                out = new Uri[] { data.getData() };
            }
        }
        try { fileCb.onReceiveValue(out); } catch (Throwable ignored) { }
        fileCb = null;
    }

    /**
     * 「允许使用你的位置？」回来了（见 onGeolocationPermissionsShowPrompt）。
     *
     * 🔴 一定要给页面一个答复：允许就说 true，拒绝就说 false。不回调的话
     *    网页那边的 `getCurrentPosition` **永远不返回** —— 不报错、不走
     *    fail 回调，界面上就是一个转不完的圈。
     * 🔴 只批「大致位置」也算给（Android 12 起系统允许只勾这一档），
     *    因为请销假只要一个大概的城市/校区，精度不是重点。
     */
    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req != REQ_GEO) return;
        GeolocationPermissions.Callback cb = geoCb;
        String origin = geoOrigin;
        geoCb = null;
        geoOrigin = null;
        if (cb == null) return;
        boolean granted = false;
        for (int r : res) {
            if (r == PackageManager.PERMISSION_GRANTED) { granted = true; break; }
        }
        try { cb.invoke(origin, granted, granted); } catch (Throwable ignored) { }
    }

    @Override
    protected void onDestroy() {
        // 页面在等「选文件」的时候被关掉 ⇒ 必须回一个 null 了结掉，
        // 不然那个回调对象连同 Activity 一起被攥住。
        if (fileCb != null) {
            try { fileCb.onReceiveValue(null); } catch (Throwable ignored) { }
            fileCb = null;
        }
        // WebView 不 destroy 会攥着 Activity 不放，来回开关几次就 OOM
        if (web != null) {
            try {
                web.stopLoading();
                web.setWebChromeClient(null);
                web.destroy();
            } catch (Throwable ignored) { }
            web = null;
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------ 杂项

    private boolean isDark() {
        return (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    /**
     * 系统画的弹层（PopupMenu / AlertDialog）要用的 Context。
     *
     * 清单里只有一个 Light 主题，弹层的底色/文字色全从「构造时那个 Context 的
     * 主题」里取 —— 不包这一层，深色模式下点 ⋮ 就是一块白板压在墨蓝页面上。
     * 样式见 res/values/styles.xml 的 AppTheme_Menu / AppTheme_MenuL。
     */
    private Context darkCtx(Context base) {
        return new ContextThemeWrapper(base,
                isDark() ? R.style.AppTheme_Menu : R.style.AppTheme_MenuL);
    }

    /** 状态栏/导航栏跟着明暗走。和 MainActivity 里那段一样，故意没抽公共类：
     *  那边是能跑的老代码，为了省 8 行去动它不划算。
     *  🔴 四个色值必须和 MainActivity.applySystemBars 逐字相同 —— 两个 Activity
     *     交替出现在前台，差一档就是「回主界面时状态栏跳一下」。 */
    private void applySystemBars(boolean dark) {
        Window w = getWindow();
        w.setStatusBarColor(Color.parseColor(dark ? "#0b1322" : "#edf6ff"));
        w.setNavigationBarColor(Color.parseColor(dark ? "#16223a" : "#ffffff"));
        View dv = w.getDecorView();
        int flags = dv.getSystemUiVisibility();
        if (dark) flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        else flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        dv.setSystemUiVisibility(flags);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** 小数版。图标是按 1dp 的一半调出来的（笔画对齐像素），需要一个 float 的换算。 */
    private float dpf(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
