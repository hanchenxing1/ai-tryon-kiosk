# AI 智能试衣台 · 后端接口说明（开源独立版）

`server/server.py` 是单文件 Python 3 标准库 HTTP 服务（无第三方依赖），每个部署实例都是**完全独立的个体后台**：
自带 `config.json`、`kiosk/` 数据目录与 `data/` 结果目录，不依赖任何中心服务器。

## 0. 启动与独立配置

```bash
cd server
python server.py          # 默认监听 0.0.0.0:3000，可用环境变量 PORT 修改
```

首次启动会自动生成 `server/config.json`（已在 .gitignore 中，不会提交），包含**每个实例随机生成**的：

| 字段 | 说明 |
|---|---|
| `share_code` | 独立后台分享码（10 位），所有业务接口都要带 `?sharecode=`，相当于本实例的访问凭证 |
| `kiosk_token` | 广告机设备令牌（`X-Voice-Token` 头），用于远程更新 / 遥测 / 远程指令 |
| `kiosk_release_token` | 发布新 APK 到 `/app/release` 时使用的令牌 |
| `merchant_admin` | 管理员账号（默认 `admin`）与随机初始密码 |
| `aiwyq_api_key` | **必填**：到 https://new.aiwyq.bond 注册登录 → 创建 API Key 后填入 |
| `aiwyq_base` | 默认 `https://new.aiwyq.bond/v1`（预留统一接口，OpenAI 兼容） |
| `model` / `chat_model` / `fallback_model` / `video_model` | 模型 ID 只保存在数据里：默认值来自数据文件 `server/models.json`，首次启动写入本实例的 `config.json`，可按需用自选模型 ID 替换（无需改代码） |
| `biz_url` | 可选：广告机二维码默认跳转的商家后台地址 |
| `merchant_docs` | 商家注册资质开关（门头 / 店内 / 营业执照） |
| `merchant_sms` | 短信验证码开关（可选，聚合数据 `key` + `tpl_id`） |

环境变量 `AIWYQ_API_KEY` / `AIWYQ_BASE` / `PORT` 可覆盖对应配置。
启动日志会打印：管理员后台 `merchant.html?sharecode=...`、审核页 `admin-merchants.html?sharecode=...`、广告机运维后台 `kiosk-admin.html?sharecode=...`。

> 未配置 API Key 时，所有推理/生图调用都会明确返回：
> `尚未配置 new.aiwyq.bond API Key：请先到 https://new.aiwyq.bond 注册账号并创建 API Key...`，不会静默回退到任何第三方渠道。

## 1. 访问门禁

- `/api/*`、`/v1/*`、`/admin/*`、`/app/*`、`/catalog/*`、`/match` 必须带 `?sharecode=<share_code>`，或请求头 `X-Voice-Token: <kiosk_token>`，否则返回 403。
- 静态页面（`merchant.html`、`admin-merchants.html`、`kiosk-admin.html`）本身可直接打开，但页面内所有接口调用都会带上地址栏里的 `sharecode`；页面没有内置任何默认分享码，缺 `sharecode` 时会提示手动输入。
- `/api/config` 会返回 `ai_key_configured`、`gateway`、`share_code` 等公开配置，可用于自检（JSON 数据里会带当前数据配置的模型 ID，仅作为接口数据返回，不在页面明文展示）。

## 2. 广告机 APK 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/auth/device` | 设备会话登录，下发 `bo_sid` / `__wb_rsc` Cookie（APK 依赖该接口判断会话可用） |
| POST | `/v1/chat/completions` | OpenAI 兼容对话/视觉，服务端转发到 `new.aiwyq.bond/v1/chat/completions`（需 `aiwyq_api_key`） |
| POST | `/v1/images/generations` | 生图，转发到 `new.aiwyq.bond/v1/images/generations`，返回 `data[0].b64_json` |
| POST | `/api/ai/tryon`、`/api/tasks` | 提交异步生图/推理任务（`type=image/chat`），返回任务 `id` |
| GET | `/api/ai/tryon?id=` | 轮询任务状态（`pending/done/error`，附带 `url`） |
| GET | `/api/tasks/result?id=` | 任务完成后返回 PNG 二进制 |
| POST | `/api/ai/nysave` | 广告机上传合成图（贺卡/海报等，base64，1KB~8MB），返回 `{ok,id,url}`，保留 48 小时 |
| GET | `/api/ai/nyimg?id=&sharecode=...` | 取回上传的图片 |
| GET | `/catalog/dynamic?sharecode=...` | 商家动态目录（仅已通过审核商家的在售商品） |
| GET | `/catalog/img/<item_id>?sharecode=...` | 商品图（jpg/png/webp） |
| POST | `/catalog/expose` | 广告机上报曝光过的商品 ID，驱动公平曝光轮转 |
| GET | `/match?sharecode=...&pf=<JSON>&limit=400` | 按画像（性别/年龄/风格）对目录排序匹配 |
| GET | `/api/config?sharecode=...` | 公开配置（是否已配置 Key、资质开关等） |
| GET | `/api/diag?sharecode=...` | 自检：是否配置 Key、探测 `new.aiwyq.bond/v1/models` |
| GET | `/api/channels?sharecode=...` | 当前上游通道（开源版只有一个：`new.aiwyq.bond`） |
| POST | `/app/report` | 广告机遥测上报（`X-Voice-Token`） |
| GET | `/app/version?sharecode=...` | 版本检查（`kiosk/app_update.json`） |
| GET | `/app/download?sharecode=...&offset=N` | APK 断点下载（`X-Total-Size`，支持 `offset`） |
| POST | `/app/release` | 发布新 APK（需 `kiosk_release_token`），写入 `kiosk/current.apk` 与 `app_update.json` |
| POST | `/app/cmd/poll` `/app/cmd/ack` | 远程指令轮询与回执 |
| POST | `/app/cam/frame` `/app/tryon` | 广告机上传摄像头帧 / 试穿结果图 |
| GET | `/app/log?token=...&n=2000` | 查看最近遥测日志 |
| GET | `/app/merch?token=...` | 导出商铺数据库 |

## 3. 商家后台接口（`merchant.html`）

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/merchant/register` | 注册（`username/password/name/sub/no/floor/zone/route/tags/accent`，可选 `mobile`、`sms_code`、`docs`），注册后 `pending` 待审核 |
| POST | `/merchant/send_sms` | 发送短信验证码（需后台开启短信并配置聚合数据 key/tpl_id） |
| POST | `/merchant/login` | 商家登录（仅已通过审核的商家） |
| POST | `/merchant/me` | 当前商家信息与在售商品（`X-Merchant-Id` + `X-Merchant-Token`） |
| POST | `/merchant/item`、`/merchant/items/batch` | 上架单件 / 批量上架（≤30 件/批） |
| POST | `/merchant/update`、`/merchant/delete` | 修改 / 下架商品 |
| POST | `/merchant/analyze` | AI 识别款式卖点（走 new.aiwyq.bond 对话模型） |
| POST | `/merchant/gen_image` | AI 生成商品形象图（走 new.aiwyq.bond 生图模型） |

## 4. 管理员审核台接口（`admin-merchants.html`）

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/admin/login` | 管理员登录（账号见 `config.json` 的 `merchant_admin`） |
| POST | `/admin/me`、`/admin/password` | 当前管理员 / 修改密码 |
| POST | `/admin/merchants`、`/admin/approve` | 查看与审核（通过 / 驳回 / 暂停）商家 |
| POST | `/admin/docs` | 配置注册资质开关（`require_storefront` / `require_interior` / `require_license` / `sms_enabled`） |
| POST | `/admin/kiosk/overview`、`/admin/kiosk/cmd` | 广告机远程运维后台（`kiosk-admin.html`）：设备状态、远程指令 |

## 5. 商家注册资质与短信（可选）

- 资质照片：`storefront` 门头 / `interior` 店内 / `license` 营业执照，base64 或 dataURL，JPG/PNG/WEBP ≤6MB，落盘 `kiosk/merch_img/`。
- 短信通道：聚合数据 `POST https://v.juhe.cn/sms/send`（`key`、`mobile`、`tpl_id`、`vars={"code":"..."}`）；同手机号 60 秒 1 条，验证码 5 分钟有效。
- 启用步骤：`config.json` → `merchant_sms` 填 `key`、`tpl_id`、`var`；管理员后台打开对应开关；也可直接修改 `kiosk/merch.json` 的 `docs_cfg`。

## 6. 数据持久化（每个部署实例各自独立）

```
server/
├── models.json                # 默认模型 ID 数据文件（纯数据，首次启动写入 config.json）
├── config.json                # 首次启动自动生成（含随机的 share_code / kiosk_token / 管理员密码）
├── kiosk/
│   ├── merch.json             # 商家 / 商品 / 审核状态 / 管理员账号（PBKDF2-SHA256 存储密码）
│   ├── merch_img/             # 商家资质与商品图片
│   ├── report.log             # 广告机遥测日志（>3MB 自动裁剪最近 3000 行）
│   ├── app_update.json        # 远程更新清单
│   ├── current.apk            # 通过 /app/release 发布的 APK
│   ├── catalog.json           # 可选：静态服饰目录（自备数据，不随仓库分发）
│   └── remote/                # 远程指令 / 摄像头帧 / 试穿结果图
└── data/results/              # 异步任务结果图（ny/ 为 48 小时自动清理的分享图）
```

## 7. 迁移 / 备份 / 升级

- 备份：整个 `server/` 目录（`config.json` + `kiosk/` + `data/`）即完整实例，拷走即可迁移。
- 新版本替换 `server.py` 与 `*.html` 后重启即可，数据与 `config.json` 不动。
- 反向代理（Nginx）需把 `/` 全部转发到 `python server.py` 的端口，并把 HTTPS 证书交给代理；APK 同时支持 `http://` 与 `https://` 自建地址。
