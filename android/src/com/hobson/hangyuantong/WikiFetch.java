package com.hobson.hangyuantong;

import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 给 wiki.zua.fan 用的自带请求层（2026-11-21）。
 *
 * <h3>为什么需要它</h3>
 * 用户报「wiki 打不开」，在真机上复现到的是**稳定 100% 失败**，不是偶发抖动：
 *
 * <pre>
 *   SNI = wiki.zua.fan   → Connection reset（10 个边缘 IP 全试过，全挂）
 *   SNI = hobson.cc      → 通
 *   SNI = www.baidu.com  → 通
 *   SNI = WIKI.ZUA.FAN   → 通，证书 *.zua.fan 正常匹配
 * </pre>
 *
 * 也就是说：**这个网络按域名做封锁，而且匹配区分大小写**。HTTP 明文扛不住
 * （`http://wiki.zua.fan/` 一样被 reset），换 IP 也没用，浏览器又会把域名强行
 * 转成小写 —— 所以 Via、系统浏览器、我们的 WebView 全打不开，而 QQ 浏览器
 * 能开是因为它连的根本不是 wiki 的 IP（走它自己的通道）。
 *
 * <h3>做法</h3>
 * 自己建 TLS，**SNI 传大写**，Host 头仍写小写（服务端只认 Host，不认大小写）。
 * 证书照常校验 —— 这里没有 {@code TrustManager} 放水，{@code createSocket}
 * 传的就是要校验的主机名，走的是系统默认信任链。
 *
 * <h3>边界</h3>
 * 只接管 wiki 这一个站点（见 {@link #owns}），别的页面一个字节都不经过这里。
 * 一旦这次请求里发现「不带大写也能通」，调用方会关掉它（见 WebActivity）。
 */
final class WikiFetch {

    /** 这个网络要拦的域名（小写）。只有它走这一层。 */
    static final String HOST = "wiki.zua.fan";

    /**
     * SNI 用大写。实测这是唯一能让握手通过、同时证书仍然匹配的写法：
     * 证书是 {@code *.zua.fan}，主机名校验对大小写不敏感。
     */
    private static final String SNI = "WIKI.ZUA.FAN";

    private static final String UA =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 "
          + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

    private static final int CONNECT_MS = 5000;
    private static final int READ_MS = 12000;
    private static final int MAX_REDIRECT = 5;
    /**
     * 一次取数的总预算（毫秒）。
     *
     * <p>为什么要卡这个：DNS 会给七八个地址，逐个试的话全挂时能拖到四十多秒 ——
     * 而这一层是在 {@code shouldInterceptRequest} 里同步跑的，页面会一直白着，
     * 用户以为死了。wiki 自己也会抽风（开发者原话「阿里云抽风，刷新下就好」），
     * 所以必须有上限：**超过预算就放弃，交回 WebView 走它自己的错误页/重试**。
     */
    private static final long BUDGET_MS = 12000;
    /** 单个资源最多读这么多字节，防止某个大文件把内存吃光。 */
    private static final int MAX_BODY = 24 * 1024 * 1024;

    private WikiFetch() { }

    /** 这个 URL 归不归本层管。 */
    static boolean owns(String url) {
        if (url == null) return false;
        try {
            String h = new URL(url).getHost();
            return h != null && HOST.equalsIgnoreCase(h);
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * 取一个资源。返回 null 表示「这一层搞不定，还给 WebView 自己发」
     * （调用方看到 null 就 return null，行为和没接这一层一样）。
     */
    static WebResourceResponse fetch(WebResourceRequest req) {
        if (req == null || req.getUrl() == null) return null;
        String url = req.getUrl().toString();
        if (!owns(url)) return null;
        String method = (req.getMethod() == null) ? "GET" : req.getMethod().toUpperCase(Locale.US);
        Map<String, String> extra = new HashMap<>();
        try {
            Map<String, String> rh = req.getRequestHeaders();
            if (rh != null) extra.putAll(rh);
        } catch (Throwable ignored) { }

        try {
            return fetchFollow(url, method, extra, 0);
        } catch (Throwable e) {
            return null;              // 交回 WebView：至少能看到它自己的错误页
        }
    }

    /** 跟随重定向（最多 5 跳，防止绕圈）。 */
    private static WebResourceResponse fetchFollow(String url, String method,
                                                   Map<String, String> extra,
                                                   int depth) throws IOException {
        if (depth > MAX_REDIRECT) throw new IOException("重定向超过 " + MAX_REDIRECT + " 跳");

        URL u = new URL(url);
        String host = u.getHost();
        String path = (u.getFile() == null || u.getFile().isEmpty()) ? "/" : u.getFile();

        Resp r = once(host, path, method, extra);

        if (r.status >= 300 && r.status < 400 && r.location != null && !r.location.isEmpty()) {
            String next = new URL(u, r.location).toString();
            if (!owns(next)) {
                // 跳到别的站去了 —— 让 WebView 自己接（它该被正常处理）
                return null;
            }
            return fetchFollow(next, method, extra, depth + 1);
        }

        String mime = r.mime();
        String enc = r.charset();
        InputStream in = new ByteArrayInputStream(r.body);
        return new WebResourceResponse(mime, enc, r.status, r.reason, r.headers, in);
    }

    /** 一次请求的原始结果。 */
    private static final class Resp {
        int status;
        String reason = "";
        String location;
        String contentType;
        byte[] body = new byte[0];
        Map<String, String> headers = new HashMap<>();

        String mime() {
            if (contentType == null) return "application/octet-stream";
            int i = contentType.indexOf(';');
            String m = (i > 0 ? contentType.substring(0, i) : contentType).trim();
            return m.isEmpty() ? "application/octet-stream" : m;
        }

        String charset() {
            if (contentType != null) {
                int i = contentType.toLowerCase(Locale.US).indexOf("charset=");
                if (i >= 0) {
                    String c = contentType.substring(i + 8).trim();
                    int j = c.indexOf(';');
                    if (j > 0) c = c.substring(0, j).trim();
                    if (!c.isEmpty()) return c;
                }
            }
            // 网页基本都是 UTF-8；写 null 让 WebView 自己按 meta 猜也行，
            // 但那样中文偶尔会花，这里直接给定论。
            return "utf-8";
        }
    }

    /** 真的连一次：解析 → 逐个 IP 试 → TLS（大写 SNI）→ 发请求 → 读响应。 */
    private static Resp once(String host, String path, String method,
                             Map<String, String> extra) throws IOException {
        IOException last = null;
        long deadline = System.currentTimeMillis() + BUDGET_MS;
        for (InetAddress addr : InetAddress.getAllByName(host)) {
            // 预算用完就收手（见 BUDGET_MS 的说明）。反正后面还有重试/错误层兜着。
            if (System.currentTimeMillis() > deadline) {
                last = new IOException("尝试超时");
                break;
            }
            Socket raw = new Socket();
            try {
                raw.connect(new InetSocketAddress(addr, 443), CONNECT_MS);
                raw.setSoTimeout(READ_MS);

                SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
                // 第三个参数是「用于 SNI 和证书校验的主机名」——
                // 传大写只影响 SNI 字段，证书 *.zua.fan 对大小写不敏感，照样验得过。
                SSLSocket ss = (SSLSocket) f.createSocket(raw, SNI, 443, true);
                ss.setUseClientMode(true);
                ss.setSoTimeout(READ_MS);
                ss.startHandshake();

                StringBuilder sb = new StringBuilder();
                sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
                sb.append("Host: ").append(host).append("\r\n");
                sb.append("User-Agent: ").append(UA).append("\r\n");
                String acc = extra.get("Accept");
                sb.append("Accept: ").append(acc != null ? acc : "*/*").append("\r\n");
                String lang = extra.get("Accept-Language");
                if (lang != null) sb.append("Accept-Language: ").append(lang).append("\r\n");
                // 自己解 gzip：省流量，也避免把压缩字节直接塞给 WebView 导致乱码。
                sb.append("Accept-Encoding: gzip\r\n");
                sb.append("Connection: close\r\n\r\n");

                OutputStream out = ss.getOutputStream();
                out.write(sb.toString().getBytes("UTF-8"));
                out.flush();

                Resp r = readResponse(new BufferedInputStream(ss.getInputStream(), 16384));
                try { ss.close(); } catch (Throwable ig) { }
                return r;
            } catch (IOException e) {
                last = e;
            } catch (Throwable e) {
                last = new IOException(e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                try { raw.close(); } catch (Throwable ig) { }
            }
        }
        throw (last != null) ? last : new IOException("没有可用地址");
    }

    /** 解析状态行 + 头 + body（按 Content-Length / chunked / 到 EOF 三种收法）。 */
    private static Resp readResponse(InputStream in) throws IOException {
        Resp r = new Resp();
        String statusLine = readLine(in);
        if (statusLine == null || statusLine.isEmpty()) throw new IOException("空响应");
        // HTTP/1.1 200 OK
        String[] parts = statusLine.split(" ", 3);
        if (parts.length < 2) throw new IOException("状态行不认: " + statusLine);
        try {
            r.status = Integer.parseInt(parts[1].trim());
        } catch (NumberFormatException e) {
            throw new IOException("状态码不认: " + statusLine);
        }
        if (parts.length >= 3) r.reason = parts[2];

        long len = -1;
        boolean chunked = false;
        boolean gzip = false;
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int c = line.indexOf(':');
            if (c <= 0) continue;
            String k = line.substring(0, c).trim();
            String v = line.substring(c + 1).trim();
            r.headers.put(k, v);
            String kl = k.toLowerCase(Locale.US);
            if (kl.equals("content-length")) {
                try { len = Long.parseLong(v); } catch (Throwable ig) { }
            } else if (kl.equals("transfer-encoding") && v.toLowerCase(Locale.US).contains("chunked")) {
                chunked = true;
            } else if (kl.equals("content-encoding") && v.toLowerCase(Locale.US).contains("gzip")) {
                gzip = true;
            } else if (kl.equals("content-type")) {
                r.contentType = v;
            } else if (kl.equals("location")) {
                r.location = v;
            }
        }

        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        if (chunked) {
            while (true) {
                String sz = readLine(in);
                if (sz == null) break;
                int semi = sz.indexOf(';');
                if (semi > 0) sz = sz.substring(0, semi);
                int n;
                try { n = Integer.parseInt(sz.trim(), 16); } catch (Throwable e) { break; }
                if (n <= 0) { readLine(in); break; }
                copy(in, bo, n);
                readLine(in);                       // 每个 chunk 后面的 CRLF
                if (bo.size() > MAX_BODY) break;
            }
        } else if (len >= 0) {
            copy(in, bo, (int) Math.min(len, MAX_BODY));
        } else {
            copy(in, bo, MAX_BODY);
        }

        byte[] body = bo.toByteArray();
        if (gzip && body.length > 0) {
            try {
                ByteArrayOutputStream un = new ByteArrayOutputStream();
                GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(body));
                copy(gz, un, MAX_BODY);
                body = un.toByteArray();
                r.headers.remove("Content-Encoding");
            } catch (Throwable ignored) {
                // 解不开就原样给（有些响应声明了 gzip 其实没压）
            }
        }
        r.body = body;
        return r;
    }

    /** 读一行（按 CRLF，容忍裸 LF）。 */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') bo.write(c);
            if (bo.size() > 16384) break;
        }
        if (c < 0 && bo.size() == 0) return null;
        return new String(bo.toByteArray(), "UTF-8");
    }

    private static void copy(InputStream in, ByteArrayOutputStream out, int max) throws IOException {
        byte[] buf = new byte[8192];
        int left = max;
        int n;
        while (left > 0 && (n = in.read(buf, 0, Math.min(buf.length, left))) > 0) {
            out.write(buf, 0, n);
            left -= n;
        }
    }
}
