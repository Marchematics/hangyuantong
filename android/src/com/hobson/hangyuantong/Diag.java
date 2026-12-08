package com.hobson.hangyuantong;

import android.content.Context;
import android.os.Build;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 出错时把「现场」传回去。0.56.0 v19 加（2026-11-28）。
 *
 * 用户：「之前说的那个出错后自动上传错误相关信息的功能，你也加一下」。
 *
 * ================================================================
 * 为什么网页那边已经有一条了，Java 这边还要一条
 * ================================================================
 * 网页那条（app.js 的 diagSend）走的是同一个口（`/fb`），但它只在
 * **页面活着**的时候发得出去。而后台最常见的三种失败恰恰是页面根本没起来：
 *
 *   · `startForeground` 被系统拒（Android 12+）—— 服务直接退出；
 *   · WebView 起不来 / 资产读不到（升级装坏、空间满）—— 页面白着；
 *   · 跑满超时 —— 页面还在，但那一轮已经判死了。
 *
 * 这三种只有 Java 知道。没有这条，用户说「后台还是不行」时我们手上
 * 依旧只有一句转述。
 *
 * ================================================================
 * 🔴 三条线（和网页那条一致）
 * ================================================================
 * 1) **只传「哪一步错了」**。没有账号、学号、手机号、卡号、设备号；
 *    连机型都不传 —— 排查用不到，却能把人缩小到很小一圈。
 * 2) **开关说了算**：`Auto.p(c).getBoolean("reportOn", true)`。用户在
 *    「我的 → 关于本项目」关掉匿名上报，这里一条都不发。
 * 3) **发不出去就算了**：单独线程、不重试、不提示，绝不阻塞服务。
 *
 * 路径必须是 `/fb`（反馈通道）：`/r` 的字段白名单只收一句话（160 字），
 * 装不下现场；而 `/fb` 早就部署好了，加这个功能不用改 Worker。
 */
final class Diag {

    private static final String URL_FB = "https://hobson.cc/fb";
    /** 同一类 10 分钟一条：失败会连环触发，不限速就是在刷自己的库。 */
    private static final long GAP_MS = 10 * 60_000L;

    private Diag() {
    }

    static void send(Context c, String kind, String msg) {
        send(c, kind, msg, "");
    }

    /**
     * @param kind 哪一步（"cx" / "wt" / "service" / "job"）
     * @param msg  出了什么事（我们自己的话，不是用户输入）
     * @param extra 现场补充（进度、耗时），可以为空
     */
    static void send(final Context c, final String kind, final String msg, final String extra) {
        if (c == null) return;
        try {
            if (!Auto.p(c).getBoolean("reportOn", true)) return;
            long now = System.currentTimeMillis();
            String key = "diagAt_" + kind;
            if (now - Auto.p(c).getLong(key, 0L) < GAP_MS) return;
            Auto.p(c).edit().putLong(key, now).apply();
        } catch (Throwable t) {
            return;
        }
        final Context app = c.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    post(app, kind, msg, extra);
                } catch (Throwable ignored) {
                    // 传不出去不许影响任何正事
                }
            }
        }, "hyt-diag").start();
    }

    private static void post(Context c, String kind, String msg, String extra) throws Exception {
        String desc = clean("自动上报 · " + kind + " · " + msg +
                            (extra == null || extra.isEmpty() ? "" : " · " + extra), 500);
        if (desc.isEmpty()) return;

        JSONObject o = new JSONObject();
        o.put("v", verName(c));
        o.put("c", verCode(c));
        o.put("ch", Auto.p(c).getString("ch", "stable"));
        o.put("e", "android");
        // 系统那一行只到「Android 13」这一档：够判断是不是系统版本问题，
        // 又指不到某台机器。
        o.put("os", "Android " + Build.VERSION.RELEASE);
        o.put("desc", desc);
        o.put("log", "");       // 这里没有日志缓冲；上下文都在 desc 里

        byte[] body = o.toString().getBytes("UTF-8");
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(URL_FB).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            OutputStream out = conn.getOutputStream();
            try {
                out.write(body);
            } finally {
                try { out.close(); } catch (Throwable ignored) { }
            }
            conn.getResponseCode();      // 不读内容，只要它走完这一趟
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) { }
            }
        }
    }

    /** 和网页那边同一套脱敏：一串 5 位以上的数字、邮箱、token=… 一律抹掉。 */
    private static String clean(String s, int max) {
        String t = String.valueOf(s == null ? "" : s)
                .replaceAll("[\\r\\n\\t]+", " ")
                .replaceAll("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+", "#")
                .replaceAll("(?i)\\b(password|passwd|pwd|token|sign|auth|session|cookie|uid)=([^&\\s]+)",
                            "$1=#")
                .replaceAll("\\d{5,}", "#")
                .trim();
        return t.length() <= max ? t : t.substring(0, max);
    }

    private static String verName(Context c) {
        try {
            return String.valueOf(c.getPackageManager()
                    .getPackageInfo(c.getPackageName(), 0).versionName);
        } catch (Throwable t) {
            return "0.0.0";
        }
    }

    private static int verCode(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionCode;
        } catch (Throwable t) {
            return 0;
        }
    }
}
