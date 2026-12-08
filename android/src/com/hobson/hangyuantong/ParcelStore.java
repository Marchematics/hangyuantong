package com.hobson.hangyuantong;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 取件码本地库。0.55.0 加。
 *
 * ================================================================
 * 为什么不上服务器
 * ================================================================
 * 取件码是**能直接拿到别人包裹的东西**：码 + 驿站 = 快递归谁。它比课表、
 * 比积分重要得多。所以这一份数据只在手机上，走 `SharedPreferences`
 * 的私有目录（跟 CredStore 一样是 app 内部存储，别的应用读不到），
 * 不落日志、不上报、不进任何接口。
 *
 * 顺带一个好处：不用登录、不用建账号，装上就能用。
 *
 * ================================================================
 * 为什么是 SharedPreferences 而不是 SQLite
 * ================================================================
 * 一个人同时在等取的包裹，最多十几条；库上限 {@link #CAP} 条，按时间倒序。
 * 这个体量下 SQLite 的建表、迁移、游标全是负担 —— 而 0.55.0 的包只有 600 KB，
 * 为十几条记录引一个数据库不合适。真到几百条那天再换。
 *
 * 🔴 写入必须 `synchronized`：通知是**并行**来的（短信和微信可能同一秒响），
 *    读-改-写不锁的话后一条会把前一条覆盖掉 —— 表现就是「明明收到了却没记上」。
 */
final class ParcelStore {

    private static final String SP = "parcel_v1";
    private static final String K = "items";

    /** 库的硬上限。超了从**最老的已取**开始删，再不够删最老的待取。 */
    private static final int CAP = 80;

    /** 同一个码在这么长时间内重复出现，认为是同一条通知的重发（微信 + 短信双推）。 */
    private static final long DEDUPE_MS = 2L * 60 * 60 * 1000;

    /** 「到件待查」（没码）合并的时间窗。见 {@link #addPending} 的注释。 */
    private static final long PENDING_MS = 12L * 60 * 60 * 1000;

    private ParcelStore() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    /** 全量列表（时间倒序，新的在前）。读失败就当空 —— 别让一张坏数据把整页打不开。 */
    static synchronized JSONArray list(Context c) {
        String raw = sp(c).getString(K, "");
        if (raw == null || raw.isEmpty()) return new JSONArray();
        try {
            return dropProgressOnly(new JSONArray(raw));
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    /**
     * 把「进度推送被当成到件待查」的旧脏数据挡在列表外。
     *
     * 🔴 0.58.0 之前，`isParcelNotice` 只要看见「驿站」两个字就记一条待查，
     *    于是每个包裹的每条进度都留在库里（用户手机上就是这样一片「通知里
     *    没有码」）。改了判据之后**新的一律不记**，但已经躺在库里的那些不会
     *    自己消失 —— 用户升级完看到的还是同一屏垃圾，会以为没修好。
     *    这里只挡「没码 + 原文明显是进度」的，其余照旧（不误删真实待查）。
     *    不在这里落盘：读的时候过滤就够了，下一次任何写操作会自然把脏数据丢掉。
     */
    private static JSONArray dropProgressOnly(JSONArray arr) {
        JSONArray out = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (o.optString("code", "").isEmpty()
                    && ParcelParse.progressNotice(o.optString("raw", ""))) {
                continue;
            }
            out.put(o);
        }
        return out;
    }

    /**
     * 收一条。返回 true = 真的新增了，false = 判成重复、没动。
     *
     * 去重口径：**码 + 地点**都相同，且在 {@link #DEDUPE_MS} 之内。
     * 只比码不行：同一个码过几天可能被驿站重新分配给另一个包裹；
     * 只比地点更不行：一个柜子里天天有包裹。
     */
    static synchronized boolean add(Context c, ParcelParse.Hit h, String pkg, String raw) {
        if (h == null) return false;
        long now = System.currentTimeMillis();
        JSONArray arr = list(c);
        String key = keyOf(h);
        JSONArray out = new JSONArray();
        boolean dup = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            boolean same = key.equals(keyOf(o));
            long ts = o.optLong("ts", 0);
            if (same && now - ts < DEDUPE_MS) {
                // 重复：保留原来那条（`done` 状态别被后来的推送抹掉）
                dup = true;
                out.put(o);
            } else {
                out.put(o);
            }
        }
        if (dup) return false;

        JSONObject o = new JSONObject();
        try {
            o.put("id", Long.toString(now) + "-" + Math.abs(key.hashCode() % 9973));
            o.put("code", h.code == null ? "" : h.code);
            // 一条短信可能给两个码（菜鸟两个包裹）。`code` 仍存第一个 ——
            // 去重键、老版本前端都读它；`codes` 是全量，新前端按它渲染。
            org.json.JSONArray cs = new org.json.JSONArray();
            if (h.codes != null) {
                for (String v : h.codes) cs.put(v == null ? "" : v);
            }
            o.put("codes", cs);
            o.put("cell", h.cell == null ? "" : h.cell);
            o.put("site", h.site == null ? "" : h.site);
            o.put("brand", h.brand == null ? "快递" : h.brand);
            o.put("pkg", pkg == null ? "" : pkg);
            o.put("ts", now);
            o.put("done", false);
            // 原文留着：用户说「这个没认对」时，没有原文就只能靠猜。
            o.put("raw", cut(raw, 300));
            out.put(o);
        } catch (Throwable t) {
            return false;
        }
        save(c, trim(out));
        return true;
    }

    /** 「到件待查」：只收到「到了」，没有码。`code` 留空，页面上显示成待查。
     *
     *  ================================================================
     *  🔴 2026-11-30 用户报「弹个快递进度就会被记录」：这条去重原来只比
     *     **原文全同**，而推送的措辞每次都在变（「已揽收」→「运输中」→
     *     「派送中」→「已到站」），一条都比不上 ⇒ 一个包裹能攒四五条空条目。
     *     现在按「谁家寄的 + 放在哪」认：{@code brand + site} 相同、
     *     且 12 小时内还没取，就当成**同一个包裹的新一条**，把时间挪到现在、
     *     原文换成最新的，不新增一行。
     *     为什么是 12 小时而不是更长：驿站当天到、当天取；一个 brand+site 在
     *     半天里冒第二条，多半是另一个包裹没码（例如两次都没给码），
     *     这时候合并会让人少拿一件 —— 12 小时是个折中，也和 DEDUPE_MS 同量级。
     */
    static synchronized boolean addPending(Context c, String brand, String site, String raw) {
        long now = System.currentTimeMillis();
        JSONArray arr = list(c);
        JSONArray out = new JSONArray();
        JSONObject same = null;          // 同一个包裹的上一条（要挪到最前面去）
        String key = ParcelParse.pendingKey(brand, site);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            boolean pending = o.optString("code", "").isEmpty()
                    && !o.optBoolean("done", false);
            // ① 同一条通知被重复回调（微信 + 系统各推一次）：原文一模一样，直接不动
            if (pending && raw != null && raw.equals(o.optString("raw", ""))) {
                return false;
            }
            // ② 同一个包裹的**下一条**进度：品牌 + 地点相同、还没取、半天之内
            if (pending && same == null
                    && key.equals(ParcelParse.pendingKey(o.optString("brand", ""),
                                                        o.optString("site", "")))
                    && now - o.optLong("ts", 0) < PENDING_MS) {
                same = o;
                continue;                // 先不放进 out，一会儿挪到最前面
            }
            out.put(o);
        }
        if (same != null) {
            try {
                same.put("ts", now);     // 时间挪到现在：列表按时间倒序，它该在最上面
                same.put("raw", cut(raw, 300));
            } catch (Throwable ignored) {
            }
            JSONArray head = new JSONArray();
            head.put(same);
            for (int i = 0; i < out.length(); i++) {
                JSONObject o = out.optJSONObject(i);
                if (o != null) head.put(o);
            }
            save(c, trim(head));
            return false;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("id", Long.toString(now) + "-p");
            o.put("code", "");
            o.put("cell", "");
            // 地点要存：它和 brand 一起当去重键，也省得用户看到一行没有地点的待查
            o.put("site", site == null ? "" : site.trim());
            o.put("brand", brand == null || brand.trim().isEmpty() ? "快递" : brand.trim());
            o.put("pkg", "");
            o.put("ts", now);
            o.put("done", false);
            o.put("raw", cut(raw, 300));
            out.put(o);
        } catch (Throwable t) {
            return false;
        }
        save(c, trim(out));
        return true;
    }

    static synchronized void setDone(Context c, String id, boolean done) {
        JSONArray arr = list(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (id != null && id.equals(o.optString("id"))) {
                try {
                    o.put("done", done);
                    if (done) o.put("doneTs", System.currentTimeMillis());
                } catch (Throwable ignored) {
                }
            }
        }
        save(c, arr);
    }

    static synchronized void del(Context c, String id) {
        JSONArray arr = list(c);
        JSONArray out = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (id != null && id.equals(o.optString("id"))) continue;
            out.put(o);
        }
        save(c, out);
    }

    /** 清掉所有「已取」的。取件页上那颗「清理」按它。 */
    static synchronized int clearDone(Context c) {
        JSONArray arr = list(c);
        JSONArray out = new JSONArray();
        int n = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (o.optBoolean("done", false)) {
                n++;
                continue;
            }
            out.put(o);
        }
        save(c, out);
        return n;
    }

    // ---------------------------------------------------------------- 内部

    /** 去重用的键：全部码 + 地点。两边都空（待查）时退回原文前 60 字。 */
    private static String keyOf(ParcelParse.Hit h) {
        return join(h.codes) + "|" + (h.site == null ? "" : h.site);
    }

    private static String keyOf(JSONObject o) {
        String code = joinCodes(o);
        String site = o.optString("site", "");
        if (code.isEmpty() && site.isEmpty()) return "|raw:" + cut(o.optString("raw", ""), 60);
        return code + "|" + site;
    }

    /** 一条记录的全部码。老版本只存了 `code`，没有 `codes` —— 退回那一个。 */
    private static String joinCodes(JSONObject o) {
        org.json.JSONArray cs = o.optJSONArray("codes");
        if (cs != null && cs.length() > 0) {
            java.util.List<String> v = new java.util.ArrayList<>();
            for (int i = 0; i < cs.length(); i++) v.add(cs.optString(i, ""));
            return join(v);
        }
        return o.optString("code", "");
    }

    private static String join(java.util.List<String> v) {
        if (v == null || v.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String s : v) {
            if (s == null || s.isEmpty()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(s);
        }
        return sb.toString();
    }

    /** 超上限时：先删最老的已取，再删最老的待取 —— 待取永远比已取优先保留。 */
    private static JSONArray trim(JSONArray arr) {
        if (arr.length() <= CAP) return arr;
        JSONArray keep = new JSONArray();
        int over = arr.length() - CAP;
        // 第一轮：删已取（从最老的开始）
        for (int i = arr.length() - 1; i >= 0 && over > 0; i--) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && o.optBoolean("done", false)) {
                arr.remove(i);
                over--;
            }
        }
        // 还不够就删最老的待取（从末尾，也就是最老的）
        while (arr.length() > CAP) arr.remove(arr.length() - 1);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) keep.put(o);
        }
        return keep;
    }

    private static void save(Context c, JSONArray arr) {
        try {
            sp(c).edit().putString(K, arr.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    private static String cut(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n);
    }
}
