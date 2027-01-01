#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""AI 智能试衣台 · 独立后端（开源版）

- 单文件 HTTP 服务：商家后台 / 管理员审核台 / 广告机 APK 接口 / 异步生图与推理任务
- 所有推理模型与生图模型接口统一走 https://new.aiwyq.bond 预留接口（OpenAI 兼容）
- 使用前请先到 https://new.aiwyq.bond 注册账号并创建 API Key，写入本目录 config.json 的
  "aiwyq_api_key"（或设置环境变量 AIWYQ_API_KEY）
- 每个部署者拥有自己独立的 config.json / data / kiosk 数据 / 管理员账号 / 分享码：无需共用任何中心后台
"""
import base64
import hashlib
import json
import mimetypes
import os
import re
import secrets
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

ROOT = os.path.dirname(os.path.abspath(__file__))
CONFIG_PATH = os.path.join(ROOT, "config.json")
# 默认模型名只保存在数据文件 models.json 中（代码、页面、文档均不出现具体模型名）
MODELS_FILE = os.path.join(ROOT, "models.json")
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"


def _load_model_data():
    try:
        with open(MODELS_FILE, "r", encoding="utf-8") as f:
            d = json.load(f)
        if isinstance(d, dict):
            return {k: str(d.get(k) or "") for k in ("model", "fallback_model", "chat_model", "video_model")}
    except Exception:
        pass
    return {"model": "", "fallback_model": "", "chat_model": "", "video_model": ""}


_MODEL_DATA = _load_model_data()

DEFAULT_CONFIG = {
    "aiwyq_base": "https://new.aiwyq.bond/v1",
    "aiwyq_api_key": "",
    "model": _MODEL_DATA["model"],
    "fallback_model": _MODEL_DATA["fallback_model"],
    "chat_model": _MODEL_DATA["chat_model"],
    "video_model": _MODEL_DATA["video_model"],
    "timeout": 180,
    "retries": 1,
    "share_code": "",
    "kiosk_token": "",
    "kiosk_release_token": "",
    "merchant_admin": {"username": "admin", "password": ""},
    "biz_url": "",
    "merchant_docs": {"require_storefront": False, "require_interior": False, "require_license": False, "require_wechat": False},
    "merchant_sms": {"enabled": False, "key": "", "tpl_id": "", "var": "code"},
}


def _rand_code(n=10):
    alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    return "".join(secrets.choice(alphabet) for _ in range(n))


def _bootstrap_config():
    """首次运行自动生成独立配置（随机分享码 / 令牌 / 管理员密码），文件与数据都在本机，互不共用。"""
    if os.path.isfile(CONFIG_PATH):
        return None
    cfg = json.loads(json.dumps(DEFAULT_CONFIG))
    cfg["share_code"] = _rand_code(10)
    cfg["kiosk_token"] = secrets.token_urlsafe(24)
    cfg["kiosk_release_token"] = secrets.token_hex(16)
    cfg["merchant_admin"] = {"username": "admin", "password": "Admin@" + _rand_code(8)}
    with open(CONFIG_PATH, "w", encoding="utf-8") as f:
        json.dump(cfg, f, ensure_ascii=False, indent=2)
    return cfg


_BOOT = _bootstrap_config()
with open(CONFIG_PATH, "r", encoding="utf-8") as f:
    CFG = json.load(f)
# 老 config 缺字段时自动补齐默认值（不覆盖已有值）
for _k, _v in DEFAULT_CONFIG.items():
    if _k not in CFG:
        CFG[_k] = _v
if not CFG.get("share_code"):
    CFG["share_code"] = _rand_code(10)
if not CFG.get("kiosk_token"):
    CFG["kiosk_token"] = secrets.token_urlsafe(24)
if not (CFG.get("merchant_admin") or {}).get("password"):
    CFG.setdefault("merchant_admin", {})["password"] = "Admin@" + _rand_code(8)
    CFG["merchant_admin"].setdefault("username", "admin")
    with open(CONFIG_PATH, "w", encoding="utf-8") as f:
        json.dump(CFG, f, ensure_ascii=False, indent=2)

MODEL = CFG.get("model") or _MODEL_DATA["model"]
FALLBACK_MODEL = CFG.get("fallback_model") or _MODEL_DATA["fallback_model"]
CHAT_MODEL = CFG.get("chat_model") or _MODEL_DATA["chat_model"]
VIDEO_MODEL = CFG.get("video_model") or _MODEL_DATA["video_model"]
TIMEOUT = int(CFG.get("timeout", 180))
RETRIES = int(CFG.get("retries", 1))
MAX_CHANNEL_TRIES = 1
COOLDOWN_SEC = 60
GATEWAY_BASE = str(os.environ.get("AIWYQ_BASE") or CFG.get("aiwyq_base") or "https://new.aiwyq.bond/v1").rstrip("/")
GATEWAY_SITE = "https://new.aiwyq.bond"
PREFERRED_BASE = GATEWAY_BASE
SHARE_CODE = CFG.get("share_code")

# ===== 广告机（com.xingxing.tryon）自带更新与远程运维：数据放在随源码的 kiosk/ 目录 =====
KIOSK_DIR = os.path.join(ROOT, "kiosk")
KIOSK_UPDATE = os.path.join(KIOSK_DIR, "app_update.json")
KIOSK_APK = os.path.join(KIOSK_DIR, "current.apk")
KIOSK_LOG = os.path.join(KIOSK_DIR, "report.log")
MERCH_DB = os.path.join(KIOSK_DIR, "merch.json")
MERCH_IMG_DIR = os.path.join(KIOSK_DIR, "merch_img")
KIOSK_REMOTE_DIR = os.path.join(KIOSK_DIR, "remote")
KIOSK_CMD_FILE = os.path.join(KIOSK_REMOTE_DIR, "commands.json")
KIOSK_CAM_DIR = os.path.join(KIOSK_REMOTE_DIR, "cam")
KIOSK_CAM_META = os.path.join(KIOSK_REMOTE_DIR, "cam_meta.json")
KIOSK_TRYON_DIR = os.path.join(KIOSK_REMOTE_DIR, "tryons")
KIOSK_TRYON_INDEX = os.path.join(KIOSK_REMOTE_DIR, "tryons.json")
REMOTE_LOCK = threading.Lock()
RESULTS_DIR = os.path.join(ROOT, "data", "results")
NY_DIR = os.path.join(RESULTS_DIR, "ny")

MERCH_ADMIN_CFG = CFG.get("merchant_admin") or {}
MERCH_ADMIN_USER = str(MERCH_ADMIN_CFG.get("username") or "admin").strip().lower()
MERCH_ADMIN_PW = str(MERCH_ADMIN_CFG.get("password") or "Admin@change-me")
KIOSK_TOKEN = str(CFG.get("kiosk_token") or "")
KIOSK_RELEASE_TOKEN = str(CFG.get("kiosk_release_token") or "")

MERCH_DOCS_CFG = CFG.get("merchant_docs") or {}
MERCH_DOC_TYPES = {
    "storefront": {"label": "门头照片", "required_key": "require_storefront"},
    "interior": {"label": "店内照片", "required_key": "require_interior"},
    "license": {"label": "营业执照", "required_key": "require_license"},
    "wechat": {"label": "微信二维码", "required_key": "require_wechat"},
}
MERCH_SMS_CFG = CFG.get("merchant_sms") or {}
MERCH_SMS_ENABLED = bool(MERCH_SMS_CFG.get("enabled", False))
MERCH_SMS_KEY = str(MERCH_SMS_CFG.get("key") or "").strip()
MERCH_SMS_TPL_ID = str(MERCH_SMS_CFG.get("tpl_id") or "").strip()
MERCH_SMS_VAR = str(MERCH_SMS_CFG.get("var") or "code").strip() or "code"
MERCH_SMS_URL = "https://v.juhe.cn/sms/send"

JOBS = {}
CHANNELS = []
CHANNEL_BY_ID = {}
COOLDOWN = {}
CURSOR = 0
LOCK = threading.Lock()


class UpstreamHTTPError(Exception):
    def __init__(self, code, body):
        super().__init__("HTTP %d %s" % (code, str(body)[:200]))
        self.code = code
        self.body = str(body)

    def read(self):
        return self.body.encode("utf-8", "ignore")


def http_json(url, payload=None, key="", timeout=None, method="POST"):
    """向 new.aiwyq.bond（OpenAI 兼容）发请求，返回 JSON。"""
    headers = {"Authorization": "Bearer " + (key or ""), "User-Agent": UA, "Accept": "application/json"}
    data = None
    if payload is not None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout or TIMEOUT) as r:
            raw = r.read().decode("utf-8", "ignore")
            return json.loads(raw) if raw.strip().startswith(("{", "[")) else {"raw": raw}
    except urllib.error.HTTPError as e:
        raise UpstreamHTTPError(e.code, e.read().decode("utf-8", "ignore")[:400])
    except urllib.error.URLError as e:
        raise RuntimeError("无法连接 %s: %s" % (GATEWAY_SITE, e))


def _api_key():
    return str(os.environ.get("AIWYQ_API_KEY") or CFG.get("aiwyq_api_key") or "").strip()


def load_channels():
    """开源版只有一个上游：new.aiwyq.bond 预留接口，使用部署者自己的 API Key。"""
    global CHANNELS, CHANNEL_BY_ID
    key = _api_key()
    if key:
        CHANNELS = [{
            "id": "aiwyq", "name": "new.aiwyq.bond",
            "key": key, "base_url": GATEWAY_BASE,
            "models": ",".join([MODEL, FALLBACK_MODEL, CHAT_MODEL, VIDEO_MODEL]),
            "status": "1",
        }]
    else:
        CHANNELS = []
    CHANNEL_BY_ID = {c["id"]: c for c in CHANNELS}
    print("[twin] new.aiwyq.bond 上游：%s（API Key %s）" % (GATEWAY_BASE, "已配置" if CHANNELS else "未配置"))


load_channels()

NO_KEY_HINT = ("尚未配置 new.aiwyq.bond API Key：请先到 " + GATEWAY_SITE +
               " 注册账号并创建 API Key，然后写入 server/config.json 的 aiwyq_api_key（或设置环境变量 AIWYQ_API_KEY）后重启服务")


def pick_channel(model=None, channel_id=None, exclude=None):
    if not CHANNELS:
        raise RuntimeError(NO_KEY_HINT)
    return CHANNELS[0]


def call_with_failover(kind, payload, channel_id=None, max_tries=None, timeout=None):
    """所有推理/生图统一走 new.aiwyq.bond；返回 (upstream_json, channel)。"""
    if not CHANNELS:
        raise RuntimeError(NO_KEY_HINT)
    if kind == "video":
        raise RuntimeError("开源版仅接入 new.aiwyq.bond 的对话/生图接口，暂未开放视频生成")
    chan = CHANNELS[0]
    model = payload.get("model") or (MODEL if kind == "image" else CHAT_MODEL)
    path = "/images/generations" if kind == "image" else "/chat/completions"
    body = dict(payload)
    body["model"] = model
    if kind == "chat":
        body["stream"] = False
    if kind == "image":
        body.setdefault("n", 1)
    last_err = None
    tries = max(1, int(RETRIES))
    for attempt in range(tries):
        try:
            res = http_json(chan["base_url"].rstrip("/") + path, body, chan["key"], timeout=timeout)
            if isinstance(res, dict) and res.get("error"):
                err = res["error"]
                raise RuntimeError(str(err.get("message") if isinstance(err, dict) else err)[:240])
            return res, chan
        except Exception as e:
            last_err = e
            print("[twin] new.aiwyq.bond %s 调用失败(%d/%d): %s" % (kind, attempt + 1, tries, str(e)[:200]), flush=True)
            if attempt + 1 < tries:
                time.sleep(1.5)
    raise RuntimeError("new.aiwyq.bond 接口调用失败: %s" % str(last_err)[:240])


def extract_image_bytes(res):
    items = res.get("data") or []
    if isinstance(items, dict):
        items = [items]
    for it in items:
        b64 = it.get("b64_json") or it.get("base64") or ""
        if b64:
            if b64.startswith("data:"):
                b64 = b64.split(",", 1)[1]
            try:
                return base64.b64decode(b64)
            except Exception:
                pass
        url = it.get("url")
        if url:
            with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": UA}), timeout=90) as r:
                return r.read()
    return None


def run_task(job_id, kind, payload, channel_id=None):
    with LOCK:
        job = JOBS.get(job_id)
        if not job:
            return
        job["state"] = "running"
        job["updated_at"] = time.time()
    try:
        if kind == "chat":
            res, chan = call_with_failover("chat", payload, channel_id)
            with LOCK:
                job = JOBS.get(job_id)
                if not job:
                    return
                job["channel_id"] = chan["id"]
                job["result"] = res
                job["state"] = "done"
                job["result_url"] = "/api/tasks/result?id=" + job_id
                job["updated_at"] = time.time()
            return
        if kind == "video":
            raise RuntimeError("开源版暂未开放视频生成")
        # image / tryon
        res, chan = call_with_failover("image", payload, channel_id)
        img = extract_image_bytes(res)
        if not img:
            raise RuntimeError("上游未返回图片数据")
        os.makedirs(RESULTS_DIR, exist_ok=True)
        with open(os.path.join(RESULTS_DIR, job_id + ".png"), "wb") as f:
            f.write(img)
        with LOCK:
            job = JOBS.get(job_id)
            if not job:
                return
            job["channel_id"] = chan["id"]
            if chan.get("note"):
                job["note"] = chan["note"]
            job["state"] = "done"
            job["result_url"] = "/api/tasks/result?id=" + job_id
            # 结果 URL 自带 sharecode，只拼 url 不补 sharecode 的老客户端也能直接下载。
            job["url"] = "/api/ai/result?id=" + job_id + "&sharecode=" + SHARE_CODE
            job["updated_at"] = time.time()
    except Exception as e:
        with LOCK:
            job = JOBS.get(job_id)
            if job:
                job["state"] = "error"
                job["error"] = str(e)[:400]
                job["updated_at"] = time.time()


def cleanup_jobs():
    now = time.time()
    with LOCK:
        for k in list(JOBS.keys()):
            if now - JOBS[k]["at"] > 1800:
                JOBS.pop(k, None)
                try:
                    os.remove(os.path.join(RESULTS_DIR, k + ".png"))
                except OSError:
                    pass


def submit_task(kind, payload, channel_id=None):
    cleanup_jobs()
    job_id = secrets.token_hex(12)
    model = payload.get("model") or (CHAT_MODEL if kind == "chat" else (
        VIDEO_MODEL if kind == "video" else MODEL))
    job = {
        "id": job_id, "state": "pending", "type": kind, "model": model,
        "channel_id": channel_id or "", "error": "", "result_url": "",
        "result": None, "at": time.time(), "updated_at": time.time(),
    }
    with LOCK:
        JOBS[job_id] = job
    threading.Thread(target=run_task, args=(job_id, kind, dict(payload), channel_id), daemon=True).start()
    return {"id": job_id, "state": "pending", "type": kind, "model": model}


# ============================================================================
# 商铺后端：商家注册 → 添加服饰 → 广告机前台动态目录 → 全目录公平曝光轮转
# ----------------------------------------------------------------------------
# 存储：kiosk/merch.json（随源码上传，重部署不丢；发布脚本会先从线上导回最新数据）
# 商品图：kiosk/merch_img/<item_id>.<ext>，经 GET /catalog/img/<item_id> 公开取图
# 前端契约与内置目录完全一致（id/shop/name/cat/group/slot/aud/kg/ageMin/.../img），
# 动态商品的 img 为 "/catalog/img/<id>"，kiosk 前端加载时补上域名与 sharecode。
# ============================================================================

STYLE_NEAR = {
    "通勤": ["简约", "优雅"], "优雅": ["通勤", "甜美"], "甜美": ["优雅", "休闲", "可爱"],
    "休闲": ["简约", "潮流", "运动", "可爱"], "潮流": ["休闲", "运动"], "运动": ["休闲", "户外", "潮流"],
    "户外": ["运动", "休闲"], "简约": ["通勤", "休闲"], "复古": ["优雅", "简约"], "可爱": ["甜美", "休闲"],
    "家居": ["休闲", "甜美"],
}
CAT_SLOT = {
    "羽绒服": "outer", "羊毛大衣": "outer", "棉服": "outer", "夹克": "outer", "卫衣": "outer",
    "毛衣": "outer", "抓绒": "outer", "开衫": "outer", "风衣": "outer", "大衣": "outer",
    "打底衫": "inner", "保暖内衣": "inner", "吊带": "inner", "背心": "inner", "文胸": "inner",
    "连体衣": "inner", "家居服": "home", "睡袍": "home", "睡衣": "home",
    "裤装": "bottom", "裤子": "bottom", "短裤": "bottom", "半身裙": "bottom", "裙": "bottom",
    "帽子": "hat", "围巾": "acc", "手套": "acc", "袜子": "acc",
}
GROUP_OF_SLOT = {
    "outer": "冬装上衣", "inner": "内衣", "bottom": "裤装", "hat": "帽子",
    "acc": "围巾/手套", "home": "家居服",
}
SEASON_IDEAL_WARMTH = {"winter": 4.5, "spring": 2.5, "summer": 1.0, "autumn": 3.5}


def season_now():
    m = int(time.strftime("%m"))
    if m >= 11 or m <= 2:
        return "winter"
    if m <= 5:
        return "spring"
    if m <= 8:
        return "summer"
    return "autumn"


def merch_default_db():
    admin_salt = "wb_merch_admin_v1"
    return {
        "version": 2, "merchants": {}, "items": {}, "seq": 0, "mseq": 0,
        "admin": {
            "username": MERCH_ADMIN_USER, "salt": admin_salt,
            "pw_hash": merch_hash(MERCH_ADMIN_PW, admin_salt), "token": "",
        },
        "docs_cfg": {
            "require_storefront": bool(MERCH_DOCS_CFG.get("require_storefront", False)),
            "require_interior": bool(MERCH_DOCS_CFG.get("require_interior", False)),
            "require_license": bool(MERCH_DOCS_CFG.get("require_license", False)),
            "sms_enabled": MERCH_SMS_ENABLED,
            "sms_key_set": bool(MERCH_SMS_KEY),
        },
        "sms_codes": {},
        "static_expose": {}, "static_last_expose": {},
    }


def merch_load():
    if not os.path.isfile(MERCH_DB):
        return merch_default_db()
    try:
        with open(MERCH_DB, "r", encoding="utf-8") as f:
            d = json.load(f)
        if not isinstance(d, dict):
            d = merch_default_db()
    except Exception:
        d = merch_default_db()
    d.setdefault("merchants", {})
    d.setdefault("items", {})
    d.setdefault("seq", 0)
    d.setdefault("mseq", 0)
    d.setdefault("static_expose", {})
    d.setdefault("static_last_expose", {})
    if not d.get("admin"):
        admin_salt = "wb_merch_admin_v1"
        d["admin"] = {
            "username": MERCH_ADMIN_USER, "salt": admin_salt,
            "pw_hash": merch_hash(MERCH_ADMIN_PW, admin_salt), "token": "",
        }
    d.setdefault("docs_cfg", {
        "require_storefront": bool(MERCH_DOCS_CFG.get("require_storefront", False)),
        "require_interior": bool(MERCH_DOCS_CFG.get("require_interior", False)),
        "require_license": bool(MERCH_DOCS_CFG.get("require_license", False)),
        "sms_enabled": MERCH_SMS_ENABLED,
        "sms_key_set": bool(MERCH_SMS_KEY),
    })
    d.setdefault("sms_codes", {})
    # 存量商家默认视作已审核（兼容旧版本已上线数据）
    for m in d["merchants"].values():
        m.setdefault("status", "approved")
    return d


def merch_save(db):
    os.makedirs(KIOSK_DIR, exist_ok=True)
    tmp = MERCH_DB + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(db, f, ensure_ascii=False)
    os.replace(tmp, MERCH_DB)


def merch_hash(pw, salt):
    return hashlib.pbkdf2_hmac("sha256", str(pw).encode("utf-8"), str(salt).encode("utf-8"), 20000).hex()


def merch_auth(db, merchant_id, token):
    """只有通过管理员审核的商家才拥有有效会话。"""
    m = db["merchants"].get(str(merchant_id or ""))
    if not m or m.get("status") != "approved" or not token or str(token) != m.get("token"):
        return None
    return m


def merch_admin_auth(db, token):
    a = db.get("admin") or {}
    if not token or str(token) != a.get("token") or not a.get("token"):
        return None
    return a


def merch_fit_score(it, aud, age, style, season):
    """与 kiosk 前端 scoreItem 同口径的适配分（保证离线兜底与在线排序一致）。返回 -1 表示不适配。"""
    s = 0.0
    iaud = it.get("aud") or "unisex"
    if aud == "kids":
        if iaud != "kids":
            return -1
        s = 46
        kg = it.get("kg") or "unisex"
        if kg == "unisex":
            s += 19
        else:
            s += 14  # 服务器不知道男童/女童，按通用童装计
    elif aud == "unisex":
        if iaud == "kids":
            return -1
        s += 42 if iaud == "unisex" else 34
    else:
        if iaud == "kids":
            return -1
        if iaud == aud:
            s += 42
        elif iaud == "unisex":
            s += 30
        else:
            return -1
    age_min = int(it.get("ageMin") or 0)
    age_max = int(it.get("ageMax") or 200)
    if age_min <= age <= age_max:
        s += 24
    else:
        d = age_min - age if age < age_min else age - age_max
        s += max(-20, 12 - d * 3)
    istyle = it.get("style") or ""
    if istyle == style:
        s += 14
    elif istyle in STYLE_NEAR.get(style, []):
        s += 7
    ideal = SEASON_IDEAL_WARMTH.get(season, 3.0)
    w = float(it.get("warmth") or 3)
    s += max(0.0, 7.5 - abs(w - ideal) * 1.5)
    return s


def merch_fairness_bonus(expose, created_at):
    """公平曝光轮转：曝光越少加分越高；全新上架保底置顶，保证每个商家
    的每件商品都有机会出现在前台（在新画像到来时优先轮换到它）。"""
    ex = int(expose or 0)
    if ex <= 0:
        return 24.0
    return 18.0 * (2.718281828 ** (-ex / 6.0))


def merch_match(pf, season, limit):
    """完整目录的「上身效果 fit + 公平曝光轮转」排序。
    静态内置 250 款与商家动态上架的服饰在同一池里按同一口径打分，
    已充分曝光的款式自然降权，未曝光/新品获得优先展示机会，
    保证所有服饰都有机会出现在前台，同时不牺牲上身适配度。"""
    aud = pf.get("aud") or "unisex"
    age = int(pf.get("age") or 30)
    style = pf.get("style") or "休闲"
    db = merch_load()
    static_exp = db.setdefault("static_expose", {})
    static_last = db.setdefault("static_last_expose", {})
    rows = []
    now = time.time()
    approved = {mid for mid, m in db["merchants"].items() if m.get("status") == "approved"}
    pool = [(it, it.get("expose"), it.get("last_expose")) for it in db["items"].values()
            if it.get("active", True) and it.get("shop") in approved]
    for it in static_catalog_items():
        pool.append((it, static_exp.get(it["id"], 0), static_last.get(it["id"], 0.0)))
    for it, expose, last in pool:
        fit = merch_fit_score(it, aud, age, style, season)
        if fit < 26:
            continue
        bonus = merch_fairness_bonus(expose, it.get("created_at"))
        # 刚曝光过的商品短期内降权，避免同屏反复出现同一款
        if now - float(last or 0.0) < 90:
            bonus -= 8
        rows.append({"id": it["id"], "shop": it.get("shop", ""), "fit": round(fit, 1),
                     "bonus": round(bonus, 1), "expose": int(expose or 0),
                     "rank_score": round(fit + bonus, 1)})
    rows.sort(key=lambda r: (-r["rank_score"], r["shop"], r["id"]))
    total = len(rows)
    return {"ok": True, "season": season, "total_fit": total, "items": rows[:limit]}


def merch_shop_public(mid, m, docs=None):
    """商家对外展示字段（广告机前台：平面图坐标 / 电话 / 商品参考价 / 微信二维码）。"""
    docs = docs if docs is not None else (m.get("docs") or {})
    wx = docs.get("wechat") or ""
    mx, my = m.get("mapX"), m.get("mapY")
    try:
        mx = None if mx is None or mx == "" else round(float(mx), 2)
        my = None if my is None or my == "" else round(float(my), 2)
    except (TypeError, ValueError):
        mx, my = None, None
    if mx is not None:
        mx = max(0.0, min(100.0, mx))
    if my is not None:
        my = max(0.0, min(100.0, my))
    try:
        price = max(0, min(999999, int(m.get("price") or 0)))
    except (TypeError, ValueError):
        price = 0
    return {
        "id": mid, "name": m.get("name") or mid, "sub": m.get("sub") or "商家自营 · AI 智能推荐",
        "no": m.get("no") or "", "floor": m.get("floor") or "", "zone": m.get("zone") or "",
        "route": m.get("route") or m.get("note") or "", "tags": m.get("tags") or [],
        "accent": m.get("accent") or "#37C6A8", "dynamic": True,
        "mapX": mx, "mapY": my, "phone": str(m.get("phone") or "")[:24],
        "price": price, "wechat": wx,
    }


def merch_public_catalog():
    db = merch_load()
    approved = {mid for mid, m in db["merchants"].items() if m.get("status") == "approved"}
    shops = []
    for mid, m in db["merchants"].items():
        if mid not in approved:
            continue
        cnt = sum(1 for it in db["items"].values() if it.get("shop") == mid and it.get("active", True))
        if cnt <= 0:
            continue
        shops.append(merch_shop_public(mid, m))
    shop_price = {}
    for s in shops:
        if s.get("price"):
            shop_price[s["id"]] = s["price"]
    items = []
    for it in db["items"].values():
        if not it.get("active", True) or it.get("shop") not in approved:
            continue
        o = dict(it)
        o["img"] = "/catalog/img/" + it["id"]
        o.pop("salt", None)
        # 商品未填价格时回落到店铺登记的商品价格
        if not o.get("price") and shop_price.get(o.get("shop")):
            o["price"] = shop_price[o.get("shop")]
        items.append(o)
    return {"ok": True, "updated_at": db.get("updated_at", ""), "shops": shops, "items": items}


def merch_detect_img_ext(raw):
    if raw[:8] == b"\x89PNG\r\n\x1a\n":
        return "png"
    if raw[:3] == b"\xff\xd8\xff":
        return "jpg"
    if raw[:4] == b"RIFF" and raw[8:12] == b"WEBP":
        return "webp"
    return None


def merch_img_dataurl(s):
    """把前端传来的 data URL / 裸 base64 解析为 (mime, raw_bytes, data_url)。"""
    s = str(s or "").strip()
    if not s:
        raise ValueError("请先上传商品照片")
    m = re.match(r"^data:image/([a-z0-9+.-]+);base64,(.+)$", s, re.I | re.S)
    if m:
        raw = base64.b64decode(m.group(2), validate=False)
    else:
        raw = base64.b64decode(s, validate=False)
    ext = merch_detect_img_ext(raw)
    if not ext:
        raise ValueError("仅支持 JPG / PNG / WEBP 图片")
    if len(raw) > 6 * 1024 * 1024:
        raise ValueError("图片不能超过 6MB")
    mime = "image/jpeg" if ext == "jpg" else "image/" + ext
    return mime, raw, "data:%s;base64,%s" % (mime, base64.b64encode(raw).decode("ascii"))


MERCH_CATS = ["羽绒服", "羊毛大衣", "棉服", "夹克", "卫衣", "毛衣", "抓绒", "开衫",
              "打底衫", "保暖内衣", "背心", "吊带", "裤装", "半身裙", "帽子", "围巾",
              "手套", "袜子", "家居服", "连体衣"]
MERCH_STYLES = ["休闲", "简约", "通勤", "优雅", "甜美", "潮流", "运动", "户外", "复古", "家居", "可爱"]
MERCH_AUDS = ["women", "men", "unisex", "kids"]
CAT_EN_NOUN = {
    "羽绒服": "a down / padded jacket", "羊毛大衣": "a wool coat", "棉服": "a padded cotton jacket",
    "夹克": "a jacket", "卫衣": "a hoodie or sweatshirt", "毛衣": "a knit sweater",
    "抓绒": "a fleece jacket", "开衫": "a cardigan", "打底衫": "a base-layer top",
    "保暖内衣": "thermal underwear", "背心": "a vest", "吊带": "a camisole",
    "裤装": "a pair of trousers", "半身裙": "a skirt", "帽子": "a hat",
    "围巾": "a scarf", "手套": "a pair of gloves", "袜子": "a pair of socks",
    "家居服": "a set of loungewear", "连体衣": "a one-piece bodysuit",
}


def merch_create_item(db, mid, body):
    """创建一件商品并落盘图片；返回 item 字典，校验失败抛 ValueError。"""
    name = str(body.get("name") or "").strip()
    cat = str(body.get("cat") or "").strip() or "夹克"
    if not name or len(name) > 60:
        raise ValueError("服饰名称 1-60 字")
    if len(cat) > 20:
        raise ValueError("品类 1-20 字")
    aud = str(body.get("aud") or "unisex")
    if aud not in MERCH_AUDS:
        raise ValueError("aud 需为 women/men/unisex/kids")
    kg = str(body.get("kg") or "")
    if kg not in ("boy", "girl", "unisex"):
        kg = ""
    try:
        age_min = max(0, min(120, int(body.get("ageMin") or 18)))
        age_max = max(0, min(120, int(body.get("ageMax") or 45)))
        price = max(0, min(999999, int(body.get("price") or 0)))
        orig_price = max(0, min(999999, int(body.get("origPrice") or 0)))
        warmth = max(1, min(5, int(body.get("warmth") or 3)))
        stock = max(0, min(999999, int(body.get("stock") or 0)))
    except (TypeError, ValueError):
        raise ValueError("数字字段不合法")
    if age_max < age_min:
        age_max = age_min
    style = str(body.get("style") or "休闲")[:12]
    slot = str(body.get("slot") or "")
    if slot not in ("outer", "inner", "bottom", "hat", "acc", "home"):
        slot = CAT_SLOT.get(cat, "outer")
    group = str(body.get("group") or "")[:20] or GROUP_OF_SLOT.get(slot, "服饰")
    hex_color = str(body.get("hex") or "")
    if not re.match(r"^#[0-9A-Fa-f]{6}$", hex_color):
        hex_color = "#8899AA"
    hi_raw = body.get("hi") or []
    if isinstance(hi_raw, str):
        hi_raw = [x for x in re.split(r"[，,、;；]", hi_raw) if x.strip()]
    hi = [str(x).strip()[:30] for x in hi_raw[:3] if str(x).strip()]

    db["seq"] = int(db.get("seq") or 0) + 1
    item_id = "%s-%03d" % (mid, db["seq"])
    item = {
        "id": item_id, "shop": mid, "name": name, "cat": cat, "group": group,
        "slot": slot, "aud": aud, "kg": kg, "ageMin": age_min, "ageMax": age_max,
        "style": style, "color": str(body.get("color") or "")[:20], "hex": hex_color,
        "warmth": warmth, "price": price, "origPrice": orig_price, "stock": stock,
        "sizes": str(body.get("sizes") or "")[:60], "material": str(body.get("material") or "")[:80],
        "hi": hi, "img": "/catalog/img/" + item_id,
        "expose": 0, "last_expose": 0.0,
        "created_at": time.strftime("%Y-%m-%d %H:%M:%S"), "active": True,
    }
    img_b64 = str(body.get("img_b64") or "")
    if img_b64:
        _, raw, _ = merch_img_dataurl(img_b64)
        ext = merch_detect_img_ext(raw)
        os.makedirs(MERCH_IMG_DIR, exist_ok=True)
        with open(os.path.join(MERCH_IMG_DIR, item_id + "." + ext), "wb") as f:
            f.write(raw)
    db["items"][item_id] = item
    return item


def merch_save_docs(db, mid, docs):
    """把商家提交的门头/店内/营业执照 base64 图片落盘到 kiosk/merch_img/。"""
    os.makedirs(MERCH_IMG_DIR, exist_ok=True)
    saved = {}
    for key in MERCH_DOC_TYPES:
        label = MERCH_DOC_TYPES[key]["label"]
        b64 = str((docs or {}).get(key) or "").strip()
        if not b64:
            continue
        m = re.match(r"^data:image/[a-z0-9+.-]+;base64,(.+)$", b64, re.I | re.S)
        if m:
            b64 = m.group(1)
        try:
            raw = base64.b64decode(b64, validate=False)
        except Exception:
            raise ValueError(label + " base64 解析失败")
        ext = merch_detect_img_ext(raw)
        if not ext:
            raise ValueError(label + " 仅支持 JPG/PNG/WEBP")
        if len(raw) > 6 * 1024 * 1024:
            raise ValueError(label + " 不能超过 6MB")
        fname = "%s_%s.%s" % (mid, key, ext)
        with open(os.path.join(MERCH_IMG_DIR, fname), "wb") as f:
            f.write(raw)
        # 删除旧扩展名的同名文件，避免残留
        for old in ("jpg", "png", "webp"):
            if old != ext:
                old_fp = os.path.join(MERCH_IMG_DIR, "%s_%s.%s" % (mid, key, old))
                if os.path.isfile(old_fp):
                    try:
                        os.remove(old_fp)
                    except OSError:
                        pass
        saved[key] = "/catalog/img/" + fname
    return saved


def merch_send_sms(db, mobile):
    """调用聚合数据（juhe.cn）短信验证码接口发送 6 位验证码。

    文档：https://www.juhe.cn/docs/api/id/54
    POST https://v.juhe.cn/sms/send（application/x-www-form-urlencoded）
    参数：key、mobile、tpl_id（已审核的短信模板 ID）、vars（模板变量 JSON，默认变量名 code）。
    返回 JSON 中 error_code == 0 表示发送成功。key 与 tpl_id 从 config.json 的
    merchant_sms 段读取，不硬编码到代码中。
    """
    if not re.match(r"^1\d{10}$", str(mobile or "")):
        raise ValueError("手机号格式不正确")
    if not MERCH_SMS_KEY:
        raise RuntimeError("短信服务未配置，请先填写聚合数据 key")
    if not MERCH_SMS_TPL_ID:
        raise RuntimeError("短信模板未配置，请先填写聚合数据 tpl_id")
    # 限频：同手机号 60 秒内只发 1 条；先判频再调用，避免短信发出却没存下验证码
    now = time.time()
    db.setdefault("sms_codes", {})
    last = db["sms_codes"].get(mobile) or {}
    if now - float(last.get("ts") or 0) < 60:
        return False, "获取过于频繁，请 60 秒后再试"
    code = "%06d" % secrets.randbelow(1000000)
    form = urllib.parse.urlencode({
        "key": MERCH_SMS_KEY,
        "mobile": mobile,
        "tpl_id": MERCH_SMS_TPL_ID,
        "vars": json.dumps({MERCH_SMS_VAR: code}, ensure_ascii=False),
    }).encode("utf-8")
    req = urllib.request.Request(MERCH_SMS_URL, data=form, headers={
        "User-Agent": UA, "Content-Type": "application/x-www-form-urlencoded"})
    with urllib.request.urlopen(req, timeout=12) as r:
        raw = r.read().decode("utf-8", "ignore")
    try:
        d = json.loads(raw)
    except Exception:
        raise RuntimeError("聚合数据返回解析失败")
    if int(d.get("error_code") if d.get("error_code") is not None else -1) != 0:
        return False, "聚合数据：%s" % str(d.get("reason") or "发送失败")
    db["sms_codes"][mobile] = {"code": code, "ts": now, "mobile": mobile}
    for k in list(db["sms_codes"].keys()):
        if now - float(db["sms_codes"].get(k, {}).get("ts") or 0) > 600:
            del db["sms_codes"][k]
    merch_save(db)
    return True, "ok"


def merch_check_sms(db, mobile, code):
    """校验手机号验证码是否正确且未过期。"""
    rec = (db.get("sms_codes") or {}).get(str(mobile or ""))
    if not rec:
        return False
    if time.time() - float(rec.get("ts") or 0) > 300:
        return False
    if str(code or "") != str(rec.get("code") or ""):
        return False
    # 用后即删
    del db["sms_codes"][mobile]
    merch_save(db)
    return True


def merch_ai_analyze(img_b64, hint=""):
    """拍照识别：款式、品类、受众、风格、颜色、适龄、保暖度与 3 条卖点。"""
    _, _, data_url = merch_img_dataurl(img_b64)
    q = (
        "You are a senior Chinese e-commerce apparel merchandiser. Analyze the garment in the photo and "
        "output ONLY one valid JSON object (no markdown, no explanation):\n"
        '{"name":"专业电商商品名(中文,<=20字)","cat":"品类","aud":"women|men|unisex|kids",'
        '"kg":"boy|girl|unisex|","style":"风格","ageMin":18,"ageMax":45,"warmth":1-5,'
        '"color":"颜色中文名","hex":"#RRGGBB","sizes":"S,M,L,XL","material":"面料/材质(简短)",'
        '"hi":["卖点1(4-8字)","卖点2(4-8字)","卖点3(4-8字)"]}\n'
        "Allowed cat: " + ", ".join(MERCH_CATS) + ".\n"
        "Allowed style: " + ", ".join(MERCH_STYLES) + ".\n"
        "warmth: 1=夏季薄款, 2=春薄, 3=春秋, 4=秋冬厚, 5=羽绒/极厚保暖.\n"
        "hi must be 3 concrete selling points visible or reasonably implied from the photo "
        "(e.g. 立领防风, 双面呢面料, 显瘦直筒版型), never generic filler."
    )
    if hint:
        q += "\nMerchant hint: " + str(hint)[:120]
    res, chan = call_with_failover("chat", {
        "model": CHAT_MODEL, "temperature": 0.1,
        "messages": [{"role": "user", "content": [
            {"type": "text", "text": q},
            {"type": "image_url", "image_url": {"url": data_url}},
        ]}],
    }, max_tries=3, timeout=60)
    txt = ""
    try:
        txt = res["choices"][0]["message"]["content"]
    except Exception:
        raise RuntimeError("视觉识别未返回文本内容")
    s = str(txt).strip()
    s = re.sub(r"^```(?:json)?\s*|\s*```$", "", s, flags=re.I)
    a, b = s.find("{"), s.rfind("}")
    if a < 0 or b <= a:
        raise RuntimeError("视觉识别结果不是合法 JSON")
    d = json.loads(s[a:b + 1])
    fields = {
        "name": str(d.get("name") or "").strip()[:60],
        "cat": str(d.get("cat") or "").strip(),
        "aud": str(d.get("aud") or "unisex").strip().lower(),
        "kg": str(d.get("kg") or "").strip().lower(),
        "style": str(d.get("style") or "").strip(),
        "ageMin": 3 if d.get("aud") == "kids" else 18,
        "ageMax": 12 if d.get("aud") == "kids" else 45,
        "warmth": max(1, min(5, int(d.get("warmth") or 3))),
        "color": str(d.get("color") or "").strip()[:20],
        "hex": str(d.get("hex") or "").strip(),
        "sizes": str(d.get("sizes") or "").strip()[:60],
        "material": str(d.get("material") or "").strip()[:80],
        "hi": [str(x).strip()[:30] for x in (d.get("hi") or [])[:3] if str(x).strip()],
    }
    if fields["cat"] not in MERCH_CATS:
        fields["cat"] = "夹克"
    if fields["style"] not in MERCH_STYLES:
        fields["style"] = "休闲"
    if fields["aud"] not in MERCH_AUDS:
        fields["aud"] = "unisex"
    if fields["kg"] not in ("boy", "girl", "unisex"):
        fields["kg"] = ""
    if not re.match(r"^#[0-9A-Fa-f]{6}$", fields["hex"]):
        fields["hex"] = "#8899AA"
    if not fields["name"]:
        fields["name"] = fields["color"] + fields["cat"]
    return {"ok": True, "fields": fields, "channel": chan["id"]}


def merch_ai_image(img_b64, fields, mode="product"):
    """把随手拍的照片重绘成专业电商形象图（平铺白底 / 模特上身两种模式）。"""
    _, _, data_url = merch_img_dataurl(img_b64)
    f = fields if isinstance(fields, dict) else {}
    cat = str(f.get("cat") or "夹克")
    noun = CAT_EN_NOUN.get(cat, "the garment")
    name = str(f.get("name") or "")[:60]
    color = str(f.get("color") or "")
    hi = ", ".join(str(x) for x in (f.get("hi") or [])[:3])
    if mode == "model":
        prompt = (
            "Create ONE professional e-commerce fashion lookbook photo of a model wearing the EXACT SAME " +
            noun + (" named \"" + name + "\"" if name else "") + " from the input photo.\n"
            "ABSOLUTE RULE: the garment MUST remain the SAME KIND and design as in the input (" + noun +
            "), with identical colour, collar, sleeves, length, buttons, zippers, pockets, prints and fabric texture. "
            "Never redesign or replace it with another clothing type.\n"
            "Studio setting: seamless plain VERY LIGHT grey background (#f2f2f2), soft even high-key lighting, "
            "neat confident standing pose, whole garment clearly visible and unobstructed, sharp focus, "
            "magazine-quality commercial photography, photorealistic.\n"
            "Remove everything else: no props, no handbags, no phones, no sports equipment, no scenery, "
            "no other people, no text, no logo overlay, no watermark, no border."
        )
        size = "1024x1365"
    else:
        prompt = (
            "Extract ONE " + noun + (" named \"" + name + "\"" if name else "") +
            " from the input photo and redraw it as a clean professional e-commerce product photo.\n"
            "ABSOLUTE RULE: the output MUST be the SAME KIND of object as in the input, namely " + noun +
            ". A shoe stays a shoe, a hat stays a hat, trousers stay trousers, a jacket stays a jacket. "
            "Never turn it into a different garment type.\n"
            "Rules: 1. Keep the exact same silhouette, colours, prints, pattern placement, buttons, zippers, "
            "pockets, trims, logos and fabric texture; do not redesign or add decoration. "
            "2. Lay it flat and symmetric, front side up, shot from directly above, sleeves/legs spread out "
            "naturally, never folded or overlapping. "
            "3. Seamless plain VERY LIGHT grey background (#f2f2f2), evenly lit, whole item fully inside the "
            "frame with a faint natural shadow underneath. "
            "4. Remove everything else: no person, no hands, no hanger, no mannequin, no other clothes, "
            "no props, no text, no watermark, no border. "
            "5. Soft even studio lighting, sharp focus, catalog quality, photorealistic."
        )
        size = "1024x1024"
    if color:
        prompt += "\nDominant garment colour: " + color + "."
    if hi:
        prompt += "\nKey features to preserve: " + hi + "."
    res, chan = call_with_failover("image", {
        "model": MODEL, "prompt": prompt, "image": [data_url],
        "size": size, "n": 1, "response_format": "b64_json",
    }, max_tries=3, timeout=75)
    raw = extract_image_bytes(res)
    if not raw:
        try:
            url = (res.get("data") or [{}])[0].get("url") or ""
            if url.startswith("http"):
                with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": UA}), timeout=30) as r:
                    raw = r.read()
        except Exception:
            raw = b""
    ext = merch_detect_img_ext(raw or b"")
    if not ext:
        raise RuntimeError("形象图生成未返回有效图片，请重试")
    mime = "image/jpeg" if ext == "jpg" else "image/" + ext
    return {"ok": True, "img_b64": "data:%s;base64,%s" % (mime, base64.b64encode(raw).decode("ascii")),
            "mode": mode, "channel": chan["id"], "bytes": len(raw)}


# 内置目录（APK 里的那 250 款）在孪生台留一份副本，让 /match 与曝光轮转
# 覆盖「静态内置 + 商家动态」的完整目录，所有服饰都参与公平展示。
STATIC_CATALOG = os.path.join(KIOSK_DIR, "catalog.json")
_static_cache = {"mtime": 0.0, "items": []}


def static_catalog_items():
    try:
        mt = os.path.getmtime(STATIC_CATALOG)
    except OSError:
        return []
    if _static_cache["mtime"] != mt or not _static_cache["items"]:
        try:
            with open(STATIC_CATALOG, "r", encoding="utf-8") as f:
                d = json.load(f)
            _static_cache["mtime"] = mt
            _static_cache["items"] = d.get("items") or []
        except Exception:
            return _static_cache["items"] or []
    return _static_cache["items"]


# ================= 小车互联网中转（ESP32 长轮询 + 手机 HTTP 转发） =================
# 车在家庭路由器/热点内网，没有公网 IP；车主动每 ~150ms 来 /car/poll 领指令并带状态。
# 手机（App 的“互联网”链路）把 /car/status /car/api?l=&r=&ms= /car/stop /car/estop /car/clear
# 打到孪生台，孪生台把指令放进该车 pending 槽，车下一次轮询取走执行。
RELAY_LOCK = threading.Lock()
RELAY_CARS = {}
RELAY_OFFLINE_SEC = 4.0

# 互联网中转（单车默认 id=car1）

# ================= v3.11.0 广告机远程运维辅助 =================

def kiosk_client_ip(handler):
    for h in ("CF-Connecting-IP", "X-Forwarded-For", "X-Real-IP"):
        v = handler.headers.get(h) or ""
        if v:
            return v.split(",")[0].strip()[:64]
    try:
        return handler.client_address[0][:64]
    except Exception:
        return ""


def kiosk_tok_ok(handler, q=None, body=None):
    tok = handler.headers.get("X-Voice-Token") or handler.headers.get("X-Kiosk-Token") or ""
    if not tok and q:
        tok = (q.get("token") or [""])[0]
    if not tok and isinstance(body, dict):
        tok = str(body.get("token") or "")
    return tok == KIOSK_TOKEN


def kiosk_admin_ok(handler, q=None, body=None):
    tok = handler.headers.get("X-Admin-Token") or ""
    if not tok and q:
        tok = (q.get("admin_token") or [""])[0]
    if not tok and isinstance(body, dict):
        tok = str(body.get("admin_token") or "")
    if not tok:
        return False
    try:
        return bool(merch_admin_auth(merch_load(), tok))
    except Exception:
        return False


def _remote_load(path, default):
    try:
        if os.path.isfile(path):
            with open(path, "r", encoding="utf-8") as f:
                return json.load(f)
    except Exception:
        pass
    return default


def _remote_save(path, obj):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(obj, f, ensure_ascii=False)
    os.replace(tmp, path)


def _safe_did(did):
    s = re.sub(r"[^A-Za-z0-9_.-]", "_", str(did or "unknown"))[:64]
    return s or "unknown"


def kiosk_report_records(limit=5000):
    if not os.path.isfile(KIOSK_LOG):
        return []
    try:
        with open(KIOSK_LOG, "r", encoding="utf-8", errors="replace") as f:
            lines = f.readlines()[-limit:]
    except OSError:
        return []
    out = []
    for ln in lines:
        ln = ln.strip()
        if not ln:
            continue
        i = ln.find("{")
        try:
            rec = json.loads(ln[i:] if i >= 0 else ln)
            if isinstance(rec, dict):
                out.append(rec)
        except Exception:
            out.append({"ts": "", "event": "raw", "detail": ln[:400]})
    return out


def kiosk_device_status(limit=8000):
    recs = kiosk_report_records(limit)
    devices = {}
    for r in recs:
        did = str(r.get("did") or "unknown")
        d = devices.setdefault(did, {
            "did": did, "first_ts": r.get("ts") or "", "last_ts": r.get("ts") or "",
            "last_event": "", "last_detail": "", "local": r.get("local"), "ver": "",
            "model": "", "ip": "", "stat": None, "stat_ts": "", "events": 0, "counts": {},
        })
        ev = str(r.get("event") or "")
        if r.get("ts"):
            d["last_ts"] = r.get("ts")
            if not d["first_ts"]:
                d["first_ts"] = r.get("ts")
        d["last_event"] = ev
        d["last_detail"] = str(r.get("detail") or "")[:300]
        d["events"] += 1
        d["counts"][ev] = d["counts"].get(ev, 0) + 1
        for k in ("ver", "model", "ip"):
            if r.get(k):
                d[k] = r.get(k)
        if r.get("local") is not None:
            d["local"] = r.get("local")
        if ev == "stat" and isinstance(r.get("meta"), dict):
            d["stat"] = r.get("meta")
            d["stat_ts"] = r.get("ts") or ""
    now = time.time()
    for d in devices.values():
        age = None
        try:
            age = int(now - time.mktime(time.strptime(d["last_ts"], "%Y-%m-%d %H:%M:%S")))
        except Exception:
            pass
        d["age_sec"] = age
        d["online"] = age is not None and age <= 150
        d["counts"] = dict(sorted(d["counts"].items(), key=lambda kv: -kv[1])[:20])
    return devices


def kiosk_cmds_load():
    v = _remote_load(KIOSK_CMD_FILE, [])
    return v if isinstance(v, list) else []


def kiosk_cmds_save(lst):
    if len(lst) > 300:
        lst = lst[-300:]
    _remote_save(KIOSK_CMD_FILE, lst)


def kiosk_cam_meta_load():
    v = _remote_load(KIOSK_CAM_META, {})
    return v if isinstance(v, dict) else {}


def kiosk_tryons_load():
    v = _remote_load(KIOSK_TRYON_INDEX, [])
    return v if isinstance(v, list) else []


def kiosk_tryons_save(lst):
    if len(lst) > 300:
        lst = lst[-300:]
    _remote_save(KIOSK_TRYON_INDEX, lst)


def kiosk_decode_image(b64):
    """解码纯 base64 或 data:image/...;base64,xxx，返回 (bytes, ext) 或抛异常。"""
    s = str(b64 or "").strip()
    if s.startswith("data:"):
        s = s.split(",", 1)[-1]
    raw = base64.b64decode(s, validate=False)
    if len(raw) < 32:
        raise ValueError("图片数据为空")
    if raw[:3] == b"\xff\xd8\xff":
        return raw, "jpg"
    if raw[:8] == b"\x89PNG\r\n\x1a\n":
        return raw, "png"
    if raw[:4] == b"RIFF" and raw[8:12] == b"WEBP":
        return raw, "webp"
    raise ValueError("不是有效的 JPEG/PNG/WebP 图片")


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        msg = fmt % args
        if "/api/tasks/result" not in msg and "/api/ai/result" not in msg and "/data/" not in msg:
            print("[twin] " + msg, flush=True)

    def send_json(self, obj, status=200, extra_headers=None):
        raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        for k, v in (extra_headers or {}).items():
            if isinstance(v, (list, tuple)):
                for item in v:
                    self.send_header(k, item)
            else:
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(raw)

    def send_bytes(self, raw, content_type="application/octet-stream", status=200, extra_headers=None):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        for k, v in (extra_headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(raw)

    def read_body(self):
        n = int(self.headers.get("Content-Length", "0") or "0")
        if n <= 0 or n > 30 * 1024 * 1024:
            return {}
        try:
            return json.loads(self.rfile.read(n).decode("utf-8"))
        except Exception:
            return {}

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "*")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def handle_car_relay(self, p, q):
        cid = (q.get("id") or ["car1"])[0] or "car1"
        cid = re.sub(r"[^A-Za-z0-9_-]", "", cid)[:32] or "car1"
        now = time.time()
        with RELAY_LOCK:
            car = RELAY_CARS.setdefault(cid, {"pending": None, "st": "", "seen": 0.0})
            if p == "/car/poll":
                st = (q.get("st") or [""])[0]
                if st:
                    try:
                        car["st"] = urllib.parse.unquote(st)[:200]
                    except Exception:
                        car["st"] = st[:200]
                car["seen"] = now
                cmd = car.get("pending") or "NONE"
                car["pending"] = None
                return self.send_bytes(cmd.encode("utf-8"), "text/plain; charset=utf-8")
            if p == "/car/status":
                alive = (now - (car.get("seen") or 0.0)) < RELAY_OFFLINE_SEC
                if alive:
                    body = "ONLINE %s" % (car.get("st") or "relay ok")
                else:
                    ago = int(now - car["seen"]) if car.get("seen") else -1
                    body = "OFFLINE 小车未接入中转" + (" (上次%ds前)" % ago if ago >= 0 else "")
                return self.send_bytes(body.encode("utf-8"), "text/plain; charset=utf-8")
            if p in ("/car/api", "/car/stop", "/car/estop", "/car/clear"):
                if p == "/car/api":
                    try:
                        l = int(float((q.get("l") or ["0"])[0] or 0))
                        r = int(float((q.get("r") or ["0"])[0] or 0))
                        ms = int(float((q.get("ms") or ["400"])[0] or 400))
                    except Exception:
                        l, r, ms = 0, 0, 400
                    l = max(-100, min(100, l))
                    r = max(-100, min(100, r))
                    ms = max(0, min(10000, ms))
                    cmd = "DRIVE %d %d %d" % (l, r, ms)
                else:
                    cmd = p.rsplit("/", 1)[-1].upper()
                car["pending"] = cmd
                return self.send_bytes(("OK " + cmd).encode("utf-8"), "text/plain; charset=utf-8")
        return self.send_json({"error": "unknown car endpoint"}, 404)

    def _sc_ok(self, p, q, body=None):
        """独立后台门禁：业务接口必须携带本实例随机生成的 sharecode（或有效的设备令牌）。
        每位部署者的 share_code 都不同且自动生成，相当于各自独立后台的访问凭证。"""
        protected = ("/api/", "/v1/", "/admin/", "/app/", "/catalog", "/match", "/ads/", "/ai/")
        if not any(p == pre or p.startswith(pre) for pre in protected):
            return True
        tok = self.headers.get("X-Voice-Token") or self.headers.get("X-Kiosk-Token") or ""
        if KIOSK_TOKEN and tok == KIOSK_TOKEN:
            return True
        sc = ""
        vals = q.get("sharecode") if isinstance(q, dict) else None
        if vals:
            sc = str(vals[0] or "")
        if not sc and isinstance(body, dict):
            sc = str(body.get("sharecode") or "")
        return bool(SHARE_CODE) and sc == SHARE_CODE

    def do_GET(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        p = u.path
        if not self._sc_ok(p, q):
            return self.send_json({"ok": False, "error": "sharecode 无效：请使用部署者提供的独立后台链接（?sharecode=你的分享码）"}, 403)

        if p.startswith("/car/"):
            return self.handle_car_relay(p, q)

        if p == "/v1/models":
            items = []
            for mid in (MODEL, FALLBACK_MODEL, CHAT_MODEL, VIDEO_MODEL):
                if mid and not any(x["id"] == mid for x in items):
                    items.append({"id": mid, "object": "model", "owned_by": "system",
                                  "supported_endpoint_types": ["openai"]})
            return self.send_json({"object": "list", "data": items})

        if p == "/api/config":
            db = merch_load()
            docs_cfg = db.get("docs_cfg") or {}
            return self.send_json({
                "ok": True,
                "model": MODEL,
                "fallback_model": FALLBACK_MODEL,
                "chat_model": CHAT_MODEL,
                "endpoint": "/v1/images/generations",
                "chat_endpoint": "/v1/chat/completions",
                "task_endpoint": "/api/tasks",
                "tryon_endpoint": "/api/ai/tryon",
                "upstream": GATEWAY_BASE + "/images/generations",
                "gateway": GATEWAY_SITE,
                "ai_key_configured": bool(CHANNELS),
                "share_code": SHARE_CODE,
                "bizUrl": str(CFG.get("biz_url") or ""),
                "merchant_docs": {
                    "require_storefront": bool(docs_cfg.get("require_storefront")),
                    "require_interior": bool(docs_cfg.get("require_interior")),
                    "require_license": bool(docs_cfg.get("require_license")),
                },
                "merchant_sms_enabled": bool(docs_cfg.get("sms_enabled") and MERCH_SMS_KEY and MERCH_SMS_TPL_ID),
            })

        if p.startswith("/api/diag/") and p != "/api/diag":
            return self.send_json({"ok": False, "error": "开源版仅支持 new.aiwyq.bond 统一接口，请访问 /api/diag 检查配置"})

        if p == "/api/diag":
            ok = bool(CHANNELS)
            out = {
                "ok": True, "preferred_base": GATEWAY_BASE, "gateway": GATEWAY_SITE,
                "channels_active": len(CHANNELS), "api_key_configured": ok,
                "hint": "" if ok else NO_KEY_HINT,
            }
            if ok:
                t0 = time.time()
                try:
                    r = http_json(GATEWAY_BASE + "/models", None, CHANNELS[0]["key"], timeout=25, method="GET")
                    out["models_probe"] = {
                        "ok": True, "ms": int((time.time() - t0) * 1000),
                        "data": [m.get("id") for m in (r.get("data") or []) if isinstance(m, dict)][:30],
                    }
                except Exception as e:
                    out["models_probe"] = {"ok": False, "ms": int((time.time() - t0) * 1000),
                                           "error": "%s: %s" % (type(e).__name__, str(e)[:160])}
            return self.send_json(out)

        if p == "/api/channels":
            return self.send_json({
                "ok": True, "total": len(CHANNELS),
                "channels": [{"id": c["id"], "name": c.get("name", ""), "models": c.get("models", ""),
                              "status": c.get("status", "1")} for c in CHANNELS],
            })

        if p == "/api/tasks" or p == "/api/ai/tryon":
            job_id = (q.get("id") or [""])[0]
            with LOCK:
                job = JOBS.get(job_id)
            if not job:
                return self.send_json({"state": "error", "error": "任务不存在或已过期"}, 404)
            return self.send_json(job)

        # v3.9.0 跨年新年季：扫码取合成图（公开 GET，短随机 ID 不可枚举）
        if p == "/api/ai/nyimg":
            nid = (q.get("id") or [""])[0]
            if not re.match(r"^[a-f0-9]{16,40}$", nid):
                return self.send_json({"error": "无效图片 ID"}, 400)
            for ext, ctype in ((".jpg", "image/jpeg"), (".png", "image/png")):
                fp = os.path.join(NY_DIR, nid + ext)
                if os.path.isfile(fp):
                    try:
                        with open(fp, "rb") as f:
                            return self.send_bytes(f.read(), ctype)
                    except OSError:
                        break
            return self.send_json({"error": "图片不存在或已过期"}, 404)

        if p == "/api/tasks/result" or p == "/api/ai/result":
            job_id = (q.get("id") or [""])[0]
            if not job_id.isalnum():
                return self.send_json({"error": "无效任务 ID"}, 400)
            fp = os.path.join(RESULTS_DIR, job_id + ".png")
            with LOCK:
                job = JOBS.get(job_id)
            if os.path.isfile(fp):
                with open(fp, "rb") as f:
                    return self.send_bytes(f.read(), "image/png")
            if job and job.get("result") is not None:
                return self.send_json(job["result"])
            return self.send_json({"error": "结果不存在或尚未完成"}, 404)

        # ================= 广告机自带更新服务 =================
        if p == "/app/version":
            if not os.path.isfile(KIOSK_UPDATE):
                return self.send_json({"error": "no release"}, 404)
            try:
                with open(KIOSK_UPDATE, "r", encoding="utf-8") as f:
                    meta = json.load(f)
            except Exception as e:
                return self.send_json({"error": "bad release meta: %s" % e}, 500)
            return self.send_json(meta)

        if p == "/app/download":
            if not os.path.isfile(KIOSK_APK):
                return self.send_json({"error": "no apk"}, 404)
            total = os.path.getsize(KIOSK_APK)
            start = 0
            off = (q.get("offset") or [""])[0]
            rng = self.headers.get("Range") or ""
            m = re.match(r"bytes=(\d+)-", rng)
            if off.isdigit():
                start = int(off)
            elif m:
                start = int(m.group(1))
            if start > total or start < 0:
                return self.send_json({"error": "offset out of range", "size": total}, 416)
            if start == total:
                return self.send_json({"error": "already complete", "size": total}, 416)
            with open(KIOSK_APK, "rb") as f:
                if start:
                    f.seek(start)
                data = f.read()
            headers = {"Content-Range": "bytes %d-%d/%d" % (start, start + len(data) - 1, total),
                       "Accept-Ranges": "bytes", "X-Total-Size": str(total)}
            status = 206 if start else 200
            return self.send_bytes(data, "application/vnd.android.package-archive",
                                   status=status, extra_headers=headers)

        if p == "/app/merch":
            # 运维备份：导出完整商铺数据（含商家 token/曝光计数），重新部署前由发布脚本拉回本地
            tok = self.headers.get("X-Kiosk-Token") or (q.get("token") or [""])[0]
            if tok != KIOSK_TOKEN:
                return self.send_json({"ok": False, "error": "unauthorized"}, 401)
            if not os.path.isfile(MERCH_DB):
                return self.send_json({"ok": True, "db": merch_default_db()})
            with open(MERCH_DB, "r", encoding="utf-8") as f:
                return self.send_json({"ok": True, "db": json.load(f)})

        if p == "/app/log":
            # 遥测查询（运维用）：返回最后 N 行。含设备/客流信息，需 kiosk_token。
            tok = self.headers.get("X-Kiosk-Token") or (q.get("token") or [""])[0]
            if tok != KIOSK_TOKEN:
                return self.send_json({"ok": False, "error": "unauthorized"}, 401)
            if not os.path.isfile(KIOSK_LOG):
                return self.send_json({"ok": True, "lines": []})
            n = int((q.get("n") or ["40"])[0] or "40")
            n = max(1, min(n, 500))
            with open(KIOSK_LOG, "r", encoding="utf-8", errors="replace") as f:
                lines = f.readlines()
            return self.send_json({"ok": True, "total": len(lines),
                                   "lines": [l.rstrip("\n") for l in lines[-n:]]})

        # ================= v3.11.0 广告机遥测 / 状态 / 实时摄像头 / 试穿图 =================
        if p == "/app/telemetry":
            tok = self.headers.get("X-Kiosk-Token") or self.headers.get("X-Admin-Token") or (q.get("token") or [""])[0] or (q.get("admin_token") or [""])[0]
            if tok != KIOSK_TOKEN and not kiosk_admin_ok(self, q):
                return self.send_json({"ok": False, "error": "unauthorized"}, 401)
            try:
                limit = int((q.get("limit") or ["1000"])[0] or "1000")
            except Exception:
                limit = 1000
            limit = max(1, min(limit, 5000))
            did_f = (q.get("did") or [""])[0]
            ev_f = (q.get("event") or [""])[0]
            since = (q.get("since") or [""])[0]
            recs = kiosk_report_records(20000)
            out = []
            for r in recs:
                if did_f and str(r.get("did") or "unknown") != did_f:
                    continue
                if ev_f and not str(r.get("event") or "").startswith(ev_f):
                    continue
                if since and str(r.get("ts") or "") < since:
                    continue
                out.append(r)
            total = len(out)
            out = out[-limit:]
            return self.send_json({"ok": True, "total": total, "count": len(out),
                                   "server_time": time.strftime("%Y-%m-%d %H:%M:%S"), "records": out})

        if p == "/app/status":
            if not kiosk_tok_ok(self, q) and not kiosk_admin_ok(self, q):
                return self.send_json({"ok": False, "error": "unauthorized"}, 401)
            devs = kiosk_device_status()
            cam_meta = kiosk_cam_meta_load()
            for did, d in devs.items():
                cm = cam_meta.get(did)
                if isinstance(cm, dict):
                    d["cam"] = cm
            cmds = kiosk_cmds_load()
            return self.send_json({
                "ok": True, "server_time": time.strftime("%Y-%m-%d %H:%M:%S"),
                "server_epoch": int(time.time()),
                "devices": sorted(devs.values(), key=lambda x: x.get("last_ts") or "", reverse=True),
                "pending_cmds": sum(1 for c in cmds if c.get("status") == "pending"),
                "online_cmds": sum(1 for c in cmds if c.get("status") in ("pending", "delivered")),
            })

        if p == "/app/cam/latest":
            if not (kiosk_tok_ok(self, q) or kiosk_admin_ok(self, q)):
                return self.send_json({"ok": False, "error": "unauthorized"}, 401)
            meta = kiosk_cam_meta_load()
            did = (q.get("did") or [""])[0]
            if not did:
                if len(meta) == 1:
                    did = next(iter(meta))
                elif meta:
                    did = sorted(meta.keys(), key=lambda k: meta[k].get("ts", ""), reverse=True)[0]
            key = _safe_did(did)
            for ext, ct in (("jpg", "image/jpeg"), ("png", "image/png")):
                fp = os.path.join(KIOSK_CAM_DIR, key + "." + ext)
                if os.path.isfile(fp):
                    try:
                        with open(fp, "rb") as f:
                            raw = f.read()
                        m = meta.get(did) or meta.get(key) or {}
                        self.send_bytes(raw, ct, extra_headers={
                            "Cache-Control": "no-store",
                            "X-Frame-Ts": str(m.get("ts") or ""),
                            "X-Frame-Live": "1" if m.get("live") else "0",
                        })
                        return
                    except OSError:
                        break
            return self.send_json({"ok": False, "error": "no camera frame yet", "did": did}, 404)

        if p == "/app/cam/stream":
            if not (kiosk_tok_ok(self, q) or kiosk_admin_ok(self, q)):
                return self.send_json({"ok": False, "error": "unauthorized"}, 401)
            meta = kiosk_cam_meta_load()
            did = (q.get("did") or [""])[0]
            if not did:
                if len(meta) == 1:
                    did = next(iter(meta))
                elif meta:
                    did = sorted(meta.keys(), key=lambda k: meta[k].get("ts", ""), reverse=True)[0]
            key = _safe_did(did)
            try:
                max_sec = float((q.get("max") or ["300"])[0] or "300")
            except Exception:
                max_sec = 300.0
            max_sec = max(5.0, min(max_sec, 900.0))
            self.send_response(200)
            self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            self.close_connection = True
            t0 = time.time()
            last_sig = None
            idle_since = None
            try:
                while time.time() - t0 < max_sec:
                    fp = None
                    for ext in ("jpg", "png"):
                        cand = os.path.join(KIOSK_CAM_DIR, key + "." + ext)
                        if os.path.isfile(cand):
                            fp = cand
                            break
                    if fp:
                        try:
                            st = os.stat(fp)
                            sig = (st.st_mtime_ns, st.st_size)
                            if sig != last_sig:
                                with open(fp, "rb") as f:
                                    raw = f.read()
                                hdr = (b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " +
                                       str(len(raw)).encode("ascii") + b"\r\n\r\n")
                                self.wfile.write(hdr + raw + b"\r\n")
                                self.wfile.flush()
                                last_sig = sig
                                idle_since = None
                        except OSError:
                            pass
                    if idle_since is None:
                        idle_since = time.time()
                    elif time.time() - idle_since > 15:
                        break
                    time.sleep(0.25)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                pass
            return

        if p == "/app/tryon/list":
            if not (kiosk_tok_ok(self, q) or kiosk_admin_ok(self, q)):
                return self.send_json({"ok": False, "error": "unauthorized"}, 401)
            try:
                limit = int((q.get("limit") or ["50"])[0] or "50")
            except Exception:
                limit = 50
            limit = max(1, min(limit, 200))
            did_f = (q.get("did") or [""])[0]
            lst = kiosk_tryons_load()
            if did_f:
                lst = [e for e in lst if e.get("did") == did_f]
            out = []
            for e in reversed(lst[-limit:]):
                x = dict(e)
                x.pop("file", None)
                out.append(x)
            return self.send_json({"ok": True, "total": len(lst), "items": out})

        if p == "/app/tryon/img":
            if not (kiosk_tok_ok(self, q) or kiosk_admin_ok(self, q)):
                return self.send_json({"ok": False, "error": "unauthorized"}, 401)
            tid = (q.get("id") or [""])[0]
            if not re.match(r"^[a-zA-Z0-9_-]{6,48}$", tid):
                return self.send_json({"ok": False, "error": "bad id"}, 400)
            entry = None
            for e in kiosk_tryons_load():
                if e.get("id") == tid:
                    entry = e
                    break
            if not entry:
                return self.send_json({"ok": False, "error": "not found"}, 404)
            ext = entry.get("ext") or "jpg"
            fp = os.path.join(KIOSK_TRYON_DIR, tid + "." + ext)
            if not os.path.isfile(fp):
                return self.send_json({"ok": False, "error": "not found"}, 404)
            ct = {"jpg": "image/jpeg", "png": "image/png", "webp": "image/webp"}.get(ext, "application/octet-stream")
            try:
                with open(fp, "rb") as f:
                    raw = f.read()
                return self.send_bytes(raw, ct, extra_headers={"Cache-Control": "private, max-age=3600"})
            except OSError:
                return self.send_json({"ok": False, "error": "read failed"}, 500)

        # ================= 商铺：动态目录 / 商品图 / 智能匹配排序 =================
        if p == "/catalog/dynamic":
            # 广告机前台启动时拉取：商家注册后添加的服饰自动出现在前台目录
            return self.send_json(merch_public_catalog())

        if p.startswith("/catalog/img/"):
            ref = p[len("/catalog/img/"):].strip("/")
            if not re.match(r"^[a-z0-9][a-z0-9._-]{1,47}$", ref):
                return self.send_json({"error": "bad ref"}, 400)
            db = merch_load()
            # 资质图文件名形如 m1001_storefront.jpg / m1001_interior.png / m1001_license.jpg / m1001_wechat.png
            # 商品图文件名形如 m1001-001.jpg / m1001-002.png
            doc_type = None
            bare_ref = ref
            if "_" in ref:
                # 尝试拆出资质类型后缀
                m2 = re.match(r"^([a-z0-9]+)_(storefront|interior|license|wechat)$", ref.split(".")[0])
                if m2:
                    bare_ref = m2.group(1)
                    doc_type = m2.group(2)
            is_doc = doc_type is not None
            it = None if is_doc else db["items"].get(ref)
            m = None
            own = False
            hdr_mid = self.headers.get("X-Merchant-Id") or ""
            hdr_tok = self.headers.get("X-Merchant-Token") or ""
            admin_ok = bool(merch_admin_auth(db, self.headers.get("X-Admin-Token") or ""))
            if is_doc:
                m = db["merchants"].get(bare_ref)
                own = admin_ok or bool(m and merch_auth(db, bare_ref, hdr_tok))
                if doc_type == "wechat":
                    # 微信二维码：审核通过的商家对广告机前台公开；未审核仅商家本人/管理员可预览
                    if not own and not (m and m.get("status") == "approved"):
                        return self.send_json({"error": "image not found"}, 404)
                elif not own or not m:
                    return self.send_json({"error": "image not found"}, 404)
            else:
                m = db["merchants"].get((it or {}).get("shop", "")) if it else None
                own = bool(it and hdr_mid == it.get("shop") and merch_auth(db, hdr_mid, hdr_tok))
                if not own and (not it or not it.get("active", True) or not m or m.get("status") != "approved"):
                    return self.send_json({"error": "image not found"}, 404)
            for ext in ("jpg", "png", "webp"):
                # 资质图用 <mid>_<type>.<ext>；商品图用 <item_id>.<ext>
                if is_doc:
                    fp = os.path.join(MERCH_IMG_DIR, "%s_%s.%s" % (bare_ref, doc_type, ext))
                else:
                    fp = os.path.join(MERCH_IMG_DIR, ref + "." + ext)
                if os.path.isfile(fp):
                    with open(fp, "rb") as f:
                        return self.send_bytes(f.read(), "image/" + ext,
                                               extra_headers={"Cache-Control": "public, max-age=86400"})
            return self.send_json({"error": "image not found"}, 404)

        if p == "/match":
            # 服务端排序：fit（上身效果）+ 公平曝光轮转（保证全目录都有机会展示）
            try:
                pf = json.loads((q.get("pf") or ["{}"])[0])
            except Exception:
                return self.send_json({"ok": False, "error": "pf 需为 JSON"}, 400)
            season = (q.get("season") or [season_now()])[0]
            if season not in SEASON_IDEAL_WARMTH:
                season = season_now()
            limit = int((q.get("limit") or ["40"])[0] or "40")
            limit = max(8, min(limit, 200))
            return self.send_json(merch_match(pf, season, limit))

        # 静态文件（管理台页面 / 数据包 / SDK）；禁止泄露密钥与源码
        rel = p.lstrip("/") or "index.html"
        base = os.path.basename(rel).lower()
        if ".." in rel or rel.startswith(".") or base in (
                "config.json", "models.json", "channels.json", "server.py", "channel_sql_batches.json",
                "sync_cloud.mjs") \
                or base.endswith((".py", ".pyc", ".pyo", ".log", ".bak", ".orig", ".swp")) \
                or ".bak" in base or rel.startswith(("kiosk/", "__pycache__/")):
            return self.send_json({"error": "forbidden"}, 403)
        fp = os.path.join(ROOT, rel)
        if os.path.isdir(fp):
            fp = os.path.join(fp, "index.html")
        if not os.path.isfile(fp):
            return self.send_json({"error": "not found"}, 404)
        ct = mimetypes.guess_type(fp)[0] or "application/octet-stream"
        if fp.endswith(".gz"):
            ct = "application/gzip"
        with open(fp, "rb") as f:
            return self.send_bytes(f.read(), ct)

    def do_POST(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        p = u.path
        body = self.read_body()
        if not self._sc_ok(p, q, body):
            return self.send_json({"ok": False, "error": "sharecode 无效：请使用部署者提供的独立后台链接（?sharecode=你的分享码）"}, 403)

        if p == "/api/auth/device":
            sid = "bo_sid=" + secrets.token_hex(16)
            rsc = "__wb_rsc=" + secrets.token_hex(12)
            return self.send_json({"ok": True, "model": MODEL}, extra_headers={
                "Set-Cookie": [
                    rsc + "; Path=/; SameSite=Lax",
                    sid + "; Path=/; SameSite=Lax",
                ],
            })

        if p == "/api/channels/reload":
            load_channels()
            return self.send_json({"ok": True, "channels_active": len(CHANNELS)})

        # ================= 商铺后端：管理员审核 / 注册 / 登录 / 上架 / 曝光轮转 =================
        if p == "/admin/login":
            username = str(body.get("username") or "").strip().lower()
            password = str(body.get("password") or "")
            with LOCK:
                db = merch_load()
                a = db["admin"]
                if username != a.get("username") or merch_hash(password, a["salt"]) != a["pw_hash"]:
                    return self.send_json({"ok": False, "error": "管理员账号或密码不正确"}, 401)
                token = secrets.token_urlsafe(24)
                a["token"] = token
                merch_save(db)
            return self.send_json({"ok": True, "token": token, "username": a["username"]})

        if p in ("/admin/kiosk/overview", "/admin/kiosk/cmd"):
            atok = str(body.get("admin_token") or self.headers.get("X-Admin-Token") or "").strip()
            dbb = merch_load()
            a0 = merch_admin_auth(dbb, atok)
            if not a0:
                return self.send_json({"ok": False, "error": "管理员未登录或登录已失效"}, 401)
            if p.endswith("/overview"):
                devs = kiosk_device_status()
                cam_meta = kiosk_cam_meta_load()
                for did, d in devs.items():
                    if did in cam_meta:
                        d["cam"] = cam_meta[did]
                # 只有摄像头帧、还没有遥测的设备也列出来
                for did, cm in cam_meta.items():
                    if did not in devs:
                        devs[did] = {"did": did, "online": False, "last_ts": cm.get("ts") or "",
                                     "last_event": "cam", "ver": "", "local": None, "stat": None,
                                     "events": 0, "cam": cm}
                try:
                    limit = int(body.get("limit") or 80)
                except Exception:
                    limit = 80
                limit = max(1, min(limit, 500))
                recs = kiosk_report_records(4000)
                events = list(reversed(recs[-limit:]))
                return self.send_json({
                    "ok": True,
                    "server_time": time.strftime("%Y-%m-%d %H:%M:%S"),
                    "server_epoch": int(time.time()),
                    "devices": sorted(devs.values(), key=lambda x: x.get("last_ts") or "", reverse=True),
                    "commands": list(reversed(kiosk_cmds_load()[-40:])),
                    "tryons": list(reversed(kiosk_tryons_load()[-60:])),
                    "cam_meta": cam_meta,
                    "events": events,
                })
            action = str(body.get("action") or "")
            if action not in ("reboot", "restart_app", "update", "cam_on", "ping"):
                return self.send_json({"ok": False, "error": "不支持的指令"}, 400)
            target = str(body.get("did") or body.get("target") or "").strip()[:64]
            if not target or target == "*":
                return self.send_json({"ok": False, "error": "请指定目标设备 did"}, 400)
            raw_payload = body.get("payload") if isinstance(body.get("payload"), dict) else {}
            if action == "cam_on":
                try:
                    secs = int(raw_payload.get("seconds", 120) or 120)
                except Exception:
                    secs = 120
                payload = {"seconds": max(10, min(secs, 900))}
            elif action == "update":
                payload = {"force": bool(raw_payload.get("force", False))}
            else:
                payload = {}
            now_s = time.strftime("%Y-%m-%d %H:%M:%S")
            cmd = {
                "id": "cmd_" + secrets.token_hex(6),
                "action": action, "did": target, "payload": payload,
                "status": "pending", "created_at": now_s,
                "created_by": a0.get("username", "admin"),
                "note": str(body.get("note") or "")[:120],
            }
            with REMOTE_LOCK:
                lst = kiosk_cmds_load()
                lst.append(cmd)
                kiosk_cmds_save(lst)
            return self.send_json({"ok": True, "cmd": cmd})

        if p.startswith("/admin/"):
            atok = str(body.get("admin_token") or self.headers.get("X-Admin-Token") or "").strip()
            action = p[len("/admin/"):].strip("/")
            with LOCK:
                db = merch_load()
                a = merch_admin_auth(db, atok)
                if not a:
                    return self.send_json({"ok": False, "error": "管理员未登录或登录已失效"}, 401)
                if action == "me":
                    ms = list(db["merchants"].values())
                    return self.send_json({
                        "ok": True, "admin": {"username": a.get("username")},
                        "docs_cfg": dict(db.get("docs_cfg") or {},
                                         sms_key_set=bool(MERCH_SMS_KEY),
                                         sms_tpl_set=bool(MERCH_SMS_TPL_ID)),
                        "stats": {
                            "pending": sum(1 for m in ms if m.get("status") == "pending"),
                            "approved": sum(1 for m in ms if m.get("status") == "approved"),
                            "rejected": sum(1 for m in ms if m.get("status") == "rejected"),
                            "items": len(db["items"]),
                            "active_items": sum(1 for it in db["items"].values() if it.get("active", True)),
                            "total_expose": sum(int(it.get("expose") or 0) for it in db["items"].values()),
                        },
                    })
                if action == "docs":
                    for k in ("require_storefront", "require_interior", "require_license"):
                        if k in body:
                            db["docs_cfg"][k] = bool(body.get(k))
                    if "sms_enabled" in body:
                        db["docs_cfg"]["sms_enabled"] = bool(body.get("sms_enabled"))
                    db["updated_at"] = time.strftime("%Y-%m-%d %H:%M:%S")
                    merch_save(db)
                    return self.send_json({"ok": True, "docs_cfg": db["docs_cfg"]})
                if action == "password":
                    old_pw = str(body.get("old_password") or "")
                    new_pw = str(body.get("new_password") or "")
                    if merch_hash(old_pw, a["salt"]) != a["pw_hash"]:
                        return self.send_json({"ok": False, "error": "原密码不正确"}, 400)
                    if len(new_pw) < 8:
                        return self.send_json({"ok": False, "error": "新密码至少 8 位"}, 400)
                    a["salt"] = secrets.token_hex(8)
                    a["pw_hash"] = merch_hash(new_pw, a["salt"])
                    a["token"] = ""
                    merch_save(db)
                    return self.send_json({"ok": True, "message": "密码已更新，请重新登录"})
                if action == "merchants":
                    rows = []
                    for m in db["merchants"].values():
                        its = [it for it in db["items"].values() if it.get("shop") == m["id"]]
                        rows.append({
                            "id": m["id"], "username": m.get("username"), "name": m.get("name"),
                            "sub": m.get("sub"), "no": m.get("no"), "floor": m.get("floor"),
                            "route": m.get("route"), "accent": m.get("accent"),
                            "mobile": m.get("mobile", ""), "sms_verified": bool(m.get("sms_verified")),
                            "phone": m.get("phone", ""), "price": int(m.get("price") or 0),
                            "mapX": m.get("mapX"), "mapY": m.get("mapY"),
                            "docs": m.get("docs") or {},
                            "status": m.get("status", "approved"), "note": m.get("note", ""),
                            "created_at": m.get("created_at", ""), "reviewed_at": m.get("reviewed_at", ""),
                            "items": len(its), "active_items": sum(1 for it in its if it.get("active", True)),
                            "expose": sum(int(it.get("expose") or 0) for it in its),
                        })
                    rows.sort(key=lambda r: (0 if r["status"] == "pending" else 1, r["created_at"]))
                    return self.send_json({"ok": True, "merchants": rows})
                if action == "approve":
                    mid = str(body.get("merchant_id") or "").strip()
                    st = str(body.get("status") or "").strip()
                    m = db["merchants"].get(mid)
                    if not m:
                        return self.send_json({"ok": False, "error": "商家不存在"}, 404)
                    if st not in ("approved", "rejected", "pending", "suspended"):
                        return self.send_json({"ok": False, "error": "status 不合法"}, 400)
                    m["status"] = st
                    m["note"] = str(body.get("note") or "")[:120]
                    m["reviewed_at"] = time.strftime("%Y-%m-%d %H:%M:%S")
                    if st != "approved":
                        m["token"] = ""
                    elif not m.get("token"):
                        m["token"] = secrets.token_urlsafe(24)
                    db["updated_at"] = time.strftime("%Y-%m-%d %H:%M:%S")
                    merch_save(db)
                    return self.send_json({"ok": True, "merchant": {
                        "id": m["id"], "name": m.get("name"), "status": st, "note": m.get("note")}})
                return self.send_json({"ok": False, "error": "unknown admin action"}, 404)

        if p == "/merchant/register":
            username = str(body.get("username") or "").strip().lower()
            password = str(body.get("password") or "")
            name = str(body.get("name") or "").strip()
            mobile = str(body.get("mobile") or "").strip()
            if not re.match(r"^[a-z0-9_-]{3,32}$", username):
                return self.send_json({"ok": False, "error": "账号需为 3-32 位字母/数字/下划线"}, 400)
            if len(password) < 6:
                return self.send_json({"ok": False, "error": "密码至少 6 位"}, 400)
            if not name or len(name) > 40:
                return self.send_json({"ok": False, "error": "店铺名称 1-40 字"}, 400)
            with LOCK:
                db = merch_load()
                for m in db["merchants"].values():
                    if m.get("username") == username:
                        return self.send_json({"ok": False, "error": "该账号已注册"}, 409)
                    if mobile and m.get("mobile") == mobile:
                        return self.send_json({"ok": False, "error": "该手机号已被其他店铺绑定"}, 409)
                db["mseq"] = int(db.get("mseq") or 0) + 1
                mid = "m%04d" % (1000 + db["mseq"])
                while mid in db["merchants"]:
                    db["mseq"] += 1
                    mid = "m%04d" % (1000 + db["mseq"])
                salt = secrets.token_hex(8)
                docs_cfg = db.get("docs_cfg") or {}
                # 手机号：开启短信且已配置 key/tpl_id 时必须先发送并验证；未开启时可留空
                sms_ready = bool(docs_cfg.get("sms_enabled") and MERCH_SMS_KEY and MERCH_SMS_TPL_ID)
                if sms_ready:
                    if not re.match(r"^1\d{10}$", mobile):
                        return self.send_json({"ok": False, "error": "请填写正确的手机号"}, 400)
                    sms_code = str(body.get("sms_code") or "").strip()
                    if not merch_check_sms(db, mobile, sms_code):
                        return self.send_json({"ok": False, "error": "手机号验证码不正确或已过期"}, 400)
                else:
                    mobile = re.sub(r"[^\d+]", "", mobile)
                # 对外展示：店铺电话 / 商品价格 / 平面图坐标（百分比 0-100，由注册页平面图点选）
                phone_raw = str(body.get("phone") or "").strip()
                phone = re.sub(r"[^\d+\- ]", "", phone_raw).strip()[:20]
                if phone_raw and not phone:
                    return self.send_json({"ok": False, "error": "店铺电话格式不正确"}, 400)
                if phone and not re.match(r"^[0-9+\-\s]{5,20}$", phone):
                    return self.send_json({"ok": False, "error": "店铺电话格式不正确"}, 400)
                try:
                    shop_price = max(0, min(999999, int(float(body.get("price") or 0))))
                except (TypeError, ValueError):
                    return self.send_json({"ok": False, "error": "商品价格需为整数"}, 400)
                map_x = map_y = None
                if body.get("mapX") not in (None, "") and body.get("mapY") not in (None, ""):
                    try:
                        map_x = round(max(0.0, min(100.0, float(body.get("mapX")))), 2)
                        map_y = round(max(0.0, min(100.0, float(body.get("mapY")))), 2)
                    except (TypeError, ValueError):
                        map_x = map_y = None
                mrec = {
                    "id": mid, "username": username, "salt": salt,
                    "pw_hash": merch_hash(password, salt), "token": "",
                    "status": "pending", "note": "", "reviewed_at": "",
                    "name": name, "sub": str(body.get("sub") or "")[:60],
                    "no": str(body.get("no") or "")[:16], "floor": str(body.get("floor") or "")[:16],
                    "zone": str(body.get("zone") or "")[:30], "route": str(body.get("route") or "")[:120],
                    "tags": [str(x)[:12] for x in (body.get("tags") or [])[:6]],
                    "accent": str(body.get("accent") or "#37C6A8")[:9],
                    "mobile": mobile, "sms_verified": bool(sms_ready),
                    "phone": phone, "price": shop_price, "mapX": map_x, "mapY": map_y,
                    "docs": {},
                    "created_at": time.strftime("%Y-%m-%d %H:%M:%S"),
                }
                docs = body.get("docs") or {}
                # 必填资质由管理员在 docs_cfg 中控制
                required = [k for k, v in MERCH_DOC_TYPES.items() if docs_cfg.get(v["required_key"])]
                for k in required:
                    if not str(docs.get(k) or "").strip():
                        return self.send_json({"ok": False, "error": "请上传" + MERCH_DOC_TYPES[k]["label"]}, 400)
                try:
                    mrec["docs"] = merch_save_docs(db, mid, docs)
                except ValueError as e:
                    return self.send_json({"ok": False, "error": str(e)}, 400)
                db["merchants"][mid] = mrec
                db["updated_at"] = time.strftime("%Y-%m-%d %H:%M:%S")
                merch_save(db)
            return self.send_json({"ok": True, "merchant_id": mid, "status": "pending",
                                   "message": "注册成功，请等待管理员审核后登录"})

        if p == "/merchant/send_sms":
            mobile = str(body.get("mobile") or "").strip()
            if not re.match(r"^1\d{10}$", mobile):
                return self.send_json({"ok": False, "error": "手机号格式不正确"}, 400)
            with LOCK:
                db = merch_load()
                if not (db.get("docs_cfg") or {}).get("sms_enabled") or not MERCH_SMS_KEY or not MERCH_SMS_TPL_ID:
                    return self.send_json({"ok": False, "error": "短信服务未配置"}, 502)
                for m in db["merchants"].values():
                    if m.get("mobile") == mobile and m.get("username"):
                        return self.send_json({"ok": False, "error": "该手机号已注册"}, 409)
                now = time.time()
                last = (db.get("sms_codes") or {}).get(mobile) or {}
                if now - float(last.get("ts") or 0) < 60:
                    return self.send_json({"ok": False, "error": "获取过于频繁，请 60 秒后再试"}, 429)
                try:
                    ok, err = merch_send_sms(db, mobile)
                except ValueError as e:
                    return self.send_json({"ok": False, "error": str(e)}, 400)
                except Exception as e:
                    return self.send_json({"ok": False, "error": "短信发送失败：" + str(e)[:200]}, 502)
                if not ok:
                    return self.send_json({"ok": False, "error": err}, 429)
            return self.send_json({"ok": True, "message": "验证码已发送，请查收短信"})

        if p == "/merchant/login":
            username = str(body.get("username") or "").strip().lower()
            password = str(body.get("password") or "")
            with LOCK:
                db = merch_load()
                target = None
                for m in db["merchants"].values():
                    if m.get("username") == username:
                        target = m
                        break
                if not target or merch_hash(password, target["salt"]) != target["pw_hash"]:
                    return self.send_json({"ok": False, "error": "账号或密码不正确"}, 401)
                st = target.get("status", "approved")
                if st != "approved":
                    msg = {"pending": "账号待管理员审核，审核通过后即可登录",
                           "rejected": "账号未通过审核，请联系管理员",
                           "suspended": "账号已暂停，请联系管理员"}.get(st, "账号不可用")
                    return self.send_json({"ok": False, "error": msg, "status": st}, 403)
                token = secrets.token_urlsafe(24)
                target["token"] = token
                db["updated_at"] = time.strftime("%Y-%m-%d %H:%M:%S")
                merch_save(db)
            return self.send_json({"ok": True, "merchant_id": target["id"], "token": token,
                                   "name": target.get("name", "")})

        if p.startswith("/merchant/"):
            mid = str(body.get("merchant_id") or self.headers.get("X-Merchant-Id") or "").strip()
            token = str(body.get("token") or self.headers.get("X-Merchant-Token") or "").strip()
            action = p[len("/merchant/"):].strip("/")

            if action == "me":
                body2 = body if body else {
                    "merchant_id": mid, "token": token,
                }
                mid = str(body2.get("merchant_id") or mid)
                token = str(body2.get("token") or token)
                with LOCK:
                    db = merch_load()
                    m = merch_auth(db, mid, token)
                    if not m:
                        return self.send_json({"ok": False, "error": "未登录或登录已失效"}, 401)
                    items = [dict(it) for it in db["items"].values() if it.get("shop") == mid]
                for it in items:
                    it["img"] = "/catalog/img/" + it["id"]
                items.sort(key=lambda x: x["id"])
                return self.send_json({"ok": True, "merchant": {k: v for k, v in m.items()
                                                                if k not in ("pw_hash", "salt")},
                                       "items": items})

            if action in ("analyze", "gen_image"):
                # 耗时 AI 调用放在 LOCK 之外，避免阻塞其它商家请求
                with LOCK:
                    if not merch_auth(merch_load(), mid, token):
                        return self.send_json({"ok": False, "error": "未登录或登录已失效"}, 401)
                try:
                    if action == "analyze":
                        return self.send_json(merch_ai_analyze(body.get("img_b64"), body.get("hint") or ""))
                    return self.send_json(merch_ai_image(
                        body.get("img_b64"), body.get("fields") or {},
                        "model" if body.get("mode") == "model" else "product"))
                except ValueError as e:
                    return self.send_json({"ok": False, "error": str(e)}, 400)
                except Exception as e:
                    return self.send_json({"ok": False, "error": "AI 处理失败：" + str(e)[:200]}, 502)

            if action == "item":
                with LOCK:
                    db = merch_load()
                    if not merch_auth(db, mid, token):
                        return self.send_json({"ok": False, "error": "未登录或登录已失效"}, 401)
                    try:
                        item = merch_create_item(db, mid, body)
                        db["updated_at"] = time.strftime("%Y-%m-%d %H:%M:%S")
                        merch_save(db)
                    except ValueError as e:
                        return self.send_json({"ok": False, "error": str(e)}, 400)
                return self.send_json({"ok": True, "item": item})

            if action == "items/batch":
                rows = body.get("items") or []
                if not isinstance(rows, list) or not rows or len(rows) > 30:
                    return self.send_json({"ok": False, "error": "每次批量上架 1-30 件"}, 400)
                created, failed = [], []
                with LOCK:
                    db = merch_load()
                    if not merch_auth(db, mid, token):
                        return self.send_json({"ok": False, "error": "未登录或登录已失效"}, 401)
                    for idx, row in enumerate(rows):
                        try:
                            if not isinstance(row, dict):
                                raise ValueError("条目格式不正确")
                            created.append(merch_create_item(db, mid, row))
                        except ValueError as e:
                            failed.append({"index": idx, "name": str((row or {}).get("name") or ""),
                                           "error": str(e)})
                    if created:
                        db["updated_at"] = time.strftime("%Y-%m-%d %H:%M:%S")
                        merch_save(db)
                return self.send_json({"ok": True, "created": created, "failed": failed,
                                       "count": len(created), "fail_count": len(failed)})

            if action == "update":
                item_id = str(body.get("item_id") or "").strip()
                with LOCK:
                    db = merch_load()
                    if not merch_auth(db, mid, token):
                        return self.send_json({"ok": False, "error": "未登录或登录已失效"}, 401)
                    it = db["items"].get(item_id)
                    if not it or it.get("shop") != mid:
                        return self.send_json({"ok": False, "error": "商品不存在或不属于该商家"}, 404)
                    if "active" in body:
                        it["active"] = bool(body.get("active"))
                    if "stock" in body:
                        try:
                            it["stock"] = max(0, min(999999, int(body.get("stock") or 0)))
                        except (TypeError, ValueError):
                            return self.send_json({"ok": False, "error": "库存需为整数"}, 400)
                    if "sizes" in body:
                        it["sizes"] = str(body.get("sizes") or "").strip()[:60]
                    if "price" in body:
                        try:
                            it["price"] = max(0, min(999999, int(body.get("price") or 0)))
                        except (TypeError, ValueError):
                            return self.send_json({"ok": False, "error": "售价需为整数"}, 400)
                    if "origPrice" in body:
                        try:
                            it["origPrice"] = max(0, min(999999, int(body.get("origPrice") or 0)))
                        except (TypeError, ValueError):
                            return self.send_json({"ok": False, "error": "原价需为整数"}, 400)
                    if "name" in body and str(body.get("name") or "").strip():
                        it["name"] = str(body.get("name")).strip()[:60]
                    db["updated_at"] = time.strftime("%Y-%m-%d %H:%M:%S")
                    merch_save(db)
                return self.send_json({"ok": True, "item": it})

            if action == "delete":
                item_id = str(body.get("item_id") or "").strip()
                with LOCK:
                    db = merch_load()
                    if not merch_auth(db, mid, token):
                        return self.send_json({"ok": False, "error": "未登录或登录已失效"}, 401)
                    it = db["items"].get(item_id)
                    if not it or it.get("shop") != mid:
                        return self.send_json({"ok": False, "error": "商品不存在或不属于该商家"}, 404)
                    it["active"] = False
                    db["updated_at"] = time.strftime("%Y-%m-%d %H:%M:%S")
                    merch_save(db)
                return self.send_json({"ok": True})

            if action == "profile":
                # 商家资料：店铺电话 / 商品价格 / 平面图位置标注 / 微信二维码 / 位置指引
                with LOCK:
                    db = merch_load()
                    m = merch_auth(db, mid, token)
                    if not m:
                        return self.send_json({"ok": False, "error": "未登录或登录已失效"}, 401)
                    if "sub" in body:
                        m["sub"] = str(body.get("sub") or "").strip()[:60]
                    if "route" in body:
                        m["route"] = str(body.get("route") or "").strip()[:120]
                    if "phone" in body:
                        phone_raw = str(body.get("phone") or "").strip()
                        phone = re.sub(r"[^\d+\- ]", "", phone_raw).strip()[:20]
                        if phone_raw and not phone:
                            return self.send_json({"ok": False, "error": "店铺电话格式不正确（5-20 位数字，可带 + - 空格）"}, 400)
                        if phone and not re.match(r"^[0-9+\-\s]{5,20}$", phone):
                            return self.send_json({"ok": False, "error": "店铺电话格式不正确（5-20 位数字，可带 + - 空格）"}, 400)
                        m["phone"] = phone
                    if "price" in body:
                        try:
                            m["price"] = max(0, min(999999, int(float(body.get("price") or 0))))
                        except (TypeError, ValueError):
                            return self.send_json({"ok": False, "error": "商品价格需为整数"}, 400)
                    if "mapX" in body or "mapY" in body:
                        mx_raw, my_raw = body.get("mapX"), body.get("mapY")
                        if mx_raw in (None, "") and my_raw in (None, ""):
                            m["mapX"] = m["mapY"] = None
                        else:
                            try:
                                m["mapX"] = round(max(0.0, min(100.0, float(mx_raw))), 2)
                                m["mapY"] = round(max(0.0, min(100.0, float(my_raw))), 2)
                            except (TypeError, ValueError):
                                return self.send_json({"ok": False, "error": "平面图标注坐标不合法"}, 400)
                    docs = body.get("docs") or {}
                    wx_b64 = str(docs.get("wechat") or body.get("wechat_b64") or "").strip()
                    docs_saved = m.get("docs") or {}
                    if wx_b64:
                        try:
                            docs_saved.update(merch_save_docs(db, mid, {"wechat": wx_b64}))
                        except ValueError as e:
                            return self.send_json({"ok": False, "error": str(e)}, 400)
                    if body.get("clear_wechat"):
                        old = docs_saved.pop("wechat", "")
                        if old:
                            try:
                                fp = os.path.join(MERCH_IMG_DIR, os.path.basename(old.split("?")[0]))
                                if os.path.isfile(fp):
                                    os.remove(fp)
                            except OSError:
                                pass
                    m["docs"] = docs_saved
                    db["updated_at"] = time.strftime("%Y-%m-%d %H:%M:%S")
                    merch_save(db)
                    out = {k: v for k, v in m.items() if k not in ("pw_hash", "salt")}
                return self.send_json({"ok": True, "merchant": out})

            return self.send_json({"ok": False, "error": "unknown merchant action"}, 404)

        if p == "/catalog/expose":
            # 广告机上报实际展示过的商品，驱动公平轮转（所有服饰都会逐步轮到展示）。
            ids = body.get("ids") or body.get("item_ids") or []
            if not isinstance(ids, list) or not ids:
                return self.send_json({"ok": False, "error": "ids 需为数组"}, 400)
            now = time.time()
            touched = 0
            with LOCK:
                db = merch_load()
                approved = {k for k, m in db["merchants"].items() if m.get("status") == "approved"}
                static_exp = db.setdefault("static_expose", {})
                static_last = db.setdefault("static_last_expose", {})
                for raw_id in ids[:40]:
                    iid = str(raw_id)
                    it = db["items"].get(iid)
                    if it and it.get("active", True) and it.get("shop") in approved:
                        it["expose"] = int(it.get("expose") or 0) + 1
                        it["last_expose"] = now
                        touched += 1
                    elif any(s.get("id") == iid for s in static_catalog_items()):
                        static_exp[iid] = int(static_exp.get(iid) or 0) + 1
                        static_last[iid] = now
                        touched += 1
                if touched:
                    merch_save(db)
            return self.send_json({"ok": True, "touched": touched})

        if p == "/v1/images/generations":
            payload = dict(body)
            payload.setdefault("model", MODEL)
            payload.setdefault("n", 1)
            try:
                res, chan = call_with_failover("image", payload)
                img = extract_image_bytes(res)
                if not img:
                    raise RuntimeError("上游未返回图片数据")
                return self.send_json({
                    "created": int(time.time()),
                    "model": payload["model"],
                    "channel": chan["id"],
                    "data": [{"b64_json": base64.b64encode(img).decode("ascii")}],
                })
            except Exception as e:
                return self.send_json({"error": {"message": str(e)[:300], "type": "upstream_error"}}, 502)

        if p == "/v1/chat/completions":
            payload = dict(body)
            payload.setdefault("model", CHAT_MODEL)
            payload["stream"] = False
            try:
                res, chan = call_with_failover("chat", payload)
                res["channel"] = chan["id"]
                return self.send_json(res)
            except Exception as e:
                return self.send_json({"error": {"message": str(e)[:300], "type": "upstream_error"}}, 502)

        if p in ("/api/tasks", "/api/ai/tryon"):
            kind = str(body.get("type") or body.get("kind") or ("image" if p == "/api/ai/tryon" else "image")).lower()
            kind = {"tryon": "image", "image": "image", "chat": "chat", "inference": "chat",
                    "text": "chat", "video": "video"}.get(kind, "image")
            payload = dict(body)
            payload.pop("type", None)
            payload.pop("kind", None)
            payload.pop("channel_id", None)
            payload.pop("id", None)
            channel_id = body.get("channel_id") or body.get("channel")
            if kind != "video" and (kind == "image" or p == "/api/ai/tryon"):
                payload.setdefault("model", MODEL)
                payload.setdefault("n", 1)
                payload.setdefault("size", "1024x1024")
                if not payload.get("prompt"):
                    return self.send_json({"error": "缺少 prompt"}, 400)
            if kind == "chat" and not (payload.get("messages") or payload.get("prompt")):
                return self.send_json({"error": "缺少 messages 或 prompt"}, 400)
            if payload.get("prompt") and not payload.get("messages") and kind == "chat":
                payload["messages"] = [{"role": "user", "content": payload["prompt"]}]
                payload.pop("prompt", None)
            return self.send_json(submit_task(kind, payload, channel_id))

        # v3.9.0 跨年新年季：广告机上传合成好的贺卡/海报/奖状/签文/愿景板图，返回手机扫码可保存的地址
        if p == "/api/ai/nysave":
            img = str(body.get("img") or "")
            if "," in img and img[:5].lower() == "data:":
                img = img.split(",", 1)[1]
            raw = b""
            try:
                raw = base64.b64decode(img, validate=False)
            except Exception:
                raw = b""
            if len(raw) < 1000 or len(raw) > 8 * 1024 * 1024:
                return self.send_json({"error": "图片大小不合法（需 1KB~8MB）"}, 400)
            is_png = raw[:8] == b"\x89PNG\r\n\x1a\n"
            is_jpg = raw[:3] == b"\xff\xd8\xff"
            if not (is_png or is_jpg):
                return self.send_json({"error": "不是有效的图片数据"}, 400)
            try:
                os.makedirs(NY_DIR, exist_ok=True)
                try:
                    cutoff = time.time() - 48 * 3600
                    for fn in os.listdir(NY_DIR):
                        fp = os.path.join(NY_DIR, fn)
                        try:
                            if os.path.isfile(fp) and os.path.getmtime(fp) < cutoff:
                                os.remove(fp)
                        except OSError:
                            pass
                except Exception:
                    pass
                nid = secrets.token_hex(12)
                ext = ".png" if is_png else ".jpg"
                tmp = os.path.join(NY_DIR, nid + ext + ".tmp")
                with open(tmp, "wb") as f:
                    f.write(raw)
                os.replace(tmp, os.path.join(NY_DIR, nid + ext))
            except Exception as e:
                return self.send_json({"error": "保存失败: %s" % str(e)[:120]}, 500)
            url = "/api/ai/nyimg?id=" + nid + "&sharecode=" + SHARE_CODE
            return self.send_json({"ok": True, "id": nid, "url": url})

        # ================= 广告机遥测上报与发布 =================
        if p == "/app/report":
            tok = self.headers.get("X-Voice-Token") or ""
            if tok != KIOSK_TOKEN:
                return self.send_json({"ok": False, "error": "unauthorized"}, 401)
            if not isinstance(body, dict) or not body.get("event"):
                return self.send_json({"ok": False, "error": "bad payload"}, 400)
            os.makedirs(KIOSK_DIR, exist_ok=True)
            meta = body.get("meta") if isinstance(body.get("meta"), dict) else None
            rec = {"ts": time.strftime("%Y-%m-%d %H:%M:%S"),
                   "event": str(body.get("event"))[:64],
                   "detail": str(body.get("detail") or "")[:800],
                   "local": body.get("local"),
                   "did": str(body.get("did") or "unknown")[:64],
                   "ver": str(body.get("ver") or "")[:40],
                   "model": str(body.get("model") or "")[:60],
                   "sdk": body.get("sdk"),
                   "ip": kiosk_client_ip(self)}
            if meta is not None:
                rec["meta"] = meta
            with LOCK:
                with open(KIOSK_LOG, "a", encoding="utf-8") as f:
                    f.write("%s %s\n" % (rec["ts"], json.dumps(rec, ensure_ascii=False)))
                # 日志护栏：超过 3MB 时只保留最近 3000 行，避免公开接口被灌爆
                try:
                    if os.path.getsize(KIOSK_LOG) > 3 * 1024 * 1024:
                        with open(KIOSK_LOG, "r", encoding="utf-8", errors="replace") as f:
                            tail = f.readlines()[-3000:]
                        with open(KIOSK_LOG, "w", encoding="utf-8") as f:
                            f.writelines(tail)
                except OSError:
                    pass
            print("[kiosk-report] %s %s" % (rec["event"], rec["detail"][:120]), flush=True)
            return self.send_json({"ok": True})

        # ================= v3.11.0 远程指令 / 实时摄像头帧 / 远程试穿图 =================
        if p == "/app/cmd/poll":
            if not kiosk_tok_ok(self, None, body):
                return self.send_json({"ok": False, "error": "unauthorized"}, 401)
            did = str(body.get("did") or "unknown")[:64]
            now_t = time.time()
            now_s = time.strftime("%Y-%m-%d %H:%M:%S")
            out = []
            with REMOTE_LOCK:
                lst = kiosk_cmds_load()
                changed = False
                for c in lst:
                    if c.get("status") in ("done", "failed"):
                        continue
                    if str(c.get("did") or "") != did:
                        continue
                    if c.get("status") == "pending":
                        c["status"] = "delivered"
                        c["delivered_at"] = now_s
                        changed = True
                        out.append({"id": c.get("id"), "action": c.get("action"),
                                    "payload": c.get("payload") or {}})
                    elif c.get("status") == "delivered":
                        # 超过 10 秒未 ack，重发一次（客户端用已执行集合去重）
                        try:
                            age = now_t - time.mktime(time.strptime(c.get("delivered_at") or "", "%Y-%m-%d %H:%M:%S"))
                        except Exception:
                            age = 999
                        if age > 10:
                            out.append({"id": c.get("id"), "action": c.get("action"),
                                        "payload": c.get("payload") or {}})
                if changed:
                    kiosk_cmds_save(lst)
            return self.send_json({"ok": True, "cmds": out, "server_time": now_s})

        if p == "/app/cmd/ack":
            if not kiosk_tok_ok(self, None, body):
                return self.send_json({"ok": False, "error": "unauthorized"}, 401)
            cid = str(body.get("id") or "")
            did = str(body.get("did") or "unknown")[:64]
            ok = bool(body.get("ok", True))
            result = str(body.get("result") or "")[:300]
            now_s = time.strftime("%Y-%m-%d %H:%M:%S")
            found = None
            with REMOTE_LOCK:
                lst = kiosk_cmds_load()
                for c in lst:
                    if c.get("id") == cid:
                        c["status"] = "done" if ok else "failed"
                        c["done_at"] = now_s
                        c["result"] = result
                        c["ack_did"] = did
                        found = c
                        break
                if found:
                    kiosk_cmds_save(lst)
            if not found:
                return self.send_json({"ok": False, "error": "cmd not found"}, 404)
            try:
                with LOCK:
                    with open(KIOSK_LOG, "a", encoding="utf-8") as f:
                        f.write("%s %s\n" % (now_s, json.dumps({
                            "ts": now_s, "event": "remote_ack", "local": body.get("local"),
                            "did": did, "detail": "%s ok=%s %s" % (found.get("action"), ok, result),
                        }, ensure_ascii=False)))
            except OSError:
                pass
            return self.send_json({"ok": True})

        if p == "/app/cam/frame":
            if not kiosk_tok_ok(self, None, body):
                return self.send_json({"ok": False, "error": "unauthorized"}, 401)
            did = str(body.get("did") or "unknown")[:64]
            try:
                raw, ext = kiosk_decode_image(body.get("img"))
            except Exception as e:
                return self.send_json({"ok": False, "error": "bad image: %s" % str(e)[:80]}, 400)
            if len(raw) > 5 * 1024 * 1024:
                return self.send_json({"ok": False, "error": "image too large"}, 413)
            os.makedirs(KIOSK_CAM_DIR, exist_ok=True)
            key = _safe_did(did)
            tmp = os.path.join(KIOSK_CAM_DIR, key + "." + ext + ".tmp")
            with open(tmp, "wb") as f:
                f.write(raw)
            os.replace(tmp, os.path.join(KIOSK_CAM_DIR, key + "." + ext))
            for other in ("jpg", "png", "webp"):
                if other != ext:
                    try:
                        pth = os.path.join(KIOSK_CAM_DIR, key + "." + other)
                        if os.path.isfile(pth):
                            os.remove(pth)
                    except OSError:
                        pass
            now_s = time.strftime("%Y-%m-%d %H:%M:%S")
            with REMOTE_LOCK:
                meta = kiosk_cam_meta_load()
                meta[did] = {"ts": now_s, "size": len(raw), "ext": ext,
                             "live": bool(body.get("live")), "ip": kiosk_client_ip(self)}
                _remote_save(KIOSK_CAM_META, meta)
            return self.send_json({"ok": True, "ts": now_s, "size": len(raw)})

        if p == "/app/tryon":
            if not kiosk_tok_ok(self, None, body):
                return self.send_json({"ok": False, "error": "unauthorized"}, 401)
            did = str(body.get("did") or "unknown")[:64]
            try:
                raw, ext = kiosk_decode_image(body.get("img"))
            except Exception as e:
                return self.send_json({"ok": False, "error": "bad image: %s" % str(e)[:80]}, 400)
            if len(raw) > 8 * 1024 * 1024:
                return self.send_json({"ok": False, "error": "image too large"}, 413)
            os.makedirs(KIOSK_TRYON_DIR, exist_ok=True)
            tid = "tr_" + time.strftime("%Y%m%d%H%M%S") + "_" + secrets.token_hex(4)
            fp = os.path.join(KIOSK_TRYON_DIR, tid + "." + ext)
            tmp = fp + ".tmp"
            with open(tmp, "wb") as f:
                f.write(raw)
            os.replace(tmp, fp)
            now_s = time.strftime("%Y-%m-%d %H:%M:%S")
            entry = {
                "id": tid, "did": did,
                "kind": str(body.get("kind") or "tryon")[:16],
                "garmentId": str(body.get("garmentId") or "")[:80],
                "garmentName": str(body.get("garmentName") or "")[:120],
                "scene": str(body.get("scene") or "")[:40],
                "shareUrl": str(body.get("shareUrl") or "")[:400],
                "bytes": len(raw), "ext": ext, "ts": now_s,
                "ip": kiosk_client_ip(self),
                "url": "/app/tryon/img?id=" + tid + "&sharecode=" + SHARE_CODE,
            }
            with REMOTE_LOCK:
                lst = kiosk_tryons_load()
                lst.append(entry)
                while len(lst) > 300:
                    old = lst.pop(0)
                    try:
                        os.remove(os.path.join(KIOSK_TRYON_DIR, old["id"] + "." + (old.get("ext") or "jpg")))
                    except OSError:
                        pass
                kiosk_tryons_save(lst)
            print("[kiosk-tryon] %s %s %s bytes=%d" % (did, entry["kind"], tid, len(raw)), flush=True)
            return self.send_json({"ok": True, "id": tid, "url": entry["url"]})

        if p == "/app/release":
            # 发布新 APK：JSON {versionCode, versionName, changelog, md5, apk_b64}
            # 认证：X-Kiosk-Release 头或 body.release_token 必须等于 kiosk_release_token。
            tok = self.headers.get("X-Kiosk-Release") or body.get("release_token") or ""
            if not KIOSK_RELEASE_TOKEN or tok != KIOSK_RELEASE_TOKEN:
                return self.send_json({"ok": False, "error": "unauthorized"}, 401)
            apk_b64 = body.get("apk_b64") or ""
            if not apk_b64:
                return self.send_json({"ok": False, "error": "缺少 apk_b64"}, 400)
            try:
                raw = base64.b64decode(apk_b64, validate=False)
            except Exception as e:
                return self.send_json({"ok": False, "error": "apk_b64 解析失败: %s" % e}, 400)
            import hashlib
            actual_md5 = hashlib.md5(raw).hexdigest()
            want_md5 = str(body.get("md5") or "")
            if want_md5 and want_md5.lower() != actual_md5:
                return self.send_json({"ok": False, "error": "md5 不一致 %s != %s" % (actual_md5, want_md5)}, 400)
            if len(raw) < 1000 or not raw[:2] == b"PK":
                return self.send_json({"ok": False, "error": "不是合法 APK"}, 400)
            code = int(body.get("versionCode") or 0)
            name = str(body.get("versionName") or "")
            if code <= 0 or not name:
                return self.send_json({"ok": False, "error": "缺少 versionCode/versionName"}, 400)
            os.makedirs(KIOSK_DIR, exist_ok=True)
            tmp = KIOSK_APK + ".new"
            with open(tmp, "wb") as f:
                f.write(raw)
            os.replace(tmp, KIOSK_APK)
            meta = {"versionCode": code, "versionName": name,
                    "changelog": str(body.get("changelog") or "")[:300],
                    "md5": actual_md5, "size": len(raw),
                    "force": bool(body.get("force")), "published_at": time.strftime("%Y-%m-%d %H:%M:%S")}
            with open(KIOSK_UPDATE, "w", encoding="utf-8") as f:
                json.dump(meta, f, ensure_ascii=False)
            with LOCK:
                with open(KIOSK_LOG, "a", encoding="utf-8") as f:
                    f.write("%s %s\n" % (meta["published_at"], json.dumps(
                        {"ts": meta["published_at"], "event": "server_release",
                         "detail": "code=%d name=%s md5=%s size=%d" % (code, name, actual_md5, len(raw))},
                        ensure_ascii=False)))
            print("[kiosk-release] %s %d bytes md5=%s" % (name, len(raw), actual_md5), flush=True)
            return self.send_json({"ok": True, "meta": meta})

        return self.send_json({"error": "not found"}, 404)


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "3000"))
    server = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    print("[twin] listening on %d, upstream=%s, api_key=%s" % (port, GATEWAY_BASE, "configured" if CHANNELS else "MISSING"), flush=True)
    print("[twin] 管理员后台：/merchant.html?sharecode=%s ｜ 审核页：/admin-merchants.html?sharecode=%s ｜ 广告机后台：/kiosk-admin.html?sharecode=%s" % (SHARE_CODE, SHARE_CODE, SHARE_CODE), flush=True)
    print("[twin] 管理员账号 %s ｜ 初始密码见 server/config.json 的 merchant_admin.password" % MERCH_ADMIN_USER, flush=True)
    server.serve_forever()
