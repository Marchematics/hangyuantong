/* ============================================================================
 * 客制化内核（2026-12-03）
 *
 * 这个文件只做三件事，**不碰界面**（界面在 app.js 的 page-custom 里）：
 *   ① 配色：8 个旋钮 → 派生 24 个 CSS 变量 → 注入一段 <style>
 *   ② 主题包：打包成一串短码（可复制、可生成二维码）
 *   ③ 版块：把「哪张卡在第几位、要不要」变成数据
 *
 * 🔴 为什么不是「全都开放」：app.css 里那 110 个变量**不是同一种东西**。
 *    `--bg` `--card` `--accent` 是「用户可以选的」；
 *    `--sky` `--pg-fill` 是**组合出来的**（它们引用前者，改了前者自己就跟着变）；
 *    `--m-*` 那一组是「沉浸光感 / 液态玻璃」的材质参数，改了就不是那套材质了；
 *    `--noise-l` 是烘进 alpha 的噪点图，换掉画面就起颗粒。
 *    所以这里只写第一类 —— 组合类和材质类一律不碰，交给现有的层叠。
 *
 * 🔴 为什么用「注入 <style>」而不是「元素上设 style.setProperty」：
 *    内联样式会**同时**盖掉浅色和深色两套（`html[data-theme=dark]` 再也起不来），
 *    而且盖掉 `html[data-ui=immersive]` 的材质。写成带属性选择器的规则，
 *    让层叠自己按「现在的明暗 + 现在的风格」挑那一条，切主题时不用再跑一遍 JS。
 *    代价是要把 6 种组合都生成出来 —— 但那是循环，不是手写。
 * ========================================================================== */
(function () {
  'use strict';

  /* ==================== 一、颜色工具 ==================== */

  /** #rrggbb / #rgb → [r,g,b]。认不出来就给 null，调用方决定退回什么。 */
  function parse(hex) {
    var h = String(hex || '').trim().replace(/^#/, '');
    if (h.length === 3) h = h[0] + h[0] + h[1] + h[1] + h[2] + h[2];
    if (!/^[0-9a-fA-F]{6}$/.test(h)) return null;
    return [parseInt(h.slice(0, 2), 16), parseInt(h.slice(2, 4), 16), parseInt(h.slice(4, 6), 16)];
  }

  function hex(c) {
    var s = '#';
    for (var i = 0; i < 3; i++) {
      var v = Math.max(0, Math.min(255, Math.round(c[i])));
      s += (v < 16 ? '0' : '') + v.toString(16);
    }
    return s;
  }

  /** a 和 b 按 t 混合（t=0 全是 a，t=1 全是 b）。sRGB 直混，不转到 Lab：
   *  用户要的是「我说的那个颜色」，不是「色域更均匀的颜色」。 */
  function mix(a, b, t) {
    var x = parse(a), y = parse(b);
    if (!x || !y) return a;
    return hex([x[0] + (y[0] - x[0]) * t, x[1] + (y[1] - x[1]) * t, x[2] + (y[2] - x[2]) * t]);
  }

  /** 带透明度的颜色串。CSS 变量里那些 .05/.10 的线全靠它。 */
  function rgba(c, a) {
    var x = parse(c);
    if (!x) return 'rgba(0,0,0,' + a + ')';
    return 'rgba(' + x[0] + ',' + x[1] + ',' + x[2] + ',' + a + ')';
  }

  /** 相对亮度（WCAG 那条式子）。只用来决定「字该是白还是黑」。 */
  function lum(c) {
    var x = parse(c);
    if (!x) return 0;
    var f = function (v) { v /= 255; return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4); };
    return 0.2126 * f(x[0]) + 0.7152 * f(x[1]) + 0.0722 * f(x[2]);
  }

  /** 压在这个颜色上的字应该是什么色。
   *  🔴 阈值 .45 而不是 .5：浅色强调色（比如柠檬黄 #f5c542）亮度 .55，
   *     配白字只有 1.9:1，配深字有 9:1 —— 阈值放到 .5 会刚好判成白字。 */
  function inkOn(c) { return lum(c) > 0.45 ? '#111820' : '#ffffff'; }

  /* ==================== 二、内置色板 ====================
   * 只给 7 个颜色 + 一个圆角倍率。**不给 30 个**：给多了用户不知道该改哪个，
   * 给少了（只给一个强调色）又变成「换个蓝色」。
   *
   * 🔴 `dark` 字段是「这一套**设计上**是深底还是浅底」，不是「现在用的是不是深色」。
   *    现在用的是哪一档由 `CFG.theme` 决定，跟色板无关 —— 同一套色板要在
   *    白天和夜里都能看，深色那一面是算出来的（见 faceDark）。
   */
  var PRESETS = [
    { id: 'hyt', n: '航院通', bg: '#edf6ff', card: '#ffffff', text: '#0e1522', sub: '#5a6b85',
      ac: '#2f6bee', ok: '#248a3d', dg: '#d70015', r: 1 },

    { id: 'ink', n: '墨纸', bg: '#f4f1ea', card: '#fffdf8', text: '#1d1a16', sub: '#6b635a',
      ac: '#8a5a2b', ok: '#3f7a3f', dg: '#b3382c', r: 0.75 },

    { id: 'mint', n: '薄荷', bg: '#eefaf5', card: '#ffffff', text: '#0d201b', sub: '#547069',
      ac: '#129a7a', ok: '#1a9a52', dg: '#d0353f', r: 1.15 },

    { id: 'grape', n: '葡萄', bg: '#f5eefc', card: '#ffffff', text: '#1b1226', sub: '#6b5b7d',
      ac: '#7c4dff', ok: '#2f9e58', dg: '#d13a5a', r: 1 },

    { id: 'salt', n: '海盐', bg: '#eef2f6', card: '#ffffff', text: '#121820', sub: '#5d6a79',
      ac: '#3d6b96', ok: '#2b7f5e', dg: '#c0392b', r: 0.65 },

    { id: 'sakura', n: '樱花', bg: '#fdf0f3', card: '#ffffff', text: '#22141a', sub: '#7a6068',
      ac: '#d4487a', ok: '#3f8a5f', dg: '#c62f42', r: 1.35 }
  ];

  /* ==================== 三、派生 ====================
   * 输入 7 个颜色，输出 24 个 CSS 变量。公式尽量按现成那套
   * （`:root` 里 --line 是 rgba(14,21,34,.10)、--row-bg 是 #f0f5fd …）
   * 反推出来的，所以「默认色板」跑出来的结果和现在的界面**几乎一致** ——
   * 这一点很要紧：新功能不能让没用过它的人觉得界面变了。
   */
  function face(p, dark) {
    // ---- 深色那一面是**算出来**的，不是第二套色板 ----
    // 用户只调「白天长什么样」，夜里那份由底色推：保留色相、压到很暗、
    // 卡片比底色亮一档、字反过来。
    // 🔴 为什么不做「深色预设」（一开始是这么写的，踩了）：
    //    一套天生深底的色板，配上 `CFG.theme='light'`，底栏、弹层、分段控件
    //    那些**只在 `data-theme=dark` 下才有深色版**的部件仍然是白的 ——
    //    卡片是黑的、底栏是白的，看着像没做完。
    //    明暗本来就已经是独立的一根轴（外观面板里那三档），色板只该管色相。
    var bg  = dark ? mix(mix(p.bg, '#070d14', 0.88), p.ac, 0.05) : p.bg;
    var card = dark ? mix(bg, '#ffffff', 0.07) : p.card;
    var text = dark ? mix(p.text, '#ffffff', 0.90) : p.text;
    var sub  = dark ? mix(p.sub, '#ffffff', 0.55) : p.sub;
    var ac   = dark ? mix(p.ac, '#ffffff', 0.18) : p.ac;

    // 阴影的色相跟着强调色走：蓝调界面配蓝影，暖调配暖影。
    // 纯黑阴影会让暖色界面发灰 —— 这是 `--shadow-card` 那段注释里的原话。
    var tint = mix(ac, text, 0.55);

    return {
      '--bg': bg,
      '--sky-1': mix(bg, ac, 0.16),
      '--sky-2': mix(bg, '#ffffff', dark ? 0.06 : 0.55),
      '--bg-grad':
        'radial-gradient(900px 580px at 46% 112%, ' +
          rgba(mix(ac, '#6ed6c8', 0.5), dark ? 0.07 : 0.16) + ', transparent 66%),' +
        'linear-gradient(180deg, ' + mix(bg, '#ffffff', dark ? 0.04 : 0.72) + ' 0%, ' +
          bg + ' 54%, ' + mix(bg, '#ffffff', dark ? 0.02 : 0.35) + ' 100%)',

      '--card': card,
      // .card 的底色读的是这一份（96% 不透明），不是 --card。
      // 🔴 两个都要给：只给 --card 的话，卡片不会变色 —— 这是踩过的。
      '--card-rgb': (function () {
        var c = parse(card);
        return c ? c[0] + ', ' + c[1] + ', ' + c[2] : '255, 255, 255';
      })(),
      '--card-grad': 'linear-gradient(180deg, ' + card + ' 0%, ' + mix(card, bg, 0.28) + ' 100%)',
      '--card-line': rgba(text, 0.05),
      '--row-bg': mix(mix(card, bg, 0.55), text, 0.02),

      '--text': text,
      '--sub': sub,
      '--faint': rgba(text, 0.32),

      '--line': rgba(text, 0.10),
      '--rule': rgba(text, 0.06),
      '--line-strong': rgba(text, 0.18),
      '--active': rgba(ac, 0.10),
      '--fill': rgba(text, 0.055),

      '--accent': ac,
      '--accent-soft': mix(ac, bg, 0.88),
      '--accent-ink': mix(ac, dark ? '#ffffff' : '#000000', 0.18),
      '--primary': ac,
      '--primary-ink': inkOn(ac),

      '--hdr-rgb': (function () {
        var c = parse(mix(card, bg, 0.25));
        return c ? c[0] + ', ' + c[1] + ', ' + c[2] : '250, 253, 255';
      })(),
      '--hdr-line': rgba(text, 0.07),

      '--shadow-card': '0 2px 6px ' + rgba(tint, dark ? 0.10 : 0.05) + ',\n                 0 14px 34px -10px ' + rgba(tint, dark ? 0.55 : 0.18),
      '--shadow-raise': '0 2px 6px ' + rgba(tint, dark ? 0.12 : 0.07) + ',\n                  0 22px 40px -20px ' + rgba(tint, dark ? 0.62 : 0.46)
    };
  }

  /* ==================== 四、应用 ==================== */

  /* 圆角的基准值。**不能写死在这**：app.css 里改了 `--r-card` 这边就漂了。
     首次应用时从浏览器算出来的值读一遍存下 —— 之后再应用就用这个基准乘倍率，
     否则第二次应用会把「已经放大过」的值再放大一次（1.2 × 1.2 = 1.44）。 */
  var RKEYS = ['--r', '--r-card', '--r-sheet', '--r-ctl', '--r-chip'];
  var baseR = null;

  function readBaseR() {
    if (baseR) return baseR;
    baseR = {};
    var cs = getComputedStyle(document.documentElement);
    for (var i = 0; i < RKEYS.length; i++) {
      var v = parseFloat(cs.getPropertyValue(RKEYS[i]));
      baseR[RKEYS[i]] = isNaN(v) ? 14 : v;
    }
    return baseR;
  }

  function radiusCss(p) {
    var b = readBaseR(), out = '', k = Math.max(0.3, Math.min(2, Number(p.r) || 1));
    for (var i = 0; i < RKEYS.length; i++) {
      // 保留 1 位小数：`12.5px` 在高分屏上不糊，`12.4999px` 会让某些 WebView 四舍五入到子像素。
      out += RKEYS[i] + ':' + (Math.round(b[RKEYS[i]] * k * 10) / 10) + 'px;';
    }
    return out;
  }

  function decl(t) {
    var s = '';
    for (var k in t) if (t.hasOwnProperty(k)) s += k + ':' + t[k] + ';';
    return s;
  }

  /** 把一套色板落成 CSS。
   *
   *  六种组合的顺序**不能颠倒**：后面那几条的权重更高（属性多一个），
   *  靠它盖掉 app.css 里同名的 `html[data-ui=…]` 与 `html[data-theme=dark]`。
   *
   *  🔴 沉浸光感 / 液态玻璃下面**只写「画布类」**（底色、天光、字、强调色）。
   *     `--card` `--card-grad` `--row-bg` 那几项留给材质 —— 那两套的美感
   *     全在「卡片是半透明的玻璃」上，把卡片刷成一块实色就不叫玻璃了。
   *     用户换的是「这个 App 是什么颜色的」，不是「卡片是不是玻璃」。 */
  function buildCss(p) {
    var L = face(p, false), D = face(p, true), r = radiusCss(p);
    var canvasKeys = ['--bg', '--sky-1', '--sky-2', '--bg-grad', '--text', '--sub',
      '--faint', '--accent', '--accent-soft', '--accent-ink', '--primary',
      '--primary-ink', '--hdr-rgb', '--hdr-line', '--line', '--fill', '--active'];

    function pick(t, keys) {
      var o = {};
      for (var i = 0; i < keys.length; i++) if (t[keys[i]]) o[keys[i]] = t[keys[i]];
      return o;
    }

    return [
      'html[data-skin]{' + decl(L) + r + '}',
      'html[data-skin][data-theme="dark"]{' + decl(D) + '}',
      'html[data-skin][data-ui="immersive"]{' + decl(pick(L, canvasKeys)) + '}',
      'html[data-skin][data-ui="liquid"]{' + decl(pick(L, canvasKeys)) + '}',
      'html[data-skin][data-theme="dark"][data-ui="immersive"]{' + decl(pick(D, canvasKeys)) + '}',
      'html[data-skin][data-theme="dark"][data-ui="liquid"]{' + decl(pick(D, canvasKeys)) + '}'
    ].join('\n');
  }

  var styleEl = null;

  /** 和「航院通」那套比，是不是一模一样。
   *  🔴 比颜色，**不比 id**：用户在「航院通」上把强调色改成紫色时，id 还是航院通，
   *     可那已经不是默认了。按 id 判会出现「改了颜色没反应」。 */
  function isDefault(p) {
    if (!p) return true;
    var b = PRESETS[0], k = ['bg', 'card', 'text', 'sub', 'ac', 'ok', 'dg'];
    for (var i = 0; i < k.length; i++) {
      if (String(p[k[i]] || '').toLowerCase() !== b[k[i]]) return false;
    }
    return true;
  }

  /** 落到页面上。`p` 为空 = 用默认色板（也就是「没改过」的样子）。 */
  function apply(p) {
    var h = document.documentElement;
    if (!styleEl) {
      styleEl = document.createElement('style');
      styleEl.id = 'skinCss';
      // 追加到 head 末尾：app.css 是 <link>，在它后面才压得住同名的规则。
      // 🔴 但用户自己写的 CSS（#custCss）必须**排在它后面** —— 用户是最后说话的人。
      //    这个文件是 defer，比 app.js 早执行，自执行那一段可能已经把 #custCss
      //    建好了；这里再直接 append，skinCss 就跑到用户 CSS 后面去了，
      //    用户写的 `--accent` 会被主题派生值盖掉（表现是「我写了没反应」）。
      var uh = document.getElementById('custCss');
      if (uh && uh.parentNode) uh.parentNode.insertBefore(styleEl, uh);
      else (document.head || h).appendChild(styleEl);
    }
    var rk = Math.max(0.3, Math.min(2, Number(p && p.r) || 1));
    if (isDefault(p)) {
      // 默认色板 = 完全交给 app.css。**不生成任何颜色规则**：
      // 只要生成，就等于把现值抄一遍，以后 app.css 改了这边还压着一份旧值。
      // 但圆角是个例外：它是用户单独调的，跟色板无关。
      if (Math.abs(rk - 1) < 0.001) {
        styleEl.textContent = '';
        h.removeAttribute('data-skin');
      } else {
        styleEl.textContent = 'html[data-skin]{' + radiusCss(p) + '}';
        h.setAttribute('data-skin', 'custom');
      }
      return;
    }
    styleEl.textContent = buildCss(p);
    h.setAttribute('data-skin', p.id || 'custom');
  }

  /* ============ 四之二、极客层：用户自己写 CSS ============
   * 只开 CSS，不开 JS —— 这是用户当时选的（「要，但只开放 CSS」）。
   * 差别不是「CSS 简单一点」：
   *   CSS 能改长相，**不能发请求、不能读数据、不能执行逻辑**；
   *   而一段用户 JS 可以在他不知情的时候把登录 cookie 发到别人的服务器上。
   *   「自由度」要给，但给出去的东西必须是他能自己看懂的。
   *
   * 但 CSS 也不是完全安全，下面几样必须拦：
   *   url(...)        CSS 注入的经典外发通道：把信息塞进请求路径，
   *                   对方日志里就有了「谁在什么时候打开了 App」。顺带还会
   *                   让「断网也能用」这个前提失效。
   *   @import         同上，而且能拉一整个外部样式表进来。
   *   position:fixed  这条不是安全问题，是**功能冲突**：底栏、弹层、
   *                   拖拽镜片全排布在 fixed 层里，用户来一个全屏 fixed
   *                   就盖住了返回按钮 —— 挡住之后他连进来关掉都做不到。
   *   expression() / javascript: / behavior: / -moz-binding
   *                   老 IE / 老 FF 的执行入口。现代 WebView 不认，
   *                   但认出来说明这段 CSS 是从哪儿抄来的，多半还带着别的，
   *                   一并拒掉更省事。
   *
   * 🔴 整段拒绝，不做「悄悄删掉那一行」：
   *    悄悄删掉会让用户以为成功了，然后纳闷「我写的为什么没反应」。
   *    直接告诉他里面有 url()，他删掉重试就行 —— 这才是能自己解决的错误。
   */

  /** 上限 8000 字。CFG 是**整包**写进 localStorage 的，这里不封顶的话，
   *  用户粘一个 200KB 的框架 CSS 进来，之后每次 store.set 都要序列化一遍。 */
  var CSS_MAX = 8000;

  var CSS_BAN = [
    [/@import/i, '@import'],
    [/url\s*\(/i, 'url()'],
    [/expression\s*\(/i, 'expression()'],
    [/javascript\s*:/i, 'javascript:'],
    [/behavior\s*:/i, 'behavior:'],
    [/-moz-binding/i, '-moz-binding'],
    [/position\s*:\s*fixed/i, 'position:fixed'],
    // 把整页藏掉 / 整页点不动 = 把**逃生口本身**也废掉
    // （长按救不了看不见的标题，也救不了收不到事件的屏幕）。
    // 只挡最粗暴的那种写法，不是完整的静态分析：`*{display:none}`、
    // `body{visibility:hidden}`、`html{pointer-events:none}` 这类
    // 「选择器就是根节点」的块。
    // `.card{display:none}`、`.deco{pointer-events:none}` 这种正常用法不会误伤
    // （选择器后面跟的是空格或字母，不是 `,` 或 `{`）。
    [/(^|[};])\s*(?:\*|html|body|:root)\s*[,{][^}]*(?:display\s*:\s*none|visibility\s*:\s*hidden|pointer-events\s*:\s*none)/i,
      '整页失效']
  ];

  /** 检查一段用户 CSS。返回 `{ css, bad }`：`bad` 为空才算能用。 */
  function cleanCss(text) {
    // 统一换行：Windows 上粘过来的 \r\n 在 textarea 里数行数会多一行。
    var s = String(text == null ? '' : text).replace(/\r\n?/g, '\n');
    var bad = [], i;
    for (i = 0; i < CSS_BAN.length; i++) {
      if (CSS_BAN[i][0].test(s)) bad.push(CSS_BAN[i][1]);
    }
    if (s.length > CSS_MAX) bad.push('超过 ' + CSS_MAX + ' 字');
    // 有禁用项就返回空串：调用方拿 css 为空就知道「别应用」。
    return { css: bad.length ? '' : s.trim(), bad: bad };
  }

  var cssEl = null;

  /** 把用户写的「根节点选择器」换成带属性的版本。
   *
   *  🔴 这一步不是洁癖，是**必须**的。CSS 的层叠先看特异性，顺序只是最后一道裁判：
   *     用户写 `html{--accent:#ff2d55}` —— 特异性 (0,0,1)，
   *     而主题那条是 `html[data-skin]{--accent:…}` (0,1,1)，
   *     **写得再靠后也赢不了**。表现是「我明明改了，界面没动」，
   *     而且他找不到任何线索 —— 因为在 DevTools 里那行确实没被划掉，是根本没赢。
   *     换成 `html[data-css]{…}` (0,1,1) 之后就同级了，靠「在后面」赢。
   *
   *  只动 `:root` / `html` / `body` 三种，别的一概不碰：
   *     `.card{…}` 对 `.card{…}` 本来就同级，顺序在后就赢，不需要提权。
   *     贸然给所有选择器提权会改变用户自己写的层叠（比如他故意用 `.x` 低于 `.y`）。
   *
   *  正则不敢说覆盖了全部 CSS 语法，只覆盖实际会被写出来的形态：
   *  以 `@` 开头的是 at-rule，原样放过；`html` 后面跟 `[`/字母/`-` 的不动
   *  （那是 `html[data-x]`，已经自带属性了，再提一次会变成两个属性）。
   */
  function liftRoot(css) {
    return css.replace(/(^|[}{;])([^{}]+)\{/g, function (m, pre, sel) {
      var s = sel.trim();
      if (s.charAt(0) === '@') return m;
      if (!/(^|,)\s*(?::root|html|body)(?![\w\-[])/i.test(s)) return m;
      s = s
        .replace(/(^|,)\s*:root\b/gi, '$1html[data-css]')
        .replace(/(^|,)\s*html(?![\w\-[])/gi, '$1html[data-css]')
        .replace(/(^|,)\s*body(?![\w\-[])/gi, '$1html[data-css] body');
      return pre + ' ' + s + '{';
    });
  }

  /** 把用户 CSS 落到页面上。传空串 = 清掉。
   *  ⚠️ 这里**不再过滤一遍** —— 过滤只发生在「存」的那一刻（见 app.js）。
   *     每次 apply 都过滤等于把已经验过的文本重算一次，纯浪费；
   *     而且首帧那次来不及弹提示，静默丢内容更糟。 */
  function applyCss(text) {
    var s = liftRoot(String(text == null ? '' : text).replace(/\r\n?/g, '\n').trim());
    var h = document.documentElement;
    if (!cssEl) {
      cssEl = document.createElement('style');
      cssEl.id = 'custCss';
      (document.head || h).appendChild(cssEl);
    }
    cssEl.textContent = s;
    // `data-css` 是给判据、调试和上面 liftRoot 用的挂点。
    // 顺序上先设属性、后设文本更稳妥（样式是懒重算的，但没必要赌这个）：
    // 属性晚一步的话，`html[data-css]` 那几条在中间那一刻是匹配不上的。
    if (s) h.setAttribute('data-css', '1');
    else h.removeAttribute('data-css');
    return s;
  }

  /* ==================== 五、主题包编解码 ====================
   * 用一串短码而不是 JSON 文件，为了能塞进二维码。
   * 格式：`H1` + 7 个 6 位十六进制 + 圆角三位 + 名字（可选）
   *   例：H1edf6ff ffffff 0e1522 5a6b85 2f6bee 248a3d d70015 100 航院通
   * 实际写出来没有空格：`H1edf6ffffffff0e1522...`
   * 🔴 圆角是**三位**不是两位：倍率 1.0 要写成 100，两位装不下（`0100`.slice(-2)
   *    会变 `00`，也就是「圆角 0」，整站变直角 —— 这个坑第一次就踩到了。
   *
   * 🔴 为什么不直接塞 JSON：`{"id":"x","bg":"#edf6ff",…}` 光键名就 60 多个字符，
   *    二维码要胖一圈，扫起来更容易失败。短码 46 个字符，版本 3 的 QR 就装得下。
   */
  var CODE_RE = /^H1([0-9a-f]{6}){7}([0-9a-f]{3})(.*)$/i;

  /** 短码的「正身」：只有颜色和圆角，**不含名字**。47 个字符，全是 ASCII。
   *  🔴 二维码只放这一段。名字是中文，而这版只带了 qrcode.js（Latin-1 编码），
   *     没有 qrcode_UTF8.js —— 中文进去出来就是乱码，扫码的人会拿到一串
   *     解不开的字节。名字是给人看的，留在界面上就够了。 */
  function packCore(p) {
    if (!p) return '';
    var c = function (v) { var x = parse(v); return x ? hex(x).slice(1) : '000000'; };
    return 'H1' + c(p.bg) + c(p.card) + c(p.text) + c(p.sub) + c(p.ac) + c(p.ok) + c(p.dg) +
      ('00' + Math.round(Math.max(0.3, Math.min(2, Number(p.r) || 1)) * 100)).slice(-3);
  }

  function pack(p) {
    if (!p) return '';
    return packCore(p) + (p.n || '').slice(0, 12);
  }

  function unpack(code) {
    var m = CODE_RE.exec(String(code || '').replace(/\s+/g, ''));
    if (!m) return null;
    var s = String(code).replace(/\s+/g, '').slice(2);
    var at = function (i) { return '#' + s.substr(i, 6); };
    return {
      id: 'imp', n: (s.slice(45) || '导入的'), d: false,
      bg: at(0), card: at(6), text: at(12), sub: at(18),
      ac: at(24), ok: at(30), dg: at(36),
      r: parseInt(s.substr(42, 3), 10) / 100 || 1
    };
  }

  /** 认一下这串东西是不是我们认识的：短码 / 完整 JSON 都收。
   *  JSON 那条是给「以后想手写一个」留的口子，也方便别的工具生成。 */
  function parseAny(text) {
    var t = String(text || '').trim();
    if (!t) return null;
    if (/^H1/i.test(t)) return unpack(t);
    if (t[0] === '{') {
      try {
        var o = JSON.parse(t);
        var p = {
          id: 'imp', n: String(o.n || o.name || '导入的').slice(0, 12), d: !!o.dark,
          bg: o.bg || o.background, card: o.card, text: o.text,
          sub: o.sub, ac: o.ac || o.accent, ok: o.ok, dg: o.dg || o.danger,
          r: Number(o.r || o.radius || 1)
        };
        return (parse(p.bg) && parse(p.card) && parse(p.text) && parse(p.ac)) ? p : null;
      } catch (e) { return null; }
    }
    return null;
  }

  /* ==================== 六、版块层 ====================
   * 「哪些卡在第几位、要不要显示」变成数据。
   *
   * 🔴 隐藏用 `display:none` 的类，**不用 `hidden` 属性**：
   *    这些卡片本来就有一半由业务逻辑控制 `hidden`（没登录就藏 `#waterOn`）。
   *    我们再去写 `hidden`，两边就打架 —— 用户明明打开了「接水」，可没登录时
   *    强行显示出来就是一张空白卡。只做「追加一层隐藏」，业务逻辑说显示才显示。
   */

  /* 功能页的版块。`ids` 是**一组**节点：接水那块由两张卡组成
     （没登录的提示 + 登录后的设备），它们必须一起动、一起留位置。 */
  var CAMPUS = [
    { k: 'pair', n: '饮水与电量', s: '两个钱包并排', ids: ['cpPair'] },
    { k: 'parcel', n: '取快递 · 场地', s: '取件码和空场地', ids: ['pcCard'] },
    { k: 'water', n: '接水设备', s: '要先登录慧生活', ids: ['wtNeedLogin', 'waterOn'] },
    { k: 'chips', n: '通知 · 课表 · 洗衣', s: '底部那排小入口', ids: ['cpchips'] }
  ];

  function campusOrder(layout) {
    var want = (layout && layout.order && layout.order.campus) || [];
    var seen = {}, out = [];
    for (var i = 0; i < want.length; i++) {
      for (var j = 0; j < CAMPUS.length; j++) {
        if (CAMPUS[j].k === want[i] && !seen[CAMPUS[j].k]) { seen[CAMPUS[j].k] = 1; out.push(CAMPUS[j]); }
      }
    }
    // 数据里没有的版块补在后面：以后加了新卡，老配置不能把它弄丢。
    for (var m = 0; m < CAMPUS.length; m++) if (!seen[CAMPUS[m].k]) out.push(CAMPUS[m]);
    return out;
  }

  /** 重排 + 隐藏。调用一次就够，之后切换只改数据再调一次。 */
  function applyCampus(layout) {
    var page = document.getElementById('page-campus');
    if (!page) return;
    var scroll = page.querySelector('.scroll');
    if (!scroll) return;
    var order = campusOrder(layout);
    var hide = (layout && layout.hide && layout.hide.campus) || [];

    for (var i = 0; i < order.length; i++) {
      var sec = order[i];
      var off = hide.indexOf(sec.k) >= 0;
      for (var j = 0; j < sec.ids.length; j++) {
        var el = document.getElementById(sec.ids[j]);
        if (!el) continue;
        el.classList.toggle('sec-off', off);
        // 🔴 必须**按顺序 append**：appendChild 会把已在文档里的节点挪过去，
        //    按 order 从头加一遍，顺序就正好是 order。不能 insertBefore ——
        //    那要算「下一个是谁」，而下一个可能还没挪过位置。
        scroll.appendChild(el);
      }
    }
  }

  /** 学校那九格。数据在 app.js 的 `SCH_APPS`，这里只给「顺序 + 隐藏」。 */
  function orderApps(list, layout) {
    var want = (layout && layout.order && layout.order.school) || [];
    var hide = (layout && layout.hide && layout.hide.school) || [];
    var byKey = {}, out = [], i;
    for (i = 0; i < list.length; i++) byKey[list[i].k] = list[i];
    for (i = 0; i < want.length; i++) {
      if (byKey[want[i]] && hide.indexOf(want[i]) < 0) { out.push(byKey[want[i]]); delete byKey[want[i]]; }
    }
    for (i = 0; i < list.length; i++) {
      if (byKey[list[i].k] && hide.indexOf(list[i].k) < 0) out.push(list[i]);
    }
    return out;
  }

  /* ==================== 七、界面开关层 ====================
   * 配色之外的那些开关：字号、疏密、动效、底栏、课表显示。
   *
   * 🔴 这一层全部是「数据 → 属性/类/变量」，不放交互和 toast ——
   *    和配色层同一个理由：纯函数才能单独量（在浏览器里比 `getComputedStyle`、
   *    数底栏有哪几格），掺进 app.js 那一万多行里就只能靠眼睛看。
   *
   * 为什么用 `--fs-k` 乘系数，而不是 `zoom`：
   *    zoom 是把整个界面等比放大 —— 1px 的线变粗、底栏和格子一起涨、
   *    `100dvh` 那些按视口算出来的高度全部要重新推。那是「显示器缩放」，
   *    不是「字体大小」。用户想调的是「字看不看得清」，所以只动字。
   *    app.css 里每条 `font-size` 都换成了 `calc(Npx * var(--fs-k, 1))`，
   *    默认 1 时算出来还是 Npx，一个像素都不差。
   */

  /* 底栏那五格。这里有一份对照表，是给「布局」那一页的排序列表用的 ——
     index.html 里那五个 button 的文案才是真的，这份只负责「叫什么、干什么」。
     ⚠️ 以后增删 tab，两边都要改。少一个的表现：排序列表里看不见它，
        但它还在底栏上，用户会以为漏了一项。 */
  var TABS = [
    { k: 'schedule', n: '课表', s: '默认打开的那一页' },
    { k: 'exams', n: '学习', s: '学习通、考试、成绩' },
    { k: 'wiki', n: 'WIKI', s: '郑航攻略' },
    // 副标题写短——320 宽的屏上，这一行要跟右边的上下移按钮（52）和
    // 开关（46）抢位置，加上左边的拖拽把手，多两个字就开始截断（实测过）。
    { k: 'campus', n: '功能', s: '饮水、一卡通、办事' },
    { k: 'me', n: '我的', s: '设置和反馈，不能藏' }
  ];

  /* 🔴 「我的」不许藏：设置、反馈、权限全在这一页。藏掉之后用户再也进不去
   *    「外观」，也就再也把它放不回来 —— 死锁，只能重装。
   *    排序仍然可以动（有人习惯它在末尾，也有人想放中间）。 */
  var TAB_LOCK = { me: 1 };

  /* 🔴 底栏至少留 3 个：只剩 2 个时下面空一大块，看着像没加载完。
   *    「一个都不要」这种需求，真正想要的是把东西收进功能页，
   *    不是把底栏拆了 —— 那件事这个开关做不到，所以干脆不让。 */
  var TAB_MIN = 3;

  /* 字号倍率的合法区间。
   * 🔴 上限 1.25 不是随手定的：再大，44px 宽的课块里那三行字、还有顶栏那排
   *    按钮就开始互相挤，`fitBlockText` 会把字号一路压回 8px ——
   *    用户调了「更大」，看到的反而更小。下限 0.9 同理（再小就贴着 8px 下限了）。 */
  var FS_MIN = 0.9, FS_MAX = 1.25;

  var DENSITY = { tight: 0.82, std: 1, loose: 1.22 };

  function clampK(v, lo, hi, dft) {
    var n = Number(v);
    if (!isFinite(n) || n <= 0) return dft;
    return Math.min(hi, Math.max(lo, n));
  }

  function tabOrder(ui) {
    var want = (ui && ui.tabOrder) || [];
    var seen = {}, out = [], i, j;
    for (i = 0; i < want.length; i++) {
      for (j = 0; j < TABS.length; j++) {
        if (TABS[j].k === want[i] && !seen[TABS[j].k]) { seen[TABS[j].k] = 1; out.push(TABS[j]); }
      }
    }
    // 数据里没有的补在后面：以后加一格新的，老配置不能把它弄丢
    //（弄丢的表现是「更新之后底栏少了一个入口」，用户会当成 bug 来报）。
    for (j = 0; j < TABS.length; j++) if (!seen[TABS[j].k]) out.push(TABS[j]);
    return out;
  }

  /** 这一格现在藏不藏。「我的」恒为 false。 */
  function tabHidden(ui, k) {
    if (TAB_LOCK[k]) return false;
    return ((ui && ui.tabHide) || []).indexOf(k) >= 0;
  }

  /** 底栏重排 + 隐藏。
   *  🔴 隐藏用 `.tab-off`（`display:none`）而不是从 DOM 里摘掉：
   *     摘掉之后 `switchTab` 里那句 `querySelector('.tab[data-tab=...]')`
   *     会拿到 null，选中态就再也标不上去 —— 而且以后想加回来还得重建节点。
   *     留着她、只是不显示，`switchTab` 照常能切过去（深链、首页卡片的跳转都靠它）。 */
  function applyTabs(ui) {
    var bar = document.querySelector('.tabbar');
    if (!bar) return;
    var order = tabOrder(ui);
    for (var i = 0; i < order.length; i++) {
      var b = bar.querySelector('.tab[data-tab="' + order[i].k + '"]');
      if (!b) continue;
      b.classList.toggle('tab-off', tabHidden(ui, order[i].k));
      // 按 order 从头 append 一遍 = 重排。和 applyCampus 同一个套路：
      // appendChild 对已经在文档里的节点就是「挪过去」，不用算下标。
      bar.appendChild(b);
    }
  }

  function applyUI(ui) {
    var h = document.documentElement;
    var u = ui || {};
    var wk = u.week || {};

    h.style.setProperty('--fs-k', String(clampK(u.fs, FS_MIN, FS_MAX, 1)));
    h.style.setProperty('--pad-k', String(DENSITY[u.density] || 1));
    // 格子倍率和字号分开：字号是真想看清，格子是想一屏多看几节。
    h.style.setProperty('--cell-k', String(clampK(wk.cell, 0.8, 1.3, 1)));

    // 动效：`--dur-k: 0` 只够管住那些走变量的时长。呼吸灯、脉冲这类
    // keyframes 不走变量，所以另外挂一个类，CSS 里用 `animation:none` 兜住。
    var noMotion = (u.motion === 0);
    h.style.setProperty('--dur-k', noMotion ? '0' : '1');
    h.classList.toggle('no-motion', noMotion);

    // 课块里显示哪些字段。用**根节点上的类**，不给每个块写内联 ——
    // 一屏三十来个块、每次重画都写一遍，切页时会看得出来卡。
    h.classList.toggle('wk-noroom', wk.room === 0);
    h.classList.toggle('wk-notch', wk.teacher === 0);
    h.classList.toggle('wk-nooe', wk.oddEven === 0);

    applyTabs(u);
  }

  /* ==================== 八、迁移 ====================
   * 🔴 一旦开始让用户存「版块顺序」「自定义色板」，`zt.settings` 就有了结构，
   *    而它以前是一张平铺的袋子。没有版本号的话，以后改一次字段名，
   *    老用户的配置就会变成一堆读不懂的残留（表现是「我的顺序没了」）。
   *    这个函数必须**在 CFG 被用之前**跑，且要能反复跑（幂等）。
   */
  var VER = 2;

  /** 一份全新的默认开关。
   *  🔴 每次都要**新建对象**，不能返回一个共享常量：`week` 是嵌一层对象，
   *     共享的话改一个 CFG 另一个跟着变，迁移跑两遍就露馅。 */
  function uiDefault() {
    return {
      fs: 1,           // 字号倍率
      density: 'std',  // 'tight' | 'std' | 'loose'
      motion: 1,       // 1 有动效 / 0 关掉
      home: 'schedule',// 打开 App 停在哪一页
      tabOrder: TABS.map(function (t) { return t.k; }),
      tabHide: [],
      week: { cell: 1, room: 1, teacher: 1, oddEven: 1, weekend: 1 }
    };
  }

  function migrate(cfg) {
    var v = Number(cfg.schemaVersion) || 0;
    if (v < 1) {
      // 0 → 1：老配置里没有任何客制化字段，补默认值即可。
      // 默认值必须等于「现在的样子」：版块顺序 = 现在卡片在 HTML 里的顺序。
      if (!cfg.layout) cfg.layout = {};
      if (!cfg.layout.order) cfg.layout.order = { campus: ['pair', 'parcel', 'water', 'chips'] };
      if (!cfg.layout.hide) cfg.layout.hide = { campus: [], school: [] };
      if (!cfg.skin) cfg.skin = '';
      cfg.schemaVersion = 1;
      v = 1;
    }
    if (v < 2) {
      // 1 → 2：新增 `ui`（界面开关）和 `themes`（主题库）。
      // 默认值都等于「从前的样子」—— 升级完界面一点没变，用户不会莫名其妙发现底栏少了个东西。
      if (!cfg.ui || typeof cfg.ui !== 'object') cfg.ui = uiDefault();
      if (!Array.isArray(cfg.themes)) cfg.themes = [];
      cfg.schemaVersion = 2;
      v = 2;
    }
    // 逐层补齐缺字段。两件事都会走到这里：用户手改过 `zt.settings`、
    // 以及从很老的版本升上来（那时 `ui` 里只有一半的键）。
    // 🔴 不能只做外层 `Object.assign`：`week` 是嵌套的，外层的合并不会
    //    把 `week` 里缺的键补上 —— 结果是 `ui.week.cell` 是 undefined，
    //    `--cell-k` 变成 "undefined"，整条 `--cell-h` 声明作废、课表格子高度归零。
    var d = uiDefault();
    cfg.ui = Object.assign({}, d, cfg.ui);
    cfg.ui.week = Object.assign({}, d.week, cfg.ui.week || {});
    if (!cfg.ui.tabOrder || !cfg.ui.tabOrder.length) cfg.ui.tabOrder = d.tabOrder;
    if (!Array.isArray(cfg.ui.tabHide)) cfg.ui.tabHide = [];
    return v;
  }

  /* ==================== 九、对外 ==================== */
  window.Custom = {
    VER: VER,
    PRESETS: PRESETS,
    CAMPUS: CAMPUS,
    byId: function (id) {
      for (var i = 0; i < PRESETS.length; i++) if (PRESETS[i].id === id) return PRESETS[i];
      return null;
    },
    face: face,
    apply: apply,
    applyCss: applyCss,
    cleanCss: cleanCss,
    CSS_MAX: CSS_MAX,
    pack: pack,
    packCore: packCore,
    unpack: unpack,
    parseAny: parseAny,
    applyCampus: applyCampus,
    orderApps: orderApps,
    campusOrder: campusOrder,
    // 界面开关层（2026-12-03 第二批）
    TABS: TABS,
    TAB_LOCK: TAB_LOCK,
    TAB_MIN: TAB_MIN,
    FS_MIN: FS_MIN,
    FS_MAX: FS_MAX,
    DENSITY: DENSITY,
    uiDefault: uiDefault,
    tabOrder: tabOrder,
    tabHidden: tabHidden,
    applyTabs: applyTabs,
    applyUI: applyUI,
    migrate: migrate,
    /** 只给判据用：把某一套色板算成 CSS 文本，不落盘。 */
    css: buildCss
  };

  /* 🔴 自己在加载时先套一次（2026-12-03）。
     不等 app.js 来叫：这个文件是 defer，比 app.js 早执行，
     在这里套完，app.js 读到配置时屏幕已经是用户那套颜色了 ——
     少一次「先白蓝一下再跳成紫色」。app.js 后面还会再 apply 一次，
     同一个结果写两遍，幂等。 */
  try {
    var saved = JSON.parse(localStorage.getItem('zt.settings') || '{}');
    if (saved && saved.skin && typeof saved.skin === 'object') apply(saved.skin);
    // 开关（字号 / 底栏 / 课表）也在这里先套一遍：底栏重排晚一步，
    // 用户会看见底栏先按默认顺序排好、再跳成他设定的顺序。
    if (saved && saved.ui) applyUI(saved.ui);
    // 用户 CSS 放在主题**之后**：它是最后说话的那个人。顺序错了它就不生效，
    // 上面 apply() 里那段 insertBefore 是同一件事的另一半。
    if (saved && saved.customCss) applyCss(saved.customCss);
  } catch (e) { /* 配置坏了就当没设过，别把 App 卡在这一步 */ }
})();
