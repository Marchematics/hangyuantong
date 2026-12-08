package com.hobson.hangyuantong;

import java.util.Calendar;

/**
 * 小组件那点「跟时间有关」的算法，单独拎出来。0.60.0 v10 加。
 *
 * ## 为什么单独一个类
 *
 * 用户 2026-12-04：「桌面小组件不会自动刷新，需要打开 APP 才行」。
 * 根因不是系统不刷新（{@code updatePeriodMillis} 半小时一直在跑），而是
 * 每次重画用的都是**同一份「今天」**：只有打开 App 时网页才算一次推过来。
 * 过了零点，那份「今天」就是昨天的课。
 *
 * 解法是把未来四周每天的课一次推过来（见 app.js 的 `widgetPush`），
 * 原生这边**按当天日期自己挑**。于是「挑哪天」「还剩多久」「几点翻页」
 * 这三件事必须能独立验证 —— 它们全在这里，**不引用任何 android.\***
 * （所以能用普通 javac 跑起来，`check_widget_auto.py` 就是这么测的）。
 *
 * 🔴 这个类里一行 Android 依赖都不许加：加了就不能在命令行编译，
 *    判据就只能退回到「grep 源码里有没有某句话」那种假验证。
 */
final class WidgetCalc {

    private WidgetCalc() {
    }

    /**
     * 在 {@code dts}（一串 `2026-12-04`）里找今天，返回下标；找不到 -1。
     *
     * 🔴 认**日期**，不认「周几」。旧版只存了一个 `d`（「周五」），
     *    过了七天它又「对」上了 —— 桌面上摆的是上周五的课，而且看起来
     *    毫无异常。这是这次要修的那个 bug 的另一半。
     */
    static int indexOfDay(String[] dts, String today) {
        if (dts == null || today == null) return -1;
        for (int i = 0; i < dts.length; i++) {
            if (today.equals(dts[i])) return i;
        }
        return -1;
    }

    /**
     * 还剩多久：`不到 1 分钟` / `37 分钟` / `5 小时` / `3 天`。
     *
     * 口径和 app.js 的 `cxLeftShort` 一致（分钟 → 小时 → 天，都向下取整）。
     * ⚠️ 两边都改才算改：这里是小组件自己算的（App 没打开时也得算得出来），
     *    所以同一句话有两处实现 —— 判据里对着同一批数字比过。
     *
     * 🔴 负数（已经过点）返回空串：小组件上挂一条「-3 小时」比不挂更糟。
     */
    static String leftText(long ms) {
        if (ms <= 0) return "";
        long m = Math.round(ms / 60000.0);
        if (m < 1) return "不到 1 分钟";
        if (m < 60) return m + " 分钟";
        long h = m / 60;
        if (h < 24) return h + " 小时";
        return (h / 24) + " 天";
    }

    /** `2026-12-04`。**不能用 toISOString**：那是 UTC，北京时间早上八点前会退回前一天。 */
    static String iso(int year, int month1, int day) {
        return year + "-" + (month1 < 10 ? "0" : "") + month1
                + "-" + (day < 10 ? "0" : "") + day;
    }

    /**
     * 下一次「每天几点几分」的时刻（毫秒）。今天这个点已经过了 ⇒ 算明天。
     *
     * 用来排「零点过后重画一次」的闹钟：系统那半小时一跳不保证准点，
     * 用户 00:10 看桌面还挂着昨天的课，正是他说的「不会自动刷新」。
     * 闹钟本身在 {@link WidgetProvider#armMidnight} 里排，这里只算时刻。
     */
    static long nextAt(long now, int hour, int minute) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(now);
        c.set(Calendar.HOUR_OF_DAY, hour);
        c.set(Calendar.MINUTE, minute);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        if (c.getTimeInMillis() <= now) {
            // 🔴 用 add(DAY) 不用 +86400000：有夏令时的时区那天不是 24 小时。
            c.add(Calendar.DAY_OF_MONTH, 1);
        }
        return c.getTimeInMillis();
    }

    /** 今天的本地日期串。 */
    static String todayIso() {
        Calendar c = Calendar.getInstance();
        return iso(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1,
                c.get(Calendar.DAY_OF_MONTH));
    }

    /** 今天是周几（`周五`），和网页的 `DAY_CN` 一致。只在「老数据」兼容路上用。 */
    static String todayWeekCn() {
        String[] cn = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};
        return cn[Calendar.getInstance().get(Calendar.DAY_OF_WEEK) - 1];
    }
}
