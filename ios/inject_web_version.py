# -*- coding: utf-8 -*-
"""把 mobile/ios/version.json 的版本写进 iOS 包里的那份 app.js。

为什么需要这一步：Codemagic 只做 `cp -R mobile/web .../web`，而
`mobile/web/app.js` 里的渠道是 beta、code 是安卓测试版的号。直接编出来的
iOS 包会出现「Info.plist 是 0.61.0、App 里显示 0.61.0 v3、更新检查却拿
安卓的 code 去比」—— 用户明明装了新版，还会反复看到「发现新版本」。

用法（工作区根目录）：
    python mobile/ios/inject_web_version.py
    python mobile/ios/inject_web_version.py --web <某个 web 目录>

脚本只改**传进来的那份副本**，不动 mobile/web/app.js。
"""
import argparse
import io
import json
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_WEB = os.path.join(HERE, "app", "HangYuanTong", "web")
VERSION = os.path.join(HERE, "version.json")


def inject(web_dir, version, code):
    js = os.path.join(web_dir, "app.js")
    if not os.path.exists(js):
        raise SystemExit("找不到 %s —— 先把 mobile/web 拷进 iOS 工程" % js)
    s = io.open(js, encoding="utf-8").read()
    subs = [
        (r"^const APP_VERSION = '[^']+';",
         "const APP_VERSION = '%s';" % version),
        (r"^const APP_CODE = \d+;", "const APP_CODE = %d;" % code),
        (r"^const APP_CHANNEL = '[a-z]+';", "const APP_CHANNEL = 'stable';"),
        (r"^const APP_BETA_SEQ = \d+;", "const APP_BETA_SEQ = 0;"),
    ]
    for pat, rep in subs:
        s, n = re.subn(pat, rep, s, count=1, flags=re.M)
        if n != 1:
            raise SystemExit("改 iOS 版本失败：%r 没命中（app.js 常量写法变了？）" % pat)
    io.open(js, "w", encoding="utf-8", newline="").write(s)
    return js


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--web", default=DEFAULT_WEB)
    args = ap.parse_args()
    d = json.load(io.open(VERSION, encoding="utf-8"))
    ver = str(d.get("version") or "").strip()
    build = int(d.get("build") or 0)
    if not ver or build <= 0:
        raise SystemExit("mobile/ios/version.json 的 version/build 不合法：%r / %r"
                         % (ver, build))
    js = inject(args.web, ver, build)
    print("iOS 网页版本已写成 %s / %d：%s" % (ver, build, js))


if __name__ == "__main__":
    main()
