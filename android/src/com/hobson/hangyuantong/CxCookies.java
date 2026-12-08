package com.hobson.hangyuantong;

import android.net.Uri;
import android.webkit.CookieManager;

import java.net.HttpCookie;

/**
 * 把 **WebView 罐子**里的 cookie 搬回 **java.net 罐子**。
 *
 * ================================================================
 * 为什么值得单独一个类（2026-11-19）
 * ================================================================
 * 用户报了很多次的那句话：「明明登录着，学习界面打开一两秒就说登录失效」。
 *
 * 查下来不是文案问题，也不是判定阈值问题 —— 是**两个罐子**：
 *   · 用户在「打开学习通」那个网页里登录的，cookie 在 android.webkit 那边；
 *   · 而扫描（`/api/cx/scan`）走的是 java.net 这边。
 * 以前只在**离开那个网页的那一刻**搬一次（WebActivity.persistBack）。
 * 于是有两种情况没人管：
 *   ① 那天他没打开过网页，只在 App 里登录过一次 —— 罐子里那份早就过期了；
 *   ② 网页里重新登过，但那次 `onPageFinished` 没触发（返回键 / 进程被收走）。
 * 老那份 cookie 里**名字还在**（UID 有值），`CxNet.hasLogin()` 照样返回 true，
 * 于是扫描跳过预检、直接去问课程列表，服务器回登录页 —— 一秒内就得出
 * 「登录过期」。而人在网页里明明是登着的。
 *
 * 修法：**在判定「过期」之前搬一次**。谁都可以调（扫描、状态检查、账号页），
 * 不依赖那个网页 Activity 还开着。搬完还认不过去，才算真的过期。
 *
 * ================================================================
 * 三条规矩
 * ================================================================
 * 1. **按 host 一个个问**：`CookieManager.getCookie` 只给 `a=1; b=2`，
 *    拿不到 Domain/Path。同一张 UID 在几个子域上都会问出来，于是每个 host
 *    各得一份「仅此域名」的副本 —— 对「请求带不带得上」这件事效果相同。
 * 2. **必须显式 `setDomain(host)`**：不写的话 `CxNet.dumpCookies()` 导出成
 *    `domain: ""`，而 `loadCookies()` 对空 domain 是直接丢掉的 ⇒ 重启又白干。
 * 3. **空值不搬**：那是服务端下发的「删掉这条」，搬回来会把还在的那条覆盖成空。
 */
public final class CxCookies {

    private CxCookies() {
    }

    /** 学习通固定走这几个子域（见 CxNet 顶部那张表）。
     *
     * ================================================================
     * 🔴 2026-11-28：「学习通消息刷新不出来」——这份名单差点漏掉一整个功能
     * ================================================================
     * 名单里原来只有七个域，**没有 `notice.chaoxing.com`**（收件箱/消息），
     * 也没有 `groupweb.chaoxing.com`（讨论区）。而名单就是「往哪些域各存一份
     * 仅此域名的副本」——没在名单上的域，罐子里一条都没有。
     *
     * 后果不是「少带一条」，是那台服务器认为**根本没登录**：
     *   POST notice.chaoxing.com/pc/notice/getNoticeList
     *   → 302 passport2.chaoxing.com/login?...
     *   → 302 passport2-api.chaoxing.com/views/error/passport404.html
     * 那个错误页里既没有 `passport2.chaoxing.com` 也没有「用户登录」，
     * 所以 `cxLooksLoggedOut` 认不出来，最后报成「接口可能变了」——假话。
     *
     * ⚠️ 为什么必须一个个域存，而不是干脆都写成 `.chaoxing.com` 一份：
     *    `java.net.HttpCookie` 的域名匹配是 **RFC 6265 的 host-only 语义** ——
     *    `domainMatches("chaoxing.com", "notice.chaoxing.com")` 是 **false**，
     *    只有带点的 `.chaoxing.com` 才跨子域（2026-11-28 在 JDK17 上验过）。
     *    而 passport2 的 `JSESSIONID` / `route` 是 host-only 的，把它写成
     *    `.chaoxing.com` 发给 mooc1，服务端会回「无效的用户！」（见 CxNet 顶部）。
     *    ⇒ 只能按域各存一份，「哪些域」就得有人维护。
     *
     * ⚠️ 加域的时候请对着「代码里真请求过的 host」查一遍（下面这条命令），
     *    别再靠记：`grep -oh "[a-z0-9-]*\.chaoxing\.com" mobile/web/native.js
     *    mobile/chaoxing.py | sort -u`。判据 `check_cx_cookie.py` 的 [E]
     *    就是拿这条对拍的 —— 名单漏一个域，它会红。
     */
    private static final String[] CHAOXING_HOSTS = {
            "passport2.chaoxing.com", "chaoxing.com", "i.chaoxing.com",
            "mooc1.chaoxing.com", "mooc1-api.chaoxing.com",
            "mooc2-ans.chaoxing.com", "mobilelearn.chaoxing.com",
            "notice.chaoxing.com", "groupweb.chaoxing.com"
    };

    /** 这个地址是不是学习通自己的。 */
    public static boolean isChaoxing(String url) {
        if (url == null) return false;
        try {
            String host = Uri.parse(url).getHost();
            if (host == null) return false;
            host = host.toLowerCase(java.util.Locale.ROOT);
            return host.equals("chaoxing.com") || host.endsWith(".chaoxing.com");
        } catch (Throwable t) {
            return false;
        }
    }

    /** 要问哪些 host。 */
    public static String[] hostsToAsk(String url) {
        if (isChaoxing(url)) return CHAOXING_HOSTS.clone();
        try {
            String host = Uri.parse(url).getHost();
            if (host == null || host.isEmpty()) return new String[0];
            host = host.toLowerCase(java.util.Locale.ROOT);
            java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<String>();
            set.add(host);                       // 当前这页自己的
            if (host.equals("zua.edu.cn") || host.endsWith(".zua.edu.cn")) {
                set.add("sfrz.zua.edu.cn");      // 身份证（CAS）在这儿
                set.add("rhmh.zua.edu.cn");      // 门户首页
            }
            return set.toArray(new String[0]);
        } catch (Throwable t) {
            return new String[0];
        }
    }

    /** 学习通这几个子域，一次搬完。扫描判定「过期」之前、打开收件箱之前调它。 */
    public static int syncChaoxing() {
        return sync(CHAOXING_HOSTS);
    }

    /** 照 url 属于谁，搬它那一套（网页 Activity 退出 / 翻页时调）。 */
    public static int syncBack(String url) {
        return sync(hostsToAsk(url));
    }

    /**
     * 真搬。问不到的 host 直接跳过，单条写不进去也跳过 —— 一条坏 cookie
     * 不许带走整批（那等于白搬）。
     *
     * @return 搬回来几条（0 = 网页那边也没有，不是「搬失败了」）。
     */
    private static int sync(final String[] hosts) {
        if (hosts == null || hosts.length == 0) return 0;
        // 🔴 这一步会问 `android.webkit.CookieManager`，那是 WebView 自己的线程。
        //    从 JS 桥（后台线程）直接问，个别机型会抛「Calling this from the
        //    wrong thread」；而 JS 桥又不能异步（返回值要用）。所以搬到主线程
        //    跑、这边等结果，最多等 1.5 秒 —— 搬不到就当没搬，调用方照常判定。
        if (!onMainThread()) {
            final int[] box = new int[1];
            final java.util.concurrent.CountDownLatch latch =
                    new java.util.concurrent.CountDownLatch(1);
            try {
                new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            box[0] = syncNow(hosts);
                        } catch (Throwable ignored) {
                            box[0] = 0;
                        }
                        latch.countDown();
                    }
                });
                if (latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    return box[0];
                }
            } catch (Throwable ignored) {
                // 主线程排不进去：下面自己试一次
            }
        }
        return syncNow(hosts);
    }

    private static boolean onMainThread() {
        try {
            return android.os.Looper.myLooper() == android.os.Looper.getMainLooper();
        } catch (Throwable t) {
            return true;                 // 判不出来就当在主线程，别多绕一层
        }
    }

    private static int syncNow(String[] hosts) {
        int n = 0;
        try {
            // 后台任务可能先于任何 Activity 起来（见 CxNet.ensureCookieHandler）
            CxNet.ensureCookieHandler();
            java.net.CookieHandler h = java.net.CookieHandler.getDefault();
            if (!(h instanceof java.net.CookieManager)) return 0;
            java.net.CookieStore store = ((java.net.CookieManager) h).getCookieStore();
            CookieManager wc = CookieManager.getInstance();
            wc.setAcceptCookie(true);

            for (String host : hosts) {
                if (host == null || host.isEmpty()) continue;
                String line;
                try {
                    line = wc.getCookie("https://" + host + "/");
                } catch (Throwable ignored) {
                    continue;                     // 这个 host 问不出来就跳过
                }
                if (line == null || line.isEmpty()) continue;
                for (String piece : line.split(";")) {
                    String s = piece.trim();
                    if (s.isEmpty()) continue;
                    int eq = s.indexOf('=');
                    if (eq <= 0) continue;        // 没有名字或没有等号
                    String name = s.substring(0, eq).trim();
                    String val = s.substring(eq + 1).trim();
                    if (name.isEmpty() || val.isEmpty()) continue;
                    try {
                        HttpCookie ck = new HttpCookie(name, val);
                        ck.setDomain(host);       // 显式写，理由见类注释第 2 条
                        ck.setPath("/");
                        store.add(new java.net.URI("https://" + host + "/"), ck);
                        n++;
                        // 🔴 同一个名字、值不一样的**旧那条必须删掉**。
                        //    请求头里出现两个 UID（旧的域 cookie + 新的仅此域），
                        //    服务端认第一个 —— 那多半就是过期的那条，于是
                        //    「网页里明明登着，扫描说掉线」，怎么改文案都没用。
                        purgeStale(store, name, val, host);
                    } catch (Throwable ignored) {
                        // 这一条写不进去就跳过
                    }
                }
            }
        } catch (Throwable ignored) {
            // 罐子摸不到 = 当没搬（调用方会照常判定，只是少了一次机会）
        }
        return n;
    }

    /** 删掉同名、值不一样的旧 cookie（新那条留着）。
     *
     *  `CookieStore.remove(uri, cookie)` 要求 uri 能匹配那条 cookie 的 domain，
     *  所以用它自己的 domain 拼地址；没有 domain 的用它所在的 host。
     *  任何一条删不掉都只跳过 —— 删旧的是「更好」，不是「必须」。
     */
    private static void purgeStale(java.net.CookieStore store, String name,
                                   String val, String fallbackHost) {
        if (store == null || name == null || name.isEmpty()) return;
        java.util.List<HttpCookie> all;
        try {
            all = store.getCookies();
        } catch (Throwable t) {
            return;
        }
        if (all == null) return;
        for (HttpCookie oc : all) {
            if (oc == null) continue;
            if (!name.equals(oc.getName())) continue;
            if (val.equals(oc.getValue())) continue;      // 同值就是刚写进去的那条
            String dom = oc.getDomain();
            if (dom == null || dom.isEmpty()) dom = fallbackHost;
            String bare = dom != null && dom.startsWith(".") ? dom.substring(1) : dom;
            if (bare == null || bare.isEmpty()) continue;
            try {
                store.remove(new java.net.URI("https://" + bare + "/"), oc);
            } catch (Throwable ignored) {
                // 删不掉就算了
            }
        }
    }

    /** 搬完顺手落盘。网页那边登的会话以前只在退出网页时存，进程被收走就没了。 */
    public static int syncAndPersist() {
        int n = syncChaoxing();
        try {
            if (CxNet.hasLogin()) CredStore.saveCx(CxNet.dumpCookies());
        } catch (Throwable ignored) {
            // 存不上只影响下次要不要重登
        }
        return n;
    }
}
