package com.hobson.hangyuantong;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 零点过后把桌面小组件重画一遍。0.60.0 v10 加。
 *
 * ## 为什么需要它
 *
 * 用户 2026-12-04：「桌面小组件不会自动刷新，需要打开 APP 才行」。
 * 系统那半小时一次的 {@code updatePeriodMillis} **不保证准点**，省电模式下
 * 能拖到一小时后；而小组件的内容是「今天几节课」，跨了零点整张卡就过期了。
 *
 * 现在小组件自己带了「今天起四周」的课表（原生按日期挑，见
 * {@link WidgetProvider#pickDay}），所以这里只要**叫它重画一次**就够，
 * 不用起网页、不用联网、不用唤醒 App。
 *
 * 🔴 只认自己的 action：这个 receiver 是 exported=false（见 AndroidManifest），
 *    唯一的发送方是 {@link WidgetProvider#armMidnight} 排的那颗 PendingIntent。
 *    即使有别人发进来，最坏结果也只是白重画一次（读的是本机 SharedPreferences）。
 */
public class WidgetTick extends BroadcastReceiver {

    /** 自己发、自己收的那条广播。写成常量，免得两处字符串拼错还查不出来。 */
    static final String ACTION_TICK = "com.hobson.hangyuantong.WIDGET_TICK";

    @Override
    public void onReceive(Context c, Intent it) {
        if (c == null) return;
        // 一行都别往外抛：广播里崩掉的后果是系统弹「航院通已停止」，
        // 而用户只是把它放在桌面上，根本没打开过。
        try {
            WidgetProvider.refresh(c);
        } catch (Throwable ignored) {
            // 画不出来就等下一次（系统那半小时一跳还在）。
        }
        // 闹钟是**一次性的**（不重复排），所以每响一次就排下一颗。
        // 忘了这一句，小组件就只会自动刷新这一次，之后再也不动 ——
        // 而且没人会发现，直到用户又报一遍同样的问题。
        try {
            WidgetProvider.armMidnight(c);
        } catch (Throwable ignored) {
        }
    }
}
