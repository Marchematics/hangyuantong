import { http, socket } from '@kit.NetworkKit';
import { webview } from '@kit.ArkWeb';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { Want, ConfigurationConstant } from '@kit.AbilityKit';
import { util } from '@kit.ArkTS';
import { fileIo as fs } from '@kit.CoreFileKit';
import { router } from '@kit.ArkUI';
import { appContext, aesCbc, b64Of, rawDel, rawGet, rawHas,
  sealGet, sealPut, sealState } from './Store';

const TAG: string = 'HYT-Net';
const BASE: string = 'http://jwglxt.zua.edu.cn';
const UA: string =
  'Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) ' +
  'Chrome/131.0.0.0 Mobile Safari/537.36';

/* 原生请求桥。协议照抄 Android 的 `NativeBridge`：
 *
 *      JS 侧  Android.req2(id, method, path, body, referer, headers)
 *      原生  发请求 → window.__nativeDone(id, "<json 字符串>")
 *
 *  json = {status, body, url, date}
 *
 *  🔴 为什么必须沿用这个协议：`native.js` 里那一千多行登录/解析逻辑
 *     （学习通、教务、慧生活）全靠它。协议一换，那套代码就得在鸿蒙上
 *     重写一遍 —— 而它是这个 App 唯一被真实账号验证过的部分。
 *
 *  🔴🔴 状态全部放**模块级**，`req`/`req2` 里一个 `this` 都不许出现。
 *     这两个方法由 ArkWeb 从 JS 侧回调进来，**谁也不知道它调用时绑不绑
 *     `this`**。写 `this.doReq(...)`，一旦那边是「掏出函数直接调」，
 *     就是 TypeError，请求一条都发不出去，而且 JS 侧只看到一个永远
 *     不会回来的 Promise（界面就是一直转圈）。
 *
 *  ⚠️ 与 Android 的三处硬差别（2026-11-14 用户报「还是完全不行」时补的）：
 *     ① Java 那边靠系统 CookieHandler 自动带 cookie；鸿蒙的 http 不带，
 *        这里自己维护罐子 —— 而且必须**按域名 + 路径**匹配，因为教务、
 *        学习通、慧生活三个域名都用 `JSESSIONID`，只按名字存必然串；
 *        学习通的 cookie 还挂在 `.chaoxing.com` 上，要能带给所有子域。
 *     ② Java 的 HttpURLConnection 自动跟 301/302/303；鸿蒙这边不保证，
 *        而教务登录成功就是 302 —— 不跟的话拿到的是一张小跳转页，
 *        正文里没有首页标记，判成「登录失败」。所以自己跟。
 *     ③ 学习通密码要 AES 加密（`cxAes`）。Android 是 Java 里算的，
 *        这边原来**整块没实现**，于是学习通直接报「密码加密失败」。
 */

/** 回调要往哪个 Web 容器里送。Index.ets 建好组件时设一次。 */
let CTL: webview.WebviewController | null = null;

export function setWebController(c: webview.WebviewController): void {
  CTL = c;
}

// ------------------------------------------------------------------ cookie 罐子

interface JarCookie {
  name: string;
  value: string;
  /** 小写，不带前导点。`hostOnly` 为假时表示「这个域及其所有子域」。 */
  domain: string;
  hostOnly: boolean;
  path: string;
  /** 秒；0 = 这次会话有效。 */
  expires: number;
}

let JAR: JarCookie[] = [];

/** cookie 属性名。这些不能当 cookie 存 —— `Path=/` 不是一条 cookie。 */
const ATTRS: string[] = ['path', 'domain', 'expires', 'max-age', 'httponly',
  'secure', 'samesite', 'version', 'comment', 'priority'];

function isAttr(k: string): boolean {
  return ATTRS.indexOf(k.toLowerCase()) >= 0;
}

/** `http://a.b/c` → `a.b`。取不到就返回空串。 */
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

function pathOf(url: string): string {
  const m: RegExpMatchArray | null = url.match(/^[a-zA-Z]+:\/\/[^\/?#]*([^?#]*)/);
  const p: string = (m === null || m[1].length === 0) ? '/' : m[1];
  return p;
}

function hostMatch(host: string, c: JarCookie): boolean {
  if (c.hostOnly) {
    return host === c.domain;
  }
  return host === c.domain || host.endsWith('.' + c.domain);
}

/** 相对 Location → 绝对地址。 */
function absUrl(base: string, loc: string): string {
  if (loc.startsWith('http://') || loc.startsWith('https://')) {
    return loc;
  }
  const m: RegExpMatchArray | null = base.match(/^([a-zA-Z]+:\/\/[^\/?#]+)/);
  const root: string = m === null ? '' : m[1];
  if (loc.startsWith('/')) {
    return root + loc;
  }
  let dir: string = pathOf(base);
  const cut: number = dir.lastIndexOf('/');
  dir = cut >= 0 ? dir.substring(0, cut + 1) : '/';
  return root + dir + loc;
}

/**
 * 一条 `Set-Cookie` 原文 → 若干段。
 *
 * 🔴 不能直接 `split(';')` 了事：属性也在里面（`Path=/`）。要靠**属性名表**
 *    把「cookie」和「属性」分开，否则会往罐子里塞一堆叫 `path` 的垃圾，
 *    下一次请求又把它们当 cookie 发出去。
 * 🔴 也不能只按 `\n` 切：多条 cookie 有可能被合并成 `a=1, b=2`。
 *    逗号只在「后面紧跟 name=」的地方切 —— `Expires=Wed, 21 Oct …` 里的
 *    那个逗号后面是数字，不会被切开。
 */
function splitSetCookie(raw: string): string[] {
  const parts: string[] = [];
  const lines: string[] = raw.split('\n');
  for (let i = 0; i < lines.length; i++) {
    const line: string = lines[i];
    const re: RegExp = /,(?=\s*[A-Za-z_][A-Za-z0-9_.\-]*\s*=)/g;
    let start: number = 0;
    let m: RegExpExecArray | null = re.exec(line);
    while (m !== null) {
      parts.push(line.substring(start, m.index));
      start = m.index + 1;
      m = re.exec(line);
    }
    parts.push(line.substring(start));
  }
  return parts;
}

/** 把一条 `name=value; Path=/; …` 记进罐子。 */
function putSetCookie(raw: string, host: string): void {
  const segs: string[] = raw.split(';');
  if (segs.length === 0) {
    return;
  }
  const head: string = segs[0].trim();
  const eq: number = head.indexOf('=');
  if (eq <= 0) {
    return;
  }
  const name: string = head.substring(0, eq).trim();
  const value: string = head.substring(eq + 1).trim();
  if (name.length === 0 || isAttr(name)) {
    return;
  }
  let domain: string = host;
  let hostOnly: boolean = true;
  let path: string = '';
  let expires: number = 0;
  for (let i = 1; i < segs.length; i++) {
    const s: string = segs[i].trim();
    const e: number = s.indexOf('=');
    if (e <= 0) {
      continue;
    }
    const k: string = s.substring(0, e).trim().toLowerCase();
    const v: string = s.substring(e + 1).trim();
    if (k === 'domain' && v.length > 0) {
      domain = v.replace(/^\./, '').toLowerCase();
      hostOnly = false;
    } else if (k === 'path' && v.length > 0) {
      path = v;
    } else if (k === 'max-age') {
      const n: number = parseInt(v, 10);
      if (!isNaN(n)) {
        expires = Math.floor(Date.now() / 1000) + n;
      }
    } else if (k === 'expires') {
      const t: number = Date.parse(v);
      if (!isNaN(t)) {
        expires = Math.floor(t / 1000);
      }
    }
  }

  // 同名同域的后写覆盖先写；`Max-Age<=0` 是「删掉这条」。
  const now: number = Math.floor(Date.now() / 1000);
  const keep: JarCookie[] = [];
  for (let i = 0; i < JAR.length; i++) {
    const c: JarCookie = JAR[i];
    const same: boolean = c.name === name && c.domain === domain;
    if (!same) {
      keep.push(c);
    }
  }
  JAR = keep;
  if (expires > 0 && expires <= now) {
    return;
  }
  JAR.push({
    name: name,
    value: value,
    domain: domain,
    hostOnly: hostOnly,
    path: path.length > 0 ? path : '/',
    expires: expires
  });
}

/** 发给某个地址的 `Cookie` 头。 */
function cookieHeader(url: string): string {
  const host: string = hostOf(url);
  const path: string = pathOf(url);
  const now: number = Math.floor(Date.now() / 1000);
  const parts: string[] = [];
  for (let i = 0; i < JAR.length; i++) {
    const c: JarCookie = JAR[i];
    if (c.expires > 0 && c.expires <= now) {
      continue;
    }
    if (!hostMatch(host, c)) {
      continue;
    }
    if (c.path !== '/' && !path.startsWith(c.path)) {
      continue;
    }
    parts.push(c.name + '=' + c.value);
  }
  return parts.join('; ');
}

function headerValue(rsp: http.HttpResponse, name: string): string {
  try {
    const h: Record<string, string> = rsp.header as Record<string, string>;
    const keys: string[] = Object.keys(h);
    for (let i = 0; i < keys.length; i++) {
      if (keys[i].toLowerCase() === name) {
        return String(h[keys[i]]);
      }
    }
  } catch (e) {
    return '';
  }
  return '';
}

/** 响应里的 cookie 全收进罐子。 */
function eatCookies(rsp: http.HttpResponse, url: string): void {
  const host: string = hostOf(url);
  const raws: string[] = [];
  // ① 专门的 `cookies` 字段（多条 set-cookie 合在一起）。优先用它：
  //    `header` 里同名响应头怎么合并，各版本行为不一致。
  try {
    const c: string = rsp.cookies;
    if (c !== undefined && c !== null && c.length > 0) {
      raws.push(c);
    }
  } catch (e) {
    hilog.warn(0x0000, TAG, 'cookies 字段读不到');
  }
  // ② 兜底：header 里的 set-cookie。两条都收，重复的会被覆盖，不会多出来。
  const h: string = headerValue(rsp, 'set-cookie');
  if (h.length > 0) {
    raws.push(h);
  }
  for (let i = 0; i < raws.length; i++) {
    const one: string[] = splitSetCookie(raws[i]);
    for (let j = 0; j < one.length; j++) {
      putSetCookie(one[j], host);
    }
  }
}

// ------------------------------------------------------------------ 回执

/** 发给 JS 的回执。`id` 是 JS 侧给的序号，认不出来就当没人等。 */
function finish(id: number, json: string): void {
  const c = CTL;
  if (c === null) {
    hilog.error(0x0000, TAG, '没有 Web 容器，回执丢掉（id=%{public}d）', id);
    return;
  }
  // 🔴 第二次 stringify 是给 JS 看的：第一次得到结果 JSON，
  //    第二次把它变成一个**字符串字面量**，嵌进表达式里。
  const call: string = 'window.__nativeDone(' + id + ',' + JSON.stringify(json) + ')';
  c.runJavaScript(call).catch((e: Error) => {
    hilog.warn(0x0000, TAG, '回执第一次没送到（%{public}s），再试一次', e.message);
    setTimeout(() => {
      c.runJavaScript(call).catch((e2: Error) => {
        hilog.error(0x0000, TAG, '回执送不到：%{public}s', e2.message);
      });
    }, 300);
  });
}

function fail(msg: string): string {
  const o: Record<string, Object> = {
    'status': 0,
    'body': '',
    'url': '',
    'date': 0,
    'error': msg
  };
  return JSON.stringify(o);
}

// ------------------------------------------------------------------ 请求

/** `{"k":"v"}` → 逐个设头。解析失败就当没传（同 Android 的处理）。 */
function applyHeaders(header: Record<string, string>, json: string): void {
  if (json === undefined || json.length === 0) {
    return;
  }
  try {
    const o: Record<string, string> = JSON.parse(json) as Record<string, string>;
    const keys: string[] = Object.keys(o);
    for (let i = 0; i < keys.length; i++) {
      const k: string = keys[i];
      if (k.length === 0) {
        continue;
      }
      if (k.toLowerCase() === 'content-length') {
        continue;
      }
      header[k] = String(o[k]);
    }
  } catch (e) {
    hilog.warn(0x0000, TAG, '请求头解析失败，按没有处理');
  }
}

// ------------------------------------------------------------------ 明文 HTTP

/**
 * 🔴🔴 为什么教务这条路要自己走 TCP（2026-11-14 第三次「还是完全不行」之后）：
 *
 *   `https` 的学习通、完美校园都通，只有教务连不上 —— 而教务是**唯一的 http**
 *   （实测 `https://jwglxt.zua.edu.cn:443` 直接连不上，学校没开 443）。
 *   HarmonyOS 默认禁明文，官方说法是配 `network_config.json` + module.json5 里的
 *   metadata。问题在于**meta 的 name 到底叫什么，七种写法都在流传**：
 *     network_security_config / networkSecurityConfig / ohos.network.config /
 *     ohos.net.network_config / ohos.net.network.security.config / network_config …
 *   我在 GitHub 上按 `$profile:network_config` 搜了 18 个真实工程，七种各有一堆，
 *   说明**大部分是抄错的**、抄了也不生效。我们两条都写了，真机上仍然被拦。
 *
 *   所以不再跟这套配置赌：明文拦截是 `@ohos.net.http` 这层（错误码 2300997
 *   `Cleartext traffic not permitted`）里的策略，**TCP socket 是字节流，不过那道闸**。
 *   这里就自己拼 HTTP/1.1 发出去。只做我们真正用到的那一小块：
 *   GET / POST、`Connection: close`、Content-Length 与 chunked 两种收法、
 *   按 Content-Type 里的 charset 解码。**不发 Accept-Encoding**，所以不用管 gzip。
 */

interface Shot {
  status: number;
  text: string;
  loc: string;
  date: string;
  /** 明文通道自己发的报文摘要（请求行 + 头名 + 长度），4xx 时进日志。
   *  只记结构不记值：Cookie 和令牌不能落到运行日志里。 */
  probe?: string;
}

/** 把错的原文摊开：`2300997 Cleartext traffic not permitted`。
 *  只进日志和诊断，不进用户面前那句话（见 native.js 那条注释）。 */
function errText(e: Error): string {
  const be = e as BusinessError;
  let code: number = 0;
  try {
    code = Number(be.code);
  } catch (x) {
    code = 0;
  }
  const msg: string = (be.message === undefined || be.message === null) ? '' : be.message;
  return code === 0 ? msg : (String(code) + ' ' + msg);
}

/** 系统 http 模块发一次。不跟跳转 —— 跳转由 doReq 统一处理。 */
async function httpOnce(m: string, url: string, header: Record<string, string>,
                        send: string): Promise<Shot> {
  const opt: http.HttpRequestOptions = {
    method: m === 'POST' ? http.RequestMethod.POST : http.RequestMethod.GET,
    header: header,
    connectTimeout: 15000,
    readTimeout: 30000,
    expectDataType: http.HttpDataType.STRING
  };
  if (send.length > 0) {
    opt.extraData = send;
  } else if (m === 'POST') {
    // 🔴 POST **没有 body 也必须报长度 0**（2026-11-21）。
    //    学校财务处前面那台 IIS 对「没有 Content-Length 也没有 chunked」的 POST
    //    直接回 411 Length Required，页面上就是「财务处这会儿没响应」。
    //    安卓的 OkHttp 会自动补这一行，所以只有鸿蒙版出问题 —— 别把它当成网络故障。
    //    两条路一起走：头里写死 0，同时给一个空 extraData，让底层也按「有 body」发。
    header['Content-Length'] = '0';
    opt.extraData = '';
  }
  const req = http.createHttp();
  try {
    const rsp: http.HttpResponse = await req.request(url, opt);
    eatCookies(rsp, url);
    const text: string = typeof rsp.result === 'string' ? rsp.result : '';
    return {
      status: Number(rsp.responseCode),
      text: text,
      loc: headerValue(rsp, 'location'),
      date: headerValue(rsp, 'date')
    };
  } finally {
    req.destroy();
  }
}

interface WireUrl {
  host: string;
  port: number;
  /** 请求行里那一段：`/path?query`。 */
  target: string;
}

function parseWireUrl(u: string): WireUrl {
  let rest: string = u;
  const at: number = rest.indexOf('://');
  if (at >= 0) {
    rest = rest.substring(at + 3);
  }
  let host: string = rest;
  let target: string = '/';
  const slash: number = rest.indexOf('/');
  if (slash >= 0) {
    host = rest.substring(0, slash);
    target = rest.substring(slash);
  }
  let port: number = 80;
  const colon: number = host.lastIndexOf(':');
  if (colon > 0) {
    const p: number = parseInt(host.substring(colon + 1), 10);
    if (!isNaN(p)) {
      port = p;
      host = host.substring(0, colon);
    }
  }
  if (host.length === 0) {
    throw new Error('地址看不懂：' + u);
  }
  return { host: host, port: port, target: target };
}

function concatBytes(parts: Uint8Array[], total: number): Uint8Array {
  const out: Uint8Array = new Uint8Array(total);
  let at: number = 0;
  for (let i = 0; i < parts.length; i++) {
    out.set(parts[i], at);
    at += parts[i].length;
  }
  return out;
}

/** 找 `\r\n\r\n`，返回头结束位置（含那四个字节）。找不到 −1。 */
function headEndAt(b: Uint8Array): number {
  for (let i = 3; i < b.length; i++) {
    if (b[i] === 10 && b[i - 1] === 13 && b[i - 2] === 10 && b[i - 3] === 13) {
      return i + 1;
    }
  }
  return -1;
}

function textOf(b: Uint8Array, charset: string): string {
  try {
    return util.TextDecoder.create(charset).decodeToString(b);
  } catch (e) {
    return util.TextDecoder.create('utf-8').decodeToString(b);
  }
}

interface HeadParts {
  status: number;
  charset: string;
  chunked: boolean;
  /** −1 = 没有 Content-Length（那就读到对端关连接）。 */
  length: number;
  loc: string;
  date: string;
  cookies: string[];
}

function parseHead(head: string): HeadParts {
  const lines: string[] = head.split('\r\n');
  let status: number = 0;
  if (lines.length > 0) {
    const seg: string[] = lines[0].split(' ');
    if (seg.length > 1) {
      const n: number = parseInt(seg[1], 10);
      if (!isNaN(n)) {
        status = n;
      }
    }
  }
  let charset: string = 'utf-8';
  let chunked: boolean = false;
  let length: number = -1;
  let loc: string = '';
  let date: string = '';
  const cookies: string[] = [];
  for (let i = 1; i < lines.length; i++) {
    const ln: string = lines[i];
    const c: number = ln.indexOf(':');
    if (c <= 0) {
      continue;
    }
    const k: string = ln.substring(0, c).trim().toLowerCase();
    const v: string = ln.substring(c + 1).trim();
    if (k === 'content-type') {
      const m = v.match(/charset=([^;]+)/i);
      if (m !== null) {
        charset = m[1].trim().toLowerCase();
      }
    } else if (k === 'transfer-encoding') {
      chunked = v.toLowerCase().indexOf('chunked') >= 0;
    } else if (k === 'content-length') {
      const n: number = parseInt(v, 10);
      if (!isNaN(n)) {
        length = n;
      }
    } else if (k === 'location') {
      loc = v;
    } else if (k === 'date') {
      date = v;
    } else if (k === 'set-cookie') {
      // 我们自己用 `Connection: close`，一个响应头一行，不用拆逗号。
      cookies.push(v);
    }
  }
  return {
    status: status, charset: charset, chunked: chunked, length: length,
    loc: loc, date: date, cookies: cookies
  };
}

function dechunk(b: Uint8Array): Uint8Array {
  const out: Uint8Array = new Uint8Array(b.length);
  let len: number = 0;
  let i: number = 0;
  while (i < b.length) {
    let eol: number = -1;
    for (let j = i; j + 1 < b.length; j++) {
      if (b[j] === 13 && b[j + 1] === 10) {
        eol = j;
        break;
      }
    }
    if (eol < 0) {
      break;
    }
    const spec: string = textOf(b.subarray(i, eol), 'utf-8').split(';')[0].trim();
    const n: number = parseInt(spec, 16);
    if (isNaN(n) || n <= 0) {
      break;
    }
    const from: number = eol + 2;
    const to: number = Math.min(from + n, b.length);
    for (let k = from; k < to; k++) {
      out[len] = b[k];
      len++;
    }
    i = to + 2;
  }
  return out.subarray(0, len);
}

/** chunked 编码**收完了没有**（看到长度 0 的那一块就算完）。
 *
 *  🔴 2026-11-21 用户反馈「鸿蒙端财务处打不开，没法查看宿舍电量」。
 *     查下来是这样：教务 `jwglxt` 回 `Content-Length`（实测 145 字节），
 *     财务处 `cwcfw` 回 `Transfer-Encoding: chunked`。而这里原来对 chunked
 *     一律返回 false，只能等对端关连接 —— 在鸿蒙上 close 落地时数据常常还没
 *     派发完（也可能压根不来），于是空着 body 去解析、报「响应没收全」，
 *     25 秒读超时也是同一条路。界面那句话是「财务处这会儿没响应」，
 *     看着像学校服务器的问题，其实是这边没认出结束块。
 *
 *  教务一直没事，正是因为它有长度、在 message 里当场就收工了。
 *  现在两种都认：有长度按长度，chunked 按结束块，谁也不等对方关连接。
 */
function chunkedDone(all: Uint8Array, he: number): boolean {
  let i: number = he;
  while (i < all.length) {
    let eol: number = -1;
    for (let j = i; j + 1 < all.length; j++) {
      if (all[j] === 13 && all[j + 1] === 10) {
        eol = j;
        break;
      }
    }
    // 长度行都没收全 —— 继续等。
    if (eol < 0) {
      return false;
    }
    const spec: string = textOf(all.subarray(i, eol), 'utf-8').split(';')[0].trim();
    const n: number = parseInt(spec, 16);
    if (isNaN(n)) {
      return false;
    }
    // 结束块。后面可能还有 trailer，不用等 —— body 到这里就完了。
    if (n === 0) {
      return true;
    }
    // 这一块的内容 + 结尾的 CRLF 都到齐了才往下走。
    const next: number = eol + 2 + n + 2;
    if (next > all.length) {
      return false;
    }
    i = next;
  }
  return false;
}

/** 把攒下来的字节解析成结果。**只解析一次**，收齐了再调。 */
function parseWire(all: Uint8Array, url: string): Shot {
  const he: number = headEndAt(all);
  if (he < 0) {
    throw new Error('响应没收全（没有响应头结尾）');
  }
  const h: HeadParts = parseHead(textOf(all.subarray(0, he), 'utf-8'));
  let body: Uint8Array = all.subarray(he);
  if (h.chunked) {
    body = dechunk(body);
  } else if (h.length >= 0 && body.length > h.length) {
    body = body.subarray(0, h.length);
  }
  const host: string = hostOf(url);
  for (let i = 0; i < h.cookies.length; i++) {
    putSetCookie(h.cookies[i], host);
  }
  return {
    status: h.status,
    text: textOf(body, h.charset),
    loc: h.loc,
    date: h.date
  };
}

async function wireOnce(m: string, url: string, header: Record<string, string>,
                        send: string): Promise<Shot> {
  const pu: WireUrl = parseWireUrl(url);
  // 空 body 不要过 `encodeInto('')`：鸿蒙这边它可能返回空值，
  // 后面取 `.length` 就抛异常，整条明文通道白费（错误还被 fallback 吃掉）。
  const body: Uint8Array = send.length > 0
    ? new util.TextEncoder('utf-8').encodeInto(send)
    : new Uint8Array(0);

  const lines: string[] = [];
  lines.push(m + ' ' + pu.target + ' HTTP/1.1');
  lines.push('Host: ' + pu.host);
  const ks: string[] = Object.keys(header);
  for (let i = 0; i < ks.length; i++) {
    const k: string = ks[i];
    const lk: string = k.toLowerCase();
    // 这几个我们自己写：Host 要带端口口径、长度按真实字节算、连接必须关。
    if (lk === 'host' || lk === 'connection' || lk === 'content-length') {
      continue;
    }
    lines.push(k + ': ' + header[k]);
  }
  lines.push('Content-Length: ' + body.length);
  lines.push('Connection: close');
  const headBytes: Uint8Array =
    new util.TextEncoder('utf-8').encodeInto(lines.join('\r\n') + '\r\n\r\n');
  const payload: Uint8Array = new Uint8Array(headBytes.length + body.length);
  payload.set(headBytes, 0);
  payload.set(body, headBytes.length);

  const sock: socket.TCPSocket = socket.constructTCPSocketInstance();
  return new Promise<Shot>((resolve, reject) => {
    const parts: Uint8Array[] = [];
    let total: number = 0;
    let done: boolean = false;
    let timer: number = -1;

    const settle = (err: string): void => {
      if (done) {
        return;
      }
      done = true;
      if (timer !== -1) {
        clearTimeout(timer);
      }
      sock.close().catch((e: Error) => {
        hilog.warn(0x0000, TAG, '关连接失败：%{public}s', e.message);
      });
      if (err.length > 0) {
        reject(new Error(err));
        return;
      }
      try {
        const shot: Shot = parseWire(concatBytes(parts, total), url);
        // 只留结构不留值：4xx 时这串会进运行日志，不能带 Cookie。
        shot.probe = m + ' ' + pu.target + ' | 头' + ks.join(',') + ' | CL=' + body.length;
        resolve(shot);
      } catch (e) {
        reject(new Error((e as Error).message));
      }
    };

    /** 收够了就收工，别等对端关连接（有些服务器关得慢）。 */
    const enough = (): boolean => {
      if (total === 0) {
        return false;
      }
      const all: Uint8Array = concatBytes(parts, total);
      const he: number = headEndAt(all);
      if (he < 0) {
        return false;
      }
      const h: HeadParts = parseHead(textOf(all.subarray(0, he), 'utf-8'));
      // 🔴 chunked 也要当场认出结束块（财务处就是这种），见 chunkedDone 的注释。
      //    只剩「没有长度、也不是 chunked」那种才真得等对方关连接。
      if (h.chunked) {
        return chunkedDone(all, he);
      }
      if (h.length < 0) {
        return false;
      }
      return all.length - he >= h.length;
    };

    sock.on('message', (info: socket.SocketMessageInfo) => {
      const b: Uint8Array = new Uint8Array(info.message);
      parts.push(b);
      total += b.length;
      if (enough()) {
        settle('');
      }
    });
    sock.on('close', () => {
      // 🔴 close 可能比最后一段 message 先到（鸿蒙的回调顺序不保证）。
      //    立刻解析会拿到空 body，报「响应没收全」—— 看着像服务器没回话。
      //    一拍之后再收工，让残着的数据先落地。
      if (total === 0) {
        setTimeout(() => settle(''), 120);
        return;
      }
      settle('');
    });
    sock.on('error', (e: BusinessError) => {
      // 🔴 数据已经收全了才断的，不算失败。财务处那种「发完就 RST」很常见
      //    （命令行直接打它也见过 `Connection was reset`），而安卓的栈是
      //    数据够了就正常返回。这边要是把 RST 当错误，前面收到的就白收了。
      if (enough()) {
        settle('');
        return;
      }
      settle(errText(e as Error));
    });
    // 财务处这个平台忙起来一发要 14~20 秒（native.js 里记过），25 秒切得太紧：
    // 差一点就超时的话，重试三次全是「没响应」，用户永远进不去。
    timer = setTimeout(() => {
      settle('读超时');
    }, 35000);

    sock.connect({ address: { address: pu.host, port: pu.port }, timeout: 15000 })
      .then((): void => {
        const opt: socket.TCPSendOptions = { data: payload.buffer as ArrayBuffer };
        sock.send(opt).catch((e: Error) => {
          settle('发不出去：' + errText(e));
        });
      })
      .catch((e: Error) => {
        settle('连接失败：' + errText(e));
      });
  });
}

/** 真正干活的那一段。**不碰 `this`**，见文件头。 */
async function doReq(method: string, path: string, body: string,
                     referer: string, headersJson: string): Promise<string> {
  const absolute: boolean =
    path !== undefined && (path.startsWith('http://') || path.startsWith('https://'));
  let url: string = absolute ? path : BASE + path;
  let m: string = (method === undefined || method.length === 0) ? 'GET' : method;
  // null 也要当空串：`null.length` 会直接抛，整条请求就死在函数开头。
  let send: string = (body === undefined || body === null) ? '' : body;
  /** 这一发走过的岔路（明文通道抛错退到系统通道之类），4xx 时带给界面记日志。 */
  let hint: string = '';

  const base: Record<string, string> = {
    'User-Agent': UA,
    'Accept-Language': 'zh-CN,zh;q=0.9',
    'Accept': 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8'
  };
  if (referer !== undefined && referer.length > 0) {
    const refAbs: boolean =
      referer.startsWith('http://') || referer.startsWith('https://');
    base['Referer'] = refAbs ? referer : BASE + referer;
  }
  applyHeaders(base, headersJson);
  if (send.length > 0 && base['Content-Type'] === undefined) {
    base['Content-Type'] = 'application/x-www-form-urlencoded';
  }

  let hops: number = 0;
  while (true) {
    const header: Record<string, string> = {};
    const bk: string[] = Object.keys(base);
    for (let i = 0; i < bk.length; i++) {
      header[bk[i]] = base[bk[i]];
    }
    const cookie: string = cookieHeader(url);
    if (cookie.length > 0) {
      header['Cookie'] = cookie;
    }

    // 🔴 `http://` 先走自己的 TCP 通道：明文拦截在 http 模块里，socket 不在那道闸下。
    //    它要是也失败（真的连不上），再退回系统模块碰一次运气，两条的原文都记着，
    //    这样「被拦」和「网络到不了」在日志里能分开。
    let shot: Shot;
    if (url.startsWith('http://')) {
      try {
        shot = await wireOnce(m, url, header, send);
      } catch (e1) {
        const w1: string = errText(e1 as Error);
        // 🔴 退到系统通道还能成功，所以这里不能只记在失败回执里 ——
        //    把原因挂到这发的 hint 上，界面 4xx 时会写进运行日志。
        //    （财务处 411 那次就是明文通道先抛、系统通道接手，一点痕迹都没留。）
        hint = '明文通道没用上（' + w1 + '），这次走的是系统通道';
        try {
          shot = await httpOnce(m, url, header, send);
        } catch (e2) {
          throw new Error('明文通道 ' + w1 + '；系统通道 ' + errText(e2 as Error));
        }
      }
    } else {
      shot = await httpOnce(m, url, header, send);
    }

    // 自己跟跳转：教务登录成功是 302 → homeExt，鸿蒙这边不保证会跟。
    if (shot.status >= 300 && shot.status < 400 && hops < 5 && shot.loc.length > 0) {
      url = absUrl(url, shot.loc);
      hops++;
      if (shot.status === 301 || shot.status === 302 || shot.status === 303) {
        m = 'GET';
        send = '';
      }
      continue;
    }

    const date: number = Date.parse(shot.date);
    const o: Record<string, Object> = {
      'status': shot.status,
      'body': shot.text,
      'url': url,
      'date': isNaN(date) ? 0 : Math.floor(date / 1000)
    };
    if (hint.length > 0) {
      o['hint'] = hint;
    } else if (shot.status >= 400 && shot.probe !== undefined && shot.probe.length > 0) {
      // 走的就是明文通道、却还是 4xx：把那一发长什么样也带上，省一轮装包。
      o['hint'] = '发出 ' + shot.probe;
    }
    return JSON.stringify(o);
  }
}

/** 一次请求的完整流程：发 → 回来把结果送给 JS。任何一步抛错都变成失败回执。 */
function start(id: number, method: string, path: string, body: string,
               referer: string, headersJson: string): void {
  doReq(method, path, body, referer, headersJson)
    .then((json: string) => finish(id, json))
    .catch((e: Error) => {
      // 带上原始 message：界面上「网络不通」和「权限被拦」得能分开，
      // 不然下一个人报上来还是同一句「登不上」。
      hilog.error(0x0000, TAG, '请求失败 %{public}s：%{public}s', path, e.message);
      finish(id, fail(e.message));
    });
}

// ------------------------------------------------------------------ 学习通密码

/** 学习通的密码加密：AES-128-CBC/PKCS7，**密钥和 IV 是同一个串**，
 *  结果 base64（不带换行）。和 Android 的 `CxNet.aesB64` 逐字对齐 ——
 *  差一个字服务端就判「密码不对」，而且它不会告诉你是加密错了。
 *  密钥是公开的（学习通网页版自己就把它写在 JS 里），不是秘密。 */
const CX_AES_KEY: string = 'u2oh6Vu^HWe4_AES';

function bytesOf(s: string): Uint8Array {
  return new util.TextEncoder('utf-8').encodeInto(s);
}

function cxAesB64(pwd: string): string {
  const k: Uint8Array = bytesOf(CX_AES_KEY);
  return b64Of(aesCbc(true, k, k, bytesOf(pwd)));
}

// ------------------------------------------------------------------ 凭据

interface Cred {
  u: string;
  p: string;
}

interface CxCookie {
  name: string;
  value: string;
  domain: string;
  path: string;
}

const K_CRED: string = 'cred';
const K_PORTAL: string = 'cred.portal';
const K_CXCOOKIE: string = 'cx.cookies';
const K_CXPWD: string = 'cx.pwd';
/** 完美校园那套状态（账号 / token / 设备列表）。安卓叫 saveWater/loadWater。 */
const K_WATER: string = 'water';
/** 财务处（校园统一支付平台）。**独立一格** —— 四套账号混一起必然串号。 */
const K_CW: string = 'cw';
/** 笑联洗衣：手机号 + 密码（0.56.0）。和上面几套都不是一个账号体系。 */
const K_XL: string = 'xl.pass';

/**
 * 用户选的外观档位（'auto' / 'dark' / 'light'）。
 *
 * 🔴 桥这侧只**记**，涂系统栏是 EntryAbility 的事（窗口在那儿）。
 *    两边共用一个模块级变量 + 一个回调：桥在 ArkWeb 的线程上被调，
 *    拿不到窗口，也不该去拿 —— 那会让桥依赖 UI。
 */
let THEME_PREF: string = 'auto';
let THEME_APPLY: ((pref: string) => void) | null = null;

/** EntryAbility 启动时注册；注册的当下就按当前档位涂一遍。 */
export function setThemeApplier(fn: (pref: string) => void): void {
  THEME_APPLY = fn;
  fn(THEME_PREF);
}

function credJson(u: string, p: string): string {
  const o: Cred = { u: u, p: p };
  return JSON.stringify(o);
}

function isCx(c: JarCookie): boolean {
  return c.domain === 'chaoxing.com' || c.domain.endsWith('.chaoxing.com');
}

function dropCx(): void {
  const keep: JarCookie[] = [];
  for (let i = 0; i < JAR.length; i++) {
    if (!isCx(JAR[i])) {
      keep.push(JAR[i]);
    }
  }
  JAR = keep;
}

function cxHasLoginNow(): boolean {
  const now: number = Math.floor(Date.now() / 1000);
  for (let i = 0; i < JAR.length; i++) {
    const c: JarCookie = JAR[i];
    if (!isCx(c)) {
      continue;
    }
    if (c.expires > 0 && c.expires <= now) {
      continue;
    }
    if (c.name === 'UID') {
      return true;
    }
  }
  return false;
}

/**
 * 注入到 `window.Android` 的那个对象。
 *
 * 方法体里**不许出现 `this`** —— 见文件头那段。要加方法，先看那条规矩。
 */
// ------------------------------------------------------------------ 本机占用

function filesDirOf(): string {
  const ctx = appContext();
  return (ctx === null || ctx.filesDir === undefined) ? '' : ctx.filesDir;
}

function cacheDirOf(): string {
  const ctx = appContext();
  return (ctx === null || ctx.cacheDir === undefined) ? '' : ctx.cacheDir;
}

/** 目录里所有文件加起来多大。`depth` 是往下走几层（防止软链绕圈）。
 *  数不出来就按 0 —— 这是给「清缓存」提示用的数，不该因为它抛错把整页弄挂。 */
function dirBytes(dir: string, depth: number): number {
  if (dir.length === 0 || depth < 0) {
    return 0;
  }
  let names: string[] = [];
  try {
    names = fs.listFileSync(dir);
  } catch (e) {
    return 0;
  }
  let total: number = 0;
  for (let i = 0; i < names.length; i++) {
    const p: string = dir + '/' + names[i];
    try {
      const st = fs.statSync(p);
      if (st.isDirectory()) {
        total += dirBytes(p, depth - 1);
      } else {
        total += st.size;
      }
    } catch (e) {
      // 某个文件读不到不影响别的
    }
  }
  return total;
}

// ------------------------------------------------------------------ 网页窗口
//
// 2026-11-21：鸿蒙也有 App 内网页了（`pages/WebPage.ets`，对位安卓的
// `WebActivity`）。之前外链一律 `openUrl` 交给系统浏览器，后果有三条，
// 用户报了两条：
//   ① 系统浏览器用**自己的**cookie 罐，读不到 App 里存的学校票 ⇒
//      「明明登录了门户，点开学校应用还要登录」；
//   ② 网页窗口里没法补 hash ⇒ 点请假、登完落在工作台（安卓 v60 修的就是它）；
//   ③ wiki 那条按域名掐 TLS 的问题，只能在我们自己的网络栈里绕。
//
// 🔴 两个罐子的方向要分清（和安卓一模一样）：
//    打开前：`webSeedCookies` 把本机罐（JAR）灌进网页罐；
//    每次加载完：`webReadBack` 把网页罐里这个站的 cookie 搬回本机罐 ——
//    网页里登的学工 / 教务，回来接着用接口拿数据，靠的就是这一趟。
//
// 搬的时候**不按目标域名筛**：门户那张票（CASTGC）在 `sfrz.zua.edu.cn`，
// 要用的应用在 `xssq.zua.edu.cn` —— 只搬同域等于白搬。每条 cookie 按
// **它自己的域**灌进网页罐，各归各位。

export interface WebParams {
  url: string;
  title: string;
  /** 要不要在落到登录页时提示「门户登录已过期」。公开页（公告、wiki）传 false。 */
  warn: boolean;
  /** 'eams' = 这个窗口是**为了登录教务**开的，认到首页就关窗并把结果带回去。 */
  goal: string;
}

/** 网页窗口用的 UA：和接口那套同一串（学校按 UA 分派手机版模板）。 */
export function webUserAgent(): string {
  return UA;
}

/** 本机罐里还没过期的 cookie。 */
function liveCookies(now: number): JarCookie[] {
  const out: JarCookie[] = [];
  for (let i = 0; i < JAR.length; i++) {
    const c: JarCookie = JAR[i];
    if (c.expires > 0 && c.expires <= now) {
      continue;
    }
    out.push(c);
  }
  return out;
}

/** 把本机罐全量灌进网页罐。返回灌进去几条（0 也不必报错：可能真的没登过）。 */
export function webSeedCookies(): number {
  const now: number = Math.floor(Date.now() / 1000);
  const list: JarCookie[] = liveCookies(now);
  let n: number = 0;
  for (let i = 0; i < list.length; i++) {
    const c: JarCookie = list[i];
    if (c.domain.length === 0) {
      continue;
    }
    // 每条挂到自己的域上。`hostOnly` 的不写 domain 属性，否则会变成
    // 「这个域及其子域」，把会话漏给别的站。
    let one: string = c.name + '=' + c.value;
    one += '; path=' + (c.path.length === 0 ? '/' : c.path);
    if (!c.hostOnly) {
      one += '; domain=' + c.domain;
    }
    one += '; Secure';
    try {
      // 🔴 configCookieSync 的第二个参数是**一条** Set-Cookie 原文，
      //    第一个参数只用来决定「挂在哪个域下」。
      webview.WebCookieManager.configCookieSync('https://' + c.domain + '/', one);
      n++;
    } catch (e) {
      const err = e as BusinessError;
      hilog.warn(0x0000, TAG, '灌一条 cookie 失败（%{public}s）：%{public}s',
        c.domain, err.message);
    }
  }
  hilog.info(0x0000, TAG, '网页窗口：灌进 %{public}d 条 cookie', n);
  return n;
}

/** "a=1; b=2; c=3" → 一条条塞进本机罐（同域同名覆盖）。返回条数。 */
function mergeCookieHeader(raw: string, host: string, path: string): number {
  if (raw === undefined || raw === null || raw.length === 0 || host.length === 0) {
    return 0;
  }
  const parts: string[] = raw.split(';');
  let n: number = 0;
  for (let i = 0; i < parts.length; i++) {
    const s: string = parts[i].trim();
    const eq: number = s.indexOf('=');
    if (eq <= 0) {
      continue;
    }
    const name: string = s.substring(0, eq).trim();
    // 🔴 值里可能有 '='（base64 常见），只按**第一个** '=' 切。
    const value: string = s.substring(eq + 1).trim();
    let hit: boolean = false;
    for (let j = 0; j < JAR.length; j++) {
      const c: JarCookie = JAR[j];
      if (c.name === name && c.domain === host && c.path === path) {
        c.value = value;
        hit = true;
        break;
      }
    }
    if (!hit) {
      JAR.push({
        name: name, value: value, domain: host, hostOnly: false,
        path: path, expires: 0
      });
    }
    n++;
  }
  return n;
}

/** 把网页罐里这个地址的 cookie 搬回本机罐。返回搬了几条。 */
export function webReadBack(url: string): number {
  const host: string = hostOf(url);
  if (host.length === 0) {
    return 0;
  }
  try {
    const raw: string = webview.WebCookieManager.fetchCookieSync(url);
    return mergeCookieHeader(raw, host, pathOf(url));
  } catch (e) {
    const err = e as BusinessError;
    hilog.warn(0x0000, TAG, '读网页 cookie 失败：%{public}s', err.message);
    return 0;
  }
}

/** 网页罐里某个地址的整串 cookie（`a=1; b=2`）。读不到回空串。 */
function webCookieString(url: string): string {
  if (url === undefined || url === null || url.length === 0) {
    return '';
  }
  try {
    return webview.WebCookieManager.fetchCookieSync(url);
  } catch (e) {
    const err = e as BusinessError;
    hilog.warn(0x0000, TAG, '读网页罐失败：%{public}s', err.message);
    return '';
  }
}

/** 开网页窗口。**不写 `this`** —— 这些方法都由 ArkWeb 从 JS 侧回调，
 *  谁也不知道调用时绑不绑 `this`（`req` 那一课上过一回）。 */
function openWebInApp(p: WebParams): string {
  try {
    router.pushUrl({ url: 'pages/WebPage', params: p });
    return '';
  } catch (e) {
    const err = e as BusinessError;
    hilog.error(0x0000, TAG, '开不了网页窗口：%{public}s', err.message);
    return 'fail: ' + err.message;
  }
}

/**
 * 往本机罐（JAR）里放一条 cookie。`putCookie` 和 `putWebCookie` 共用。
 *
 * 🔴 为什么不在类里放一个私有方法、两个调用它：`ReqBridge` 的方法体里
 *    **一个 `this` 都不许出现** —— ArkWeb 把方法当回调调时不保证绑 this，
 *    一旦用了 `this.xxx()` 就可能是 `undefined is not a function`，
 *    而且只在真机某些路径上炸（`check_hap` [D] 咬着这一条）。
 */
function jarPut(url: string, name: string, value: string,
                domain: string, path: string): string {
  if (name === undefined || name === null || name.length === 0
    || value === undefined || value === null) {
    return 'fail';
  }
  const host: string = (domain === undefined || domain === null || domain.length === 0)
    ? hostOf((url === undefined || url === null) ? '' : url)
    : domain.replace(/^\./, '').toLowerCase();
  if (host.length === 0) {
    return 'fail';
  }
  const p: string = (path === undefined || path === null || path.length === 0) ? '/' : path;
  for (let i = 0; i < JAR.length; i++) {
    const c: JarCookie = JAR[i];
    if (c.name === name && c.domain === host && c.path === p) {
      c.value = value;
      c.expires = 0;
      return 'ok';
    }
  }
  JAR.push({
    name: name, value: value, domain: host, hostOnly: false,
    path: p, expires: 0
  });
  return 'ok';
}

export class ReqBridge {
  // ---- 网络 ----

  /** native.js 老壳走这个（没有自定义头）。 */
  req(id: number, method: string, path: string, body: string, referer: string): void {
    start(id, method, path, body, referer, '');
  }

  req2(id: number, method: string, path: string, body: string,
       referer: string, headersJson: string): void {
    start(id, method, path, body, referer, headersJson);
  }

  // ---- 学习通 ----

  /** 密码加密。失败返回空串（JS 那边会如实说「加密失败」，不拿明文顶）。 */
  cxAes(pwd: string): string {
    try {
      return cxAesB64(pwd === undefined || pwd === null ? '' : pwd);
    } catch (e) {
      const err = e as Error;
      hilog.error(0x0000, TAG, '密码加密失败：%{public}s', err.message);
      return '';
    }
  }

  cxDumpCookies(): string {
    const out: CxCookie[] = [];
    for (let i = 0; i < JAR.length; i++) {
      const c: JarCookie = JAR[i];
      if (!isCx(c)) {
        continue;
      }
      out.push({
        name: c.name,
        value: c.value,
        domain: c.hostOnly ? c.domain : '.' + c.domain,
        path: c.path
      });
    }
    return JSON.stringify(out);
  }

  cxLoadCookies(json: string): number {
    try {
      const arr: CxCookie[] = JSON.parse(json) as CxCookie[];
      let n: number = 0;
      for (let i = 0; i < arr.length; i++) {
        const o: CxCookie = arr[i];
        if (o === null || o === undefined || o.name === undefined || o.name.length === 0) {
          continue;
        }
        const dom: string = (o.domain === undefined || o.domain.length === 0)
          ? 'chaoxing.com' : o.domain;
        JAR.push({
          name: o.name,
          value: o.value === undefined ? '' : o.value,
          domain: dom.replace(/^\./, '').toLowerCase(),
          hostOnly: !dom.startsWith('.'),
          path: (o.path === undefined || o.path.length === 0) ? '/' : o.path,
          expires: 0
        });
        n++;
      }
      return n;
    } catch (e) {
      hilog.warn(0x0000, TAG, 'cookie 还原失败');
      return 0;
    }
  }

  cxHasLogin(): boolean {
    return cxHasLoginNow();
  }

  /** 学习通 cookie 落盘（加密）。'' / 'soft' / 'fail: …' */
  cxSave(json: string): string {
    return sealPut(K_CXCOOKIE, json);
  }

  cxLoad(): string {
    return sealGet(K_CXCOOKIE);
  }

  cxClear(): void {
    rawDel(K_CXCOOKIE);
    dropCx();
  }

  cxClearCookies(): void {
    dropCx();
  }

  // ---- 教务 / 门户 / 学习通凭据 ----

  loadCred(): string {
    return sealGet(K_CRED);
  }

  /** '' = 存好了；'soft' = 存了但用的是本机密钥；'fail: …' = 没存上。 */
  saveCred(user: string, pass: string): string {
    return sealPut(K_CRED, credJson(user, pass));
  }

  credState(): string {
    return sealState(K_CRED);
  }

  clearCred(): void {
    rawDel(K_CRED);
  }

  loadPortalCred(): string {
    return sealGet(K_PORTAL);
  }

  savePortalCred(user: string, pass: string): string {
    return sealPut(K_PORTAL, credJson(user, pass));
  }

  portalCredState(): string {
    return sealState(K_PORTAL);
  }

  clearPortalCred(): void {
    rawDel(K_PORTAL);
  }

  loadCxPwd(): string {
    return sealGet(K_CXPWD);
  }

  saveCxPwd(user: string, pass: string): string {
    return sealPut(K_CXPWD, credJson(user, pass));
  }

  cxPwdState(): string {
    return sealState(K_CXPWD);
  }

  clearCxPwd(): void {
    rawDel(K_CXPWD);
  }

  // ---- 笑联洗衣账号（0.56.0，对位安卓 CredStore.saveXlPwd…）----
  //
  // 🔴 这四条缺了的症状不是「洗衣页打不开」，而是**每次进去都要重输手机号
  //    和密码**：页面判 `typeof Android.loadXlPwd === 'function'` 判不到
  //    就退回「不记住」，不报错。所以宁可给，也别让它悄悄降级。

  loadXlPwd(): string {
    return sealGet(K_XL);
  }

  /** '' = 存好了；'soft' = 存了但用的是本机密钥；'fail: …' = 没存上。 */
  saveXlPwd(user: string, pass: string): string {
    return sealPut(K_XL, credJson(user, pass));
  }

  xlPwdState(): string {
    return sealState(K_XL);
  }

  clearXlPwd(): void {
    rawDel(K_XL);
  }

  // ---- cookie 维护 ----

  /** 罐子里某个名字的值（门户拿 `Authorization` 用）。 */
  cookie(url: string, name: string): string {
    const u: string = (url === undefined || url === null) ? '' : url;
    const host: string = hostOf(u);
    const path: string = pathOf(u);
    const now: number = Math.floor(Date.now() / 1000);
    for (let i = 0; i < JAR.length; i++) {
      const c: JarCookie = JAR[i];
      if (c.name !== name) {
        continue;
      }
      if (c.expires > 0 && c.expires <= now) {
        continue;
      }
      if (!hostMatch(host, c)) {
        continue;
      }
      if (c.path !== '/' && !path.startsWith(c.path)) {
        continue;
      }
      return c.value;
    }
    return '';
  }

  clearCookies(): boolean {
    JAR = [];
    return true;
  }

  /** 只清某个域名（含其子域）的 cookie。解绑门户别把教务会话一起清了。 */
  clearCookiesFor(host: string): boolean {
    const h: string = (host === undefined ? '' : host).replace(/^\./, '').toLowerCase();
    if (h.length === 0) {
      return false;
    }
    const keep: JarCookie[] = [];
    for (let i = 0; i < JAR.length; i++) {
      const c: JarCookie = JAR[i];
      const hit: boolean =
        c.domain === h || c.domain.endsWith('.' + h) || h.endsWith('.' + c.domain);
      if (!hit) {
        keep.push(c);
      }
    }
    JAR = keep;
    return true;
  }

  // ---- 完美校园（饮水）的账号存盘 ----
  //
  // 🔴 2026-11-14 用户截图报的「此版本不记住登录（需 0.24.0 以上）」就是这里漏了：
  //    完美校园那边**登录其实成功了**（拿到 token 了），紧接着要 `Android.saveWater`
  //    把状态存下来 —— 桥里没有这个方法，`wSave` 返回 'none'，于是抛出那句
  //    「此版本不记住登录」。屏幕上看像是「没登上」，实际是「存不下」。
  //    安卓那边一模一样的坑（NativeBridge 里那段注释），这里又踩了一次 ——
  //    说明「方法名单写两遍必然漏一处」这条规矩得靠判据守，不能靠记性。
  //
  //    存的是整段 JSON（账号、token、设备列表、上次同步时间），加密复用 Store，
  //    和账号密码同一套，不另抄一份。

  /** 空串 = 存好了；'soft' = 存了但用的是本机密钥（界面要能如实说）；其余是原因。 */
  saveWater(json: string): string {
    try {
      return sealPut(K_WATER, json === undefined || json === null ? '{}' : json);
    } catch (e) {
      return 'fail: ' + (e as Error).message;
    }
  }

  /** 取回 JSON。解不开返回空串（当作没登录），不把异常抛给 JS。 */
  loadWater(): string {
    try {
      return sealGet(K_WATER);
    } catch (e) {
      return '';
    }
  }

  /** "none" 没存过 / "ok" 存着且解得开 / "broken" 存着但解不开。 */
  waterState(): string {
    try {
      return sealState(K_WATER);
    } catch (e) {
      return 'none';
    }
  }

  clearWater(): void {
    rawDel(K_WATER);
  }

  // ---- 财务处（校园统一支付平台）----
  // 和完美校园同一个形状：整段 JSON 进、整段 JSON 出，加密复用 Store。
  // 存学号 + 密码 + 上次欠费快照 + 选过的房间。密码必须留：会话是 ASP.NET 的，
  // 二十分钟不动就过期，只存 cookie 等于每次打开都要重输。

  /** 空串 = 存好了；'soft' = 存了但用的是本机密钥；其余是原因。 */
  saveCw(json: string): string {
    try {
      return sealPut(K_CW, json === undefined || json === null ? '{}' : json);
    } catch (e) {
      return 'fail: ' + (e as Error).message;
    }
  }

  loadCw(): string {
    try {
      return sealGet(K_CW);
    } catch (e) {
      return '';
    }
  }

  /** "none" 没存过 / "ok" 存着且解得开 / "broken" 存着但解不开。 */
  cwState(): string {
    try {
      return sealState(K_CW);
    } catch (e) {
      return 'none';
    }
  }

  clearCw(): void {
    rawDel(K_CW);
  }

  // ---- 系统能力 ----

  /** 本机占用。给「清除本机缓存」那张卡用；数不出来就回 `{}`，
   *  界面那边 `storageUsage()` 会当成「没有这个能力」，不显示数字（和网页版一样）。 */
  storageInfo(): string {
    try {
      const info: Record<string, number> = {
        'apk': 0,
        'cache': dirBytes(cacheDirOf(), 3),
        'webview': 0,
        'data': dirBytes(filesDirOf(), 3),
        'total': 0,
        'free': 0
      };
      info['total'] = info['data'];
      return JSON.stringify(info);
    } catch (e) {
      return '{}';
    }
  }

  // ---- App 内网页（2026-11-21，对位安卓的 WebActivity）----

  /** 老签名（对齐安卓）：默认按「这个地址要登录」处理。
   *
   *  🔴 这里**不能**写 `return this.openWebEx(...)`：这个方法由 ArkWeb
   *     从 JS 回调进来，`this` 不保证绑得上（`req` 那一课上过一回，
   *     表现是所有请求永远不回来）。所以宁可把两句校验抄一遍。 */
  openWeb(url: string, title: string): string {
    const u: string = (url === undefined || url === null) ? '' : url.trim();
    if (u.length === 0) {
      return 'fail: 没有地址';
    }
    if (!(u.startsWith('http://') || u.startsWith('https://'))) {
      return 'fail: 不是 http/https';
    }
    const p: WebParams = {
      url: u,
      title: (title === undefined || title === null) ? '' : title,
      warn: true,
      goal: ''
    };
    return openWebInApp(p);
  }

  /**
   * 在 App 里打开一个外链。返回 `''` = 窗口已经拉起来了；其余是起不来的原因。
   *
   * `warn = false` 用于**公开页**（公告、郑航百科）：那些页没有门户票也能看，
   * 拿「登录已过期」去提示它们是**假消息** —— 用户会以为看个公告还得重连门户。
   */
  openWebEx(url: string, title: string, warn: boolean): string {
    const u: string = (url === undefined || url === null) ? '' : url.trim();
    if (u.length === 0) {
      return 'fail: 没有地址';
    }
    if (!(u.startsWith('http://') || u.startsWith('https://'))) {
      return 'fail: 不是 http/https';
    }
    const p: WebParams = {
      url: u,
      title: (title === undefined || title === null) ? '' : title,
      warn: warn === true,
      goal: ''
    };
    return openWebInApp(p);
  }

  /**
   * 打开学校网页登录页，**等它回结果**（安卓见 NativeBridge.openWebLogin）。
   *
   * 这条路不是给「密码输错」准备的 —— 密码错在网页里同样登不上。它救的是
   * 学校那条接口走不通（要验证码、被风控、接口改版）的时候。
   *
   * 结果怎么回来：窗口认到教务首页（`homeExt`）就记一笔、自己关掉；
   * 主界面 `Index.ets` 的 `onPageShow` 看见这一笔，调 `window.__eamsWeb(1)`
   * 让页面带着现成的会话接着同步（安卓走的是 `startActivityForResult`）。
   */
  openWebLogin(url: string, title: string): string {
    const u: string = (url === undefined || url === null) ? '' : url.trim();
    if (u.length === 0) {
      return '没有地址';
    }
    if (!(u.startsWith('http://') || u.startsWith('https://'))) {
      return '不是 http/https';
    }
    const p: WebParams = {
      url: u,
      title: (title === undefined || title === null) ? '' : title,
      warn: false,
      goal: 'eams'
    };
    return openWebInApp(p);
  }

  /** 往本机罐里放一条 cookie（学校网页免密靠它）。路由/接口两边都能用上：
   *  接口读 JAR，网页窗口打开前 `webSeedCookies` 会把 JAR 灌进网页罐。 */
  putCookie(url: string, name: string, value: string,
    domain: string, path: string): string {
    return jarPut(url, name, value, domain, path);
  }

  /**
   * 往**网页罐**里写一条 cookie（0.57.1，场馆预约）。
   *
   * 和上面那个 `putCookie` 的区别只在语义：那个是「本机罐里存一张身份证，
   * 打开网页时顺带灌进去」，这个是「马上要开这个站，先把这张 cookie 放好」。
   * 鸿蒙这边两者落到同一个 JAR —— `webSeedCookies()` 在开窗之前会把 JAR
   * 整个灌进网页罐，写进 JAR 就等于写进网页罐。
   *
   * 单独留一个方法是为了三端同名：安卓和 iOS 的 `putCookie` 都是给 https 的
   * CAS 票据定制的（强制 Secure），明文 http 的站点用不了，那边必须分开。
   */
  putWebCookie(url: string, name: string, value: string): string {
    if (url === undefined || url === null || url.length === 0
      || name === undefined || name === null || name.length === 0
      || value === undefined || value === null) {
      return 'fail';
    }
    return jarPut(url, name, value, '', '/');
  }

  /** 网页罐里某个域下某个 cookie 的值。读不到回空串。 */
  webCookie(url: string, name: string): string {
    if (name === undefined || name === null || name.length === 0) {
      return '';
    }
    const all: string = webCookieString(url);
    if (all.length === 0) {
      return '';
    }
    const parts: string[] = all.split(';');
    for (let i = 0; i < parts.length; i++) {
      const s: string = parts[i].trim();
      const eq: number = s.indexOf('=');
      if (eq <= 0) {
        continue;
      }
      if (name === s.substring(0, eq).trim()) {
        return s.substring(eq + 1).trim();
      }
    }
    return '';
  }

  /** 网页罐里某个地址的整串 cookie（MOOC 的 rpc 接口要原样带一串）。 */
  webCookieAll(url: string): string {
    return webCookieString(url);
  }

  /** 网页罐里名字以 `prefix` 开头的 cookie 值，一行一个。
   *  CAS 那张票的名字是服务端实现细节（`CASTGC` / `CASTGC2` / 带后缀），
   *  所以这里按前缀取，不写死一个名字。 */
  webCookieLike(url: string, prefix: string): string {
    const all: string = webCookieString(url);
    if (all.length === 0) {
      return '';
    }
    const pre: string = (prefix === undefined || prefix === null) ? '' : prefix;
    const out: string[] = [];
    const parts: string[] = all.split(';');
    for (let i = 0; i < parts.length; i++) {
      const s: string = parts[i].trim();
      const eq: number = s.indexOf('=');
      if (eq <= 0) {
        continue;
      }
      if (!s.substring(0, eq).trim().startsWith(pre)) {
        continue;
      }
      out.push(s.substring(eq + 1).trim());
    }
    return out.join('\n');
  }

  /** 清网页的资源缓存（HTTP Cache）。**不动** cookie 和 localStorage ——
   *  课表和登录态在那儿，清缓存不该逼人重新绑定（和安卓 clearWebCache 同口径）。 */
  clearWebCache(): void {
    const c = CTL;
    if (c === null) {
      return;
    }
    try {
      c.removeCache(true);
    } catch (e) {
      const err = e as BusinessError;
      hilog.warn(0x0000, TAG, '清网页缓存失败：%{public}s', err.message);
    }
  }

  /** 清掉学工那家的旧票根（换票前）。只认 `xssq.zua.edu.cn` 这一家，
   *  不误伤 sfrz / rhmh。返回清了几条。 */
  schoolClearCookies(): number {
    const keep: JarCookie[] = [];
    let n: number = 0;
    for (let i = 0; i < JAR.length; i++) {
      const c: JarCookie = JAR[i];
      if (c.domain.endsWith('xssq.zua.edu.cn')) {
        n++;
      } else {
        keep.push(c);
      }
    }
    JAR = keep;
    return n;
  }

  /** 把网页里登上的学习通会话搬回本机罐（扫描在**下结论之前**调一次）。
   *
   *  为什么不能只在离开网页那一刻搬：用户可能压根没打开过网页，
   *  或者那次页面结束事件没来 —— 罐子里就一直是过期的那份，
   *  而 UID 还在 ⇒ 一秒内判成「过期」。返回搬回来几条。 */
  cxSyncWeb(): number {
    const urls: string[] = [
      'https://www.chaoxing.com',
      'https://i.chaoxing.com',
      'https://passport2.chaoxing.com'
    ];
    let n: number = 0;
    for (let i = 0; i < urls.length; i++) {
      n += webReadBack(urls[i]);
    }
    return n;
  }

  /** 交给系统浏览器（App 里点下载链接要用）。 */
  openUrl(url: string): void {
    const ctx = appContext();
    if (ctx === null || url === undefined || url === null || url.length === 0) {
      return;
    }
    try {
      const want: Want = {
        action: 'ohos.want.action.viewData',
        entities: ['entity.system.browsable'],
        uri: url
      };
      ctx.startAbility(want).catch((e: Error) => {
        hilog.error(0x0000, TAG, '打不开浏览器：%{public}s', e.message);
      });
    } catch (e) {
      const err = e as Error;
      hilog.error(0x0000, TAG, '打不开浏览器：%{public}s', err.message);
    }
  }

  // ---- 主题 / 支付（0.56.0 同步） ----

  /** 这个壳是鸿蒙（2026-11-30）。
   *
   *  为什么需要这一句：三个壳共用 `mobile/web` **一份**界面，而「沉浸光感」
   *  只给鸿蒙做（用户 2026-11-30 定：其他端不用动）。平台认不出来 ——
   *  本文件的 `UA` 是**故意**伪装成安卓 Chrome 的（学校站点按 UA 放行），
   *  `window.Android` 两边也同名。只能由壳自己答一句。
   *
   *  安卓的 `NativeBridge` 和 iOS 的 Shim 都没有这个方法，页面是
   *  `typeof window.Android.shell === 'function'` 判过才用的 —— 判不到就
   *  **整块不做**（不是「做了再降级」）。
   *
   *  🔴 它不是能力查询，是身份：别让它返回别的值，也别拿它当开关去关
   *     别的功能（那些有各自的方法）。 */
  shell(): string {
    return 'harmony';
  }

  /** 系统现在是深色吗（对位安卓 `NativeBridge.dark`）。
   *
   *  🔴 只答**系统**，不掺用户选的那一档：app.js 的 applyTheme 里
   *     'dark' / 'light' 是显式档，根本不问这一条；问到这里的只有 'auto'。
   *     把档位混进来，「跟随系统」就会在系统换色之后不跟了。 */
  dark(): boolean {
    const ctx = appContext();
    if (ctx === null) {
      return false;
    }
    try {
      return ctx.config.colorMode === ConfigurationConstant.ColorMode.COLOR_MODE_DARK;
    } catch (e) {
      return false;
    }
  }

  /** 用户选了哪一档外观。传的是**档位**（auto / dark / light），不是算好的黑白：
   *  auto 档要由系统换主题时自己重算，传死值就再也跟不上。
   *
   *  🔴 桥这侧只记，涂系统栏交给 EntryAbility（窗口在那边）。 */
  barsTheme(pref: string): void {
    const p: string = (pref === undefined || pref === null) ? 'auto' : String(pref);
    THEME_PREF = (p === 'dark' || p === 'light') ? p : 'auto';
    const fn: ((pref: string) => void) | null = THEME_APPLY;
    if (fn === null) {
      return;
    }
    try {
      fn(THEME_PREF);
    } catch (e) {
      hilog.warn(0x0000, TAG, '系统栏没跟着换');
    }
  }

  /** 把支付宝的 orderInfo 递给收银台（对位安卓 `NativeBridge.payAlipay`）。
   *
   *  返回 true = 已经发起；false = 发不出去（没装支付宝 / 参数是空的）。
   *  🔴 和安卓同一个口径：单子是服务端建的，钱一分没动。返回 false 时
   *     页面写的是「单子还在，去手机上付」，不是「充值失败」。
   *  ⚠️ 鸿蒙的 startAbility 是异步的（Promise），同步这侧只能确认参数合法；
   *     真失败会在 catch 里留一条日志，页面那边仍显示「已打开支付宝」。
   *     这一点比安卓弱，但比「什么都不做」强。 */
  payAlipay(orderInfo: string): boolean {
    const s: string = (orderInfo === undefined || orderInfo === null)
      ? '' : String(orderInfo).trim();
    if (s.length === 0) {
      return false;
    }
    const ctx = appContext();
    if (ctx === null) {
      return false;
    }
    // 和安卓 Uri.encode 同一个口径：值里只留字母数字，其余全部转义。
    // 少转义一个 & 就会被当成参数分隔符，orderInfo 直接被截断。
    const uri: string = 'alipays://platformapi/startapp?appId=20000125&orderSuffix='
      + encodeURIComponent(s);
    try {
      const want: Want = {
        action: 'ohos.want.action.viewData',
        entities: ['entity.system.browsable'],
        uri: uri
      };
      ctx.startAbility(want).catch((e: BusinessError) => {
        hilog.error(0x0000, TAG, '支付宝没起来：%{public}s', e.message);
      });
      return true;
    } catch (e) {
      const err = e as Error;
      hilog.error(0x0000, TAG, '支付宝没起来：%{public}s', err.message);
      return false;
    }
  }

  /** 权限自查（通知 / 精确定时 / 省电白名单 / 后台任务）。
   *
   *  鸿蒙这边还没做（安卓见 NativeBridge.permState）。
   *  🔴 回**空串**，不能回 `{}`：app.js 的 permState() 解析不出对象就返回 null，
   *     权限那一行整块不出现；回空对象会让页面写「四项全没开」—— 那是假话，
   *     而这正是本项目最不能犯的错（没读到 ≠ 没有）。 */
  permState(): string {
    return '';
  }

  /** 跳到能改这一项的系统页（安卓见 NativeBridge.permOpen）。
   *  鸿蒙这边没做；返回一句能看懂的话 —— 用户点下去总得有个回话。 */
  permOpen(what: string): string {
    return '这个版本打不开系统设置';
  }
}
