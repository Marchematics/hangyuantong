package com.hobson.hangyuantong;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 「后台自动」这一件事的账本 + 排程。0.50.0 v5 加。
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
 * 🔴 2026-11-28 补：**「用户点了一下」不能用这一套**。
 *    同一句话在两种场景下的结论不一样：
 *      · 系统到点叫醒（这里）→ 只能 JobScheduler，起前台服务会被系统拒；
 *      · 用户点「现在试一次」→ 应用正在前台，起前台服务是允许的，而且必须这么干，
 *        因为 JobScheduler 的延迟任务在后台/省电冻结里根本保证不了「现在」。
 *    原来把后一种也塞进 JobScheduler，用户看到的就是
 *    「点了之后放后台，再也没反应」。两条路见 {@link #runNow} 与 {@link AutoNow}。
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
 * 干活之前先把下一次排上（{@link AutoJob#onStartJob} 里第一件事），
 * 所以任务本身崩了、被系统收走了，链条也不会断。
 * 真正跑起来的间隔是 100~140 分钟，每天都不同 —— 这个差别肉眼看不出来，
 * 但「每天固定 12:00、14:00、16:00」那种规律没有了。
 *
 * 代价：一次性任务跑完就没了，必须有人接。接的三处：
 *   · 任务开头自己排下一次（主路）；
 *   · 开机 / 装完新版本（{@link BootReceiver}）；
 *   · 用户打开 App（{@link #ensure}，只在发现链条真的断了才补，
 *     不会每次开 App 都把计时器清零 —— 那等于永远不查）。
 */
final class Auto {

    /** 设置存在这里。**和网页那份是两份**：网页那份管界面显示，
     *  这份管任务 —— 应用被系统清掉之后，只有这份还读得到。 */
    static final String PREFS = "hyt_auto";

    /** 抖动的幅度：学习通 ±20 分钟，积分任务 ±10 分钟（它本来就是每小时一次，
     *  抖太多会让人等不到结果）。**不许写死成整点整分** —— 见类注释。 */
    static final long CX_JITTER_MS = 20 * 60_000L;
    static final long WT_JITTER_MS = 10 * 60_000L;

    /** 积分任务的基础间隔（分钟）。它由 {@link #wtDue} 决定跑不跑，
     *  所以这里只是一句「下次什么时候来看一眼」。
     *
     *  🔴 2026-11-14 用户：「后台进行积分任务一天似乎只会尝试一次，改成每天多次」。
     *    60 → 30：醒来只是问一句「今天该不该跑」（本地两个计数，一个请求都不发），
     *    真正动账号的那一步由 {@link #wtDue} 把着，所以醒得勤一点不会多打学校服务。
     *    原来 60 分钟一醒，遇上系统把任务攒到维护窗口（常常一次晚两三小时），
     *    一整天就只剩一两次机会；失败一次还得再等一小时。 */
    static final int WT_BASE_MIN = 30;

    /** 还有剩下的没做完时，下一轮多久之后（分钟）。
     *  比基础间隔短：用户要的是「今天在内把它做完」，不是「每小时碰一次运气」。 */
    static final int WT_RETRY_MIN = 20;

    /** 一轮无事可做（任务列表是空的）时，隔多久再看一眼。
     *  🔴 这条是「一天只尝试一次」的另一半原因：平台的当日任务不是零点就
     *    刷出来的，早上的那一轮经常看见空列表。那时要是直接记成「今天做完了」，
     *    当天就再也不看了 —— 用户看到的就是「只试了一次」。
     *    所以空列表只在**晚上**才算「今天完了」，白天一律晚点再看。 */
    static final int WT_QUIET_MIN = 120;

    /** 两个任务的 id。换 id 会让已经排上的旧任务留在系统里跑 —— 别乱改。 */
    static final int JOB_CX = 7101;
    static final int JOB_WT = 7102;
    /** 「刚打开开关，先查一次」。一次性的，跑完就没了。
     *  为什么不靠「下一次」那个：它最短也要等一整个基准间隔（两小时），
     *  用户点完开关两小时内什么都看不到，只会觉得没生效。 */
    static final int JOB_CX_NOW = 7103;
    /** 「现在试一次积分任务」（2026-11-13）。
     *  用户报「开了开关从来没自动跑过」，而 JobScheduler 什么时候真跑由系统定
     *  （可能攒到几小时后）。没有这个按钮，他永远没法自己验证链路通不通，
     *  只能干等 —— 等不到就以为功能是假的。 */
    static final int JOB_WT_NOW = 7104;

    /** 结果通知的渠道与 id。MIN 重要性：它是「告诉你一声」，不是来打断你的。 */
    static final String CH = "auto";
    static final int ID_NEW = 3002;

    /** 打开 App 自动补做的冷却（2026-12-01）。
     *
     *  🔴 为什么需要它：{@link #kick} 挂在 `MainActivity.onResume` 上，而
     *    onResume 一天会来很多次（切页返回、从通知点回来、解锁再进）。
     *    业务条件（今天做完没有、两小时内扫过没有）本来就挡得住大部分，
     *    但「积分做完了、学习通刚扫过」那一刻如果用户刚好点开又退出，
     *    下一次 onResume 又走一遍全部门判断 —— 判断本身不贵，可一旦
     *    有某一路没被挡住（比如任务列表读失败导致 wtDoneToday 没写），
     *    就会变成「每切一次页就跑一轮」。十分钟是「同一个使用动作之内
     *    只认真算一次」的意思。
     */
    static final long KICK_COOL_MS = 10 * 60_000L;

    private Auto() {
    }

    // ---------------------------------------------------------------- 读

    static SharedPreferences p(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean cxOn(Context c) {
        return p(c).getBoolean("cxOn", false);
    }

    static int cxMin(Context c) {
        // 只在 60 / 120 / 240 这几档上取，别信外面传进来的任意数字。
        int v = p(c).getInt("cxMin", 120);
        return (v == 60 || v == 240) ? v : 120;
    }

    static boolean wtOn(Context c) {
        return p(c).getBoolean("wtOn", false);
    }

    /** 打开 App 时自动补做（2026-12-01，用户：「每天打开 APP 后检查积分任务
     *  是否完成，没完成就直接开始」）。
     *
     *  🔴 它是**独立开关，默认开**，和上面两个 `cxOn` / `wtOn` 不是一回事：
     *    · `wtOn` / `cxOn` 管「系统到点要不要自己跑」（默认关 —— 后台联网
     *      替用户动账号，不能替人打开）；
     *    · `kickOn` 管「人已经打开 App 了，要不要顺手补一下」。
     *    用户当面要求的就是后者，而且它的触发源是**用户自己那一下**，
     *    不是系统在后台擅自醒来 —— 这两件事的风险完全不同，所以不能共用
     *    一个默认关的开关，否则新装的人永远看不到这个功能。
     *    想关的人仍然能关（设置里就在那两个开关下面）。
     */
    static boolean kickOn(Context c) {
        return p(c).getBoolean("kickOn", true);
    }

    static long cxLast(Context c) {
        return p(c).getLong("cxLast", 0L);
    }

    static String cxWord(Context c) {
        return p(c).getString("cxWord", "");
    }

    static long wtLast(Context c) {
        return p(c).getLong("wtLast", 0L);
    }

    static String wtWord(Context c) {
        return p(c).getString("wtWord", "");
    }

    /** 下一次大约什么时候跑（秒）。0 = 没排上。只说「大约」——
     *  系统会攒到它方便的维护窗口，实际可能晚几十分钟。 */
    static long cxNext(Context c) {
        return p(c).getLong("cxNext", 0L);
    }

    static long wtNext(Context c) {
        return p(c).getLong("wtNext", 0L);
    }

    /* ------------------------------------------------------- 运行记录 */

    /** 最多留多少条。60 条 ≈ 一天半的积分轮次 + 两天的学习通轮次。 */
    static final int HIST_MAX = 60;

    /** 追加一条「这一轮跑成了什么样」。
     *
     *  用户 2026-11-14：「点开可以看历史的学习通和积分任务的后台进行记录，
     *  包括时间与完成度」。
     *
     *  为什么用 SharedPreferences 里一个 JSON 数组，不开 SQLite：
     *  只追加、上限 60 条、读的时候整份取出画一屏。为这点数据开一张表，
     *  等于多一个要迁移的 schema，而它一条查询都不用。
     *
     *  🔴 字段用短名（t/k/ok/w/n/m/d/b/a/c），因为 SP 在开机时会被整份读。
     *     换成 longName 之后 60 条能到几 KB，而它每开机读一次、每次写一次。
     */
    static synchronized void histAdd(Context c, JSONObject row) {
        if (row == null) return;
        try {
            JSONArray arr;
            try {
                arr = new JSONArray(p(c).getString("hist", "[]"));
            } catch (Throwable t) {
                arr = new JSONArray();          // 坏掉就当没有，别让后台因此崩
            }
            JSONArray out = new JSONArray();
            out.put(row);
            for (int i = 0; i < arr.length() && out.length() < HIST_MAX; i++) {
                out.put(arr.opt(i));
            }
            p(c).edit().putString("hist", out.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    /** 记录本体，给 {@link #state} 用。拿不到给空数组。 */
    static JSONArray hist(Context c) {
        try {
            return new JSONArray(p(c).getString("hist", "[]"));
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    /** 现在这一套设置的实情，给界面显示。 */
    static String state(Context c) {
        try {
            JSONObject o = new JSONObject();
            o.put("avail", true);
            o.put("cxOn", cxOn(c));
            o.put("cxMin", cxMin(c));
            o.put("wtOn", wtOn(c));
            o.put("kickOn", kickOn(c));
            o.put("wtDoneToday", wtDoneToday(c));
            o.put("cxLast", cxLast(c));
            // 🔴 2026-11-16：`cxLast` 只在**成功**时写，所以失败过十次的面板上
            //    还写着「未跑过」—— 和下面的运行记录当场打架。cxTry 是「最近一次
            //    尝试」（成功失败都写），面板拿它说「多久前试过」。
            o.put("cxTry", p(c).getLong("cxTry", 0));
            o.put("cxWord", cxWord(c));
            o.put("wtLast", wtLast(c));
            o.put("wtWord", wtWord(c));
            // 下一次大约什么时候 —— 界面写「下次大约 15:40」。
            // 用户报过「积分任务形同虚设」，一句话说不清跑没跑；
            // 给个具体时刻，他能自己对照「到点了有没有动静」。
            o.put("cxNext", cxNext(c));
            o.put("wtNext", wtNext(c));
            // 系统里**实际排着**的那几个任务（空串 = 一个都没有）。
            // 2026-11-13 加的：用户「允许自启、允许后台高耗电，还是从来没跑过」，
            // 而界面只能说「开关开着」。开关开着 / 排上了 / 真跑了 是三件事，
            // 混在一起说他永远不知道该看哪儿。这个字段让界面能说清第一层。
            o.put("jobs", pending(c));
            // 通知被关掉时，后台白白跑，用户什么也收不到 —— 界面必须说这件事
            o.put("notify", Notify.allowed(c));
            // 后台跑过的轮次（最新的在前）。界面「运行记录」那一节画它。
            o.put("hist", hist(c));
            return o.toString();
        } catch (Throwable t) {
            return "{\"avail\":true}";
        }
    }

    /** 系统里排着的任务 id，逗号分隔。取不到给空串（不编）。 */
    static String pending(Context c) {
        try {
            if (Build.VERSION.SDK_INT < 24) return "";
            JobScheduler js = js(c);
            if (js == null) return "";
            java.util.List<JobInfo> got = js.getAllPendingJobs();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; got != null && i < got.size(); i++) {
                int id = got.get(i).getId();
                if (id != JOB_CX && id != JOB_WT && id != JOB_CX_NOW && id != JOB_WT_NOW) continue;
                if (sb.length() > 0) sb.append(',');
                sb.append(id);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    // ---------------------------------------------------------------- 写

    /**
     * 整体替换设置并重排。网页那边每点一次开关就推一次。
     *
     * 缺字段 = 保持原值（网页只传改动的那几个也不会把别的冲成默认）。
     */
    static String apply(Context c, String json) {
        try {
            JSONObject o = new JSONObject(json == null ? "{}" : json);
            SharedPreferences.Editor e = p(c).edit();
            boolean dirty = false;
            if (o.has("cxOn") && o.optBoolean("cxOn") != cxOn(c)) {
                e.putBoolean("cxOn", o.optBoolean("cxOn"));
                dirty = true;
            }
            if (o.has("cxMin")) {
                int v = o.optInt("cxMin", 120);
                v = (v == 60 || v == 240) ? v : 120;
                if (v != cxMin(c)) { e.putInt("cxMin", v); dirty = true; }
            }
            if (o.has("wtOn") && o.optBoolean("wtOn") != wtOn(c)) {
                e.putBoolean("wtOn", o.optBoolean("wtOn"));
                dirty = true;
            }
            // 打开 App 时补做（2026-12-01）。**它不参与 dirty/schedule**：
            // 这不是排程参数，改了它不需要把计时器清零 —— 只是下一次
            // onResume 的时候要不要走那条判断。把它算进 dirty 的话，
            // 用户拨一下这个开关就会把「两小时后检查学习通」推后两小时。
            if (o.has("kickOn") && o.optBoolean("kickOn", true) != kickOn(c)) {
                e.putBoolean("kickOn", o.optBoolean("kickOn", true));
            }
            // 风险说明同意过没有（2026-12-01）。{@link #kick} 靠它决定
            // 「能不能把积分任务放进队列」—— 没同意过就只扫学习通。
            //
            // 🔴 不存这一项会怎样：`kickOn` 默认开，新装用户第一次打开 App，
            //    前台服务照起、通知栏照挂「正在做积分任务」，然后网页那边
            //    `bgWtInit` 发现没同意、交回 `skip:"terms"`，AutoReport 就会
            //    弹一条「积分任务没跑成：还没同意风险说明」。
            //    他一个开关都没碰，先收到一条失败通知 —— 这比不跑更糟。
            if (o.has("wtTerms")) {
                e.putBoolean("wtTerms", o.optBoolean("wtTerms", false));
            }
            // 🔴 2026-11-28：这几项**不是**排程参数，但必须跟着一起存 ——
            //    Java 那几条出错上报（{@link Diag}）要知道用户关没关掉匿名
            //    上报、这个包是测试版还是正式版。网页那边知道自己这两件事，
            //    每次推设置时顺手带上（见 app.js 的 autoPush）。
            if (o.has("reportOn")) {
                boolean on = o.optBoolean("reportOn", true);
                if (on != p(c).getBoolean("reportOn", true)) {
                    e.putBoolean("reportOn", on);
                }
            }
            if (o.has("ch")) {
                String ch = "beta".equals(o.optString("ch", "")) ? "beta" : "stable";
                if (!ch.equals(p(c).getString("ch", "stable"))) e.putString("ch", ch);
            }
            e.apply();
            // 🔴 值没变就**不重排**（2026-11-13）。重排 = cancel + 换一个新的
            //    最小延迟，等于把计时器清零。开机时会调一次 apply 做「两边对齐」
            //    （见 app.js 的 autoBootSync），天天开 App 的人就会永远等不到那一次。
            if (dirty) schedule(c);
            return "";
        } catch (Throwable t) {
            return "没能排上（" + t.getMessage() + "）";
        }
    }

    /**
     * 马上试一次。2026-11-13 加，2026-11-28 改成**前台服务**。
     *
     * 🔴 原来这里是「排一个 30 秒后的一次性任务」。那是延迟任务，不是定时器：
     *    用户点完把 App 放后台，系统会攒到维护窗口（省电冻结里几十分钟到几小时），
     *    待机分组被判成「很少用 / 受限」时干脆不跑。用户看到的正是
     *    「点了现在试一次之后把APP放后台就再也没反应了，没有任何通知」。
     *    现在改成起一个前台服务（{@link AutoNow}）：点下去立刻跑，通知栏
     *    挂一条「正在检查学习通」；用户退到后台、锁屏都照跑。
     *
     * 为什么这里能起前台服务：用户点按钮时应用在前台，属于「用户操作触发」，
     * 系统允许。系统到点叫醒的那一路（{@link AutoJob}）才不能起（会被拒）。
     * 万一被拒，退回到老的延迟任务，不会什么都不做。
     */
    static String runNow(Context c, String kind) {
        boolean wt = "wt".equals(kind);
        if (wt && !wtOn(c)) return "先把「每天自己做积分任务」打开";
        if (!wt && !cxOn(c)) return "先把「自己检查学习通」打开";
        // 老的延迟任务先撤：它要是也在（开关刚开时排过），会和这一路撞车 ——
        // 同一份网页、同一个账号，两路一起扫看着像风控。
        cancel(c, wt ? JOB_WT_NOW : JOB_CX_NOW);
        return startChain(c, wt ? "wt" : "cx");
    }

    /** 起前台服务跑一条链（`"wt"` / `"cx"` / `"wt,cx"`）。空串 = 已经起来了。
     *
     *  🔴 2026-12-01 从 {@link #runNow} 里抽出来的。当时有**两个**发起方：
     *    用户点「现在试一次」，和打开 App 时的 {@link #kick}。
     *  🔴 2026-12-02 `kick` 那条改走 {@link QuietRun}（不起前台服务 → 不进通知栏），
     *    所以现在只剩用户点的那一下走这里。**只有它会挂通知**，这是用户划的口径。
     */
    static String startChain(Context c, String chain) {
        try {
            Intent it = new Intent(c, AutoNow.class);
            it.putExtra(AutoNow.EXTRA_KIND, chain);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(it);
            else c.startService(it);
            return "";
        } catch (Throwable t) {
            // 系统拒绝从后台起前台服务（Android 12+）：退到延迟任务。
            // 🔴 从「用户明明点了现在试一次」到「又退回延迟任务」这一步，
            //    只有 Java 看得到；网页那边以为已经开始了。上报一份，
            //    否则又变成「他说不行，我们只能猜」。
            Diag.send(c, "service", "没能起前台服务，已退回延迟任务",
                      t.getClass().getSimpleName());
            return AutoNow.fallback(c, chain.startsWith("wt"));
        }
    }

    /**
     * 打开 App 时**顺手补一下**（2026-12-01）。
     *
     * 用户原话：「每天打开 APP 后检查积分任务是否完成，如果没有完成，就直接
     * 开始进行任务，同时挂在通知栏使得 APP 保持运行，并借此刷新学习通内容
     * （注意频率不要太高，比如两个小时内不重复全量扫描）」。
     *
     * ================================================================
     * 为什么以前做不到
     * ================================================================
     * 之前「什么时候跑」完全由 JobScheduler 决定（{@link AutoJob}），而且它
     * 看见 `MainActivity.alive` 就跳过 —— 用户打开 App 的那一刻，恰恰是
     * **最不该指望后台**的时候。于是他看到的是：打开 App 什么都不发生，
     * 要等系统哪天高兴了才跑一次。
     *
     * 所以这一下必须从**前台**发起：`MainActivity.onResume` → 这里 →
     * 前台服务 {@link AutoNow}。这也是唯一能起前台服务的时机
     * （Android 12+ 禁止从后台起，见 AutoNow 类注释）。
     *
     * ================================================================
     * 判断口径（== 用户说的「没完成才做」和「两小时内不重复」）
     * ================================================================
     * · 积分：交给 {@link #wtDue} —— 今天做完 / 今天试满 / 还在退避，任一成立就不跑。
     *   它已经管着「今天做完了当天不再动」，这里不另立一套。
     * · 学习通：距**最近一次**（成功或失败）满 `cxMin` 分钟才扫。失败也算，
     *   因为失败那一次同样把几十门课全打过一遍 —— 用户要防的是「重复全量扫描」
     *   这个动作本身，不是「成功了几次」。
     *
     * 两条都不需要就**什么也不做**：不起服务、不发通知。频繁开 App 的人
     * 不该每次都被挂一条通知。
     *
     * ================================================================
     * 🔴 2026-12-02：改走 {@link QuietRun}，**不进通知栏**
     * ================================================================
     * 用户原话：「打开航院通后学习通开始在后台检查**而不是通知栏**」。
     *
     * 原来这里 `startChain` 起的是前台服务 {@link AutoNow}，Android 规定它必须
     * 常驻一条通知 —— 于是每次打开 App，通知栏都会挂一行「正在检查学习通」，
     * 检查完再弹一条结果。用户说的「频繁」有一大半是它。
     *
     * 现在改成在应用进程里跑（{@link QuietRun}）：不挂通知、结果只写进
     * 「学习」页那行字和「运行记录」。代价是用户**中途把 App 划掉这一轮就断**，
     * 下次打开按 `wtDue` / `cxMin` 重新判断，幂等。
     */
    static void kick(Context c) {
        if (!kickOn(c)) return;
        SharedPreferences sp = p(c);
        long now = System.currentTimeMillis();
        if (now - sp.getLong("kickLast", 0L) < KICK_COOL_MS) return;

        boolean wt = wtDue(c) && p(c).getBoolean("wtTerms", false);
        long seen = Math.max(cxLast(c), sp.getLong("cxTry", 0L));
        boolean cx = seen <= 0 || (now / 1000 - seen) >= cxMin(c) * 60L;
        if (!wt && !cx) return;

        // 先积分、再学习通（用户的顺序）：先把今天欠的补上，学习通那一路顺带。
        String chain = wt ? (cx ? "wt,cx" : "wt") : "cx";
        sp.edit().putLong("kickLast", now).apply();
        // 🔴 起不来**不算错**：已经在跑（用户连点、或上一条还没跑完）时返回 false，
        //    这正是我们想要的「别重复扫」。所以这里不退回冷却 —— 冷却已经设过了，
        //    十分钟内不会再试，不需要再额外做一次。
        if (!QuietRun.start(c, chain)) {
            Diag.send(c, "service", "打开 App 时没能自动补做", "已在跑，跳过这一轮");
        }
    }

    /** 按当前设置把两个任务重排一遍。**先全撤再排**，所以可以随便重入。 */
    static void schedule(Context c) {
        JobScheduler js = js(c);
        if (js == null) return;
        cancel(c, JOB_CX);
        cancel(c, JOB_WT);
        // 那个一次性的「先查一次」也要撤：不撤的话，用户关掉开关之后它还会
        // 醒来跑一次 —— 开关已经关了，后台却动了一次，这是最不该出现的事。
        cancel(c, JOB_CX_NOW);
        cancel(c, JOB_WT_NOW);

        if (cxOn(c)) {
            scheduleNextCx(c, cxDelay(c));
            // 另外排一次「一分钟后就查」：下一次最短也要等一整个基准间隔，
            // 用户点完开关两小时内什么都看不到。
            js.schedule(new JobInfo.Builder(JOB_CX_NOW, new ComponentName(c, AutoJob.class))
                .setMinimumLatency(60_000L)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .build());
        }
        if (wtOn(c)) {
            // 每 50~70 分钟醒一次，真正跑不跑由 {@link #wtDue} 判（今天还没做完才跑）。
            // 为什么醒了还要自己判：JobScheduler 只保证「大约」，而且一天要醒十几次，
            // 不判就会一天跑十几遍账号。
            scheduleNextWt(c, wtDelay(c));
        }
    }

    /**
     * 下一次隔多久。**基准 ± 抖动**，下限 15 分钟（系统对定时任务的下限）。
     *
     * 🔴 这条是整个「看起来不像脚本」的落点：固定 120 分钟就是每天同一批时刻
     *    打过去，抖 20 分钟之后每次都不一样。用 `Math.random()` 而不是
     *    「按上次时间递推」—— 递推出来的序列也是确定的，而且会更整齐。
     */
    static long nextDelay(int baseMin, long jitterMs) {
        long base = Math.max(15, baseMin) * 60_000L;
        long off = (long) ((Math.random() * 2.0 - 1.0) * jitterMs);
        return Math.max(15 * 60_000L, base + off);
    }

    static long cxDelay(Context c) {
        return nextDelay(cxMin(c), CX_JITTER_MS);
    }

    static long wtDelay(Context c) {
        return nextDelay(WT_BASE_MIN, WT_JITTER_MS);
    }

    /** 这一轮还有剩下的（任务比一批多时就是这样）：20 分钟上下再来一次。 */
    static long wtRetryDelay() {
        return nextDelay(WT_RETRY_MIN, 8 * 60_000L);
    }

    /** 这一轮无事可做：两小时后再看一眼（平台的当日任务不是零点刷出来的）。 */
    static long wtQuietDelay() {
        return nextDelay(WT_QUIET_MIN, CX_JITTER_MS);
    }

    /**
     * 排下一次学习通检查。**干活的函数开头就调它**（见 AutoJob.onStartJob），
     * 这样即使任务本身崩了、被系统收走了，链条也还在。
     */
    static void scheduleNextCx(Context c, long delayMs) {
        if (!cxOn(c)) return;
        JobScheduler js = js(c);
        if (js == null) return;
        cancel(c, JOB_CX);
        js.schedule(oneShot(c, JOB_CX, delayMs));
        p(c).edit().putLong("cxNext",
            System.currentTimeMillis() / 1000 + Math.max(0, delayMs) / 1000).apply();
    }

    static void scheduleNextWt(Context c, long delayMs) {
        if (!wtOn(c)) return;
        JobScheduler js = js(c);
        if (js == null) return;
        cancel(c, JOB_WT);
        js.schedule(oneShot(c, JOB_WT, delayMs));
        p(c).edit().putLong("wtNext",
            System.currentTimeMillis() / 1000 + Math.max(0, delayMs) / 1000).apply();
    }

    /**
     * 打开 App 时补一次：**只在链条真的断了才排**。
     *
     * 什么时候会断：用户在系统里「强行停止」过（那会清掉这个应用所有排着的任务）、
     * 换机恢复备份、或者系统自己把任务扔了。断了的后果是**永远不再跑**，
     * 而且界面上开关还是开着的 —— 用户只会说「这功能没用」。
     *
     * 🔴 不在这里无条件 `schedule()`：那会把计时器每次开 App 都清零，
     *    天天开着 App 的人就永远等不到那一次检查。
     */
    static void ensure(Context c) {
        try {
            JobScheduler js = js(c);
            if (js == null) return;
            boolean hasCx = false, hasWt = false;
            if (Build.VERSION.SDK_INT >= 24) {
                java.util.List<JobInfo> got = js.getAllPendingJobs();
                for (int i = 0; got != null && i < got.size(); i++) {
                    int id = got.get(i).getId();
                    if (id == JOB_CX || id == JOB_CX_NOW) hasCx = true;
                    if (id == JOB_WT) hasWt = true;
                }
            } else {
                // 6.0/7.0 没有 getAllPendingJobs：只能在每次打开时重排。
                // 那两版系统上「开 App 会推迟下一次」是已知代价，比不跑强。
                hasCx = false;
                hasWt = false;
            }
            if (cxOn(c) && !hasCx) scheduleNextCx(c, 120_000L);
            if (wtOn(c) && !hasWt) scheduleNextWt(c, 120_000L);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 积分任务现在该不该真的跑。
     *
     * 用户 2026-11-09 把节奏改成了这样：
     *   > 积分任务能不能改成，会记忆当天的完成情况，没完成的话后台随时都能做，
     *   > 做完后当天就记为完成，当天不再在后台做。
     *
     * 所以判据只剩两条：**今天还没做完**、**今天试的没超过 3 次**。
     * 🔴 不再有「几点之后才跑」：他要的是「有空就跑」，不是「等到九点」。
     *    这需要一个明确的「今天做完了」标记（`wtDoneDay`），不能拿
     *    `wtLast` 顶替 —— 跑了一半（还有没做完的）也是会写 `wtLast` 的，
     *    那样「没完成」就被记成了「完成」，当天再也不动了。
     * 🔴 失败上限仍然必须有：这个任务每小时醒一次，账号一出问题就是
     *    「每小时动一次账号」——原项目 README 自己写着「异常时请停止任务，
     *    勿反复运行期待自动恢复」。
     */
    static boolean wtDue(Context c) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        int today = cal.get(java.util.Calendar.YEAR) * 1000
            + cal.get(java.util.Calendar.DAY_OF_YEAR);

        SharedPreferences sp = p(c);
        // 跨天了就清掉「今天试过几次」。不清的话，昨天失败三次，
        // 今天一整天都不会再试 —— 而用户什么都没做错。
        if (sp.getInt("wtDay", 0) != today) {
            sp.edit().putInt("wtDay", today).putInt("wtTries", 0)
              .putInt("wtRuns", 0).putLong("wtCool", 0L).apply();
        }

        if (sp.getInt("wtDoneDay", 0) == today) return false;   // 今天已经做完了
        // 🔴 2026-11-12：原来「连着失败 3 次 = 今天不做了」。这条太狠 ——
        //    三次都可能是同一段没信号的地铁，而窗口是**一整天**。
        //    用户看到的就是「自动积分任务形同虚设，完全不会自动完成」。
        //    现在改成「失败之后歇一会儿再来」，一天最多试 12 次（2026-11-14 从 6 提到 12）。
        //    账号真出问题一样会被这个上限挡住：12 次 × 最短 15 分钟退避，
        //    最早也要三个多小时才能试满，而每一次都失败才会计数。
        if (sp.getInt("wtTries", 0) >= WT_MAX_TRIES) return false;
        if (System.currentTimeMillis() < sp.getLong("wtCool", 0L)) return false;
        // 🔴 「今天跑过几轮」和「失败几次」是**两件事**，必须分开记（2026-11-11）。
        //    后台一轮只做 8 下（见 app.js 的 BG_WT_CAP），任务多的时候一轮做不完，
        //    剩下的留给下一次。如果把「没做完」也算成失败，几次之后当天就废了，
        //    而那时账号、网络一切正常 —— 用户看到的是「积分任务从来不跑」。
        //    🔴 2026-11-14：8 → 16。一轮 8 下、两次之间 30 秒，一天真要做的话
        //    两三批就够了；16 是「平台任务特别多 / 一直有零星剩下」时的余量，
        //    到顶说明今天确实做不完，不是我们放弃得太早。
        return sp.getInt("wtRuns", 0) < WT_MAX_RUNS;
    }

    /** 一天最多试几次（失败才算）。和退避一起兜住「账号坏了还一直打」。
     *  2026-11-14 从 6 提到 12：用户要的是「每天多次尝试，提高稳定性」。 */
    static final int WT_MAX_TRIES = 12;

    /** 一天最多跑几轮（不算失败）。16 轮 × 8 下 = 128 下，远高于任何真实任务量。 */
    static final int WT_MAX_RUNS = 16;

    /** 现在是不是「今天已经晚了」—— 空任务列表到这会儿才算「今天没事了」。
     *
     *  🔴 平台的当日任务不是零点刷出来的，早上的那一轮经常看见空列表。
     *    列表为空就记「今天做完了」的话，当天再也不看 —— 这正是用户说的
     *    「一天似乎只会尝试一次」。19 点之后还空，那就是真没事了。 */
    static boolean wtLateNow() {
        return java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) >= 19;
    }

    /** 这一轮做完了它分到的那一批（还有剩下的留给下一轮）。不计失败。 */
    static void wtMarkRun(Context c) {
        SharedPreferences sp = p(c);
        sp.edit().putInt("wtRuns", sp.getInt("wtRuns", 0) + 1).apply();
    }

    /** 今天的积分任务做完了。当天不再动，跨天自动失效。 */
    static void wtMarkDone(Context c) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        int today = cal.get(java.util.Calendar.YEAR) * 1000
            + cal.get(java.util.Calendar.DAY_OF_YEAR);
        p(c).edit()
            .putInt("wtDoneDay", today)
            .putLong("wtLast", System.currentTimeMillis() / 1000)
            .apply();
    }

    /** 今天做完了没（给界面显示用）。 */
    static boolean wtDoneToday(Context c) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        int today = cal.get(java.util.Calendar.YEAR) * 1000
            + cal.get(java.util.Calendar.DAY_OF_YEAR);
        return p(c).getInt("wtDoneDay", 0) == today;
    }

    /** 记一次「试过了」（失败时用）。成功那一次会写 wtLast，不再需要它。
     *
     *  🔴 顺手排一段退避：连着失败还按原节奏继续打，就变成「一直动一个坏账号」——
     *     原项目 README 自己写着「异常时请停止任务，勿反复运行期待自动恢复」。
     *     但也不许「当天就不管了」：那是另一种不负责任（见 {@link #wtDue}）。 */
    static void wtTried(Context c) {
        SharedPreferences sp = p(c);
        int n = sp.getInt("wtTries", 0) + 1;
        // 2026-11-14：退避从 {30,60,120,180…} 收到 {15,20,30,45,60,90,120…}。
        // 一天 12 次的机会，全耗在「等一小时」上就白给了；而 15 分钟已经
        // 足够避开一次瞬时断网 / 学校服务器抽风。
        long[] cool = {15, 20, 30, 45, 60, 90, 120, 150, 180, 180, 180, 180};
        long min = cool[Math.min(n - 1, cool.length - 1)];
        sp.edit().putInt("wtTries", n)
          .putLong("wtCool", System.currentTimeMillis() + min * 60_000L).apply();
    }

    static void cancel(Context c, int id) {
        try {
            JobScheduler js = js(c);
            if (js != null) js.cancel(id);
        } catch (Throwable ignored) {
        }
    }

    static void cancelAll(Context c) {
        cancel(c, JOB_CX);
        cancel(c, JOB_WT);
        cancel(c, JOB_CX_NOW);
        cancel(c, JOB_WT_NOW);
    }

    /** 明天/今天 的 hour 点。已经过了就是明天。 */
    static long nextDaily(int hour) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, hour);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        long t = cal.getTimeInMillis();
        if (t <= System.currentTimeMillis() + 60_000L) t += 24L * 3600_000L;
        return t;
    }

    private static JobScheduler js(Context c) {
        try {
            return (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        } catch (Throwable t) {
            return null;
        }
    }

    private static JobInfo oneShot(Context c, int id, long delayMs) {
        // 🔴 有最小延迟保护：setMinimumLatency 太小的值没有意义（系统会攒到维护
        //    窗口），这里夹到 15 分钟，免得「每小时」被人改成 5 分钟把学校服务器打疼。
        //    ⚠️ 不要用 `setPeriodic`：周期任务是**固定间隔**，固定间隔正是
        //       这一次要解决的那个「像脚本」的问题（见类注释）。
        long d = Math.max(15 * 60_000L, delayMs);
        return new JobInfo.Builder(id, new ComponentName(c, AutoJob.class))
            .setMinimumLatency(d)
            // 没网就别醒：醒了也只能发一堆失败请求，还要用户担一次「后台在跑」
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            // 重启手机、应用被覆盖安装之后任务还在（要 RECEIVE_BOOT_COMPLETED，已有）
            .setPersisted(true)
            .build();
    }

    // ---------------------------------------------------------------- 通知

    static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager nm =
                (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null || nm.getNotificationChannel(CH) != null) return;
            NotificationChannel ch = new NotificationChannel(
                CH, "后台自动检查", NotificationManager.IMPORTANCE_MIN);
            ch.setDescription("在后台查学习通、跑积分任务时用");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 有结果了。
     *
     * @param page 点开落在哪一页（app.js 的页面名）
     */
    static void tell(Context c, int id, String title, String body, String page) {
        if (!Notify.allowed(c)) return;      // 没给通知权限：静默，别假装发了
        ensureChannel(c);
        try {
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                b = new Notification.Builder(c, CH);
            } else {
                b = new Notification.Builder(c);
                b.setPriority(Notification.PRIORITY_LOW);
            }
            b.setContentTitle(nz(title))
                .setContentText(nz(body))
                .setSmallIcon(R.drawable.ic_notify)
                .setAutoCancel(true)
                .setShowWhen(true)
                .setContentIntent(open(c, page));
            if (body != null && body.length() > 18) {
                b.setStyle(new Notification.BigTextStyle().bigText(nz(body)));
            }
            NotificationManager nm =
                (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(id, b.build());
        } catch (Throwable ignored) {
        }
    }

    private static PendingIntent open(Context c, String page) {
        Intent it = new Intent(c, MainActivity.class);
        it.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (page != null && !page.isEmpty()) it.putExtra(MainActivity.EXTRA_PAGE, page);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(c, 100, it, flags);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
