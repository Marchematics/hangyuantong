package com.hobson.hangyuantong;

import android.app.job.JobParameters;
import android.app.job.JobService;

import org.json.JSONObject;

/**
 * 系统到点叫起来的那一段。0.50.0 v5 加。
 *
 * ================================================================
 * 这里只负责「什么时候跑」，跑的过程在 {@link BgRun}
 * ================================================================
 * 2026-11-28 拆的。原来「起网页 → 推进 → 收尾 → 记账」全在这一个类里，
 * 用户点「现在试一次」只能借 JobScheduler 排一个 30 秒后的一次性任务 ——
 * 而那是**延迟任务**，退到后台、锁屏、进了省电冻结之后系统想什么时候跑
 * 就什么时候跑（用户看到的是「放后台就再也没反应」）。
 * 现在手动那一路改走前台服务 {@link AutoNow}（点下去立刻跑、带进行中通知），
 * 系统这一路照旧用 JobScheduler：它不需要常驻通知，也不该常驻。
 *
 * 🔴 两路共用 {@link BgRun}（跑）和 {@link AutoReport}（记账 + 通知），
 *    只有「谁发起、跑完谁收尾」不同 —— 抄两份必然会出现「手动能查、自动不行」。
 *
 * ================================================================
 * 为什么用 JobScheduler，而不是「闹钟 + 前台服务」
 * ================================================================
 * 第一版写的是「AlarmManager 到点 → startForegroundService → 服务里开页面」。
 * 那个写法在 **Android 12（API 31）起直接不成立**：
 * 系统禁止应用从后台启动前台服务（ForegroundServiceStartNotAllowedException），
 * 例外只有「用户刚点过」「高优先级推送」「精确闹钟」这几种。
 * 后果不是崩溃，是**后台一次都跑不起来**，而界面上开关是开着的 ——
 * 用户只会说「这功能没用」。
 *
 * JobScheduler 正好是为这件事设计的：系统在合适的时候（有网、不在省电冻结里）
 * 把任务叫起来，跑完就结束，不需要前台服务、不需要常驻通知。
 * 代价是「几点」不精确 —— 系统会攒到维护窗口，可能晚一两个小时。
 * 对「每隔一两小时看一眼有没有新作业」来说完全够，而且更省电。
 *
 * 🔴 `setPeriodic` 的下限是 15 分钟（系统会夹住更短的值）。
 *    这里最短给 60 分钟：查一次学习通要发几十个请求，太快会被风控。
 *
 * ================================================================
 * 🔴 2026-11-12：从「固定周期」改成「一次性 + 自己接下一次」
 * ================================================================
 * 用户原话：「学习通可能会检测自动化脚本，咱们的每隔两个小时登录一次风险
 * 就极高，那咱们就能改成每两小时上下 20 分钟检查一次」。
 *
 * 固定周期（`setPeriodic(2 小时)`）的问题不是技术问题，是**行为特征**：
 * 每天十几枪都落在同一个时刻，和脚本一模一样。人的手不会那么准。
 *
 * 做法：排一个 `setMinimumLatency(基准 ± 抖动)` 的**一次性**任务，
 * 干活之前先把下一次排上（{@link #onStartJob} 里第一件事），
 * 所以任务本身崩了、被系统收走了，链条也不会断。
 * 真正跑起来的间隔是 100~140 分钟，每天都不同 —— 这个差别肉眼看不出来，
 * 但「每天固定 12:00、14:00、16:00」那种规律没有了。
 *
 * 代价：一次性任务跑完就没了，必须有人接。接的三处：
 *   · 任务开头自己排下一次（主路）；
 *   · 开机 / 装完新版本（{@link BootReceiver}）；
 *   · 用户打开 App（{@link Auto#ensure}，只在发现链条真的断了才补，
 *     不会每次开 App 都把计时器清零 —— 那等于永远不查）。
 */
public class AutoJob extends JobService {

    private JobParameters params;
    private boolean cx = true;
    private boolean finished = false;
    private BgRun run;

    @Override
    public boolean onStartJob(JobParameters ps) {
        params = ps;
        // 「先查一次」那个一次性任务也算查学习通
        cx = (ps.getJobId() == Auto.JOB_CX || ps.getJobId() == Auto.JOB_CX_NOW);
        // 「现在试一次」（2026-11-13）：它是**附加**的一次，不是链条本身。
        // 每次醒来都重排一次「下一次」的话，用户每点一次试跑就把真正的
        // 那次往后推一小时 —— 试得越多、越等不到。
        boolean now = (ps.getJobId() == Auto.JOB_CX_NOW || ps.getJobId() == Auto.JOB_WT_NOW);
        finished = false;

        // 🔴 **第一件事是把下一次排上**（2026-11-12）。
        //    Job 现在是一次性的（见类注释）：跑完就没了，没人接就永远不跑。
        //    放在最前面，是因为下面每一步都可能出意外 —— 页面起不来、JS 卡住、
        //    系统在跑了一半时把任务收走。放最后的话，一次意外就是永久停摆，
        //    而界面上开关还亮着。
        if (now) {
            // 附加的那一次：只在链条真的断了的时候补，别动正在跑的那条。
            Auto.ensure(this);
        } else if (cx) {
            Auto.scheduleNextCx(this, Auto.cxDelay(this));
        } else {
            // 积分任务今天已经做完了：下一次不用一小时后又醒（醒来也只是一句
            // 「今天做完了」）。六小时后再看一眼 —— 跨天了正好接着做，没跨天
            // 就再推六小时。一天从十几次空醒降到三四次。
            Auto.scheduleNextWt(this,
                Auto.wtDoneToday(this) ? 6 * 3600_000L : Auto.wtDelay(this));
        }

        // 积分任务：系统每次醒来都问一句「今天该不该跑」——
        // 不判的话就是「每小时跑一遍任务」，那不是用户要的，而且会被平台风控。
        if (!cx && !Auto.wtDue(this)) {
            jobFinished(ps, false);
            return false;
        }
        if (cx && !Auto.cxOn(this)) {
            jobFinished(ps, false);
            return false;
        }
        // 界面正开着：页面自己会查，后台这一路跳过。
        if (MainActivity.alive) {
            jobFinished(ps, false);
            return false;
        }
        run = new BgRun(this, cx, new BgRun.Sink() {
            @Override
            public void done(String note, String json) {
                finish(note, json);
            }

            @Override
            public void tick(int i, int n) {
                // 系统这一路没有通知要更新，进度只在超时那一句里用到。
            }
        });
        run.start();
        return true;             // 还有活没干完
    }

    /** 系统要收走这个任务（没电了、被别的任务挤掉）。收干净。
     *
     *  🔴 返回 false（不要系统重排）：下一次在 {@link #onStartJob} 开头就排好了。
     *     返回 true 会让系统立刻再排一次同一个 id，和我们已经排的那次抢位置 ——
     *     表现是「有时候五分钟内跑两遍」。
     */
    @Override
    public boolean onStopJob(JobParameters ps) {
        finished = true;
        if (run != null) {
            run.stop();
            run = null;
        }
        return false;
    }

    /** 这一轮有结论了（成功、失败、超时）。**只会生效一次**。 */
    private void finish(String note, String json) {
        if (finished) return;
        finished = true;
        run = null;

        JSONObject o = null;
        try {
            if (json != null && !json.isEmpty()) o = new JSONObject(json);
        } catch (Throwable ignored) {
        }

        try {
            if (cx) AutoReport.finishCx(this, o, note, false);
            else AutoReport.finishWt(this, o, note, false);
        } catch (Throwable ignored) {
            // 记账失败不该让任务卡住
        }

        try {
            jobFinished(params, false);
        } catch (Throwable ignored) {
        }
    }
}
