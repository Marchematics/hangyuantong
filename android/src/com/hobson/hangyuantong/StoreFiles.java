package com.hobson.hangyuantong;

import java.io.File;

/**
 * 磁盘上的清理动作。**故意不 import android**，只认 {@link File} ——
 * 这样 `_lab/portal/StoreTest.java` 能在电脑的普通 JVM 上真跑一遍，
 * 而不是靠「看代码觉得对」。
 *
 * 另一半（`Store`）只负责「这些目录在手机哪儿」，逻辑全在这里。
 */
public final class StoreFiles {

    private StoreFiles() {
    }

    /**
     * 可以放心删的 WebView 缓存目录（相对 `app_webview/Default/`）。
     *
     * 🔴 这是**白名单**，不是黑名单。`Local Storage`（课表/设置）、`Cookies`
     *    （登录态）、`IndexedDB`、`Databases` 一个都不能进 —— 删了用户就要
     *    重新绑账号、重新同步，而这两件事恰恰是「清缓存」最不该造成的后果。
     *    以后 WebView 换目录结构，最多是漏清，不会误删。
     */
    public static final String[] CACHE_DIRS = {
            "Cache",
            "Code Cache",
            "GPUCache",
            "HTTP Cache",
            "blob_storage",
    };

    /** 目录总大小。读不到的条目跳过 —— 统计不该抛异常。 */
    public static long sizeOf(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        File[] kids = f.listFiles();
        if (kids == null) return 0;
        long n = 0;
        for (File k : kids) n += sizeOf(k);
        return n;
    }

    /** 只算「缓存」那几层，用来判断该不该清（Local Storage 不算）。 */
    public static long webCacheBytes(File webDir) {
        if (webDir == null) return 0;
        File d = new File(webDir, "Default");
        long n = 0;
        for (String k : CACHE_DIRS) n += sizeOf(new File(d, k));
        return n;
    }

    /**
     * 下载目录只留**最新那一个**安装包，其余（含所有 `.part`）删掉。
     *
     * 🔴 以前每更新一次就多一个 `hangyuantong-0.42.2.apk`，从不删。
     *    从 0.1.2 一路更上来，这一个目录就能占十几 MB。
     *    留着最新的是为了「刚下完还没点安装」这个瞬间 —— 删了安装器就读不到了。
     *
     * @return 释放的字节数
     */
    public static long cleanApks(File dir) {
        File[] kids = (dir == null) ? null : dir.listFiles();
        if (kids == null) return 0;
        File newest = null;
        for (File f : kids) {
            if (!f.isFile()) continue;
            if (!f.getName().endsWith(".apk")) continue;
            if (newest == null || f.lastModified() > newest.lastModified()) newest = f;
        }
        long freed = 0;
        for (File f : kids) {
            if (!f.isFile() || f.equals(newest)) continue;
            // 🔴 只删 apk 和 .part。这个目录眼下只放安装包，但「目录里只有
            //    我认识的东西」是个假设 —— 万一下载器以后往这儿放个清单/日志，
            //    上面那种「不是最新就删」会把它一起清掉。判据 check_store 抓过。
            String n = f.getName();
            if (!n.endsWith(".apk") && !n.endsWith(".part")) continue;
            long sz = f.length();
            if (f.delete()) freed += sz;
        }
        return freed;
    }

    /**
     * 缓存攒到 {@code limit} 字节才清，否则一个字节都不动。
     *
     * 为什么不是每次都清：清完第一次打开要重新编译脚本、重下学校页面资源，
     * 会慢几百毫秒。攒到阈值再清，日常感觉不到。
     *
     * @return 释放的字节数（0 = 没到阈值）
     */
    public static long trimWebViewDir(File webDir, long limit) {
        return trimWebViewDir(webDir, limit, -1);
    }

    /**
     * 同上，但可以告诉它「我已经量过了」。
     *
     * @param known 当前字节数；传 -1 表示没量过、自己扫。
     *              🔴 0.56.0：启动时 `Store.sweep` 刚把整个缓存目录递归量过一遍，
     *              紧接着 `trimWebViewCache` 又量一遍 —— 同一时刻、同一个目录、
     *              中间没有任何写入，第二遍的结果必然和第一遍一样。文件越多
     *              （用得越久，Code Cache 的小文件能有上千个）白扫得越久。
     */
    public static long trimWebViewDir(File webDir, long limit, long known) {
        if (webDir == null) return 0;
        long n = (known >= 0) ? known : webCacheBytes(webDir);
        if (n < limit) return 0;
        File d = new File(webDir, "Default");
        long freed = 0;
        for (String k : CACHE_DIRS) freed += clearDir(new File(d, k));
        return freed;
    }

    /**
     * 清掉 Chromium 的指标预分配文件（`app_webview/BrowserMetrics*.pma`）。
     *
     * 🔴 2026-12-07 实测：一台刚装好、只开过几次的机器上，
     *    `app_webview/BrowserMetrics-spare.pma` 一个文件就是 **4 MB**
     *    （4100 KB / 共 4194304 字节）—— 整个 APK 才 591 KB，它是 APK 的 7 倍。
     *    它是 WebView 给 UKM（使用统计）预分配的落地文件，**和这个 App 的功能
     *    一点关系都没有**：删掉之后连开三次，没有重建，功能一切正常。
     *
     * 为什么不在 `CACHE_DIRS` 里加：那几个是 `app_webview/Default/` 下的子目录，
     * 由 `webCacheBytes` 统计、达标（24MB）才清。这个文件在 `app_webview/` **根**上，
     * 既不算进缓存字节数，也够不到那个阈值 —— 所以它一直在，用户却在
     * 「设置 → 应用 → 存储」里看到 4 MB 说不清来历的数据。
     *
     * 只在 WebView 创建前（{@code Store.sweep}）调：进程里已经有 WebView 时
     * 删它，Chromium 可能正拿着这个 fd 写，属于没事找事。
     *
     * @return 释放的字节数
     */
    public static long cleanBlinkMetrics(File webDir) {
        File[] kids = (webDir == null) ? null : webDir.listFiles();
        if (kids == null) return 0;
        long freed = 0;
        for (File f : kids) {
            if (!f.isFile()) continue;
            String n = f.getName();
            // 只认这两个前缀 + .pma 后缀。同目录下的 `Local State`、
            // `webview_data.lock`、`pref_store` 一个都不能碰。
            if (!n.startsWith("BrowserMetrics") || !n.endsWith(".pma")) continue;
            long sz = f.length();
            if (f.delete()) freed += sz;
        }
        return freed;
    }

    /** 清空一个目录里的内容，但保留目录本身。返回释放的字节数。 */
    public static long clearDir(File dir) {
        if (dir == null) return 0;
        File[] kids = dir.listFiles();
        if (kids == null) return 0;
        long freed = 0;
        for (File k : kids) {
            long n = sizeOf(k);
            if (delTree(k)) freed += n;
        }
        return freed;
    }

    public static boolean delTree(File f) {
        if (f == null) return false;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) delTree(k);
        }
        try {
            return f.delete();
        } catch (Throwable t) {
            return false;
        }
    }
}
