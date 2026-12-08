package com.hobson.hangyuantong;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONObject;

/**
 * 「打开 App 顺手补做」这一路的跑法：**不进通知栏**（2026-12-02 加）。
 *
 * ================================================================
 * 为什么另起一路，而不是复用 {@link AutoNow}
 * ================================================================
 * 用户原话：「打开航院通后学习通开始在后台检查**而不是通知栏**」。
 *
 * 而 {@link AutoNow} 是**前台服务**：Android 规定前台服务必须挂一条常驻通知
 * （5 秒内不挂直接崩进程），所以哪怕把标题写得再客气，它都会在通知栏里留
 * 一行「正在检查学习通」。用户每次打开 App 都看一眼，这就是他说的「通知栏」。
 *
 * 前台服务存在的理由是**进程别被回收**。但这条路的发起时机恰好是
 * 「用户刚打开 App、正在前台」，进程此刻是前台优先级；真正需要常驻通知的
 * 场景（点了按钮就退到后台、锁屏）那是手动那一路，仍然走 {@link AutoNow}。
 * 代价说清楚：**跑的过程中用户把 App 划掉，这一轮就断了**。断了的后果是
 * 幂等的 —— 下次打开重新判断 `wtDue` / `cxMin` 再跑一遍，不会重复记账
 * （见 {@link AutoReport} 的 hist）。
 *
 * ================================================================
 * 和 AutoJob 的区别
 * ================================================================
 * {@link AutoJob} 也是「不挂通知」的跑法，但它归系统调度：`setMinimumLatency`
 * 是「迟早跑」，不是「现在跑」，Doze 里能攒几十分钟到几小时。而这里要的是
 * 「打开就查」，所以必须自己起线程 —— 拿的是同一份 `BgRun`。
 *
 * ================================================================
 * 两条硬约束（和 AutoNow 一样，一样都不能省）
 * ================================================================
 * 1. 一把 PARTIAL_WAKE_LOCK 盖住整条链：屏幕一关 CPU 就挂起，`BgRun` 那
 *    1.2 秒一次的推进（走主线程 Handler）会一起停住，表现成「跑到一半不走了」。
 * 2. `BgRun` 必须在**主线程**创建（WebView 只能在有 Looper 的线程建），
 *    所以 {@link #start} 直接在主线程跑，不要往 Thread 里塞。
 */
final class QuietRun {

    /** 同一时刻只允许一条：两条一起跑 = 同一个账号同时挨两轮全量扫描，像风控。 */
    private static QuietRun cur;

    private final Context app;
    private final String[] chain;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private int step;
    private BgRun run;
    private PowerManager.WakeLock wl;

    private QuietRun(Context app, String[] chain) {
        this.app = app;
        this.chain = chain;
    }

    /** 现在有没有一条静默的在跑（{@link AutoNow} 用它避免撞车）。 */
    static boolean busy() {
        return cur != null;
    }

    /** 起一条静默链。已经在跑 / 手动那一路正在跑 ⇒ 返回 false，什么也不做。
     *
     *  必须**主线程**调用（见类注释第 2 条）。 */
    static boolean start(Context c, String chain) {
        if (cur != null) return false;
        // 手动那一路正在跑：让它跑完。两路一起扫，账号会挨两遍。
        if (AutoNow.busy()) return false;
        cur = new QuietRun(c.getApplicationContext(), AutoNow.parseChain(chain));
        cur.begin();
        return true;
    }

    /** 手动那一路要接手（用户点了「现在试一次」）：把静默这条停掉，不记账。
     *
     *  🔴 不记账是有意的：这一轮**没跑完**，写成「没查成」会让「学习」页
     *     平白多一行失败、还会把 `cxFails` 加上去。手动那一路立刻会重扫一遍。 */
    static void abort() {
        QuietRun q = cur;
        cur = null;
        if (q == null) return;
        if (q.run != null) {
            q.run.stop();
            q.run = null;
        }
        q.unlock();
    }

    private void begin() {
        lock();
        step = 0;
        launch();
    }

    private void launch() {
        final boolean cx = "cx".equals(chain[step]);
        run = new BgRun(app, cx, new BgRun.Sink() {
            @Override
            public void done(String note, String json) {
                JSONObject o = null;
                try {
                    if (json != null && !json.isEmpty()) o = new JSONObject(json);
                } catch (Throwable ignored) {
                }
                run = null;
                // 🔴 `manual = false`：这一路是「自动」的，结论只写进
                //    `cxWord` / `wtWord` 和「运行记录」，一条通知都不发。
                try {
                    if (cx) AutoReport.finishCx(app, o, note, false);
                    else AutoReport.finishWt(app, o, note, false);
                } catch (Throwable ignored) {
                }
                // 收尾过程中可能被 abort() 掉了（cur 已经换人）：那就别再往下走。
                if (cur != QuietRun.this) return;
                step += 1;
                if (step < chain.length) launch();
                else end();
            }

            @Override
            public void tick(int i, int n) {
                // 静默：没有进度要画。
            }
        });
        run.start();
    }

    private void end() {
        cur = null;
        unlock();
    }

    private void lock() {
        try {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hyt:quiet");
            wl.setReferenceCounted(false);
            long total = 0;
            for (int j = 0; j < chain.length; j++) {
                total += "cx".equals(chain[j]) ? BgRun.TIMEOUT_CX : BgRun.TIMEOUT_WT;
            }
            // 和 AutoNow 一样多留 90 秒防呆：正常早就放掉了。
            wl.acquire(total + 90_000L);
        } catch (Throwable ignored) {
        }
    }

    private void unlock() {
        try {
            if (wl != null && wl.isHeld()) wl.release();
        } catch (Throwable ignored) {
        }
        wl = null;
    }
}
