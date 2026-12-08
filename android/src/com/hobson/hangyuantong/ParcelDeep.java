package com.hobson.hangyuantong;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import java.net.URLEncoder;

/**
 * 「取快递 / 身份码」四个入口，深链直达官方 App。0.55.0 加。
 *
 * ================================================================
 * 这套地址不是猜的，来自开源项目 lomoho66/flash-pick 的 Platforms.java
 * ================================================================
 * 那个项目（98 KB、零权限、不联网）只做一件事：把这些 scheme 存成桌面
 * 小组件，点一下直接打开拼多多/菜鸟的取件页和身份码页。它自己的注释里
 * 记了两条踩过的坑，一起抄过来：
 *
 * · 拼多多**必须显式带 `tab=PACKAGE`**，否则从身份码页切不回取件页；
 * · `cainiao://desktop/package` 在现行安卓菜鸟上**很可能没注册**，
 *   深链抛异常后要顺着链往下滑，否则点了没反应（看着像死按钮）。
 *
 * ================================================================
 * 🔴 2026-11-27 用户反馈：菜鸟「身份码」跳 App，「取件」却落进内置网页
 * ================================================================
 * 这**不是正常现象**，是上面第二条坑的真实形态：菜鸟注册了
 * `station_code`（身份码），没注册 `package`（取件）；于是身份码那条深链
 * 直接成功，取件那条一路失败、落到 `web()` 的内置浏览器。
 *
 * 而那个内置网页（`m-end-school-tab/home`）**在 App 的 WebActivity 里是空的** ——
 * 它要淘宝登录态，我们这里没有。用户看到的就是一个要登录的页面，等于白点。
 *
 * flash-pick 的 `open()` 里有我们漏掉的一级：深链全灭之后
 * `launchApp(mainPkg)` —— **把 App 本体拉起来**，绝不滑到网页。
 * 用户点「菜鸟取件」，看到的是菜鸟自己的首页，点一下就是取件列表；
 * 总比一个空白的 H5 强。所以这里补上 `launchApp`，并且把网页兜底
 * 降到最后一级（只在连 App 都没装时才用）。
 *
 * ================================================================
 * 为什么这条路比逆向接口强
 * ================================================================
 * 身份码是**动态码**（十分钟一刷、还绑着账号），我们既抄不下来也不该抄。
 * 而这两个 App 本来就把「取件列表」和「身份码」做成了对外的深链入口 ——
 * 用它等于借官方的手：不用登录、不用抓 cookie、平台改版也不用跟着改。
 *
 * 三级顺序（每一级都是真的"打开了东西"，不留死按钮）：
 *   ① 深链，**限定包名**（不指定包名会弹「用哪个应用打开」的选择框）
 *   ② 拉起 App 本体（菜鸟这类 App 某些页面根本没注册深链）
 *   ③ 没装这个 App → 淘宝内嵌 H5（淘宝自带登录态）→ 最后才是内置浏览器
 */
final class ParcelDeep {

    /** 四个入口。字符串是给 JS 用的 id，改名字要同步改 app.js 和判据。 */
    static final String PDD_PICK = "pdd_pick";
    static final String PDD_CODE = "pdd_code";
    static final String CN_PICK = "cn_pick";
    static final String CN_CODE = "cn_code";

    private static final String PKG_PDD = "com.xunmeng.pinduoduo";
    private static final String PKG_CN = "com.cainiao.wireless";
    private static final String PKG_TB = "com.taobao.taobao";

    /** 拼多多：取件页 / 身份码页。tab 参数是必须的（见类注释）。 */
    private static final String PDD_SCHEME =
            "pinduoduo://com.xunmeng.pinduoduo/mdkd/package?tab=%s&entry_source=11";
    private static final String PDD_WEB =
            "https://m.pinduoduo.net/mdkd/package?entry_source=18";

    /** 菜鸟：取件页 / 身份码页。两条候选，前面那条没注册就用后面那条。 */
    private static final String[] CN_PICK_SCHEME = {
            "cainiao://desktop/package", "cainiao://"};
    private static final String[] CN_CODE_SCHEME = {
            "cainiao://desktop/station_code", "cainiao://router/station_code", "cainiao://"};

    /** 菜鸟网页兜底：淘宝内嵌的驿站页（取件 / 身份码各一个）。 */
    private static final String CN_PICK_H5 =
            "https://pages-fast.m.taobao.com/wow/z/uniapp/1100333/last-mile-fe/m-end-school-tab/home";
    private static final String CN_CODE_H5 =
            "https://market.m.taobao.com/app/cn-yz/multi-activity/authCode.html";

    private ParcelDeep() {
    }

    /**
     * 打开一个入口。
     *
     * @return true = 已经交给了某个 App 或内置浏览器；false = 全都没成
     *         （调用方应当给一句提示，而不是假装点到了）。
     */
    static boolean open(Context c, String entry) {
        if (c == null || entry == null) return false;
        if (PDD_PICK.equals(entry)) return openPdd(c, "PACKAGE");
        if (PDD_CODE.equals(entry)) return openPdd(c, "ID_CODE");
        if (CN_PICK.equals(entry)) return openCn(c, true);
        if (CN_CODE.equals(entry)) return openCn(c, false);
        return false;
    }

    // ---------------------------------------------------------------- 两家

    /**
     * 拼多多：深链 → 拉起本体 → 网页。
     *
     * 拼多多的深链注册得比较全（PACKAGE / ID_CODE 都能过），所以第二级
     * 一般用不上；留着是为了 App 改版把深链干掉时不至于直接跳网页。
     */
    private static boolean openPdd(Context c, String tab) {
        if (tryScheme(c, String.format(PDD_SCHEME, tab), PKG_PDD)) return true;
        if (launchApp(c, PKG_PDD)) return true;
        return web(c, PDD_WEB);
    }

    /**
     * 菜鸟：深链 → 拉起本体 → 淘宝 H5 → 淘宝本体 → 内置浏览器。
     *
     * 🔴 第二级（`launchApp`）是关键，别再删：菜鸟**只注册了身份码那条深链**，
     *    取件那条（`cainiao://desktop/package`）在现行版本上没有路由。
     *    少了这一级，点「菜鸟取件」就直接掉进内置网页 —— 而那个 H5 需要
     *    淘宝登录态，在 WebActivity 里是一片空白（2026-11-27 用户实测反馈）。
     */
    private static boolean openCn(Context c, boolean pick) {
        if (tryScheme(c, pick ? CN_PICK_SCHEME : CN_CODE_SCHEME, PKG_CN)) return true;
        // 菜鸟装了但深链没注册 → 把菜鸟打开，用户自己在里面点「取件/身份码」
        if (launchApp(c, PKG_CN)) return true;
        // 连菜鸟都没装 → 走淘宝（淘宝自带登录态，H5 才不是空的）
        String tb = tbOpen(pick ? CN_PICK_H5 : CN_CODE_H5);
        if (tb != null && tryScheme(c, tb, PKG_TB)) return true;
        if (launchApp(c, PKG_TB)) return true;
        // 两个都没装：内置浏览器，至少让人看见「这页需要淘宝登录」
        return web(c, pick ? CN_PICK_H5 : CN_CODE_H5);
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 依次试一组 scheme。
     *
     * 🔴 `setPackage` 必须带：这些 scheme 是 `cainiao://` 这种**通用**前缀，
     *    不指定包名时系统会弹一个「用哪个应用打开」的选择框 —— 而用户
     *    装了两三个能认它的 App 时，选择框里那一堆名字他根本分不清。
     *    指定包名之后，装了就直达，没装就直接抛，正好交给下一层兜底。
     */
    private static boolean tryScheme(Context c, String[] uris, String pkg) {
        for (String u : uris) {
            if (tryScheme(c, u, pkg)) return true;
        }
        return false;
    }

    private static boolean tryScheme(Context c, String uri, String pkg) {
        try {
            Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (pkg != null) it.setPackage(pkg);
            c.startActivity(it);
            return true;
        } catch (ActivityNotFoundException e) {
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 拉起 App 本身（不指定页面）。
     *
     * 🔴 这是三级里的第二级，抄自 flash-pick 的 `launchApp`。
     *    `getLaunchIntentForPackage` 返回 null 恰好等于「没装」，
     *    所以它同时充当「装没装」的判定 —— 不用再单独查一遍包名。
     */
    private static boolean launchApp(Context c, String pkg) {
        try {
            Intent it = c.getPackageManager().getLaunchIntentForPackage(pkg);
            if (it == null) return false;
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(it);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 网页兜底：走 App 内置浏览器，别把用户踢到系统浏览器再跳回来。 */
    private static boolean web(Context c, String url) {
        try {
            Intent it = new Intent(c, WebActivity.class);
            it.putExtra(WebActivity.EXTRA_URL, url);
            it.putExtra(WebActivity.EXTRA_TITLE, "取快递");
            it.putExtra(WebActivity.EXTRA_WARN, false);   // 公开页，别弹「登录已过期」
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(it);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 淘宝的 H5 中转深链：`taobao://m.taobao.com/tbopen/index.html?h5Url=<编码>`。
     *
     * 用途：菜鸟 App 没装时，借淘宝的内置 WebView 打开菜鸟驿站 H5 ——
     * 那边有淘宝登录态，页面才是活的；直接扔进我们的 WebActivity 是空白。
     */
    static String tbOpen(String h5) {
        try {
            return "taobao://m.taobao.com/tbopen/index.html?h5Url="
                    + URLEncoder.encode(h5, "UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }
}
