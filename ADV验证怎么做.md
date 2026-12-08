# ADV 开发者验证：怎么把「未验证」这层提示去掉

> ✅ **2026-11-23 21:27:18 已通过**（vivo 应用验证，签名描述「航院通」，绑定 1 个包名
> `com.hobson.hangyuantong`，状态「已通过」）。四家互认，小米/OPPO/荣耀不用重复做。
> 下面留作记录与重做参考。

> 内部操作手册。**不含密钥**，密码在 `mobile/android/build_apk.py` 的 `KS_PASS`
> （或环境变量 `HYT_KS_PASS`）。

## 为什么必须做

2026-11-09 晚，移动智能终端生态联盟（原金标联盟）公告：OPPO、vivo、小米、荣耀四家
在中国大陆上线 **ADV（Android 侧载应用开发者身份验证）**，四家结果互认。

- 2026-10-21 小米率先上线验证功能
- 2026-10-31 小米在侧载安装环节正式启用校验
- 2026-11-09 四家联合上线

**所以「最近很多人更新时突然装不上」不是我们改坏了，是这波上线。**
vivo 提示「缺乏开发者证书」、小米提示「开发者未验证」，都是这一条。

ADV 校验的是「这个包由谁签名」，不做病毒扫描。四家公告原文：
「『已认证』不代表绝对安全，『未验证』也不等同于恶意软件」——
它只是把来源不明的包挡在门外，我们的包正好属于「不明」。

## 这件事不需要什么

| 以为需要 | 实际 |
| --- | --- |
| App 备案号 | **不需要**。ADV 和备案是两套独立机制 |
| 软著 | 不需要 |
| 上架应用商店 | 不需要（上架过的由平台自动提交验证，我们没上架才要手动做） |
| 服务器搬回境内 | 不需要 |
| 企业营业执照 | 不需要，**vivo 文档写明「支持企业认证和个人认证」** |

个人认证走身份证 + 人脸，和注册普通开发者账号是一回事。

## 需要准备什么

1. 身份证（个人认证）
2. 现有签名：`_lab/out/keystore/hangyuantong.keystore`，别名 `hangyuantong`
3. 包名：`com.hobson.hangyuantong`
4. 一张**用同一把签名签过的空包**

第 4 项是关键：vivo 要的是「签名空包」——它不管包里有什么，只验证
**这把签名是不是你的**。所以拿厂商提供的空壳，用我们的 keystore 重新签一遍上传。

## 步骤

1. 注册 `https://dev.vivo.com.cn`（小米 `https://dev.mi.com`、OPPO、荣耀任选一家，
   四家互认，**做一次就行**）
2. 账号认证 → 选**个人认证** → 身份证正反面 + 人脸
3. 管理中心 → **应用验证** → 右上角「前往验证」
4. 填签名描述：`航院通`（只用于后台展示）
5. 上传签名空包（见下一节）
6. 包名绑定：应用名 `航院通`，包名 `com.hobson.hangyuantong`
7. 提交 → 页面显示「验证成功」即完成

同一把签名可以绑多个包名；以后要换包名，回来加一条就行。

## 签名空包（已经做好了）

`mobile/android/dist/hangyuantong-sign-blank.apk`（8.5 KB），用现有 keystore 签的，
指纹与正式包完全一致 —— **验证时直接传这个文件，不用自己动手**。

🔴 **空包自己的包名必须是 `com.vivo.unsign`**。vivo 会逐字校验：

> 您上传的签名包名必须同所下载的空包包名 com.vivo.unsign 一致

第一次按主包名 `com.hobson.hangyuantong` 造，被原样打回。**这里有两个包名，别混：**

| 包名 | 指哪个 | 填什么 |
| --- | --- | --- |
| 空包的包名 | 你上传的那个壳 | `com.vivo.unsign`（厂商规定，不能改） |
| 待绑定的包名 | 页面上「包名关联」那一栏 | `com.hobson.hangyuantong` |

版本迭代不用重做：只要 keystore 没换，它一直有效。只有换签名才需要重签。

要重做的话，工具链都在 `_lab/out/` 下，和打正式包是同一套。先写一个只有包名的 manifest：

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.vivo.unsign"
    android:versionCode="1"
    android:versionName="1.0" />
```

```bash
SDK=_lab/out/sdk
JAVA=$SDK/zulu17.60.17-ca-jdk17.0.16-win_x64/bin/java.exe
ZIPALIGN=$SDK/android-14/zipalign.exe
APKSIGNER=$SDK/android-14/lib/apksigner.jar
KS=_lab/out/keystore/hangyuantong.keystore

# 1. 生成空包（只含一个二进制 manifest，635 字节）
"$SDK/android-14/aapt2.exe" link -o 空包.apk -I "$SDK/android-13/android.jar" \
  --manifest AndroidManifest.xml

# 2. 对齐
"$ZIPALIGN" -f -p 4 空包.apk 空包-aligned.apk

# 3. 用我们的签名签（密码见 build_apk.py 的 KS_PASS）
"$JAVA" -jar "$APKSIGNER" sign \
  --ks "$KS" --ks-key-alias hangyuantong \
  --ks-pass pass:<KS_PASS> \
  --out 航院通-签名空包.apk 空包-aligned.apk

# 4. 两个都要核对
"$SDK/android-14/aapt2.exe" dump packagename 航院通-签名空包.apk   # 必须是 com.vivo.unsign
"$JAVA" -jar "$APKSIGNER" verify --print-certs 航院通-签名空包.apk
```

如果改用官方下载的空包，记得先删掉它自带的签名，否则会变成双签名：

```bash
zip -d 官方空包.apk 'META-INF/*.SF' 'META-INF/*.RSA' 'META-INF/*.DSA' 'META-INF/*.MF'
```

期望输出：

```
Signer #1 certificate DN: CN=HangYuanTong, OU=Mobile, O=Hobson, L=Zhengzhou, ST=Henan, C=CN
Signer #1 certificate SHA-256 digest: 69f7d4dfed082e684c82ccc3d3498813959110f1145dff571eec278ce29b697e
```

**指纹对不上就别提交** —— 说明用的不是现在这个 keystore，
绑错了以后所有版本都会被判「未验证」。

## 做完之后的变化

| 变化 | 说明 |
| --- | --- |
| 四家的安装器不再弹「未验证 / 缺乏开发者证书」 | 这是主要目的 |
| ICP 备案提示还在 | 那是另一层，ADV 管不了 |
| 「涉诈软件」红框可能还在 | 如果包已经被打进厂商风险库，要走单独的误报申诉（vivo `dev.vivo.com.cn/appAppeal/create`，3 个工作日回邮件） |
| 签名不能换 | 换了要重新绑，换之前的所有版本会重新变成「未验证」 |

## 两个别搞混的入口

- **ADV 应用验证** → `管理中心 → 应用验证`：证明「这个包是我签的」，常态化，一次做完长期有效
- **安装器申诉** → `dev.vivo.com.cn/appAppeal/create`：针对**已经出现**的红框/禁止安装，
  传 APK、自动识别包名签名、3 个工作日邮件回复

先做 ADV，再做申诉 —— 申诉时如果系统已经认得出我们的签名，说服力高得多。

## 附：安装器申诉的说明（可直接粘）

`https://dev.vivo.com.cn/appAppeal/create`，传 APK 后页面上填：

```
应用名称：航院通
包名：com.hobson.hangyuantong
申诉类型：安装器提示「涉诈软件 / 禁止安装」

说明：
本应用是郑州航空工业管理学院在校学生开发的校园工具，用于查看课表、成绩、
考试安排，以及按时提醒上课。不收费、无广告、无会员、无任何付费或借贷功能，
不收集与功能无关的个人信息，安装包由固定密钥签名
（证书 SHA-256：69f7d4dfed082e684c82ccc3d3498813959110f1145dff571eec278ce29b697e），
并已在 vivo 开放平台完成 ADV 开发者验证。

近期有用户在 vivo 安装器遇到「涉诈软件」提示而无法完成更新。经自查，
应用内不含诱导付费、贷款、博彩、刷单、虚拟货币等功能，未接入任何广告或
第三方统计 SDK。请求复核并解除该提示。
```

要准备的附件（有多少给多少，没有也能提交）：

- 安装包本身（页面自动识别包名与签名）
- 软件著作权登记证书 —— 还没办，办了以后补
- 源码仓库地址（开源可查）
- 应用权限清单截图（「应用信息 → 权限」，11 条，全是网络/相机/定位/NFC/通知）

