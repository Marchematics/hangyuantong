package com.hobson.hangyuantong;

import android.content.Context;

import org.json.JSONObject;

/**
 * 一轮跑完之后**怎么记账、要不要通知**。0.56.0 v18 从 AutoJob 里拆出来。
 *
 * 🔴 为什么要拆：同一个结果现在有两个来源 —— 系统到点叫醒的 {@link AutoJob}，
 *    和用户点「现在试一次」的 {@link AutoNow}。记账（cxLast / cxWord / 运行记录）
 *    必须只有一份写法：抄两份的话，手动跑完面板上是空的、自动跑完有记录，
 *    或者反过来，用户看到的永远是「少一半」的账。
 *
 * 🔴 `manual` 这一档是 2026-11-28 用户报出来的：
 *    「点了现在试一次之后把APP放后台就再也没反应了，**没有任何通知**」。
 *    原来的规则是「**有新东西才响**」（`fresh > 0` 才 tell），后台自动跑的时候
 *    这是对的 —— 一天十几轮，每轮都响就是骚扰。但用户主动点的那一下，
 *    他要的就是「到底通不通」：查完了没有新增也是结论，必须说一声。
 *    所以手动那一档**一律发一条**，成功失败都发。
 */
final class AutoReport {

    private AutoReport() {
    }

    /** 记一轮运行（2026-11-14）。
     *
     *  用户：「点开可以看历史的学习通和积分任务的后台进行记录，包括时间与完成度」。
     *
     *  🔴 每一轮**只有一个出口**会走到这里 —— 记在每个分支的 return 之前。
     *     漏一处，界面上就会出现「跑过但记录里没有」，
     *     而那种缺口看起来就像「后台根本没跑」。
     */
    static void hist(Context c, String kind, boolean ok, String word, JSONObject extra) {
        try {
            JSONObject o = new JSONObject();
            o.put("t", System.currentTimeMillis() / 1000);
            o.put("k", kind);
            o.put("ok", ok);
            o.put("w", word == null ? "" : word);
            if (extra != null) {
                java.util.Iterator<String> it = extra.keys();
                while (it.hasNext()) {
                    String key = it.next();
                    o.put(key, extra.opt(key));
                }
            }
            Auto.histAdd(c, o);
        } catch (Throwable ignored) {
        }
    }

    /** 积分那一轮的记录字段。
     *  d=提交次数 / b,a=前后积分 / c=开跑前今日剩余可得分 / r=还剩几项没做。 */
    static JSONObject wtExtra(int done, int before, int after, int cap, int rest) {
        JSONObject ex = new JSONObject();
        try {
            ex.put("d", done);
            if (before >= 0) ex.put("b", before);
            if (after >= 0) ex.put("a", after);
            ex.put("c", cap);
            if (rest > 0) ex.put("r", rest);
        } catch (Throwable ignored) {
        }
        return ex;
    }

    /** 截短一句话，给记录列表用。按**字符**算，中文一个字一人宽。 */
    static String brief(String s, int n) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    /** 用户主动点的那一下，结果必须说出来（`manual` 才发，自动那档一条都不发）。
     *
     *  🔴 2026-12-02 用户划定口径原话：
     *     「学习通后台自动检查完后不再频繁发通知，打开航院通后学习通开始在
     *       后台检查而不是通知栏」。
     *     所以**只有**「现在试一次」那一下会弹通知；系统定时那一路（AutoJob）
     *     和打开 App 顺手补的那一路（Auto.kick）全部静默，结论只写进
     *     `cxWord` / `wtWord` 和「运行记录」。
     *     这一条也顺手把原来那几个绕过 `say`、直接 `Auto.tell` 的地方收进来了
     *     （登录过期、连续失败、新增 N 项、积分做完）—— 它们正是「频繁」的来源：
     *     每打开一次 App 跑一轮，有新增就弹一条。 */
    private static void say(Context c, boolean manual, String title, String body, String page) {
        if (!manual) return;
        Auto.tell(c, Auto.ID_NEW, title, body, page);
    }

    /** 学习通这一轮的结果。 */
    static void finishCx(Context c, JSONObject o, String note, boolean manual) {
        long now = System.currentTimeMillis() / 1000;
        boolean ok = o != null && o.optBoolean("ok");
        if (!ok) {
            String why = (o == null) ? note : o.optString("error", note);
            if (why == null || why.isEmpty()) why = "这次没查成";
            String kind = (o == null) ? "" : o.optString("kind", "");
            // 🔴 登录过期**和网络故障不是一回事**，不能都攒到第三次才说。
            //    网络抖动会自己好，登录过期不会 —— 用户不点「重新连接」，
            //    之后每一轮都必然失败，表现就是「后台一直在检查失败」。
            //    所以这一档当天说一次，说清楚「点开连一下」。
            //    一天一次：否则每两小时弹一条，用户三天就把通知关了。
            if ("auth".equals(kind)) {
                String day = new java.text.SimpleDateFormat("yyyyMMdd",
                        java.util.Locale.CHINA).format(new java.util.Date());
                if (!day.equals(Auto.p(c).getString("cxAuthDay", ""))) {
                    Auto.p(c).edit().putString("cxAuthDay", day).apply();
                    // 自动那档不弹（2026-12-02），「学习」页那行字会写着「登录过期」，
                    // 点进去就能重连 —— 不需要用通知去催。
                    say(c, manual, "学习通登录过期",
                            "打开应用连一次，之后照常自动检查", "exams");
                }
                Auto.p(c).edit().putInt("cxFails", 0).putLong("cxTry", now)
                        .putString("cxWord", "登录过期").apply();
                hist(c, "cx", false, "登录过期", null);
                // 🔴 2026-12-02：这里原来还有一条 `say(… "学习通没查成" …)`。
                //    上面那句已经把「过期了、去连一次」说清楚了，再来一句是
                //    **同一次事件两条通知**（同一个 id，后一条把前一条顶掉）——
                //    用户只会看到一条，但震动/亮屏各来两次。
                return;
            }
            // 连续失败攒到三次才说一次。一次网络抖动就弹通知，用户三天就关了它。
            int fails = Auto.p(c).getInt("cxFails", 0) + 1;
            // 🔴 2026-11-16：这里原来写的是「未连上」。超时的真名是**没查完**
            //    （扫到一半被时间上限截住），不是连不上 —— 用户看到「未连上」
            //    会去查网络、查账号，方向全是错的。现在原样说原因，
            //    超时那句还带「扫到第几门」。
            String word = brief(why, 12);
            Auto.p(c).edit().putInt("cxFails", fails)
                .putLong("cxTry", now)
                // 不要写「上次没查成」：界面上拼出来是
                // 「学习通上次查是 3 分钟前，上次没查成：…」，两个「上次」。
                .putString("cxWord", word).apply();
            // 记录里留一句原因（截短）：用户点开「运行记录」是想知道
            // 「为什么没查到」，只写「未连上」等于什么都没说。
            hist(c, "cx", false, word, null);
            say(c, manual, "学习通没查成", why, "exams");
            // 🔴 2026-12-02：这一档原来会「连续三次失败弹一条」。现在自动那一路
            //    一条都不发（见 say 的注释），所以只剩手动那次 —— 手动那一条
            //    已经把具体原因说完了，再来一条「连续几次失败」只会把上一条
            //    顶掉（同一个通知 id）。保留计数清零，去掉那条通知。
            if (fails >= 3) {
                Auto.p(c).edit().putInt("cxFails", 0).apply();
            }
            return;
        }

        int fresh = o.optInt("fresh", 0);
        int total = o.optInt("total", 0);
        int seeded = o.optInt("seeded", 0);
        String first = o.optString("first", "");
        String course = o.optString("course", "");
        int missed = o.optInt("missed", 0);

        String word;
        if (seeded > 0) {
            // 第一次跑：把现在这些当「已知」，别一口气弹一堆「新的」
            word = "首次记录 " + seeded + " 项";
        } else if (fresh > 0) {
            word = "新增 " + fresh + " 项";
        } else if (missed > 0) {
            word = missed + " 门未查全";
        } else {
            word = total > 0 ? "无新增" : "无待办";
        }
        Auto.p(c).edit().putInt("cxFails", 0)
            .putLong("cxLast", now).putLong("cxTry", now)
            .putString("cxWord", word).apply();
        try {
            JSONObject ex = new JSONObject();
            ex.put("n", fresh);
            ex.put("m", missed);
            ex.put("tot", total);
            hist(c, "cx", true, word, ex);
        } catch (Throwable ignored) {
            hist(c, "cx", true, word, null);
        }

        if (fresh > 0) {
            // 🔴 2026-12-02：这一条原来是**无条件**发的，正是「频繁」的主犯 ——
            //    打开一次 App 跑一轮，只要有两门课有新东西就弹一条，一天开十次
            //    弹十次。现在自动那一路静默，新增只体现在「学习」页的红点/那行字，
            //    以及「运行记录」里（hist 已经记了 n）。
            String body = course.isEmpty() ? first : (course + " · " + first);
            say(c, manual,
                fresh == 1 ? "学习通新增 1 项" : ("学习通新增 " + fresh + " 项"),
                body, "exams");
        } else {
            // 自动那档「无新增」不响是对的；手动那档必须响（见类注释）。
            say(c, manual, "学习通检查完成",
                total > 0 ? (word + " · 共 " + total + " 门") : word, "exams");
        }
    }

    /** 积分任务这一轮的结果。 */
    static void finishWt(Context c, JSONObject o, String note, boolean manual) {
        long now = System.currentTimeMillis() / 1000;
        boolean ok = o != null && o.optBoolean("ok");
        String skip = (o == null) ? "" : o.optString("skip", "");
        if (o != null && "terms".equals(skip)) {
            // 用户还没看过那段风险说明 ⇒ 一次都不许动账号。
            Auto.p(c).edit().putString("wtWord", "还没同意风险说明，没跑").apply();
            say(c, manual, "积分任务没跑成", "还没同意风险说明，请先在「接水」页同意", "campus");
            return;
        }
        if (!ok) {
            String why = (o == null) ? note : o.optString("error", note);
            if (why == null || why.isEmpty()) why = "没跑成";
            String kind = (o == null) ? "" : o.optString("kind", "");
            // 🔴 2026-11-12：积分账号的登录也会过期，而且**不会自己好**。
            //    以前只在界面上写一行字，后台一路跑一路失败，用户完全不知道。
            //    和查学习通那档一样：当天说一次，说清去哪儿连。
            if ("auth".equals(kind)) {
                String day = new java.text.SimpleDateFormat("yyyyMMdd",
                        java.util.Locale.CHINA).format(new java.util.Date());
                if (!day.equals(Auto.p(c).getString("wtAuthDay", ""))) {
                    Auto.p(c).edit().putString("wtAuthDay", day).apply();
                    say(c, manual, "积分账号登录过期",
                            "打开「接水」页重新连一次，之后照常自动做", "campus");
                }
            }
            // 记一次「试过了」：失败之后退避 30/60/120/180 分钟再来（见 Auto.wtDue）。
            // 不记的话，账号一坏就是「每小时动一次账号」。
            Auto.wtTried(c);
            Auto.p(c).edit().putString("wtWord", "未跑成").apply();
            hist(c, "wt", false, ("auth".equals(kind) ? "登录过期"
                    : "未跑成：" + brief(why, 14)), null);
            say(c, manual, "积分任务没跑成", why, "campus");
            return;
        }
        if (o.optBoolean("none", false)) {
            // 🔴 2026-11-28：`none` 有两种来路，别混成一句话。
            //    ① 平台**说**今天已经做过了（提交时回「已经完成过 / 次数用完」，
            //       见 app.js 的 WT_ALREADY）—— 这就是做完了，当天可以直接收工；
            //    ② 列表是空的 —— 平台的当日任务不是零点刷出来的，早上那一轮
            //       经常是空的，白天只记「跑过一轮」并隔两小时再看。
            int already = o.optInt("already", 0);
            if (already > 0) {
                Auto.wtMarkDone(c);
                Auto.p(c).edit().putString("wtWord", "今天已经做完了").apply();
                hist(c, "wt", true, "今天已经做完了", null);
                Auto.scheduleNextWt(c, 6 * 3600_000L);
                say(c, manual, "积分任务跑完了", "今天已经做完了，不用再做", "campus");
                return;
            }
            // 🔴 2026-11-14：**空列表不等于今天没事**。
            //    平台的当日任务不是零点刷出来的，早上那一轮经常是空的。原来这里直接 wtMarkDone，
            //    当天就再也不看了 —— 用户看到的就是「一天只尝试一次」。
            //    改成：白天只记「跑过一轮」并隔两小时再看，晚上还空才算今天完了。
            if (Auto.wtLateNow()) {
                Auto.wtMarkDone(c);
                Auto.p(c).edit().putString("wtWord", "无可做任务").apply();
                hist(c, "wt", true, "无可做任务", null);
                Auto.scheduleNextWt(c, 6 * 3600_000L);
            } else {
                Auto.wtMarkRun(c);
                Auto.p(c).edit().putLong("wtLast", now)
                    .putString("wtWord", "暂时没任务").apply();
                hist(c, "wt", true, "暂时没任务", null);
                Auto.scheduleNextWt(c, Auto.wtQuietDelay());
            }
            say(c, manual, "积分任务跑完了", "暂时没任务，稍后再看", "campus");
            return;
        }

        int done = o.optInt("done", 0);
        int before = o.optInt("before", -1);
        int after = o.optInt("after", -1);
        // 开跑那一刻「今天还能拿多少分」—— 用来算这一轮得分占多少。
        // 🔴 平台没有「当日可获上限」这个字段（见 app.js 的 bgWtInit），
        //    所以分母是我们自己数的「剩余可得分」，界面上要写「今日剩余」。
        int cap = o.optInt("cap", 0);
        // 还剩几项没做成（网页那边跑完数出来的）。
        // 🔴 「跑过一次」不等于「做完了」：中途有一项失败，剩下的还在，
        //    当天就该继续试，而不是记成完成、当天再也不动。
        int rest = o.optInt("rest", 0);
        // 还剩多少**下**提交。后台一轮只做 5 下，任务多的时候必然是
        // 「跑完了这一批、还有下一批」—— 那是正常节奏，不是失败。
        String word = done + " 次";
        if (before >= 0 && after >= 0) {
            int diff = after - before;
            word += " · " + (diff >= 0 ? "+" : "") + diff + " 分";
        }
        // 「做完自动换成余额」（默认开）在后台这一轮也换过了 —— 换掉多少
        // 是网页算出来的（out.ex，单位是积分）。不写出来的话，用户看到积分
        // 少了会以为被扣了（0.27.1 起那条「变少必须明说」的规矩）。
        int ex = o.optInt("ex", 0);
        if (ex > 0) {
            word += " · 换 ¥" + String.format(java.util.Locale.CHINA, "%.2f", ex / 1000.0);
        }

        if (rest > 0) {
            // 🔴 这里要分清两件事（2026-11-11）：
            //    · 这一批**做完了**，只是任务比一批多 → 记一轮，下一个小时继续；
            //    · 这一批**没做完就出了错**（error 有值）→ 记一次失败，连着三次就停。
            //    原来两种情况都记失败，于是任务一多，三次配额当天就烧光，
            //    而账号一点问题都没有 —— 用户看到的正是「积分任务从来不后台做」。
            boolean broke = o.has("error") && !o.optString("error", "").isEmpty();
            if (broke) {
                Auto.wtTried(c);
                Auto.p(c).edit().putLong("wtLast", now)
                    .putString("wtWord", "中途出错：" + brief(o.optString("error", ""), 14))
                    .apply();
                hist(c, "wt", false, "中途出错：" + brief(o.optString("error", ""), 14),
                        wtExtra(done, before, after, cap, rest));
                say(c, manual, "积分任务没跑成", o.optString("error", ""), "campus");
            } else {
                Auto.wtMarkRun(c);
                Auto.p(c).edit().putLong("wtLast", now)
                    .putString("wtWord", word + " · 还剩 " + rest + " 项").apply();
                hist(c, "wt", true, "还剩 " + rest + " 项",
                        wtExtra(done, before, after, cap, rest));
                // 🔴 还有剩下的就别等一整个基础间隔（2026-11-14）。用户要的是
                //    「今天做完」，不是「每小时碰一次运气」；20 分钟上下再来一批，
                //    任务多的时候一天能跑好几轮，任务少的时候一轮就完了。
                Auto.scheduleNextWt(c, Auto.wtRetryDelay());
                // 🔴 标题别写「跑完了」（2026-11-29）：用户 0.56.0 v20 的原话是
                //    「能成功做，但是没有做完积分任务」—— 他看到的标题说完了，
                //    列表里却还剩 4 项。批次是**故意**按时间收的工（一批十几下），
                //    所以标题要说「又做完一批」，还剩多少写在正文里。
                boolean byBudget = o.optBoolean("byBudget", false);
                say(c, manual, byBudget ? "积分任务又做完一批" : "积分任务跑完了",
                        word + " · 还剩 " + rest + " 项", "campus");
            }
            return;
        }

        Auto.wtMarkDone(c);
        Auto.p(c).edit().putString("wtWord", word).apply();
        hist(c, "wt", true, "已完成", wtExtra(done, before, after, cap, 0));
        // 今天做完了：直接排到六小时后（跨天正好接着做）。
        // 不排的话，onStartJob 开头那次排的是「基础间隔」，明天零点前后还要空醒一次。
        Auto.scheduleNextWt(c, 6 * 3600_000L);

        String body = word;
        String title = "积分任务跑完了";
        if (done > 0) {
            if (before >= 0 && after >= 0 && after - before > 0) {
                body = "提交 " + done + " 次 · +" + (after - before) + " 分 · 当前 " + after;
                if (ex > 0) {
                    body += " · 换 ¥" + String.format(java.util.Locale.CHINA, "%.2f", ex / 1000.0);
                }
            }
            title = "积分任务已完成";
        }
        // 🔴 2026-12-02：原来这里是 `if (done > 0) Auto.tell(...)` + 一条无条件 `say`，
        //    也就是**一轮弹两条同一个 id**（后一条把前一条顶掉，用户只看到一条，
        //    但两次震动/两次亮屏都实打实发生过）。现在合成一条，标题按有没有
        //    真提交分开，自动那档由 say 统一静默。
        say(c, manual, title, body, "campus");
    }
}
