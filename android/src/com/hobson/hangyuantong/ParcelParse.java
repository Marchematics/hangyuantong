package com.hobson.hangyuantong;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从一条通知里认出「取件码 + 在哪取」。0.55.0 加。
 *
 * ================================================================
 * 为什么这件事要单独一个类、而且不碰任何 Android API
 * ================================================================
 * 识别规则是**唯一一处会反复改的东西**：驿站换措辞、学校换短信模板、
 * 多了一家快递公司，都要动它。混进 Service 里的话，每改一次都得装 APK
 * 才能验，一次一分钟，改十次就是十分钟。
 *
 * 现在它是纯 Java（只用 java.util.regex），电脑上 `javac` 一遍就能拿真短信跑，
 * 见 `_lab/out/parcel_test/`。**别往这里 import android.\***，一 import 就跑不动了。
 *
 * ================================================================
 * 郑航的真实样本（2026-11-27 用户给的短信原文，全部按这个对齐）
 * ================================================================
 *   【近邻宝】凭「2336-1369」到航院25号宿舍南侧4号柜S21取件。
 *   【近邻宝】凭「65012020」到航院25号宿舍南侧3号柜I14取件
 *   【近邻宝】凭「6935-0538」到航院25号宿舍南侧4号柜D16取件。
 *
 * 2026-11-27 晚用户又给了三条，来源分布是「各平台自己发」：
 *   【京东快递】取件码J3574，您的快件尾号2474已送达郑州航院龙子湖校区
 *            合作服务站，地址：郑州航院西操场近邻宝(学生宿舍25号楼南边
 *            近邻宝)，取件和寄件可咨询 3.cn/3-5gRY3Y
 *   【菜鸟驿站】请凭4-3-5055，4-4-4065到航院25号宿舍楼快递服务中心取件
 *   【近邻宝】凭7928-7914到航院近邻宝【1号快递柜】Z1取件
 *
 * 这三条各自踩出一个新坑：
 *   - 京东：**一条短信两个「号」**。`取件码J3574` 是真码，`尾号2474` 是
 *     运单尾号 —— 前缀规则先命中 J 开头那个才对，靠「最长数字」兜底会取错。
 *   - 菜鸟：**一条短信两个取件码**（`4-3-5055` 和 `4-4-4065`，两个包裹）。
 *     只取第一个的话，用户到驿站少拿一件 —— 所以 {@link Hit#codes} 是列表。
 *   - 近邻宝：格口号前面多了「【1号快递柜】」，CELL 仍然只取末尾 `Z1`。
 *
 * 🔴 三条样本暴露了两个**不能想当然**的地方：
 *
 * 1. **码和格口号是两个东西**。`2336-1369` 是取件码（要报给店员 / 输进柜机），
 *    `S21` 是具体哪一个柜门。开源项目 toCode 的规则只取码，把 S21 丢了 ——
 *    而实际上找柜子靠的是 S21。所以这里单独解析 `cell`。
 * 2. **前缀词是「凭」，不是「取件码」**。toCode 那套 `(?:取件码|取货码|…)` 的
 *    一级规则在这条短信上**一条都不命中**，最后只能靠三级「4~8 位纯数字」兜底 ——
 *    而 `65012020` 正好能兜到，`2336-1369` 却会因为带横杠被拆开。
 *    所以近邻宝必须有一条专属规则，不能指望通用规则。
 *
 * 另外记一笔：码的形态有三种（`2336-1369` 四杠四、`65012020` 八位纯数字、
 * `6935-0538`），**不要写死位数**。
 */
final class ParcelParse {

    private ParcelParse() {
    }

    /** 解析结果。`code` 为空 = 这条不是取件通知，调用方应当直接丢掉。 */
    static final class Hit {
        /**
         * 全部取件码，至少 1 个。
         *
         * 🔴 为什么不是单个 String：菜鸟一条短信可以给**两个包裹**两个码
         *    （`凭4-3-5055，4-4-4065到…`）。只留第一个，用户到驿站会少拿一件，
         *    而且他根本不知道自己漏了 —— 这种错比「没识别」严重得多。
         */
        final java.util.List<String> codes;
        final String code;     // 取件码：codes 的第一个，老调用点（去重键、日志）继续用
        final String cell;     // 格口号：S21 / I14，认不出就是 null
        final String site;     // 地点：航院25号宿舍南侧4号柜
        final String brand;    // 品牌：近邻宝 / 菜鸟 / 丰巢 / 京东 …

        Hit(java.util.List<String> codes, String cell, String site, String brand) {
            this.codes = java.util.Collections.unmodifiableList(codes);
            this.code = codes.get(0);
            this.cell = cell;
            this.site = site;
            this.brand = brand;
        }
    }

    // ---------------------------------------------------------------- 近邻宝

    /**
     * 「凭 … 到 … 取件」句式。**必须排在最前面**：它的写法（前缀词是「凭」、
     * 码带引号、一句里两个码）跟别家完全不同，交给通用规则会漏
     * （见类注释第 2 条）。
     *
     * group(1) 是「凭」和「到」之间的**整段**，不是单个码 —— 里面可能有
     * 两个码用逗号隔开。分词交给 {@link #scanCodes}。
     * 允许的字符只有码本身会出现的：字母数字、横杠、各种引号括号、逗号顿号。
     * 一旦混进中文就说明不是码段（比如「凭身份证到…」），宁可整条不命中。
     *
     * 括号写了三种：`「」`（样板是中文书名号）、`【】`、`[]` —— 同一家驿站
     * 换过模板，少写一种就少认一批。
     */
    private static final Pattern PING = Pattern.compile(
            "凭\\s*(?:码\\s*)?([0-9A-Za-z「」『』【】\\[\\]\\-—–·,，、;；\\s]{2,60}?)\\s*到"
                    + "([^，。；;\\n]{2,40}?)\\s*取件");

    /** 码段里的一个 token。`4-3-5055` 要整段吃下，不能按横杠拆开。 */
    private static final Pattern TOKEN = Pattern.compile("[0-9A-Za-z][0-9A-Za-z\\-—–·]{1,19}");

    /** 地点里的格口号：末尾那段「一个大写字母 + 1~3 位数字」，如 S21 / I14 / D16。 */
    private static final Pattern CELL = Pattern.compile("([A-Z]{1,2}\\d{1,3})\\s*$");

    // ---------------------------------------------------------------- 通用（照搬 toCode 的三级）

    /** 一级：带前缀词。`[^0-9A-Za-z]{0,8}?` 是为了跳过「：」「 」和引号。 */
    private static final Pattern HEAD = Pattern.compile(
            "(?:取件码|取货码|取件号|提货码|开箱码|取件口令|凭码|提取码|取件密码|柜机码|格口码)"
                    + "[^0-9A-Za-z]{0,8}?([0-9A-Za-z][0-9A-Za-z\\-—–·]{2,19})");

    /** 二级：分段数字。`81-2-6002` `2336-1369` 都靠这条。 */
    private static final Pattern SEG = Pattern.compile(
            "\\d{1,4}[-—–·.]\\d{1,4}(?:[-—–·.]\\d{1,4})?");

    /** 日期长得跟分段码一模一样，必须先排掉，否则「2026-11-27」会被当成取件码。 */
    private static final Pattern DATE = Pattern.compile(
            "\\d{4}[-—–·.]\\d{1,2}[-—–·.]\\d{1,2}");

    /** 三级：纯数字兜底。4~8 位 —— 少于 4 位的是门牌和数量，多于 8 位的是运单号。 */
    private static final Pattern DIGITS = Pattern.compile("(?<!\\d)\\d{4,8}(?!\\d)");

    /** 年份不能被当成码（2026 是 4 位，正好落进三级规则的缝里）。 */
    private static final Pattern YEAR = Pattern.compile("1[89]\\d{2}|20\\d{2}");

    // ---------------------------------------------------------------- 地点（照搬 toCode，加「近邻宝」）

    /**
     * 地点后缀词。🔴 toCode 原表里没有「近邻宝」—— 它整张表都是**后缀词**
     * （驿站 / 快递柜 / 自提点），而「近邻宝」是品牌名，不带这些后缀。
     * 我们学校全用它，所以补上；`柜` 单独加一条，因为样本里是「4号柜S21」。
     */
    private static final String SITE_SUFFIX =
            "近邻宝|驿站|快递柜|丰巢|柜机|格口|自提点|自提柜|提货点|服务点|服务站|服务部|营业点|门店|超市|便利店|药房|代收点|代收|中心|站点";

    /**
     * 单独一行的「地址：…」。京东那条正文写的是「已送达…合作服务站」，
     * 而真正取件的地方在后面的「地址：郑州航院西操场近邻宝」——
     * 一个说「归谁管」，一个说「去哪拿」，用户要的是后者。
     */
    private static final Pattern ADDR = Pattern.compile(
            "地址\\s*[：:]\\s*([^，。；;\\n]{4,60})");

    private static final Pattern SITE_MARK = Pattern.compile(
            "(?:已到|已到达|已送至|已送达|已放入|已放至|已投柜|已投递|已投放|已存放|已入柜|已放|到达|抵达"
                    + "|请到|请前往|请至|请去|前往|送至|送往|放到|投至)"
                    + "([^，。！!？?；;\\s]{2,60}?(?:" + SITE_SUFFIX + "))");

    // ---------------------------------------------------------------- 品牌

    /** 品牌识别：只影响列表里那个小标签，认不出就是「快递」。 */
    private static final String[][] BRANDS = {
            {"近邻宝", "近邻宝"},
            {"菜鸟", "菜鸟"},
            {"丰巢", "丰巢"},
            {"京东", "京东"},
            {"顺丰", "顺丰"},
            {"中通", "中通"},
            {"圆通", "圆通"},
            {"申通", "申通"},
            {"韵达", "韵达"},
            {"极兔", "极兔"},
            {"邮政", "邮政"},
            {"EMS", "邮政"},
            {"拼多多", "拼多多"},
            {"兔喜", "兔喜"},
            {"妈妈驿站", "妈妈驿站"},
    };

    /**
     * 这条通知「像不像快递」但**不要求有码**。
     *
     * 为什么要单独一个口子：菜鸟、顺丰经常只推「您的包裹已到达，请及时取件」，
     * 码要自己点进去看。这种消息 {@link #parse} 会返回 null（没码），
     * 但**不能当噪音丢掉** —— 它至少说明「有一个包裹在等你」，
     * 列表里要能出现一条「到件待查」，点一下跳到官方 App
     * （这个做法抄的是 fanhua12/express-pickup）。
     *
     * ================================================================
     * 🔴 2026-11-30 用户报「弹个快递进度就会被记录」—— 这条口径原来太松
     * ================================================================
     * 旧写法只要正文里出现「驿站 / 到站 / 代收」就记一条待查。而菜鸟驿站
     * 这个服务号**每一条**进度推送都带「驿站」两个字：
     *
     *   「【菜鸟驿站】您的包裹已从杭州转运中心发出」   ← 在路上
     *   「【菜鸟驿站】包裹正在派送中，请保持电话畅通」 ← 在路上
     *   「【菜鸟驿站】您的包裹已签收」                 ← 已经取走了
     *
     * 三条都会被记成「到件待查」，而且每条措辞都不一样 ⇒ 去重键（原文全同）
     * 一次都命中不了 ⇒ 用户手机上每弹一次进度，列表里就多一条没有码的空条目。
     * 他要的是「到了才提醒我」，不是「快递动一下记一笔」。
     *
     * 现在必须**同时**满足三条才记：
     *   ① 有取件动作词（{@link #looksLikeParcel}）；
     *   ② **不是**进度/终态措辞（{@link #progressLike}：揽收、运输、派送中、
     *      已签收、转运中心……）；
     *   ③ 有明确的**到件**措辞（{@link #arriveLike}：已到站 / 已放入 / 已投递 /
     *      请凭…取件 / 请及时取件……）。
     * 只满足①②的是「在路上」，只满足①③的是「到过某个中转站」——都不记。
     */
    static boolean isParcelNotice(String text) {
        if (text == null) return false;
        String t = text.replace('\u00a0', ' ').trim();
        if (t.length() < 6) return false;
        if (!looksLikeParcel(t)) return false;
        if (progressLike(t)) return false;
        return arriveLike(t);
    }

    /**
     * 进度 / 终态措辞：包裹还在路上，或者已经被取走了 —— 这两种都不是
     * 「现在可以去取」。命中任意一个就当进度，不记、也不解析码。
     *
     * 🔴 「转运中心 / 分拨中心 / 集散」必须单列：它们含「中心」，
     *    而「中心」在 {@link #SITE_SUFFIX} 里（「快递服务中心」是真的取件点）。
     *    只按地点后缀判的话，「已到达郑州转运中心」会被当成本校的取件点。
     */
    private static final Pattern PROGRESS = Pattern.compile(
            "揽收|已收寄|已发货|待发货|已出库|运输中|运输|途中|中转|分拨|转运中心|集散"
                    + "|派送中|派件中|正在派送|派送员|即将派送|准备派送"
                    + "|预计送达|预计\\s*\\d|已签收|已代签|已取出|已取件|已完成取件"
                    + "|拒收|已退回|退回中");

    private static boolean progressLike(String t) {
        return PROGRESS.matcher(t).find();
    }

    /** 外面能问的一句「这条是进度推送吗」。详见 {@link #isParcelNotice} 的长注释。 */
    static boolean progressNotice(String text) {
        if (text == null) return false;
        return progressLike(text.replace('\u00a0', ' ').trim());
    }

    /**
     * 明确的「到了、可以取」措辞。
     *
     * 只认这几种，宁缺勿滥：漏一条的代价是「这条包裹没进列表」，用户还能靠
     * 短信自己看；多记一条的代价是「列表里天天多一条空条目」，那是纯噪音。
     */
    private static final Pattern ARRIVE = Pattern.compile(
            "已到站|已到达|已到|已送达|已放入|已放至|已投柜|已投递|已入柜|已存放"
                    + "|到达|抵达|到站|请凭|请及时取件|请尽快取件|请于.{0,12}前取件"
                    + "|可以取件|可取件|待取件|请到|请前往|请至");

    private static boolean arriveLike(String t) {
        return ARRIVE.matcher(t).find();
    }

    /**
     * 一条通知 → 一个取件条码。
     *
     * @param text 标题 + 正文 + 大文本 + 多行文本，**拼在一起**再给进来。
     *             别只喂 EXTRA_TEXT：微信和短信的码经常只在大文本里，
     *             EXTRA_TEXT 是被截断的那一截（或者干脆只有「查看详情」）。
     * @return null = 这条通知里没有取件码，别入库。
     */
    static Hit parse(String text) {
        if (text == null) return null;
        String t = text.replace('\u00a0', ' ').trim();
        if (t.length() < 6) return null;
        // 一屏通知里同时出现「码」和「取件」才算，避免把「您的验证码 1234」收进来。
        if (!looksLikeParcel(t)) return null;
        // 🔴 2026-11-30：进度 / 终态一律不收。它里面常常有个「订单号 / 运单尾号」，
        //    走到 ④ 的纯数字兜底就会被当成取件码存下来 —— 用户看到的是「一条
        //    莫名其妙的码」，去驿站报给店员人家查不到。宁可不记。
        if (progressLike(t)) return null;

        String brand = brandOf(t);
        java.util.List<String> codes = null;
        String cell = null;
        String site = null;

        // ① 「凭…到…取件」：一句话同时给出码和地点，优先走它。
        //    码段可能有两个码（菜鸟一条短信两个包裹）。
        Matcher m = PING.matcher(t);
        if (m.find()) {
            java.util.List<String> cs = scanCodes(m.group(1));
            if (!cs.isEmpty()) {
                codes = cs;
                String loc = m.group(2).trim();
                Matcher cm = CELL.matcher(loc);
                if (cm.find()) {
                    cell = cm.group(1);
                    site = loc.substring(0, cm.start()).trim();
                } else {
                    site = loc;
                }
                if (site != null && site.isEmpty()) site = null;
            }
        }

        // ② 带前缀词（「取件码：A1234」这种）
        if (codes == null) {
            m = HEAD.matcher(t);
            while (m.find()) {
                String c = tidy(m.group(1));
                if (plausible(c)) {
                    codes = java.util.Collections.singletonList(c);
                    break;
                }
            }
        }

        // ③ 分段数字（81-2-6002 / 2336-1369）
        if (codes == null) {
            m = SEG.matcher(t);
            while (m.find()) {
                String v = m.group();
                if (DATE.matcher(v).matches()) continue;      // 2026-11-27
                if (v.replaceAll("[^0-9]", "").length() < 4) continue;
                if (isAmount(t, m.start(), m.end())) continue; // ¥8.00
                codes = java.util.Collections.singletonList(tidy(v));
                break;
            }
        }

        // ④ 纯数字兜底。**这一步最容易误伤**，所以只在前面都没命中时走，
        //    而且年份、金额、门牌号都要排掉。
        if (codes == null) {
            java.util.List<String> cand = new java.util.ArrayList<>();
            m = DIGITS.matcher(t);
            while (m.find()) {
                String v = m.group();
                if (YEAR.matcher(v).matches()) continue;
                if (isAmount(t, m.start(), m.end())) continue;
                cand.add(v);
            }
            if (!cand.isEmpty()) {
                // 取最长的那一个；一样长且不止一个 ⇒ 判不了，宁可不收（收错了更烦）。
                int max = 0;
                for (String v : cand) max = Math.max(max, v.length());
                String best = null;
                int n = 0;
                for (String v : cand) {
                    if (v.length() == max) {
                        n++;
                        best = v;
                    }
                }
                if (n == 1) codes = java.util.Collections.singletonList(best);
            }
        }

        if (codes == null) return null;
        String code = codes.get(0);

        if (site == null) site = siteOf(t);
        if (cell == null) cell = cellOf(t, code);

        return new Hit(codes, cell, site, brand);
    }

    // ---------------------------------------------------------------- 小工具

    /**
     * 「像个取件通知吗」。
     *
     * 🔴 必须两头都看：只认「取件」的话，「您的取件地址已修改」这种也会进来；
     *    只认数字的话，验证码、账单、门牌全进来。所以要求**至少有一个
     *    取件动作词** + **后面确实能解析出码**（码由外层兜）。
     */
    private static boolean looksLikeParcel(String t) {
        if (t.contains("取件") || t.contains("取货") || t.contains("提货")
                || t.contains("领取") || t.contains("到站") || t.contains("到柜")
                || t.contains("入柜") || t.contains("代收") || t.contains("驿站")) {
            return true;
        }
        // 没有动作词但有明确的前缀词，也算（比如「开箱码：1234」）
        return t.contains("取件码") || t.contains("格口码") || t.contains("开箱码");
    }

    /**
     * 码段分词：`「2336-1369」` → 1 个；`4-3-5055，4-4-4065` → 2 个。
     *
     * 门槛是「至少 3 位数字」：`4` 这种多半是「4号柜」里的数字，
     * 真正的取件码没这么短。
     */
    private static java.util.List<String> scanCodes(String seg) {
        java.util.List<String> out = new java.util.ArrayList<>();
        Matcher m = TOKEN.matcher(seg);
        while (m.find()) {
            String v = tidy(m.group());
            if (!plausible(v)) continue;
            if (v.replaceAll("[^0-9]", "").length() < 3) continue;
            if (!out.contains(v)) out.add(v);
        }
        return out;
    }

    /**
     * 品牌 = **谁发的**，不是正文提到了谁。
     *
     * 🔴 京东那条短信正文里有「近邻宝」（代收点名字），按 contains 顺序扫
     *    会先命中近邻宝，列表里就标成「近邻宝」了 —— 而用户想知道的是
     *    「这是京东买的」。所以签名 `【京东快递】` 优先，正文只做兜底。
     */
    private static String brandOf(String t) {
        Matcher s = SIGN.matcher(t);
        if (s.find()) {
            String sig = s.group(1);
            for (String[] b : BRANDS) {
                if (sig.contains(b[0])) return b[1];
            }
        }
        for (String[] b : BRANDS) {
            if (t.contains(b[0])) return b[1];
        }
        return "快递";
    }

    /**
     * 给「到件待查」用的品牌 / 地点。
     *
     * 待查条目没有码，所以它跟别的包裹唯一的区别就是「哪家寄的、放在哪」——
     * {@link ParcelStore#addPending} 拿这两个当去重键，同一条推送重复来
     * （或者同一天的几条进度）才不会堆成一片。方法本身是 {@link #brandOf} /
     * {@link #siteOf} 的包装，规则只维护一份。
     */
    static String brandOfText(String text) {
        if (text == null) return "快递";
        return brandOf(text.replace('\u00a0', ' ').trim());
    }

    /** 见 {@link #brandOfText}。认不出地点返回 null。 */
    static String siteOfText(String text) {
        if (text == null) return null;
        return siteOf(text.replace('\u00a0', ' ').trim());
    }

    /**
     * 「到件待查」的去重键：**谁家寄的 + 放在哪**。
     *
     * 为什么不能拿原文当键（0.55.0 的做法）：同一个包裹的推送每条措辞都不一样
     * （「已揽收」→「运输中」→「派送中」→「已到站」），一条都撞不上，
     * 于是用户手机上每弹一次进度就多一行「通知里没有码」。
     * 没码的条目手里只有这两个信息是稳定的，所以就拿它当身份。
     * 放在 {@code ParcelParse} 里是为了能单测（这个类不碰 android.*）。
     */
    static String pendingKey(String brand, String site) {
        String b = brand == null || brand.trim().isEmpty() ? "快递" : brand.trim();
        String s = site == null ? "" : site.trim();
        return b + "|" + s;
    }

    /** 通知开头的签名：`【京东快递】` / `[菜鸟驿站]`。 */
    private static final Pattern SIGN = Pattern.compile("^\\s*[【\\[]([^】\\]]{2,8})[】\\]]");

    /** 通用地点：只会被 PING 没命中时用到。 */
    private static String siteOf(String t) {
        // 「地址：…」比动作句准（见 ADDR 注释）。括号里通常是重复的补充说明，
        // 截掉 —— 卡片一行放不下 30 个字。
        Matcher a = ADDR.matcher(t);
        if (a.find()) {
            String v = a.group(1).trim();
            int cut = -1;
            int p1 = v.indexOf('(');
            int p2 = v.indexOf('（');
            if (p1 >= 0) cut = p1;
            if (p2 >= 0) cut = (cut < 0) ? p2 : Math.min(cut, p2);
            if (cut >= 4) v = v.substring(0, cut).trim();
            if (v.length() >= 4) return v;
        }
        Matcher m = SITE_MARK.matcher(t);
        if (m.find()) {
            String v = m.group(1).trim().replaceAll("^[：:\\s]+", "");
            if (v.length() >= 2) return v;
        }
        return null;
    }

    /**
     * 通用格口号：地点后面紧跟的那一段（`…4号柜S21` → `S21`）。
     * 只在近邻宝规则没命中时用，否则会把取件码自己当成格口。
     */
    private static String cellOf(String t, String code) {
        Matcher m = Pattern.compile("([A-Z]{1,2}\\d{1,3})(?![0-9A-Za-z])").matcher(t);
        while (m.find()) {
            String v = m.group(1);
            if (!v.equals(code)) return v;
        }
        return null;
    }

    /** 金额不能当码：「¥8.00」「8.00 元」。 */
    private static boolean isAmount(String t, int from, int to) {
        int i = to;
        while (i < t.length() && t.charAt(i) == ' ') i++;
        if (i < t.length() && "元块圆".indexOf(t.charAt(i)) >= 0) return true;
        if (from > 0) {
            char b = t.charAt(from - 1);
            return b == '¥' || b == '￥';
        }
        return false;
    }

    /** 至少得有一个数字，纯字母的不是取件码。 */
    private static boolean plausible(String c) {
        if (c == null) return false;
        for (int i = 0; i < c.length(); i++) {
            if (Character.isDigit(c.charAt(i))) return true;
        }
        return false;
    }

    /** 去引号、去句末标点、把几种破折号统一成半角横杠（柜机只认半角）。 */
    private static String tidy(String raw) {
        String v = raw == null ? "" : raw.trim();
        v = trimChars(v, "【】[]（）()「」\"'‘’");
        int end = v.length();
        while (end > 0 && "。.，,！!？?；;、：:".indexOf(v.charAt(end - 1)) >= 0) end--;
        v = v.substring(0, end);
        return v.replace('·', '-').replace('—', '-').replace('–', '-').trim();
    }

    private static String trimChars(String v, String chars) {
        int s = 0, e = v.length();
        while (s < e && chars.indexOf(v.charAt(s)) >= 0) s++;
        while (e > s && chars.indexOf(v.charAt(e - 1)) >= 0) e--;
        return v.substring(s, e);
    }
}
