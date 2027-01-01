# AI 智能试衣台（广告机开源版）

一套可直接落地的**商场/步行街 AI 智能试衣广告机**全栈方案：

- **Android 广告机 APK**（`com.xingxing.tryon`，Kotlin，无第三方依赖）：竖屏落地大屏，前置摄像头识别人脸 → 多模态画像 → 匹配商品 → 云端 AI 试穿出图 → 二维码扫码保存；带远程更新、远程运维、远程实时画面与试穿图回传。
- **独立后端**（`server/server.py`，Python 3 标准库单文件）：商家后台、管理员审核台、广告机运维后台、AI 试穿/生图/对话任务队列、远程更新服务。
- **三个独立 Web 后台**：商家入驻/上架后台 `merchant.html`、管理员审核台 `admin-merchants.html`、广告机运维后台 `kiosk-admin.html`。
- **每个部署者都是自己的独立后台**：首次运行自动生成随机分享码、设备令牌、发布令牌与管理员初始密码；所有数据都在本机 `server/kiosk/` 与 `server/data/`；三个后台页面不内置任何默认站点或分享码。
- **所有模型接口统一走 [new.aiwyq.bond](https://new.aiwyq.bond) 预留接口**（OpenAI 兼容 `/v1/chat/completions`、`/v1/images/generations`）：使用前请先到 new.aiwyq.bond 注册并创建 API Key，未配置时所有调用都会明确报错提示，不会回退到任何其他渠道。

---

## 一、目录结构

```
ai-tryon-kiosk/
├── apk/
│   └── AI-Tryon-Kiosk-v3.12.1-oss.apk     # 已构建并签名的广告机 APK（Android 4.4 ~ 14 全版本适配）
├── server/
│   ├── server.py                          # 单文件独立后端（无第三方依赖）
│   ├── merchant.html                      # 商家独立后台（入驻 / 上架 / 装修）
│   ├── admin-merchants.html               # 管理员审核台
│   ├── kiosk-admin.html                   # 广告机远程运维后台
│   ├── INTERFACES.md                      # 接口与部署说明（必读）
│   └── floorplan.png                      # 商家后台选铺位用的平面图（可替换成自己的）
├── android/
│   ├── app/src/main/...                   # APK 源码（Kotlin + 离线前端页面）
│   ├── kotlindeps/                        # Kotlin 1.9.24 编译器（离线构建用）
│   ├── build.py                           # 一键构建脚本（不需要 Gradle）
│   └── kiosk-oss-release.jks              # 开源版签名证书（口令 tryon123456，别名 kiosk）
├── LICENSE                                 # MIT
└── .gitignore
```

---

## 二、快速开始

### 1. 部署你的独立后台

需要 Python 3.8+，无任何第三方依赖：

```bash
cd server
python server.py                     # 默认监听 0.0.0.0:3000，可设环境变量 PORT
```

首次启动会在 `server/` 下生成只属于你的 `config.json`，终端会打印：

- 管理员后台：`http://<你的地址>:3000/merchant.html?sharecode=<你的分享码>`
- 审核页：`http://<你的地址>:3000/admin-merchants.html?sharecode=<你的分享码>`
- 广告机后台：`http://<你的地址>:3000/kiosk-admin.html?sharecode=<你的分享码>`
- 管理员账号 `admin`，初始密码在 `config.json` → `merchant_admin.password`

### 2. 配置 new.aiwyq.bond 的 API Key

1. 打开 https://new.aiwyq.bond 注册账号并登录；
2. 在控制台创建 API Key（令牌）；
3. 写入 `server/config.json`：

```json
{
  "aiwyq_base": "https://new.aiwyq.bond/v1",
  "aiwyq_api_key": "你的 API Key"
}
```

（也可用环境变量 `AIWYQ_API_KEY` 覆盖。）重启服务后访问 `GET /api/diag?sharecode=<你的分享码>`，看到 `"api_key_configured": true` 且 `models_probe.ok` 为 true 即接入成功。

- 对话/视觉接口：`/v1/chat/completions`
- 生图接口：`/v1/images/generations`
- **模型 ID 只保存在数据文件里**：默认模型名放在 `server/models.json`（纯数据文件，不参与页面展示与接口自检输出），首次启动会自动写入你的 `server/config.json` 的 `model` / `chat_model` / `fallback_model` / `video_model` 字段；也可以用 `GET /api/config?sharecode=<你的分享码>` 或登录 new.aiwyq.bond 控制台查看当前可用模型 ID，直接改 `config.json` 即可切换，无需改代码。源码、页面、日志和文档里都不出现具体模型名。
- 未配置 Key 或 Key 无效时，试衣/生图会直接提示“尚未配置 new.aiwyq.bond API Key：请先到 https://new.aiwyq.bond 注册账号并创建 API Key…”。

### 3. 安装并配置广告机 APK

把 `apk/AI-Tryon-Kiosk-v3.12.1-oss.apk` 装到广告机/平板上。**首次启动**会弹出「连接你自己的独立后台」：

| 输入项 | 填写内容 |
|---|---|
| 服务器地址 | 你的后台地址，如 `http://192.168.1.10:3000` 或 `https://tryon.example.com`（末尾不要 `/`） |
| 分享码 sharecode | `server/config.json` 里的 `share_code` |
| 设备令牌 kiosk_token | `server/config.json` 里的 `kiosk_token`（远程更新 / 远程运维用；不填则仅本地试衣出图可用） |
| 商家后台地址 | 可选，二维码默认跳转地址（默认用服务器根地址） |

保存后 APK 自动刷新并连接你的后台。之后修改配置的两种方式：

- 在页面上**连点顶部标题栏 5 次**呼出「广告机设置」面板，填写服务器地址 / 分享码 / 设备令牌后点「保存并重新连接」；
- 在任意界面**长按屏幕**，打开原生设置弹窗。

### 4. 三套独立后台

| 入口 | 用途 | 登录 |
|---|---|---|
| `merchant.html?sharecode=...` | 商家注册入驻、上传资质、上架商品、AI 生成形象图 | 商家自己的账号密码（注册后需管理员审核通过） |
| `admin-merchants.html?sharecode=...` | 管理员审核商家、查看资质、开关资质要求、改密码 | `config.json` 中 `merchant_admin` |
| `kiosk-admin.html?sharecode=...` | 广告机远程运维：设备在线状态、远程重启/更新/开摄像头、远程试穿图 | 同上（管理员 token） |

> 每个部署实例的 `config.json`、`kiosk/` 数据目录、`data/` 结果目录和随机分享码 / 令牌 / 管理员密码都各不相同，彼此完全隔离；页面与 APK 也都不内置任何默认站点或分享码。

---

## 三、安卓全版本适配（Android 4.4 ~ Android 14）

`minSdkVersion 19`、`targetSdkVersion 34`（versionCode 57 / versionName 3.12.1-oss），针对各版本差异做了处理：

| 适配点 | 处理方式 |
|---|---|
| Android 6.0+ 运行时权限 | 首次启动申请 `CAMERA` / `RECORD_AUDIO`，拒绝后再次触发会重新申请；语音按钮单独校验录音权限 |
| Android 7.0+ 明文 HTTP | `android:usesCleartextTraffic="true"`，支持 `http://` 自建服务 |
| Android 8.0+ 安装未知来源应用 | 声明 `REQUEST_INSTALL_PACKAGES`；远程更新无 root 时检查 `canRequestPackageInstalls()` 并跳转授权页 |
| Android 9+ 旧根证书 / 自签证书 | `Tls.kt` 在系统信任库失败时附加 `assets/cloud-ca.pem` 信任锚；同时支持纯 HTTP 部署 |
| Android 12+ PendingIntent | 看门狗闹钟等全部显式指定 `FLAG_IMMUTABLE`（API 23+） |
| Android 12+ 组件导出 | `MainActivity`、`BootReceiver` 显式 `exported="true"`，`WatchdogReceiver` 显式 `exported="false"` |
| Android 13+ 动态广播接收器 | 安装结果广播使用 `RECEIVER_NOT_EXPORTED` 标志注册 |
| Android 14 (targetSdk 34) 兼容 | 不依赖后台启动限制外的隐式广播；相机/录音/安装权限全走官方运行时流程 |
| Android 5.0+ 无 root 自动更新 | 优先 root 静默安装；无 root 设备自动改用 `PackageInstaller` 会话安装（系统弹确认框），安装完成后自动重启应用 |
| Android 4.4 (API 19/20) | 无 `PackageInstaller` 会话，回退 `ACTION_VIEW` 调系统安装器；旧 WebView 不支持 `URLSearchParams`，前端统一用正则解析 `location.search`；`evaluateJavascript` 不可用时回退 `loadUrl("javascript:...")` |
| 分辨率/比例 | 使用 `WebView` 全屏 + `useWideViewPort`/`loadWithOverviewMode`，竖屏 9:16 ~ 16:9 均可铺满；摄像头按 1280×720 → 960×720 → 640×480 依次降级 |

---

## 四、重新构建 APK

只需要 JDK（17 推荐）+ Android SDK（`platforms/android-34` 或 35，`build-tools` 34/35/36 任一）+ 仓库里的 `android/kotlindeps/`，**不需要 Gradle**：

```bash
export ANDROID_HOME=...        # 或 Windows 下默认 %LOCALAPPDATA%\Android\Sdk
python android/build.py
```

流程：`aapt2 compile → aapt2 link → kotlinc(K2JVMCompiler 1.9.24) → d8 → 打包资源+classes.dex+assets → zipalign → apksigner(v1+v2+v3)`，产物输出到 `apk/AI-Tryon-Kiosk-v3.12.1-oss.apk`。

- 签名证书 `android/kiosk-oss-release.jks`（别名 `kiosk`，口令 `tryon123456`），开源版刻意公开，方便任何人基于它升级安装；正式商用请替换为你自己的 keystore（设置环境变量 `KS_PASS` 可用自定义口令，但需自行生成证书）。
- 页面资源在 `android/app/src/main/assets/www/index.html`，修改后重新执行 `build.py` 即可。

---

## 五、远程更新与运维

1. 用签到工具或 `curl` 把你的新 APK 发布到后台：

```bash
# 先把你构建好的 APK 做 base64（Linux/macOS: base64 -w0 apk/xxx.apk > apk.b64；Windows: certutil -encode）
python - <<'PY'
import base64, json, urllib.request
apk = open("apk/AI-Tryon-Kiosk-v3.12.1-oss.apk", "rb").read()
body = {
    "versionCode": 57,
    "versionName": "3.12.1-oss",
    "changelog": "更新说明",
    "force": False,
    "release_token": "<config.json 里的 kiosk_release_token>",
    "apk_b64": base64.b64encode(apk).decode(),
}
req = urllib.request.Request("http://<你的地址>:3000/app/release?sharecode=<share_code>",
                             data=json.dumps(body).encode(), headers={"Content-Type": "application/json"})
print(urllib.request.urlopen(req, timeout=60).read().decode())
PY
```

（`/app/release` 需要 `release_token`（或请求头 `X-Kiosk-Release`）等于 `config.json` 的 `kiosk_release_token`；`md5` 字段可选，填了会校验；详见 `server/INTERFACES.md`。）

2. 广告机启动 3 秒后自动检查 `/app/version`，发现新版本自动断点续传下载、校验 MD5、安装并重启；`kiosk-admin.html` 里也可以远程触发「立即更新」「重启应用」「打开摄像头」「实时查看画面」等指令。

> 说明：语音助手（页面右下角「小衣」）会调用后台的 `/ask`、`/chat`、`/tts`，开源后端未内置语音识别/合成服务，未部署该服务时会提示“语音服务未配置 / 语音服务暂不可用”，不影响试衣主流程。

---

## 六、常见问题

**Q：不填 `kiosk_token` 能用吗？**
可以本地试衣、扫码保存；但远程更新、遥测、远程指令会静默跳过。需要这些能力时把 `config.json` 里的 `kiosk_token` 填进 APK 设置即可。

**Q：为什么访问接口返回 403「sharecode 无效」？**
所有业务接口都要求 `?sharecode=<你的 share_code>`，或带 `X-Voice-Token: <kiosk_token>` 请求头。请从启动日志打印的链接进入后台，或在页面提示框里输入分享码。

**Q：换服务器 / 迁机怎么做？**
把整个 `server/` 目录（含 `config.json`、`kiosk/`、`data/`）拷到新机器，安装 Python 3 后 `python server.py` 即可；APK 里把服务器地址改成新地址。

**Q：没有 `kiosk/catalog.json` 会影响吗？**
不会。静态目录是可选的，不随仓库分发；动态目录来自商家后台上架并通过审核的商品，没有静态目录时页面只展示商家动态商品。

**Q：上传的图片/商品数据会共享给其他人吗？**
不会。每个部署实例的数据只存在自己的 `server/kiosk/` 与 `server/data/` 目录里；请求只发往你自己配置的后台，再由你的后台用你自己的 API Key 调 `new.aiwyq.bond`。

---

## 七、许可与免责

- 本项目以 [MIT License](LICENSE) 开源，可自由使用、修改、商用部署，请保留版权声明。
- 使用前请自行确认所在地区关于人脸/图像处理、隐私告知、广告投放的相关要求；模型生成内容请遵守 new.aiwyq.bond 的服务条款与当地法律法规。
- 项目按“现状”提供，不附带任何明示或暗示担保，因使用本软件产生的任何直接或间接损失由使用者自行承担。
