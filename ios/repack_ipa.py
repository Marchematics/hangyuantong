# -*- coding: utf-8 -*-
"""在没有 macOS 的机器上，把新版网页装回已有的未签名 iOS IPA。

🔴 这不是「重新编译 iOS 壳」。二进制（HangYuanTong）和 Swift 桥保持
   Codemagic 上次编出来的那一份，只替换 Payload/HangYuanTong.app/web/、
   改 Info.plist 的版本号。因为产物本来就是**未签名** IPA、由用户用
   SideStore / 自己的 Apple ID 重签，所以替换网页层后重新签名即可。

做法：逐条拷原 zip 的条目（保留可执行位），只换 web/ 和 Info.plist，
     不先解压再压 —— Windows 解压会丢掉 unix 权限，装上去就打不开。

用法（工作区根目录）：
    python mobile/ios/repack_ipa.py
    python mobile/ios/repack_ipa.py --src <旧 ipa> --out <新 ipa>
"""
import argparse
import hashlib
import io
import json
import os
import plistlib
import re
import shutil
import sys
import time
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
MOB = os.path.dirname(HERE)
WEB = os.path.join(MOB, "web")
VERSION = os.path.join(HERE, "version.json")
DEFAULT_SRC = os.path.join(MOB, "..", "site_static", "iosapp", "dl",
                           "hangyuantong-ios.ipa")
DEFAULT_SRC = os.path.abspath(DEFAULT_SRC)
ARCHIVE = os.path.join(MOB, "..", "..", "04_归档", "hangyuantong-ios")
SKIP = {"stats.js", "stats.css"}
APP = "Payload/HangYuanTong.app/"


def sha256_of(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def web_files(ver, build):
    out = {}
    for name in os.listdir(WEB):
        p = os.path.join(WEB, name)
        if not os.path.isfile(p) or name in SKIP:
            continue
        data = open(p, "rb").read()
        if name == "app.js":
            # 和 inject_web_version.py 同一套替换：包里必须写 iOS 自己的
            # 版本号，不能把安卓测试版的 0.61.0/399 带进去。
            s = data.decode("utf-8")
            for pat, rep in (
                (r"^const APP_VERSION = '[^']+';", "const APP_VERSION = '%s';" % ver),
                (r"^const APP_CODE = \d+;", "const APP_CODE = %d;" % build),
                (r"^const APP_CHANNEL = '[a-z]+';", "const APP_CHANNEL = 'stable';"),
                (r"^const APP_BETA_SEQ = \d+;", "const APP_BETA_SEQ = 0;"),
            ):
                s, n = re.subn(pat, rep, s, count=1, flags=re.M)
                if n != 1:
                    raise SystemExit("改 iOS app.js 失败：%r 没命中" % pat)
            data = s.encode("utf-8")
        if name == "index.html":
            s = io.open(p, encoding="utf-8").read()
            s = re.sub(r"<!-- @stats -->.*?<!-- /@stats -->", "", s, flags=re.S)
            data = s.encode("utf-8")
        out[name] = data
    return out


def zipinfo(name, mode=0o100644):
    zi = zipfile.ZipInfo(name, date_time=time.localtime()[:6])
    zi.compress_type = zipfile.ZIP_DEFLATED
    zi.external_attr = (mode & 0xFFFF) << 16
    return zi


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", default=DEFAULT_SRC)
    ap.add_argument("--out", default=DEFAULT_SRC)
    ap.add_argument("--no-archive", action="store_true")
    args = ap.parse_args()
    src = os.path.abspath(args.src)
    out = os.path.abspath(args.out)
    if not os.path.exists(src):
        raise SystemExit("找不到源 IPA：%s" % src)

    d = json.load(io.open(VERSION, encoding="utf-8"))
    ver = str(d.get("version") or "").strip()
    build = int(d.get("build") or 0)
    if not ver or build <= 0:
        raise SystemExit("version.json 的 version/build 不合法")

    if not args.no_archive:
        os.makedirs(ARCHIVE, exist_ok=True)
        try:
            with zipfile.ZipFile(src) as z:
                old = plistlib.loads(z.read(APP + "Info.plist"))
            oldv = str(old.get("CFBundleShortVersionString") or "old")
            oldb = old.get("CFBundleVersion") or "0"
            # 同一个版本重打（只换网页）不再归档，免得把中间产物也塞进归档。
            if oldv != ver or str(oldb) != str(build):
                dst = os.path.join(ARCHIVE, "hangyuantong-ios-%s-%s.ipa" % (oldv, oldb))
                if not os.path.exists(dst):
                    shutil.copy2(src, dst)
                    print("旧包已归档：%s" % dst)
        except Exception as e:
            print("  [!!] 归档旧包失败（不影响重打）：%s" % e)

    tmp = out + ".tmp"
    files = web_files(ver, build)
    with zipfile.ZipFile(src) as zin, zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            name = item.filename
            if name.startswith(APP + "web/") or name == APP + "Info.plist":
                continue
            if name.startswith(APP + "_CodeSignature/"):
                continue
            zout.writestr(item, zin.read(name))

        # Info.plist：把版本号改成 version.json 的那一组，其余保持。
        info = plistlib.loads(zin.read(APP + "Info.plist"))
        info["CFBundleShortVersionString"] = ver
        info["CFBundleVersion"] = str(build)
        blob = plistlib.dumps(info, fmt=plistlib.FMT_BINARY)
        zout.writestr(zipinfo(APP + "Info.plist"), blob)

        for name in sorted(files):
            zout.writestr(zipinfo(APP + "web/" + name), files[name])

    os.replace(tmp, out)
    size = os.path.getsize(out)
    sha = sha256_of(out)
    print("重打完成：%s" % out)
    print("  版本 %s（build %d）· %d 字节 · %s" % (ver, build, size, sha))
    print("  网页文件 %d 个；二进制和 Swift 桥未改，仍由 SideStore 重签" % len(files))

    # 顺手更新站点 iOS 清单（唯一版本源仍是 mobile/ios/version.json）
    man_path = os.path.join(MOB, "..", "site_static", "iosapp", "build.json")
    man_path = os.path.abspath(man_path)
    man = {
        "version": ver,
        "build": build,
        "code": build,
        "date": time.strftime("%Y-%m-%d"),
        "size": size,
        "sha256": sha,
        "file": "dl/hangyuantong-ios.ipa",
        "page": "https://hobson.cc/iosapp/",
        "notes": d.get("notes") or [],
    }
    io.open(man_path, "w", encoding="utf-8", newline="\n").write(
        json.dumps(man, ensure_ascii=False, indent=2) + "\n")
    print("已更新 %s" % man_path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
