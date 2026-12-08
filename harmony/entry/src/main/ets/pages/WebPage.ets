import { webview } from '@kit.ArkWeb';
import { router, promptAction } from '@kit.ArkUI';
import { webUserAgent, webSeedCookies, webReadBack, WebParams } from '../bridge/ReqBridge';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { Want } from '@kit.AbilityKit';
import { common } from '@kit.AbilityKit';

const TAG: string = 'HYT-Web';

/**
 * 补 hash 的三档时间（毫秒）。照抄安卓 `HASH_RETRY_MS`。
 *
 * 为什么要阶梯而不是补一次：学校那个前端是 umi 的 hash 路由，
 * **挂载之后**才 `replace` 成默认路由 —— `onPageEnd` 打上来时 hash 还是空的，
 * 我们补一次，它随后按自己启动那一刻（空）又改回 `#/workplace`。
 * 550ms 补第一下、1.6s / 3.2s 再补，等它起来之后那次才留得住。
 */
const HASH_RETRY_MS: number[] = [550, 1600, 3200];
/** 补几次就不再试（防「补了又被打掉」来回拉锯）。 */
const HASH_LIMIT: number = 4;

/**
 * App 内网页窗口。对位安卓的 `WebActivity`（`mobile/android/.../WebActivity.java`）。
 *
 * 为什么要有它（2026-11-21）：
 *   1. **cookie 共享** —— 之前外链交给系统浏览器，那是别人的罐子，读不到
 *      App 里存的学校票，于是「明明登录了门户，点开学校应用还要登录」。
 *   2. **补 hash** —— 学校登录跳转会把 `#/sm-holiday/student/index` 整段吃掉，
 *      回来落在工作台（安卓 v60 修的就是这个，鸿蒙一直没有网页窗口可修）。
 *   3. **wiki** —— 那条「按域名小写 SNI 掐 TLS 握手」的问题只能在自己网络栈里绕。
 *      这一条鸿蒙这边**还没做**（见文件末尾的说明），先把窗口立起来。
 *
 * 三条闸门写在这里，不写在页面里：
 *   · 手指碰过屏幕就不再补 hash（人自己翻走了，别跟他抢）；
 *   · 只在同一个主机下补（还在认证站上补没有意义）；
 *   · 认到教务首页（`homeExt`）就记一笔并关窗，让主界面接着同步。
 */
@Entry
@Component
struct WebPage {
  @State private title: string = '';
  /** 标题下面那行地址（10fp，对位安卓 WebActivity 的 urlView）。
   *  空串时整行不画 —— 还没加载完 / 读不到地址，都不该留一条空白。 */
  @State private urlText: string = '';
  @State private errShow: boolean = false;
  @State private errNote: string = '正在重试，请稍候。';
  @State private hint: string = '';

  private controller: webview.WebviewController = new webview.WebviewController();
  private startUrl: string = '';
  private startHost: string = '';
  private hashWant: string = '';
  private warn: boolean = false;
  private goal: string = '';
  /** 人碰过屏幕没有。补 hash 的唯一判据 —— 不看地址长什么样：
   *  SPA 自己跳回首页时，地址看起来和人自己翻走一模一样。 */
  private touched: boolean = false;
  private hashTry: number = 0;
  private timers: number[] = [];
  /** 「登录教务」那个窗口有没有把结果写出去（1 = 成、2 = 放弃）。 */
  private resultSet: boolean = false;

  aboutToAppear(): void {
    let p: WebParams | undefined = undefined;
    try {
      p = router.getParams() as WebParams;
    } catch (e) {
      const err = e as BusinessError;
      hilog.error(0x0000, TAG, '取参数失败：%{public}s', err.message);
    }
    if (p === undefined || p === null || p.url === undefined || p.url === null) {
      return;
    }
    this.startUrl = p.url;
    this.title = (p.title === undefined || p.title === null) ? '' : p.title;
    this.warn = p.warn === true;
    this.goal = (p.goal === undefined || p.goal === null) ? '' : p.goal;
    this.startHost = hostOf(this.startUrl);
    const cut: number = this.startUrl.indexOf('#');
    this.hashWant = cut >= 0 ? this.startUrl.substring(cut + 1) : '';

    // 🔴 灌 cookie 必须在加载之前。写在 build 里就晚了 —— 那时 src 已经开始请求。
    webSeedCookies();
  }

  aboutToDisappear(): void {
    this.clearTimers();
    // 「为了登录教务」开的窗口，无论怎么关掉都得回一句话 ——
    // 不回的话，主界面那颗按钮就一直停在「正在打开…」，
    // 安卓那边是 `RESULT_CANCELED` 兜着这件事。
    if (this.goal === 'eams' && !this.resultSet) {
      AppStorage.setOrCreate<number>('eamsWebOk', 2);
      this.resultSet = true;
    }
  }

  private clearTimers(): void {
    for (let i = 0; i < this.timers.length; i++) {
      clearTimeout(this.timers[i]);
    }
    this.timers = [];
  }

  /** 页面加载完：把网页里的会话搬回本机罐，再补 hash / 认教务首页。 */
  private onEnd(url: string): void {
    this.errShow = false;
    this.errNote = '正在重试，请稍候。';
    // 地址只在**加载完**才更新。放到 onPageBegin 会怎样：一次点击常常先起
    // 三四个重定向，每跳一下地址就闪一次，看着像坏了。
    this.urlText = shortUrl(url);
    webReadBack(url);

    // 「登录已过期」只在**真的落到登录页**时说。公开页（公告、wiki）
    // 没有门户票也能看，对它们说这句话就是假消息。
    if (this.warn && isLoginUrl(url)) {
      this.hint = '门户登录已过期，请重新登录';
    } else {
      this.hint = '';
    }

    if (this.goal === 'eams' && url.indexOf('homeExt') >= 0) {
      // 认到教务首页 = 登录成了。记一笔就关窗，主界面接着同步。
      AppStorage.setOrCreate<number>('eamsWebOk', 1);
      this.resultSet = true;
      router.back();
      return;
    }

    this.armHashRestore();
  }

  private armHashRestore(): void {
    this.clearTimers();
    if (this.hashWant.length === 0) {
      return;
    }
    for (let i = 0; i < HASH_RETRY_MS.length; i++) {
      const id: number = setTimeout(() => {
        this.restoreHash();
      }, HASH_RETRY_MS[i]);
      this.timers.push(id);
    }
  }

  /** 把进窗口时的那截 hash 补回去。四条闸门缺一条就会捣乱。 */
  private restoreHash(): void {
    if (this.hashWant.length === 0 || this.hashTry >= HASH_LIMIT) {
      return;
    }
    // 闸门①：主机得一样。还在认证站上补路由没有意义。
    let cur: string = '';
    try {
      cur = this.controller.getUrl();
    } catch (e) {
      const err = e as BusinessError;
      hilog.warn(0x0000, TAG, '读当前地址失败：%{public}s', err.message);
      return;
    }
    if (cur.length === 0 || hostOf(cur) !== this.startHost) {
      return;
    }
    const n: number = this.hashTry;
    this.hashTry = n + 1;
    // 闸门②③④交给页面里那段脚本：已经到位 / 人碰过 / 换票那一跳 / 人自己翻走了。
    // 用 `location.hash = …` 而不是重新 loadUrl：后者会**再发一次请求**，
    // 又吃一遍 302，hash 再丢一次，于是无限循环。
    const script: string =
      '(function(w,t,n){var c=location.hash||"";if(c===w)return "already";' +
      'if(t)return "touched";if(location.pathname.indexOf("shiro-cas")>=0)return "cas";' +
      'if(n>0&&c!==""&&c!=="/")return "moved";location.hash=w;return "set";})(' +
      JSON.stringify(this.hashWant) + ',' + (this.touched ? 'true' : 'false') +
      ',' + n + ')';
    this.controller.runJavaScript(script).then((res: string) => {
      hilog.info(0x0000, TAG, '补 hash 第 %{public}d 次：%{public}s', n + 1, res);
    }).catch((e: BusinessError) => {
      hilog.warn(0x0000, TAG, '补 hash 脚本没跑成：%{public}s', e.message);
    });
  }

  /** 连不上时挡在页面上。文案与安卓一致：同一件事在两端说法得一样。 */
  @Builder
  errView() {
    Column({ space: 12 }) {
      Text(this.errNote)
        .fontSize(15)
        .fontColor('#666666')
        .textAlign(TextAlign.Center)
      Button('再试一次')
        .fontSize(16)
        .height(44)
        .backgroundColor('#2196f3')
        .onClick(() => {
          this.errShow = false;
          this.hashTry = 0;
          this.touched = false;
          try {
            this.controller.refresh();
          } catch (e) {
            const err = e as BusinessError;
            hilog.warn(0x0000, TAG, '刷新失败：%{public}s', err.message);
          }
        })
      Button('用浏览器打开')
        .fontSize(16)
        .height(44)
        .backgroundColor('#f2f4f7')
        .fontColor('#1f2329')
        .onClick(() => {
          this.openExternal();
        })
    }
    .width('100%')
    .padding({ left: 24, right: 24 })
    .justifyContent(FlexAlign.Center)
  }

  private openExternal(): void {
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const want: Want = {
        action: 'ohos.want.action.viewData',
        entities: ['entity.system.browsable'],
        uri: this.controller.getUrl()
      };
      ctx.startAbility(want).catch((e: Error) => {
        hilog.error(0x0000, TAG, '打不开浏览器：%{public}s', e.message);
      });
    } catch (e) {
      const err = e as BusinessError;
      hilog.error(0x0000, TAG, '打不开浏览器：%{public}s', err.message);
    }
  }

  build() {
    Column() {
      // ---- 顶栏：关闭 / 标题 / 刷新 ----
      Row() {
        Button('关闭')
          .fontSize(15)
          .fontColor('#1f2329')
          .backgroundColor(Color.Transparent)
          .height(44)
          .onClick(() => {
            router.back();
          })
        // 标题两行：17fp 标题 + 10fp 地址。和安卓那两行同一组数值。
        // 🔴 用 Column 而不是把地址塞进同一个 Text：两行字号不同，
        //    挤在一个 Text 里只能靠 Span，而 Span 的省略号是按整行算的，
        //    长地址会把标题一起截掉。
        Column() {
          Text(this.title)
            .fontSize(17)
            .fontWeight(FontWeight.Medium)
            .fontColor('#1f2329')
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .width('100%')
            .textAlign(TextAlign.Center)
          if (this.urlText.length > 0) {
            Text(this.urlText)
              .fontSize(10)
              .fontColor('#8c8c8c')
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .width('100%')
              .textAlign(TextAlign.Center)
          }
        }
        .layoutWeight(1)
        .justifyContent(FlexAlign.Center)
        Button('刷新')
          .fontSize(15)
          .fontColor('#1f2329')
          .backgroundColor(Color.Transparent)
          .height(44)
          .onClick(() => {
            this.hashTry = 0;
            this.touched = false;
            this.errShow = false;
            try {
              this.controller.refresh();
            } catch (e) {
              const err = e as BusinessError;
              hilog.warn(0x0000, TAG, '刷新失败：%{public}s', err.message);
            }
          })
      }
      .width('100%')
      .height(48)
      .padding({ left: 4, right: 4 })
      .backgroundColor(Color.White)

      if (this.hint.length > 0) {
        Row() {
          Text(this.hint)
            .fontSize(13)
            .fontColor('#8a6d3b')
        }
        .width('100%')
        .padding({ left: 16, right: 16, top: 6, bottom: 6 })
        .backgroundColor('#fff8e6')
      }

      // ---- 网页本体 ----
      Stack() {
        Web({ src: this.startUrl, controller: this.controller })
          .javaScriptAccess(true)
          .domStorageAccess(true)
          .fileAccess(true)
          .imageAccess(true)
          .onlineImageAccess(true)
          .zoomAccess(true)
          .mixedMode(MixedMode.All)
          .cacheMode(CacheMode.Default)
          .userAgent(webUserAgent())
          /**
           * 网页里 `alert(...)`（0.57.1）。
           *
           * 🔴 不接这个回调，ArkWeb 把 alert **静默吞掉** —— 不弹、不报错、
           *    页面也不往下走一步。郑航体育的预约表单整条校验都在 alert 上
           *    （手机号格式、学号、验证码错、「这个时段已经被别人预约」），
           *    吞掉之后用户点了「提交」什么都没发生，原因一个字都看不到。
           *
           * 🔴 `result` 必须**恰好回一次**：`handleConfirm()` 之后页面才继续跑，
           *    预约成功那条要靠它跳 result.aspx。漏了就一直卡在那里。
           */
          .onAlert((ev: OnAlertEvent): boolean => {
            const msg: string = (ev.message === undefined || ev.message === null) ? '' : ev.message;
            try {
              promptAction.showDialog({
                message: msg,
                buttons: [{ text: '知道了', color: '#0a59f7' }]
              }).then(() => {
                ev.result.handleConfirm();
              }).catch(() => {
                ev.result.handleConfirm();
              });
            } catch (e) {
              // 弹不出来也得让页面继续走，否则那个 alert 永远「没结束」。
              ev.result.handleConfirm();
            }
            // 回调签名要的是 boolean（`Callback<OnAlertEvent, boolean>`）：
            // true = 这个 alert 我接管了，不让系统再弹一遍。
            return true;
          })
          .onPageEnd((e: OnPageEndEvent) => {
            this.onEnd(e.url);
          })
          .onErrorReceive((e: OnErrorReceiveEvent) => {
            // 子资源（图片、字体）失败不该挡住整页：只认主框架。
            if (!e.request.isMainFrame()) {
              return;
            }
            hilog.warn(0x0000, TAG, '主框架没连上：%{public}s', e.error.getErrorInfo());
            this.errShow = true;
            this.errNote = '这个网站暂时没连上。';
          })
        if (this.errShow) {
          Column() {
            this.errView()
          }
          .width('100%')
          .height('100%')
          .backgroundColor(Color.White)
        }
      }
      .layoutWeight(1)
      .width('100%')
      // 手指一碰就算「人自己翻走了」。挂在外层 Stack：挂在 Web 上会被
      // 页面自己的手势抢走，而我们**不消费**事件，只记一笔。
      .onTouch((e: TouchEvent) => {
        if (e.type === TouchType.Down) {
          this.touched = true;
        }
      })
    }
    .width('100%')
    .height('100%')
    .backgroundColor(Color.White)
  }

  /** 系统返回键：网页里还能退就往后退，退不动就关窗（和浏览器一致）。 */
  onBackPress(): boolean {
    try {
      if (this.controller.accessBackward()) {
        this.controller.backward();
        return true;
      }
    } catch (e) {
      const err = e as BusinessError;
      hilog.warn(0x0000, TAG, '后退失败：%{public}s', err.message);
    }
    return false;
  }
}

/** 标题下面那行地址：`https://a.b/c?x=1#/y` → `a.b/c`。
 *
 *  规则和安卓 `WebActivity.shortUrl` 逐条对齐 —— 两端显示同一句话，
 *  用户截图问「这是哪个页面」时才不会一个有、一个没有。
 *
 *  去掉协议、`www.`、query 和 fragment：query 里常有 ticket 和学号，
 *  摆在标题下面既不好看也没必要。超过 64 字截断。 */
function shortUrl(u: string): string {
  let s: string = (u === undefined || u === null) ? '' : u;
  s = s.trim();
  if (s.length === 0) {
    return '';
  }
  const hash: number = s.indexOf('#');
  if (hash >= 0) {
    s = s.substring(0, hash);
  }
  const q: number = s.indexOf('?');
  if (q >= 0) {
    s = s.substring(0, q);
  }
  if (s.startsWith('https://')) {
    s = s.substring(8);
  } else if (s.startsWith('http://')) {
    s = s.substring(7);
  }
  if (s.startsWith('www.')) {
    s = s.substring(4);
  }
  while (s.endsWith('/')) {
    s = s.substring(0, s.length - 1);
  }
  try {
    s = decodeURIComponent(s);
  } catch (e) {
    // 不合法就按原样显示 —— 这里的目的是「给人看一眼」，不是还原 URL。
  }
  if (s.length > 64) {
    s = s.substring(0, 64) + '…';
  }
  return s;
}

/** `https://a.b/c#/x` → `a.b`（小写）。取不到回空串。 */
function hostOf(url: string): string {
  const m: RegExpMatchArray | null = url.match(/^[a-zA-Z]+:\/\/([^\/?#]+)/);
  if (m === null) {
    return '';
  }
  let h: string = m[1].toLowerCase();
  const colon: number = h.indexOf(':');
  if (colon > 0) {
    h = h.substring(0, colon);
  }
  return h;
}

/** 这个地址看起来是不是「要你输账号密码」的那一页。 */
function isLoginUrl(url: string): boolean {
  const u: string = url.toLowerCase();
  return u.indexOf('/login') >= 0 || u.indexOf('lyuapserver') >= 0
    || u.indexOf('authserver') >= 0 || u.indexOf('cas/login') >= 0;
}
