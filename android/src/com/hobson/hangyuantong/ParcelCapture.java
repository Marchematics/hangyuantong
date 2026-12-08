package com.hobson.hangyuantong;

import android.app.Notification;
import android.content.Context;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.util.Log;

/**
 * 从一条通知里把取件码抄下来。0.55.0 加。
 *
 * ================================================================
 * 为什么不自己再注册一个 NotificationListenerService
 * ================================================================
 * App 里已经有 {@link DingListener}（收钉钉/完美校园），用户**早就把通知
 * 使用权开好了**。再声明一个服务的话，系统设置里会多出一项，用户得再勾一次；
 * 而且两个服务同时绑定时，哪一条通知进哪个服务并不保证 —— 钉钉那套可能
 * 突然收不到，用户完全看不出是这次改动引起的。
 *
 * 所以这里是**被 DingListener 调用的工具类**，不是 Service 本身。
 *
 * ================================================================
 * 🔴 隐私边界比钉钉那条窄，必须写清楚
 * ================================================================
 * 钉钉那条的判断是「包名在白名单里」，不命中就 return，一个字段都不碰。
 * 取件码做不到这么严 —— 短信可能来自任何一个短信 App，微信推送来自
 * `com.tencent.mm`，而这两家的通知里有验证码、转账、私聊。
 *
 * 折中办法是：**先按包名把范围收到「短信类 + 微信 + 几家快递 App」**
 * （见 {@link #isParcelSource}），命中之后才去读正文；读完立刻交给
 * {@link ParcelParse} 判，认不出取件码的**一个字都不存**、不出内存。
 *
 * 换句话说：能进到我们存储里的，只有「带取件码的那条」。微信的私聊、
 * 银行的验证码，读完就丢，不进库、不落盘、不上报。
 *
 * ================================================================
 * 🔴 三个「不报错但收不到」的坑
 * ================================================================
 * 1. **通知使用权**没开时 {@link DingListener} 根本不会被调用 —— 不报错。
 *    所以界面上要用 `parcelNotifOn()` 去问（见 NativeBridge）。
 * 2. **微信的「通知显示消息详情」被关掉**时，通知里只有「你收到一条消息」。
 *    这不是 bug，是输入没了 —— 页面上要能说清，并给「手动贴一条」的入口。
 * 3. **国产 ROM 省电策略**能掐掉后台。先查系统设置里的「限制后台」。
 */
final class ParcelCapture {

    private static final String TAG = "ParcelCapture";

    /** 自己的通知不要收（发版提示里也可能带数字）。 */
    private static final String SELF = "com.hobson.hangyuantong";

    /**
     * 只从这些来源读正文。**宁可漏一家，也不要把全机通知都读进内存。**
     *
     * 短信：安卓各家 ROM 的短信包名互不相同，而且默认短信 App 可能是
     *       第三方（比如「短信」类工具），所以用 `mms` / `messaging` / `sms`
     *       这几个片段去认，而不是逐个列全。
     * 微信：近邻宝的到站提醒走的就是服务号推送。
     * 快递 App：菜鸟（`com.cainiao.wireless`）、拼多多、京东、顺丰、丰巢。
     * 购物 App：淘宝（`com.taobao.taobao`）、抖音（`com.ss.android.ugc.aweme`）。
     *       这两家不发快递通知，但**包裹到站时会推物流消息**，正文里
     *       偶尔带码 —— 2026-11-27 用户问「抖音京东的快递呢」时补的。
     *       🔴 抖音的包名里没有 `douyin`，是 `aweme`（字节的英文名），
     *          按品牌名写规则会一条都收不到。
     *
     * ⚠️ 没加支付宝（`com.eg.android.AlipayGphone`）：它的通知绝大多数是
     *    付款到账，为了偶尔一条菜鸟小程序推送去读全部支付通知，不划算 ——
     *    菜鸟裹裹 App 本身已经覆盖了。
     */
    private static final String[] SRC_HINTS = {
            "mms", "messaging", "sms",
            "tencent.mm",
            "cainiao", "pinduoduo", "jingdong", "taobao", "aweme",
            "com.sf", "fengchao",
    };

    private ParcelCapture() {
    }

    /** 这个包名值不值得读正文。 */
    static boolean isParcelSource(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (SELF.equals(pkg)) return false;
        String p = pkg.toLowerCase();
        for (String h : SRC_HINTS) {
            if (p.contains(h)) return true;
        }
        return false;
    }

    /**
     * 收到一条通知。**只有 {@link #isParcelSource} 命中时才会被调用**。
     */
    static void capture(Context c, StatusBarNotification sbn) {
        try {
            if (sbn == null) return;
            Notification n = sbn.getNotification();
            if (n == null) return;
            // 常驻通知（播放器、下载进度）—— 不会带取件码，白白占一次解析
            if ((n.flags & Notification.FLAG_ONGOING_EVENT) != 0) return;
            // 分组的摘要行只有「N 条新消息」，正文在每一条子通知里，各自会回调
            if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;

            String text = flatten(n);
            if (text.isEmpty()) return;

            ParcelParse.Hit h = ParcelParse.parse(text);
            if (h != null) {
                if (ParcelStore.add(c, h, sbn.getPackageName(), text)) {
                    Log.i(TAG, "收到取件码 " + h.brand + " " + h.code);
                }
                return;
            }
            // 没有码，但确实是「到了」—— 记一条待查，别把这个包裹丢了
            // （抄的是 fanhua12/express-pickup 的做法：
            //   菜鸟/顺丰常常只说「已到达」，码要自己点进去看）
            //
            // 🔴 2026-11-30：品牌和地点要一起传下去。它们是待查条目的去重键 ——
            //    没码的条目只靠原文认不出「是不是同一个包裹」，而推送每条都不一样。
            if (ParcelParse.isParcelNotice(text)) {
                ParcelStore.addPending(c, ParcelParse.brandOfText(text),
                        ParcelParse.siteOfText(text), text);
            }
        } catch (Throwable t) {
            // 这里是系统的通知分发路径，异常往上冒可能让**别人的通知也显示不出来**。
            Log.w(TAG, "解析失败", t);
        }
    }

    /**
     * 把一条通知里所有可能放正文的地方拼起来。
     *
     * 🔴 只读 `EXTRA_TEXT` 是不够的：短信和微信的正文经常只在大文本
     *    （`EXTRA_BIG_TEXT`）或多行（`EXTRA_TEXT_LINES`）里，
     *    `EXTRA_TEXT` 是被截断的那一截，甚至只有「查看详情」。
     *    2026-11-27 那三条样本正是这样：码在正文中段，截断就没了。
     */
    private static String flatten(Notification n) {
        Bundle ex = n.extras;
        if (ex == null) return "";
        StringBuilder sb = new StringBuilder();
        append(sb, ex.getCharSequence(Notification.EXTRA_TITLE));
        append(sb, ex.getCharSequence(Notification.EXTRA_SUB_TEXT));
        append(sb, ex.getCharSequence(Notification.EXTRA_TEXT));
        append(sb, ex.getCharSequence(Notification.EXTRA_BIG_TEXT));
        CharSequence[] lines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
        if (lines != null) {
            for (CharSequence s : lines) append(sb, s);
        }
        return sb.toString().trim();
    }

    private static void append(StringBuilder sb, CharSequence cs) {
        if (cs == null) return;
        String s = cs.toString().trim();
        if (s.isEmpty()) return;
        // 标题和正文常常重复，拼两遍会让「最长数字」那条兜底规则判错
        if (sb.indexOf(s) >= 0) return;
        if (sb.length() > 0) sb.append(' ');
        sb.append(s);
    }
}
