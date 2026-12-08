package com.hobson.hangyuantong;

import android.app.NotificationManager;
import android.app.Service;
import android.app.job.JobInfo;
import android.content.ComponentName;
import android.content.Intent;
import android.content.Context;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONObject;

/**
 * 用户点「现在试一次」之后，**立刻**跑的那一路。0.56.0 v18 加。
 *
 * ================================================================
 * 为什么不能再用 JobScheduler（2026-11-28 用户第十次报同一件事）
 * ================================================================
 * 用户原话：「点了现在试一次之后把APP放后台就再也没反应了，没有任何通知」。
 *
 * 原来这一下是 `Auto.runNow` 排一个 `setMinimumLatency(30 秒)` 的 JobScheduler
 * 任务。那是**延迟任务**，不是定时器：应用退到后台、屏幕一关，系统会把它攒到
 * 自己认为合适的时候（省电冻结 Doze 里要等维护窗口，几十分钟到几小时），
 * 待机分组被判成「很少用 / 受限」时更是直接不跑。
 *
 * 所以「点一下就查」这件事**根本不该交给 JobScheduler** —— 它保证的是
 * 「迟早跑一次」，不是「现在就跑」。系统到点叫醒的那一路仍然用它（AutoJob），
 * 那是它擅长的；用户手动要的这一下，用前台服务。
 *
 * ================================================================
 * 为什么这里可以起前台服务（AutoJob 的注释里说「故意不加」）
 * ================================================================
 * Android 12 起禁止**从后台**启动前台服务。用户点按钮时应用正在前台，
 * 这属于「用户操作触发的启动」，系统允许。AutoJob 那条路是系统在后台叫醒的，
 * 那里起前台服务才会抛 ForegroundServiceStartNotAllowedException ——
 * 两条路的结论不一样，不能把一句话套到两处。
 *
 * 万一系统仍然拒绝（极少数 ROM、或者点的时候应用刚好被判成后台），
 * {@link Auto#runNow} 会退回 JobScheduler 那条老路，不会什么都不做。
 *
 * ================================================================
 * 🔴 三件必须做的事，顺序不能换
 * ================================================================
 * 1. `startForeground` **先**叫（5 秒内不叫，系统直接崩应用）。
 * 2. 拿一把 PARTIAL_WAKE_LOCK：前台服务只保证「进程不被当成可回收」，
 *    不保证 CPU 不睡。屏幕一关 CPU 挂起，`poll` 那 1.2 秒一次的主线程消息
 *    会一起停住，表现成「通知挂着、进度不动」。JobScheduler 那条路由系统
 *    替我们持锁（AutoJob 才不需要），这里得自己拿。
 * 3. 跑完 `stopForeground(true)` 再去发结果通知：进行中那一条是常驻的，
 *    不主动撤掉会一直挂在那儿，用户以为还在跑。
 */
public class AutoNow extends Service {

    /** 从 {@link Auto#runNow} 带过来的类型："cx" 查学习通 / "wt" 做积分。 */
    static final String EXTRA_KIND = "k";
    /** 和 {@link Notify#ID_BUSY} 同一个数：进行中那一条就这一个 id。 */
    static final int NID = Notify.ID_BUSY;

    private BgRun run;
    private boolean cx = true;
    private PowerManager.WakeLock wl;
    /** 上一次画到通知上的进度。没变就不重画（1.2 秒一次会把通知栏刷得很脏）。 */
    private int lastI = -1;
    private int lastN = -1;
    /** 上一次画到通知上是第几段。**必须一起比**：链切到下一段时 i/n 都归 0，
     *  只比 i/n 会把「换标题」这一步当成「进度没变」直接吞掉 —— 通知栏会一直
     *  停在上一件事的名字上，用户以为卡住了。 */
    private int lastStep = -1;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /**
     * 这一趟要做的事，**按顺序**（2026-12-01）。
     *
     * 原来这里只有一个 `boolean cx`：一次只干一件事，干完 stopSelf。打开 App
     * 自动补做需要「先积分、再学习通」连着做 —— 中间要是停掉服务再起一次，
     * 通知栏会闪断一下（用户看到「正在做积分任务」消失半秒又冒出「正在检查
     * 学习通」），而且两次都要重新拿锁、重新过一遍 5 秒期限。
     * 所以改成队列：服务一直在，通知一直是同一条，只是标题往下走。
     *
     * 元素只可能是 `"wt"` / `"cx"`（解析时过滤，别信 Intent 里传什么）。
     */
    private String[] chain = {"cx"};
    /** 当前做到第几段（0 起）。 */
    private int step = 0;

    /**
     * 手动这一路正在跑（2026-12-02）。
     *
     * `run` / `step` 是实例字段，{@link QuietRun} 判断不了「手动那条是不是正在跑」，
     * 只能靠这个静态标记。两边互相让路：这里 `onStartCommand` 先
     * {@link QuietRun#abort()}（手动优先），{@link QuietRun#start} 见到这个标记
     * 就让开 —— 否则同一个账号会同时挨两轮全量扫描，看着像风控。
     */
    private static volatile boolean live;

    static boolean busy() {
        return live;
    }

    @Override
    public IBinder onBind(Intent it) {
        return null;
    }

    @Override
    public int onStartCommand(Intent it, int flags, int startId) {
        String k = (it == null) ? null : it.getStringExtra(EXTRA_KIND);
        live = true;

        // 🔴 手动优先（2026-12-02）：打开 App 顺手补做那一路是静默的
        //    （{@link QuietRun}），用户此时又点了「现在试一次」—— 必须把静默那条
        //    停掉，否则两个 WebView 同时扫同一个账号。停的那一条不记账
        //    （见 QuietRun.abort 的注释），这一趟从头扫，用户看到的进度是真的。
        QuietRun.abort();

        // 已经在跑：可能是用户连点两下，也可能是「现在试一次」和打开 App 的
        // 补做撞上了。
        // 🔴 5 秒期限是**每一次** startForegroundService 各算各的，所以下面
        //    仍然要叫一次 startForeground（用当前进度重画）；但**队列不能换** ——
        //    半路把 chain 改掉，正在跑的那一段就没了收尾，通知会一直挂着。
        if (run != null || step > 0) {
            try {
                startForeground(NID, Notify.busy(this, cx,
                        Math.max(0, lastI), Math.max(0, lastN), step + 1, chain.length));
            } catch (Throwable t) {
                Diag.send(this, "service", "前台服务没能挂上通知",
                          t.getClass().getSimpleName());
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }

        chain = parseChain(k);
        step = 0;
        cx = "cx".equals(chain[0]);
        lastI = -1;
        lastN = -1;

        try {
            startForeground(NID, Notify.busy(this, cx, 0, 0, 1, chain.length));
        } catch (Throwable t) {
            // 5 秒内没叫成 startForeground 会被系统判死。这一步网页完全不知道，
            // 所以现场只能从这里传（见 Diag 的类注释）。
            Diag.send(this, "service", "前台服务没能挂上通知",
                      t.getClass().getSimpleName());
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        // 通知上先写「正在启动」：这一步在网页起来之前，用户点完立刻能看到。
        update(0, 0);
        lock();
        startRun();
        return START_NOT_STICKY;
    }

    /**
     * 把 Intent 里那串 `"wt,cx"` 变成队列。
     *
     * 🔴 **只认这两个值**，别的一律丢掉：这条串来自网页桥，写错了就变成
     *    「服务起来了、通知挂着、什么也不跑」，而它自己不会报错。
     *    去重是因为同一件事跑两遍毫无意义，只会让账号多挨一轮请求。
     *
     * 🔴 2026-12-02 从 private 放开到包内：{@link QuietRun} 也走同一条串，
     *    抄一份「哪些值算数」的规则，迟早会忘掉一边。
     */
    static String[] parseChain(String k) {
        if (k == null) return new String[]{"cx"};
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        for (String s : k.split(",")) {
            String t = s.trim();
            if (!"wt".equals(t) && !"cx".equals(t)) continue;
            if (out.contains(t)) continue;
            out.add(t);
        }
        return out.isEmpty() ? new String[]{"cx"} : out.toArray(new String[0]);
    }

    /** 起当前这一段（{@link #step} 指的那一件）。 */
    private void startRun() {
        run = new BgRun(this, cx, new BgRun.Sink() {
            @Override
            public void done(String note, String json) {
                report(note, json);
            }

            @Override
            public void tick(int i, int n) {
                update(i, n);
            }
        });
        run.start();
    }

    /** 这一轮有结论了：记账；链上还有下一件就接着跑，否则收工。 */
    private void report(String note, String json) {
        run = null;
        JSONObject o = null;
        try {
            if (json != null && !json.isEmpty()) o = new JSONObject(json);
        } catch (Throwable ignored) {
        }
        // 先记账（会发一句结果通知），再决定要不要接着跑。
        // 🔴 中途这段**不能** stopForeground：通知栏那一条是整条链的，
        //    撤了再挂会闪断，用户看到「做完积分任务」的通知突然消失。
        try {
            if (cx) AutoReport.finishCx(this, o, note, true);
            else AutoReport.finishWt(this, o, note, true);
        } catch (Throwable ignored) {
            // 记账失败不该让服务卡住
        }

        step += 1;
        if (step < chain.length) {
            // 还有下一件：进度归零、标题往下走，服务、锁、通知全都留着。
            lastI = -1;
            lastN = -1;
            cx = "cx".equals(chain[step]);
            update(0, 0);
            startRun();
            return;
        }

        // 🔴 先撤常驻通知再发结果：反过来的话，结果通知刚弹出来就被
        //    stopForeground(true) 连 id 一起清掉（两个 id 不同倒是不影响，
        //    但顺序对了少一类「有时候看不到」的猜测）。
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        live = false;
        unlock();
        stopSelf();
    }

    private void update(final int i, final int n) {
        if (i == lastI && n == lastN && step == lastStep) return;
        lastI = i;
        lastN = n;
        lastStep = step;
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    NotificationManager nm = (NotificationManager)
                            getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) nm.notify(NID,
                            Notify.busy(AutoNow.this, cx, i, n, step + 1, chain.length));
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void lock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hyt:autonow");
            wl.setReferenceCounted(false);
            // 一把锁盖住**整条链**：每段各有各的硬超时（见 BgRun.TIMEOUT_*），
            // 所以这里按段累加。原来只按当前这一段算，链上第二段一开跑锁就过期了
            // —— 屏幕一关 CPU 挂起，第二段会停在「正在启动」上不动。
            long total = 0;
            for (int j = 0; j < chain.length; j++) {
                total += "cx".equals(chain[j]) ? BgRun.TIMEOUT_CX : BgRun.TIMEOUT_WT;
            }
            // 多留 90 秒：正常早就放掉了，这是防呆的那一道。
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

    @Override
    public void onDestroy() {
        live = false;
        if (run != null) {
            run.stop();
            run = null;
        }
        unlock();
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    /**
     * 系统拒绝从后台起前台服务时（Android 12+ 的
     * ForegroundServiceStartNotAllowedException）退回老路：
     * 排一个 30 秒后的一次性任务。虽然不保证立刻跑，但比什么都不做强。
     *
     * 放在这里而不是 Auto 里，是为了让「两条路」写在同一屏 ——
     * 谁读到 `runNow` 都能看到失败之后去哪儿。
     */
    static String fallback(Context c, boolean wt) {
        try {
            android.app.job.JobScheduler js = (android.app.job.JobScheduler)
                    c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return "这台手机不支持后台任务";
            int id = wt ? Auto.JOB_WT_NOW : Auto.JOB_CX_NOW;
            js.cancel(id);
            js.schedule(new JobInfo.Builder(id, new ComponentName(c, AutoJob.class))
                .setMinimumLatency(30_000L)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .build());
            return "";
        } catch (Throwable t) {
            return "没能开始（" + t.getMessage() + "）";
        }
    }
}
