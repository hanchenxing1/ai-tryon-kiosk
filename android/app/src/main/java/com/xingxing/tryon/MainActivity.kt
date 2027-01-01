package com.xingxing.tryon

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.BatteryManager
import android.os.Debug
import android.os.PowerManager
import android.os.StatFs
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.YuvImage
import android.hardware.Camera
import android.media.FaceDetector
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.content.pm.PackageManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : Activity() {

    private lateinit var web: WebView
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("adkiosk", Context.MODE_PRIVATE) }
    private var voice: VoiceBridge? = null
    private var updateManager: UpdateManager? = null
    private var remote: RemoteControl? = null
    private var lastStatAt = 0L

    @Volatile private var camera: Camera? = null
    @Volatile private var cameraId = -1
    @Volatile private var cameraFront = true
    @Volatile private var previewW = 640
    @Volatile private var previewH = 480
    @Volatile private var cameraOpening = false
    // v3.8.3 死锁守护：记录开始打开的时间，用于检测 Camera.open() 阻塞（binder 卡死）
    @Volatile private var cameraOpenStartAt = 0L
    private val CAMERA_OPEN_TIMEOUT_MS = 12000L
    @Volatile private var running = false
    @Volatile private var busy = false
    @Volatile private var cameraRotation = 0
    @Volatile private var cameraFacingFront = true
    private var camThread: HandlerThread? = null

    private var faceSeenAt = 0L
    private var lastDetectAt = 0L
    private var lastFrameAt = 0L
    private var camOpenedAt = 0L          // v3.8.19：摄像头连续运行计时（HAL 周期性崩溃防护）
    // v3.8.20 摄像头占空比与看门狗退避：长时间无人时释放摄像头并改为低频探测窗，
    // 同时无人在场时停止向 WebView 推帧（宣传轮播本身不需要实时画面），
    // 压低 octopus HAL 连续运行时间与 Java/JS 大对象分配，根除周期性进程被杀。
    private var lastFaceSeenAt = 0L
    @Volatile private var idleDuty = false
    private var lastProbeAt = 0L
    private var lastHeartbeatAt = 0L
    private val IDLE_ENTER_MS = 90_000L
    private val IDLE_PROBE_INTERVAL_MS = 20_000L
    private val IDLE_PROBE_OPEN_MS = 6_000L
    private val ACTIVE_FRAME_WINDOW_MS = 12_000L
    private var healthCheck: Runnable = Runnable {}

    // v3.8.12 摄像头稳定性与清晰度：
    // - 复用预览缓冲 + 缓存 FaceDetector + 帧合并（预览与人脸检测共用同一次 JPEG 编码），
    //   消除每秒数次的 byte[]/Bitmap/Native 对象分配，这是卡顿与周期性崩溃的主因；
    // - 主界面 JS 帧队列加 in-flight 保护，防止慢帧积压撑爆 WebView 内存；
    // - 捕捉帧使用更高 JPEG 质量与适度锐化，改善大屏放大后的模糊感。
    private val DEBUG_SAVE_PREVIEW = false
    private var debugFrameSaved = false
    private val FRAME_INTERVAL_MS = 220L       // ≈4.5 fps，H3 上编码与 WebView 解码留足余量
    private val DETECT_INTERVAL_MS = 440L      // 每 2 帧检测一次人脸（≈2.3 fps）
    private val FACE_DWELL_MS = 2000L          // 检测到人脸后停留 2 秒激活 AI 试衣
    private val JPEG_Q_PREVIEW = 82
    private val JPEG_Q_CAPTURE = 92
    private val SHARPEN_PREVIEW = true
    private val SHARPEN_STRENGTH = 50          // 0..100，过大会放大噪声
    private val CAMERA_MAX_UPTIME_MS = 18L * 60L * 1000L  // v3.8.19：18 分钟主动换刀，压住 HAL 约 28 分钟崩溃窗
    @Volatile private var frameInFlight = false
    private val gammaLuts = arrayOfNulls<IntArray>(5)
    @Volatile private var cachedDetector: FaceDetector? = null
    private var cachedDetectorKey = ""
    private var previewPushCount = 0
    private val sceneRefUrlCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private val bizDefault = ""
    private val mallDefault = "AI 智能试衣台"

    // 开源独立版：不内置任何私有站点。服务器地址 / 分享码 / 设备令牌在首次启动弹窗或设置面板里填写，
    // 每位部署者都连接自己独立部署的后台（server/server.py）。
    private val cloudBase: String get() = ServerConfig.base(this)
    private val cloudShare: String get() = ServerConfig.share(this)
    private val devId: String get() = UpdateManager.deviceId(this)
    private val devKey: String get() = ServerConfig.devKey(this)
    @Volatile private var tryonBusy = false
    @Volatile private var lastTryonShareUrl = ""
    @Volatile private var analyzeBusy = false
    @Volatile private var lastPersonJpeg: ByteArray? = null
    private val garmentCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val sceneRefCache = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
    private val rnd = java.util.Random()

    // v3.9.0 跨年新年季（贺卡 / 海报 / 宠物奖状 / 好运签 / 愿景板）：
    // newYearMode 期间保持摄像头实时预览但关闭「2 秒自动拍照触发试衣」，由页面点按钮主动 nyShot 拍照；
    // 拍完即释放摄像头并置 busy，离开新年玩法（nyExit）时恢复常规人脸自动识别。
    @Volatile private var newYearMode = false
    @Volatile private var nyShotPending = false
    @Volatile private var nyGenBusy = false

    // 多模态画像识别（与出图同一后台，走设备会话登录）：
    // 走 cloudBase + /v1/chat/completions，由自建服务端统一转发到 new.aiwyq.bond 预留接口。
    // 请求体不带 model 时由服务端按自身数据配置（config.json 的 chat_model）补齐默认模型
    private val visionModel = ""
    private val browserUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private val sceneEn = mapOf(
        "studio" to "a clean light-grey studio backdrop with soft studio lighting and a minimalist background",
        "mall" to "a bright modern shopping mall walkway with softly blurred storefronts and warm ambient lights in the background",
        "office" to "a bright modern office lobby with glass walls and soft natural daylight",
        "cafe" to "a cozy cafe by the window with warm ambient light and a softly blurred interior background",
        "street" to "a city street on a sunny day with soft bokeh background",
        "beach" to "a sunny seaside promenade with ocean and blue sky in the background, soft natural light"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        alive = true
        // v3.8.12 重启诊断：上报每次启动（开机时长、是否看门狗拉起、运行时、崩溃次数）与 Java 崩溃
        try {
            val byWd = intent?.getBooleanExtra("watchdog", false) == true
            val now = SystemClock.elapsedRealtime()
            val last = prefs.getLong("lastLaunchAt", 0L)
            val crashes = prefs.getInt("crashCount", 0)
            val runtime = try {
                val p = java.io.File("/data/property/persist.sys.dalvik.vm.lib")
                if (p.exists()) p.readText().trim() else "unknown"
            } catch (_: Exception) { "unknown" }
            val mem = Runtime.getRuntime().let { "max=${it.maxMemory() / 1048576}MB used=${(it.totalMemory() - it.freeMemory()) / 1048576}MB" }
            prefs.edit().putLong("lastLaunchAt", now).apply()
            if (!byWd) {
                try { prefs.edit().putInt("wdStreak", 0).apply() } catch (_: Exception) {}
            }
            UpdateManager.reportEvent(this, "launch",
                "uptime=${now / 1000}s watchdog=$byWd runtime=$runtime crashes=$crashes " +
                    "sinceLast=${if (last > 0) (now - last) / 1000 else -1}s $mem")
            val ctx = this
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                val top = try { e.stackTrace[0].toString() } catch (_: Exception) { "" }
                try { ctx.getSharedPreferences("adkiosk", Context.MODE_PRIVATE)
                    .edit().putInt("crashCount", crashes + 1).apply() } catch (_: Exception) {}
                UpdateManager.reportEventSync(ctx, "crash", "${t.name}: ${e.message} | $top")
                try { android.os.Process.killProcess(android.os.Process.myPid()) } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
        // v3.8.7：手动打开应用时清除"用户主动退出"标记，恢复正常运行
        try { prefs.edit().putBoolean("userExited", false).apply() } catch (_: Exception) {}
        try { WatchdogReceiver.schedule(this) } catch (_: Exception) {}
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try { Tls.init(applicationContext) } catch (_: Exception) {}
        hideSystemBars()

        web = WebView(this)
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        web.layoutParams = lp
        setContentView(web)

        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.allowFileAccess = true
        s.allowContentAccess = true
        // v3.8.20：允许 file:// 页面 XHR 拉取孪生台动态目录与 /match 排序（CORS 由服务端放行）
        try { s.allowUniversalAccessFromFileURLs = true } catch (_: Exception) {}
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.cacheMode = WebSettings.LOAD_NO_CACHE
        s.setRenderPriority(WebSettings.RenderPriority.HIGH)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            try { WebView.setWebContentsDebuggingEnabled(true) } catch (_: Exception) {}
        }
        try {
            s.setPluginState(WebSettings.PluginState.ON)
        } catch (_: Exception) {}

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url == null) return true
                if (url.startsWith("file:") || url.startsWith("data:")) return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (_: Exception) {}
                return true
            }
        }
        web.addJavascriptInterface(Bridge(), "android")
        voice = VoiceBridge(this) { fn, args -> callJs(fn, *args) }
        try { web.setOnLongClickListener { showServerSettingsDialog(false); true } } catch (_: Exception) {}
        try { web.setOnCreateContextMenuListener { _, _, _ -> } } catch (_: Exception) {}
        loadWeb()
        ensurePermissions()
        if (!ServerConfig.configured(this)) handler.postDelayed({ showServerSettingsDialog(true) }, 600)
        // 远程更新：启动时检查服务端版本，发现新版本自动下载并静默安装
        updateManager = UpdateManager(this) { fn, args -> callJs(fn, *args) }
        // v3.11.0 远程运维：指令轮询（重启/更新/实时摄像头）+ 遥测 + 试穿图上传
        remote = RemoteControl(
            this, handler,
            onCamOn = { _ ->
                idleDuty = false
                if (camera == null && !cameraOpening) openCamera()
            },
            onRestartApp = { restartAppProcess() },
            onRebootDevice = { rebootDeviceProcess() },
            onUpdateNow = { force -> updateManager?.check(force) }
        )
        startHealth()
        remote?.start()
        handler.postDelayed({
            try { updateManager?.check() } catch (e: Exception) { Log.w("AdKiosk", "update check failed: " + e.message) }
        }, 3000)
        // 应用启动即在后台完成设备会话登录，避免首次试穿时再等一次 TLS 登录
        Thread {
            try { ensureSession() } catch (e: Exception) { Log.w("AdKiosk", "prefetch session failed: " + e.message) }
        }.start()
        // v3.8.14：若上一次进程被杀时云端已提交出图任务，重启后自动续取结果
        handler.postDelayed({ try { resumeTryonJob() } catch (e: Exception) { Log.w("AdKiosk", "resume tryon failed: " + e.message) } }, 1500)
    }

    private inner class Bridge {
        @JavascriptInterface
        fun startCamera() {
            handler.post { openCamera() }
        }

        @JavascriptInterface
        fun stopCamera() {
            releaseCamera()
        }

        /** v3.8.14：前端读取"进程被杀后从云端续取到的试穿结果"（shareUrl 换行 + base64），取到即清除 */
        @JavascriptInterface
        fun tryonRecover(): String {
            val v = prefs.getString("tryonRecover", "") ?: ""
            if (v.isEmpty()) return ""
            prefs.edit().remove("tryonRecover").apply()
            Log.i("AdKiosk", "tryonRecover served len=" + v.length)
            return v
        }

        @JavascriptInterface
        fun openBiz(url: String) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun getConfig(): String {
            val o = JSONObject()
            o.put("bizUrl", prefs.getString("bizUrl", bizDefault) ?: "")
            o.put("mallName", prefs.getString("mallName", mallDefault))
            o.put("serverBase", cloudBase)
            o.put("shareCode", cloudShare)
            o.put("kioskToken", ServerConfig.kioskToken(this@MainActivity))
            o.put("configured", ServerConfig.configured(this@MainActivity))
            o.put("versionName", UpdateManager.versionNameOf(this@MainActivity))
            return o.toString()
        }

        @JavascriptInterface
        fun saveConfig(json: String) {
            try {
                val o = JSONObject(json)
                val e = prefs.edit()
                if (o.has("bizUrl")) e.putString("bizUrl", o.optString("bizUrl", ""))
                if (o.has("mallName")) e.putString("mallName", o.optString("mallName", mallDefault))
                var changed = false
                if (o.has("serverBase")) { e.putString("serverBase", ServerConfig.normBase(o.optString("serverBase", ""))); changed = true }
                if (o.has("shareCode")) { e.putString("shareCode", o.optString("shareCode", "").trim()); changed = true }
                if (o.has("kioskToken")) { e.putString("kioskToken", o.optString("kioskToken", "").trim()); changed = true }
                e.apply()
                if (changed) {
                    prefs.edit().remove("cloud_cookie").apply()
                    handler.postDelayed({ loadWeb() }, 150)
                }
            } catch (_: Exception) {}
        }

        /** 打开原生「服务器设置」弹窗（页面设置面板 / 未配置提示可调用） */
        @JavascriptInterface
        fun openServerSettings() {
            handler.post { showServerSettingsDialog(false) }
        }

        @JavascriptInterface
        fun analyzePhoto(photoBase64: String) {
            Log.i("AdKiosk", "analyzePhoto requested len=" + photoBase64.length)
            if (analyzeBusy) return
            analyzeBusy = true
            val t0 = SystemClock.elapsedRealtime()
            Thread {
                var failMsg = ""
                val profile = try {
                    analyzeProfile(photoBase64)
                } catch (e: Exception) {
                    Log.w("AdKiosk", "analyzePhoto failed: " + e.message, e)
                    failMsg = e.message ?: "unknown"
                    fallbackProfile()
                } finally {
                    analyzeBusy = false
                }
                val ms = SystemClock.elapsedRealtime() - t0
                if (failMsg.isEmpty()) UpdateManager.reportEvent(this@MainActivity, "vision_ok", "ms=" + ms)
                else UpdateManager.reportEvent(this@MainActivity, "vision_fail", "ms=" + ms + " err=" + failMsg.take(120))
                callJs("onProfile", profile)
            }.start()
        }

        @JavascriptInterface
        fun aiTryon(photoBase64: String, garmentId: String, garmentName: String, scene: String) {
            aiTryon(photoBase64, garmentId, garmentName, scene, "")
        }

        @JavascriptInterface
        fun voiceStart() {
            handler.post {
                if (!hasAudioPermission()) { requestAudioPermission(); return@post }
                voice?.startRecord()
            }
        }

        @JavascriptInterface
        fun voiceStop() {
            handler.post { voice?.stopRecordAndAsk() }
        }

        @JavascriptInterface
        fun voiceAsk(text: String) {
            handler.post { voice?.askText(text) }
        }

        @JavascriptInterface
        fun voiceStopSpeak() {
            handler.post { voice?.stopPlayback() }
        }

        @JavascriptInterface
        fun voiceContext(json: String) {
            handler.post { voice?.setContext(json) }
        }

        @JavascriptInterface
        fun checkUpdate() {
            handler.post { updateManager?.check() }
        }

        /** v3.8.10：右上角服务状态探测。用原生 TLS（内置 CA）绕过 Android 4.4 WebView 缺根证书的问题 */
        @JavascriptInterface
        fun checkOnline(url: String) {
            checkOnlineInternal(url)
        }

        @JavascriptInterface
        fun exitApp() {
            handler.post { exitKiosk() }
        }

        @JavascriptInterface
        fun aiTryon(photoBase64: String, garmentId: String, garmentName: String, scene: String, outfitJson: String) {
            Log.i("AdKiosk", "aiTryon requested garment=" + garmentId + " scene=" + scene + " outfit=" + outfitJson.take(200))
            UpdateManager.reportEvent(this@MainActivity, "tryon_call",
                "garment=" + garmentId + " scene=" + scene + " photoLen=" + photoBase64.length)
            if (tryonBusy) {
                UpdateManager.reportEvent(this@MainActivity, "tryon_busy", "garment=" + garmentId)
                callJs("onTryonError", "正在生成中，请稍候")
                return
            }
            tryonBusy = true
            Thread {
                try {
                    val b64 = generateTryon(photoBase64, garmentId, garmentName, scene, outfitJson)
                    try { remote?.uploadTryon(b64, garmentId, garmentName, scene, lastTryonShareUrl) } catch (_: Exception) {}
                    callJs("onTryonResult", lastTryonShareUrl, b64)
                } catch (e: Exception) {
                    Log.w("AdKiosk", "aiTryon failed: " + e.message, e)
                    UpdateManager.reportEvent(this@MainActivity, "tryon_native_err",
                        "garment=" + garmentId + " err=" + (e.message ?: "?").take(200))
                    callJs("onTryonError", e.message ?: "AI 试穿暂不可用")
                } finally {
                    tryonBusy = false
                }
            }.start()
        }

        /** v3.8.16：前端事件遥测通道，把「有没有真的发起出图 / 为什么走了 fallback」送到 report.log */
        @JavascriptInterface
        fun telemetry(event: String, detail: String) {
            UpdateManager.reportEvent(this@MainActivity, "ui_" + event, detail.take(300))
        }

        // ==================== v3.9.0 跨年新年季 ====================

        /** 进入跨年玩法（或重新拉起拍照预览）：保持预览推帧、不自动触发试衣 */
        @JavascriptInterface
        fun nyEnter() {
            newYearMode = true
            nyShotPending = false
            busy = false
            faceSeenAt = 0L
            lastFaceSeenAt = 0L
            handler.post {
                idleDuty = false
                if (camera == null && !cameraOpening) openCamera()
            }
        }

        /** 离开跨年玩法，恢复正常人脸检测与自动试衣 */
        @JavascriptInterface
        fun nyExit() {
            newYearMode = false
            nyShotPending = false
            busy = false
            faceSeenAt = 0L
            lastFaceSeenAt = 0L
            handler.post {
                idleDuty = false
                if (camera == null && !cameraOpening) openCamera()
            }
        }

        /** 页面点「拍一张」：下一帧高清 JPEG 直接回传 onNyPhoto */
        @JavascriptInterface
        fun nyShot() {
            if (!newYearMode) return
            nyShotPending = true
            handler.post { if (camera == null && !cameraOpening) openCamera() }
        }

        /** 跨年玩法出图：prompt + 可选照片（纯 base64）→ 复用孪生台 /api/ai/tryon 生图任务 */
        @JavascriptInterface
        fun nyGenerate(reqId: String, prompt: String, size: String, imageBase64: String) {
            if (prompt.isBlank()) {
                callJs("onNyError", reqId, "缺少提示词")
                return
            }
            if (nyGenBusy) {
                callJs("onNyError", reqId, "正在生成中，请稍候")
                return
            }
            nyGenBusy = true
            UpdateManager.reportEvent(this@MainActivity, "ny_gen",
                "req=" + reqId + " size=" + size + " hasImg=" + imageBase64.isNotEmpty())
            Thread {
                try {
                    val b64 = generateNyImage(prompt, if (size.isBlank()) "1024x1365" else size, imageBase64)
                    try { remote?.uploadTryon(b64, reqId, "新年季玩法", "ny", "", "ny") } catch (_: Exception) {}
                    UpdateManager.reportEvent(this@MainActivity, "ny_ok", "req=" + reqId + " b64=" + b64.length)
                    callJs("onNyImage", reqId, b64)
                } catch (e: Exception) {
                    Log.w("AdKiosk", "nyGenerate failed: " + e.message)
                    UpdateManager.reportEvent(this@MainActivity, "ny_fail",
                        "req=" + reqId + " err=" + (e.message ?: "?").take(140))
                    callJs("onNyError", reqId, e.message ?: "生成失败")
                } finally {
                    nyGenBusy = false
                }
            }.start()
        }

        /** 跨年成品图上传（供手机扫码保存），成功回 onNySaved(url)，失败回 onNySaveFail */
        @JavascriptInterface
        fun nyUpload(reqId: String, dataUrl: String) {
            Thread {
                try {
                    var cookie = try { ensureSession() } catch (e: Exception) { "" }
                    val body = JSONObject().put("img", dataUrl).toString()
                    var raw = cloudPost("/api/ai/nysave?sharecode=" + cloudShare, body, cookie)
                    if (raw.contains("NEED_LOGIN")) {
                        prefs.edit().remove("cloud_cookie").apply()
                        cookie = deviceLogin()
                        raw = cloudPost("/api/ai/nysave?sharecode=" + cloudShare, body, cookie)
                    }
                    val o = JSONObject(raw)
                    val url = o.optString("url", "")
                    if (url.isEmpty()) throw RuntimeException(o.optString("error", "上传失败"))
                    callJs("onNySaved", reqId, url)
                } catch (e: Exception) {
                    Log.w("AdKiosk", "nyUpload failed: " + e.message)
                    callJs("onNySaveFail", reqId, e.message ?: "上传失败")
                }
            }.start()
        }
    }

    // ---------- 云端 AI 试穿 ----------

    private fun readStream(ins: java.io.InputStream): ByteArray {
        val bos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        try {
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                bos.write(buf, 0, n)
            }
        } finally {
            try { ins.close() } catch (_: Exception) {}
        }
        return bos.toByteArray()
    }

    private fun deviceLogin(): String {
        val conn = URL(cloudBase + "/api/auth/device?sharecode=" + cloudShare).openConnection() as HttpURLConnection
        Tls.apply(conn)
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("X-Dev-Id", devId)
            val body = JSONObject().put("key", devKey).toString()
            val out = conn.outputStream
            out.write(body.toByteArray(Charsets.UTF_8))
            out.flush()
            out.close()
            val code = conn.responseCode
            var rsc = ""
            var sid = ""
            val fields = conn.headerFields
            if (fields != null) {
                for ((k, v) in fields) {
                    if (k != null && k.equals("Set-Cookie", ignoreCase = true) && v != null) {
                        for (item in v) {
                            if (item.startsWith("__wb_rsc=")) rsc = item.substringBefore(";")
                            if (item.startsWith("bo_sid=")) sid = item.substringBefore(";")
                        }
                    }
                }
            }
            if (sid.isEmpty()) {
                UpdateManager.reportEvent(this, "login_fail", "code=" + code)
                throw RuntimeException("设备登录失败(" + code + ")")
            }
            val cookie = if (rsc.isNotEmpty()) rsc + "; " + sid else sid
            prefs.edit().putString("cloud_cookie", cookie).apply()
            Log.i("AdKiosk", "device login ok, bo_sid len=" + sid.length)
            return cookie
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    @Volatile private var onlineChecking = false

    /** 后台探测服务端是否可达，结果通过 onOnlineStatus('online'|'offline') 回到页面 */
    private fun checkOnlineInternal(url: String) {
        if (!url.startsWith("https://") && !url.startsWith("http://")) {
            callJs("onOnlineStatus", "offline"); return
        }
        if (onlineChecking) return
        onlineChecking = true
        Thread {
            var ok = false
            try {
                val conn = URL(url).openConnection() as HttpURLConnection
                Tls.apply(conn)
                conn.requestMethod = "GET"
                conn.connectTimeout = 8000
                conn.readTimeout = 15000
                val code = conn.responseCode
                ok = code in 200..299
                try { conn.inputStream?.use { it.readBytes() } } catch (_: Exception) {}
                try { conn.disconnect() } catch (_: Exception) {}
            } catch (e: Exception) {
                Log.w("AdKiosk", "online check failed: " + e.message)
            } finally {
                onlineChecking = false
            }
            callJs("onOnlineStatus", if (ok) "online" else "offline")
        }.start()
    }

    private fun ensureSession(): String {
        if (!ServerConfig.configured(this)) throw RuntimeException("尚未配置独立后台：请先填写服务器地址与分享码")
        val saved = prefs.getString("cloud_cookie", "") ?: ""
        // 必须同时含 __wb_rsc 和 bo_sid 才视为有效（/api/ai/tryon 需要两者）
        if (saved.contains("__wb_rsc=") && saved.contains("bo_sid=")) return saved
        prefs.edit().remove("cloud_cookie").apply()
        return deviceLogin()
    }

    private fun cloudPost(path: String, body: String, cookie: String): String {
        val conn = URL(cloudBase + path).openConnection() as HttpURLConnection
        Tls.apply(conn)
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 120000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("X-Dev-Id", devId)
            conn.setRequestProperty("Cookie", cookie)
            val out = conn.outputStream
            out.write(body.toByteArray(Charsets.UTF_8))
            out.flush()
            out.close()
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            return if (stream != null) String(readStream(stream), Charsets.UTF_8) else ""
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    private fun cloudGet(path: String, cookie: String, timeoutMs: Int = 60000): String {
        val conn = URL(cloudBase + path).openConnection() as HttpURLConnection
        Tls.apply(conn)
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 15000
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("X-Dev-Id", devId)
            conn.setRequestProperty("Cookie", cookie)
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            return if (stream != null) String(readStream(stream), Charsets.UTF_8) else ""
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    // ---------- 多模态画像识别（性别 / 年龄 / 风格） ----------

    private fun httpPostJson(url: String, body: String, headers: Map<String, String>, readTimeoutMs: Int): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        Tls.apply(conn)
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = readTimeoutMs
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            val out = conn.outputStream
            out.write(body.toByteArray(Charsets.UTF_8))
            out.flush()
            out.close()
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = if (stream != null) String(readStream(stream), Charsets.UTF_8) else ""
            if (code !in 200..299) throw RuntimeException("HTTP " + code + " " + text.take(120))
            return text
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    /** 用于 AI 的人物照：优先用拍照时的完整帧（保留身形与场景，出图/识别更准）。 */
    private fun personDataUrl(photoBase64: String): String {
        val full = lastPersonJpeg
        if (full != null && full.isNotEmpty()) {
            // v3.8.16：上传前统一压到 ≤720 边 / q82，控制请求体大小（弱网上传更快更稳）。
            try {
                var bmp = BitmapFactory.decodeByteArray(full, 0, full.size)
                if (bmp != null) {
                    val maxSide = 720
                    val m = maxOf(bmp.width, bmp.height)
                    if (m > maxSide) {
                        val sc = maxSide.toFloat() / m
                        val nb = Bitmap.createScaledBitmap(bmp, Math.max(1, (bmp.width * sc).toInt()), Math.max(1, (bmp.height * sc).toInt()), true)
                        if (nb !== bmp) bmp.recycle()
                        bmp = nb
                    }
                    val bos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 82, bos)
                    bmp.recycle()
                    return "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
                }
            } catch (_: Exception) {}
            return "data:image/jpeg;base64," + Base64.encodeToString(full, Base64.NO_WRAP)
        }
        return if (photoBase64.startsWith("data:")) photoBase64 else "data:image/jpeg;base64," + photoBase64
    }

    private fun analyzeProfile(photoBase64: String): String {
        val image = personDataUrl(photoBase64)
        val prompt = "You are a fashion kiosk vision assistant. Look at the photo and identify the MAIN person nearest to the camera (the largest face and body in frame). Ignore other people and the background. " +
            "Return ONLY one compact JSON object, with no markdown and no extra text, using exactly these keys: " +
            "{\"gender\":\"male or female\",\"age\":integer years,\"is_child\":true if age<14 else false," +
            "\"style\":\"通勤|甜美|休闲|潮流|运动|户外|简约|复古|优雅|可爱\",\"vibe\":\"不超过6个字的中文气质词\",\"confidence\":0.0 to 1.0}. " +
            "Estimate age from facial features and body proportions. If the person looks under 14, set is_child true. Do not explain."
        val content = JSONArray()
        content.put(JSONObject().put("type", "text").put("text", prompt))
        content.put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", image)))
        val msg = JSONObject().put("role", "user").put("content", content)
        val bodyObj = JSONObject()
            .put("messages", JSONArray().put(msg))
            .put("max_tokens", 160)
            .put("temperature", 0)
        if (visionModel.isNotEmpty()) bodyObj.put("model", visionModel)
        val body = bodyObj.toString()
        var cookie = ensureSession()
        // 会话可能被网关回收：登录失效时清掉缓存重登一次再试
        var raw = cloudPost("/v1/chat/completions?sharecode=" + cloudShare, body, cookie)
        if (raw.contains("NEED_LOGIN")) {
            prefs.edit().remove("cloud_cookie").apply()
            cookie = deviceLogin()
            raw = cloudPost("/v1/chat/completions?sharecode=" + cloudShare, body, cookie)
        }
        if (raw.contains("\"error\"")) {
            UpdateManager.reportEvent(this, "vision_upstream_err", raw.take(180))
            throw RuntimeException("画像识别上游返回错误")
        }
        val text = JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.optString("content", "") ?: ""
        Log.i("AdKiosk", "vision raw=" + text.replace("\n", " ").take(220))
        return normalizeProfile(text)
    }

    private fun normalizeProfile(text: String): String {
        val a = text.indexOf('{')
        val b = text.lastIndexOf('}')
        if (a < 0 || b <= a) throw RuntimeException("识别结果无法解析")
        val o = JSONObject(text.substring(a, b + 1))
        val gRaw = o.optString("gender", "").lowercase()
        val gender = when {
            gRaw.contains("female") || gRaw.contains("女") -> "female"
            gRaw.contains("male") || gRaw.contains("男") -> "male"
            else -> "unknown"
        }
        var age = o.optInt("age", 30).coerceIn(1, 90)
        var child = o.optBoolean("is_child", age < 14) || age < 14
        if (child && age >= 14) age = 10
        val styleSet = listOf("通勤", "甜美", "休闲", "潮流", "运动", "户外", "简约", "复古", "优雅", "可爱")
        val styleRaw = o.optString("style", "")
        var style = "休闲"
        for (st in styleSet) if (styleRaw.contains(st)) { style = st; break }
        val band = when {
            age < 2 -> "婴幼儿"
            age < 7 -> "儿童"
            age < 13 -> "学龄童"
            age < 18 -> "少年"
            age < 26 -> "青年"
            age < 36 -> "青壮年"
            age < 51 -> "中年"
            else -> "中老年"
        }
        val conf = o.optDouble("confidence", 0.8).let { if (it.isNaN()) 0.8 else it }.coerceIn(0.0, 1.0)
        val vibe = o.optString("vibe", "").take(10)
        val out = JSONObject()
        out.put("gender", gender)
        out.put("age", age)
        out.put("is_child", child)
        out.put("band", band)
        out.put("style", style)
        out.put("vibe", vibe)
        out.put("confidence", conf)
        out.put("source", "ai")
        return out.toString()
    }

    private fun fallbackProfile(): String {
        val out = JSONObject()
        out.put("gender", "unknown")
        out.put("age", 30)
        out.put("is_child", false)
        out.put("band", "青壮年")
        out.put("style", "休闲")
        out.put("vibe", "")
        out.put("confidence", 0.25)
        out.put("source", "fallback")
        return out.toString()
    }

    /** 读取目录服装图（内置 assets/www/media/catalog/<id>.jpg；商家上架款走孪生台 /catalog/img/<id>）并转成 dataURL。 */
    private fun garmentDataUrl(garmentId: String): String? {
        if (garmentId.isEmpty()) return null
        val isBuiltin = Regex("^s[1-6]-\\d{2}$").matches(garmentId)
        val isMerchant = Regex("^m\\d{4}-\\d{3}$").matches(garmentId)
        if (!isBuiltin && !isMerchant) return null
        garmentCache[garmentId]?.let { return it }
        try {
            val bytes = if (isBuiltin) {
                assets.open("www/media/catalog/" + garmentId + ".jpg").use { readStream(it) }
            } else {
                val url = cloudBase + "/catalog/img/" + garmentId + "?sharecode=" + cloudShare
                val conn = URL(url).openConnection() as HttpURLConnection
                Tls.apply(conn)
                try {
                    conn.requestMethod = "GET"
                    conn.connectTimeout = 15000
                    conn.readTimeout = 30000
                    conn.setRequestProperty("X-Dev-Id", devId)
                    if (conn.responseCode != 200) throw RuntimeException("HTTP " + conn.responseCode)
                    readStream(conn.inputStream)
                } finally {
                    try { conn.disconnect() } catch (_: Exception) {}
                }
            }
            var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val maxSide = 480
            val m = maxOf(bmp.width, bmp.height)
            if (m > maxSide) {
                val sc = maxSide.toFloat() / m
                val nb = Bitmap.createScaledBitmap(bmp, Math.max(1, (bmp.width * sc).toInt()), Math.max(1, (bmp.height * sc).toInt()), true)
                if (nb !== bmp) bmp.recycle()
                bmp = nb
            }
            val bos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, bos)
            bmp.recycle()
            val url = "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
            garmentCache[garmentId] = url
            Log.i("AdKiosk", "garment loaded " + garmentId + " bytes=" + bos.size())
            return url
        } catch (e: Exception) {
            Log.w("AdKiosk", "garment load failed " + garmentId, e)
            UpdateManager.reportEvent(this, "garment_load_fail", "id=" + garmentId + " err=" + (e.message ?: "?").take(120))
        }
        return null
    }

    /** 从 APK 资源读取场景参考图（assets/www/media/scene/<scene>/1..5.jpg），随机返回一张 dataURL。 */
    private fun sceneRefDataUrl(scene: String): String? {
        val cached = sceneRefCache[scene]
        val list: List<String>
        if (cached != null) {
            list = cached
        } else {
            val avail = mutableListOf<String>()
            for (i in 1..5) {
                val p = "www/media/scene/" + scene + "/" + i + ".jpg"
                try {
                    assets.open(p).use { it.available() }
                    avail.add(p)
                } catch (_: Exception) {
                }
            }
            Log.i("AdKiosk", "scene refs available " + scene + " = " + avail.size)
            sceneRefCache[scene] = avail
            list = avail
        }
        if (list.isEmpty()) return null
        val pick = list[rnd.nextInt(list.size)]
        sceneRefUrlCache[pick]?.let { return it }
        return try {
            // v3.8.16：场景参考图不再直接上传原始字节（最大 56KB），
            // 解码缩放到 512 再 JPEG q80 上传，整包体积下降、弱网提交更稳。
            val bytes = assets.open(pick).use { readStream(it) }
            var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bmp == null) {
                // 解码失败退回原始字节，保证链路不断
                val url = "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
                sceneRefUrlCache[pick] = url
                return url
            }
            val maxSide = 512
            val m = maxOf(bmp.width, bmp.height)
            if (m > maxSide) {
                val sc = maxSide.toFloat() / m
                val nb = Bitmap.createScaledBitmap(bmp, Math.max(1, (bmp.width * sc).toInt()), Math.max(1, (bmp.height * sc).toInt()), true)
                if (nb !== bmp) bmp.recycle()
                bmp = nb
            }
            val bos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 80, bos)
            bmp.recycle()
            val url = "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
            sceneRefUrlCache[pick] = url
            url
        } catch (e: Exception) {
            Log.w("AdKiosk", "scene ref load failed " + pick, e)
            null
        }
    }

    private fun ordinalWord(n: Int): String = when (n) {
        2 -> "second"
        3 -> "third"
        4 -> "fourth"
        5 -> "fifth"
        else -> "" + n
    }

    /** v3.8.19：按月份推断季节（中国大部分地区口径，与 C 端 seasonOf 一致）：11-2 冬、3-5 春、6-8 夏、9-10 秋。 */
    private fun seasonNowEn(): String {
        val m = java.util.Calendar.getInstance().get(java.util.Calendar.MONTH) + 1
        return when {
            m >= 11 || m <= 2 -> "winter"
            m <= 5 -> "spring"
            m <= 8 -> "summer"
            else -> "autumn"
        }
    }

    private fun generateTryon(photoBase64: String, garmentId: String, garmentName: String, scene: String, outfitJson: String = ""): String {
        // v3.8.16：出图不再被登录失败硬阻断——孪生台 /api/ai/tryon 本身不校验会话 cookie，
        // 登录成功只用于结果图下载鉴权；登录失败时尽力而为、空 cookie 也照常提交。
        var cookie = try { ensureSession() } catch (e: Exception) {
            UpdateManager.reportEvent(this, "tryon_login_skip", "err=" + (e.message ?: "?").take(120))
            ""
        }
        val person = personDataUrl(photoBase64)
        val garment = garmentDataUrl(garmentId)
        val sceneRef = sceneRefDataUrl(scene)
        if (garment == null && garmentId.isNotEmpty())
            UpdateManager.reportEvent(this, "tryon_no_garment", "id=" + garmentId)
        val sceneText = sceneEn[scene] ?: sceneEn["studio"]!!
        val outfit = try { JSONObject(if (outfitJson.isBlank()) "{}" else outfitJson) } catch (e: Exception) { JSONObject() }
        val partnerId = outfit.optString("partnerId", "")
        val partnerName = outfit.optString("partnerName", "")
        val partnerRoleRaw = outfit.optString("partnerRole", "下装")
        val partnerRoleEn = if (partnerRoleRaw.indexOf("上") >= 0) "top" else "bottom"
        val innerName = outfit.optString("innerName", "")
        val gname = if (garmentName.isNotBlank()) garmentName else "the garment"
        val partnerImg = if (partnerId.isNotEmpty() && partnerId != garmentId) garmentDataUrl(partnerId) else null

        fun buildBody(withPartnerImg: Boolean, useScene: Boolean): String {
            val images = JSONArray()
            images.put(person)
            var pos = 1
            var garmentPos = 0
            if (garment != null) { images.put(garment); pos++; garmentPos = pos }
            var partnerPos = 0
            if (withPartnerImg && partnerImg != null) { images.put(partnerImg); pos++; partnerPos = pos }
            var scenePos = 0
            if (useScene && sceneRef != null) { images.put(sceneRef); pos++; scenePos = pos }

            // v3.8.19 提示词全面升级（对齐 C 端已验证最优结构 commerceTryonShared）：
            // ① 验收清单前置 + 逐件编号 + 末尾 FINAL RE-CHECK（图像模型会忽略长 prompt 中段约束）；
            // ② 目录图 = 服饰上身展示基准（颜色/领型/门襟/图案/版型/长度逐项对齐，服饰为视觉焦点）；
            // ③ 空手约束 + 禁止道具与运动场景幻觉（此前出现手持篮球、背景篮球架）；
            // ④ 自然美颜段：只修皮肤质感与气色，绝不换脸、不磨皮成塑料感；
            // ⑤ 场景参考图只作光线/色调/氛围参考，不复制其中的物体；
            // ⑥ 竖幅 1024x1365 全身模特位构图（孪生台实测上游按该尺寸返回）。
            val season = seasonNowEn()
            val lowerEn = when (season) {
                "winter" -> "full-length straight trousers in a plain neutral colour and plain closed-toe shoes"
                "summer" -> "lightweight knee-length or full-length bottoms in a plain neutral colour and plain shoes"
                else -> "full-length trousers in a plain neutral colour and closed-toe shoes"
            }
            val childHint = if (garmentId.startsWith("s4"))
                " The featured garment is children's clothing: if the person is a child, keep natural childlike proportions and skin.\n" else ""

            val sb = StringBuilder()
            sb.append("Dress this exact same person in the outfit shown in the store catalog reference photo. Output one clean full-body e-commerce model shot that showcases the featured garment like a boutique outfit display.\n\n")
            sb.append("CRITICAL OUTPUT CHECKLIST - every line is an acceptance test, satisfy ALL of them\n")
            sb.append("- ONE person only, STANDING full-body head-to-toe, both feet on the ground and both shoes visible in frame. NO sitting, NO cropped legs, NO half-body portrait.\n")
            sb.append("- The person MUST wear ALL of these together as ONE complete outfit:\n")
            if (garmentPos > 0)
                sb.append("  (1) the featured garment \"").append(gname).append("\" exactly as shown in the ")
                    .append(ordinalWord(garmentPos)).append(" image (the store catalog photo), including its exact colour, collar, buttons and trim, print placement, silhouette and length.\n")
            else
                sb.append("  (1) the featured garment \"").append(gname).append("\" as the visual focus.\n")
            var idx = 2
            if (partnerPos > 0) {
                sb.append("  (").append(idx++).append(") the matching ").append(partnerRoleEn)
                    .append(" shown in the ").append(ordinalWord(partnerPos)).append(" image: ").append(partnerName)
                    .append(", worn together with the featured garment as one carefully styled set with harmonious colours and balanced proportions.\n")
            } else if (partnerName.isNotBlank()) {
                sb.append("  (").append(idx++).append(") a plain, neutral-toned matching ").append(partnerRoleEn).append(": ").append(partnerName)
                    .append(", worn together with the featured garment as one carefully styled set.\n")
            } else {
                sb.append("  (").append(idx++).append(") ").append(lowerEn).append(".\n")
            }
            if (idx == 3) sb.append("  (").append(idx++).append(") plain closed-toe shoes, neat and unbranded.\n")
            if (innerName.isNotBlank()) sb.append("  (").append(idx++).append(") a clean, neat inner layer (").append(innerName).append(") underneath the featured garment where appropriate.\n")
            sb.append("  Every listed item must be visible. Do not skip any item.\n")
            sb.append("- The lower body must be fully covered from waist to shoes. Bare legs, bare feet or a missing bottom garment = FAILED IMAGE.\n")
            sb.append("- EMPTY HANDS: the person holds nothing. Do NOT add balls, sports equipment, bags, umbrellas, phones, drinks or any other props. Do NOT add sports scenery such as goalposts or basketball hoops.\n\n")
            sb.append("IDENTITY LOCK (highest priority - the person must NOT change)\n")
            sb.append("1. The result must be recognizably the SAME person as the first image: keep exact face shape, jawline, eye shape and spacing, nose, lips, eyebrows, hairline, hairstyle, apparent age and body proportions.\n")
            sb.append("2. NO face swap, NO generic fashion-model face, NO slimming, NO age change, NO gender or ethnicity change. A child stays a child; an elderly person keeps natural age lines and grey hair.\n")
            sb.append("3. Keep glasses, facial hair, visible tattoos, birthmarks and accessories exactly as in the first image.\n")
            if (childHint.isNotEmpty()) sb.append(childHint)
            sb.append('\n')
            sb.append("NATURAL BEAUTY (skin retouch only - never a face change)\n")
            sb.append("4. Clean the skin like a professional studio retouch: even out skin tone, soften temporary redness and small blemishes, gently lift dullness into a fresh, healthy, slightly brighter complexion, add a soft catchlight to the eyes and a subtle healthy tint to lips and cheeks.\n")
            sb.append("5. Keep real skin texture, pores, freckles and moles, and keep the person's natural skin colour. NO heavy makeup, NO glamour filter, NO plastic or waxy skin, NO bleached or chalky skin.\n\n")
            sb.append("GARMENT LOCK (the featured product)\n")
            sb.append("6. Copy the featured item faithfully from the catalog photo. It stays the visual focus, fully visible, identical in every detail. Do NOT change it into another type of clothing; shoes stay shoes, a jacket never becomes a dress, a single item never becomes a whole matching set.\n")
            sb.append("7. Do NOT add logos, printed text, brand names or a second copy of the featured item. Any added piece must be plain, neutral-toned, unbranded and clearly secondary.\n\n")
            sb.append("SCENE AND MODEL-POS FRAMING (").append(season).append(")\n")
            sb.append("8. Full-body head-to-toe framing, person centered, arms relaxed naturally at the sides, calm confident everyday stance - like a garment presented on a boutique model stand.\n")
            if (scenePos > 0)
                sb.append("9. Use the ").append(ordinalWord(scenePos)).append(" image ONLY for lighting, colour and mood - do NOT copy any object from it. Background: ").append(sceneText).append(", softly blurred, FREE OF PEOPLE and free of objects.\n")
            else
                sb.append("9. Background: ").append(sceneText).append(", softly blurred, FREE OF PEOPLE and free of objects.\n")
            sb.append("10. Editorial e-commerce lookbook quality: crisp fabric texture, tasteful neutral colour grading, professional soft lighting. It should read as a professional model photo of THIS SAME person in a real place - not a runway show, not a flat catalogue cutout, not a 3D render.\n\n")
            sb.append("OUTPUT\n")
            sb.append("11. One sharp photorealistic image with natural hands and correct proportions.\n")
            sb.append("12. No text, no watermark, no collage, no split screen, no second person, no cropped limbs, no extra limbs, no duplicated garments.\n")
            sb.append("13. FINAL RE-CHECK before answering: standing, both feet and shoes visible, lower body fully covered, same face as the first image, featured garment identical to the catalog photo, empty hands with no props.")

            val req = JSONObject()
            req.put("n", 1)
            req.put("size", "1024x1365")   // v3.8.19：竖幅全身模特位（孪生台实测按此尺寸真实返回）
            req.put("image", images)
            req.put("prompt", sb.toString())
            return req.toString()
        }

        var jobId = ""
        var lastErr = ""
        val submitAt = System.currentTimeMillis()
        // v3.8.16 提交降级阶梯：弱网/弱设备上大包最容易失败，按「全参考图 → 去搭配图 → 去场景图」逐级瘦身重试；
        // 每一级、每一次网络异常都上报，保证任何一次「暂不可用」都能在 report.log 里定位原因。
        val totalPlans = if (partnerImg != null) 3 else 2
        var planIdx = 0
        while (planIdx < totalPlans && jobId.isEmpty()) {
            if (System.currentTimeMillis() - submitAt > 90000L) {
                UpdateManager.reportEvent(this, "tryon_submit_budget", "plan=" + planIdx + " elapsed=90s")
                break
            }
            val withPartner = planIdx == 0 && partnerImg != null
            val withScene = planIdx < 2 && sceneRef != null
            val body = buildBody(withPartner, withScene)
            var submit = ""
            var thrown = ""
            var netTry = 0
            while (netTry < 2) {
                try {
                    submit = cloudPost("/api/ai/tryon?sharecode=" + cloudShare, body, cookie)
                    thrown = ""
                    break
                } catch (e: Exception) {
                    thrown = e.message ?: "net"
                    netTry++
                    UpdateManager.reportEvent(this, "tryon_submit_net",
                        "plan=" + planIdx + " netTry=" + netTry + " garment=" + garmentId + " err=" + thrown.take(140))
                    try { Thread.sleep(2500) } catch (_: Exception) {}
                }
            }
            if (submit.contains("NEED_LOGIN")) {
                prefs.edit().remove("cloud_cookie").apply()
                try {
                    cookie = deviceLogin()
                    submit = cloudPost("/api/ai/tryon?sharecode=" + cloudShare, body, cookie)
                } catch (e: Exception) {
                    thrown = e.message ?: "net"
                    submit = ""
                    UpdateManager.reportEvent(this, "tryon_submit_net",
                        "plan=" + planIdx + " relogin err=" + thrown.take(140))
                }
            }
            val sub = try { JSONObject(submit) } catch (e: Exception) { JSONObject() }
            jobId = sub.optString("id", "")
            if (jobId.isEmpty()) {
                lastErr = if (thrown.isNotEmpty()) thrown else sub.optString("error", "服务未返回任务编号")
                Log.w("AdKiosk", "tryon submit failed plan=" + planIdx + " withPartner=" + withPartner + " err=" + lastErr + " raw=" + submit.take(160))
                UpdateManager.reportEvent(this, "tryon_submit_try",
                    "plan=" + planIdx + " garment=" + garmentId + " bodyKB=" + (body.length / 1024) +
                    " err=" + lastErr.take(120) + " raw=" + submit.take(120))
            } else {
                Log.i("AdKiosk", "tryon submitted jobId=" + jobId + " garment=" + garmentId + " partner=" + partnerId + " withPartnerImg=" + withPartner + " withSceneRef=" + withScene)
                if (planIdx > 0) UpdateManager.reportEvent(this, "tryon_degraded_ok", "plan=" + planIdx + " job=" + jobId)
            }
            planIdx++
        }
        if (jobId.isEmpty()) {
            UpdateManager.reportEvent(this, "tryon_submit_fail", "garment=" + garmentId + " err=" + lastErr.take(140))
            throw RuntimeException(lastErr.ifBlank { "服务未返回任务编号" })
        }
        // v3.8.14 结果续取：把任务号落盘。本机进程若被外部/原生层杀掉，
        // 重启后仍可向云端取回已生成的试穿图，不必让顾客重拍一次。
        persistTryonJob(jobId, garmentId, garmentName, scene)

        val deadline = System.currentTimeMillis() + 300000L
        var firstPoll = true
        var polls = 0
        var pollFails = 0
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(if (firstPoll) 700L else 1200L)
            firstPoll = false
            polls++
            // v3.8.16：轮询本身网络抖动不再直接判定失败——任务在云端仍在生成，
            // 连续 8 次取不到状态才放弃，避免「云端其实成功、端上却显示暂不可用」。
            val stateText = try {
                cloudGet("/api/ai/tryon?id=" + jobId + "&sharecode=" + cloudShare, cookie, 30000)
            } catch (e: Exception) {
                pollFails++
                UpdateManager.reportEvent(this, "tryon_poll_net",
                    "job=" + jobId + " fails=" + pollFails + " err=" + (e.message ?: "?").take(120))
                if (pollFails >= 8) {
                    UpdateManager.reportEvent(this, "tryon_poll_giveup", "job=" + jobId)
                    throw RuntimeException("状态查询失败，请稍后重试")
                }
                ""
            }
            if (stateText.isEmpty()) continue
            val st = try { JSONObject(stateText) } catch (e: Exception) {
                pollFails++
                UpdateManager.reportEvent(this, "tryon_poll_badjson", "job=" + jobId + " raw=" + stateText.take(120))
                if (pollFails >= 8) throw RuntimeException("状态解析失败")
                continue
            }
            when (st.optString("state", "")) {
                "done" -> {
                    val u = st.optString("url", "")
                    if (u.isEmpty()) {
                        UpdateManager.reportEvent(this, "tryon_done_noimg", "job=" + jobId)
                        throw RuntimeException("生成完成但没有图片地址")
                    }
                    Log.i("AdKiosk", "tryon done url=" + u)
                    var b64 = ""
                    var dlErr = ""
                    var dlTry = 0
                    while (dlTry < 3 && b64.isEmpty()) {
                        dlTry++
                        try {
                            b64 = downloadTryonImage(u, cookie)
                        } catch (e: Exception) {
                            dlErr = e.message ?: "download"
                            UpdateManager.reportEvent(this, "tryon_dl_try",
                                "job=" + jobId + " try=" + dlTry + " err=" + dlErr.take(140))
                            try { Thread.sleep(2000) } catch (_: Exception) {}
                        }
                    }
                    if (b64.isEmpty()) {
                        UpdateManager.reportEvent(this, "tryon_dl_fail", "job=" + jobId + " err=" + dlErr.take(140))
                        throw RuntimeException("结果下载失败，请稍后重试")
                    }
                    UpdateManager.reportEvent(this, "tryon_ok", "job=" + jobId + " polls=" + polls + " ms=" + (System.currentTimeMillis() - submitAt))
                    return b64
                }
                "error" -> {
                    val em = st.optString("error", "出图服务暂不可用")
                    UpdateManager.reportEvent(this, "tryon_err", "job=" + jobId + " polls=" + polls + " err=" + em.take(140))
                    throw RuntimeException(em)
                }
            }
            if (polls % 30 == 0)
                UpdateManager.reportEvent(this, "tryon_slow", "job=" + jobId + " polls=" + polls + " channel=" + st.optString("channel_id", ""))
        }
        UpdateManager.reportEvent(this, "tryon_timeout", "job=" + jobId + " polls=" + polls)
        clearTryonJob()
        throw RuntimeException("生成超时，请稍后重试")
    }

    private fun persistTryonJob(jobId: String, garmentId: String, garmentName: String, scene: String) {
        try {
            prefs.edit()
                .putString("tryonJobId", jobId)
                .putString("tryonGarmentId", garmentId)
                .putString("tryonGarmentName", garmentName)
                .putString("tryonScene", scene)
                .putLong("tryonJobAt", System.currentTimeMillis())
                .apply()
            Log.i("AdKiosk", "tryon job persisted jobId=" + jobId)
        } catch (e: Exception) {
            Log.w("AdKiosk", "persist tryon job failed: " + e.message)
        }
    }

    private fun clearTryonJob() {
        try {
            prefs.edit().remove("tryonJobId").remove("tryonGarmentId").remove("tryonGarmentName")
                .remove("tryonScene").remove("tryonJobAt").apply()
        } catch (_: Exception) {}
    }

    /**
     * v3.8.14 断点续取：APP 重启后检查上一次未取回的云端任务。
     * 任务仍在跑就继续轮询（云端结果保留 2 小时），已完成就直接下载并回放到屏幕。
     * 只在 10 分钟内的任务才续取，太旧的直接丢弃。
     */
    private fun resumeTryonJob() {
        val jobId = prefs.getString("tryonJobId", "") ?: ""
        val savedAt = prefs.getLong("tryonJobAt", 0L)
        val ageMs = System.currentTimeMillis() - savedAt
        if (jobId.isEmpty() || savedAt <= 0L || ageMs < 0L || ageMs > 600000L) {
            if (jobId.isNotEmpty()) clearTryonJob()
            return
        }
        Thread { resumeTryonJobInternal(jobId, ageMs) }.start()
    }

    private fun resumeTryonJobInternal(jobId: String, ageMs: Long) {
        var cookie = ""
        try { cookie = ensureSession() } catch (e: Exception) {
            UpdateManager.reportEvent(this, "tryon_recover_login", "job=" + jobId + " err=" + (e.message ?: "").take(120))
            clearTryonJob(); return
        }
        val deadline = System.currentTimeMillis() + 120000L
        var polls = 0
        while (System.currentTimeMillis() < deadline) {
            polls++
            try {
                val st = JSONObject(cloudGet("/api/ai/tryon?id=" + jobId + "&sharecode=" + cloudShare, cookie, 30000))
                when (st.optString("state", "")) {
                    "done" -> {
                        val u = st.optString("url", "")
                        if (u.isNotEmpty()) {
                            val b64 = downloadTryonImage(u, cookie)
                            try {
                                remote?.uploadTryon(b64,
                                    prefs.getString("tryonGarmentId", "") ?: "",
                                    prefs.getString("tryonGarmentName", "") ?: "",
                                    prefs.getString("tryonScene", "") ?: "",
                                    lastTryonShareUrl)
                            } catch (_: Exception) {}
                            UpdateManager.reportEvent(this, "tryon_recover",
                                "job=" + jobId + " age=" + ageMs / 1000 + "s polls=" + polls + " b64=" + b64.length)
                            prefs.edit().putString("tryonRecover", lastTryonShareUrl + "\n" + b64).apply()
                        } else UpdateManager.reportEvent(this, "tryon_recover_noimg", "job=" + jobId)
                        clearTryonJob(); return
                    }
                    "error" -> {
                        UpdateManager.reportEvent(this, "tryon_recover_err",
                            "job=" + jobId + " err=" + st.optString("error", "").take(120))
                        clearTryonJob(); return
                    }
                }
            } catch (e: Exception) {
                UpdateManager.reportEvent(this, "tryon_recover_poll_fail",
                    "job=" + jobId + " polls=" + polls + " err=" + (e.message ?: "").take(120))
            }
            Thread.sleep(3000L)
        }
        UpdateManager.reportEvent(this, "tryon_recover_timeout", "job=" + jobId + " polls=" + polls)
        clearTryonJob()
    }

    private fun downloadTryonImage(url: String, cookie: String): String {
        val full = if (url.startsWith("http")) url else cloudBase + url
        lastTryonShareUrl = if (full.contains("sharecode=")) full else full + (if (full.contains("?")) "&" else "?") + "sharecode=" + cloudShare
        // 独立后台的所有业务接口都要求带 sharecode，不带会返回 403 拦截。
        // 此前这里用不带 sharecode 的 full 连接，出图 done 后结果永远 403 →「AI 试穿暂不可用」。
        val conn = URL(lastTryonShareUrl).openConnection() as HttpURLConnection
        Tls.apply(conn)
        val bytes: ByteArray
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 15000
            conn.readTimeout = 120000
            conn.setRequestProperty("X-Dev-Id", devId)
            conn.setRequestProperty("Cookie", cookie)
            val code = conn.responseCode
            if (code != 200) throw RuntimeException("下载生成图失败(" + code + ")")
            bytes = readStream(conn.inputStream)
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
        try {
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bmp != null) {
                val bos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 84, bos)
                val jpg = bos.toByteArray()
                bmp.recycle()
                Log.i("AdKiosk", "tryon image compressed " + jpg.size + " bytes")
                return Base64.encodeToString(jpg, Base64.NO_WRAP)
            }
        } catch (e: Exception) {
            Log.w("AdKiosk", "compress failed, fallback raw", e)
        }
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    // ==================== v3.9.0 跨年新年季出图 ====================

    /** 跨年玩法的照片预处理：≤768 边 / JPEG q82，控制上传体积（弱网更稳） */
    private fun nyPhotoDataUrl(photoBase64: String): String? {
        if (photoBase64.isEmpty()) return null
        val raw = if (photoBase64.startsWith("data:")) {
            val cut = photoBase64.indexOf("base64,")
            if (cut < 0) return null
            photoBase64.substring(cut + 7)
        } else photoBase64
        return try {
            val bytes = Base64.decode(raw, Base64.DEFAULT)
            var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val maxSide = 768
            val m = maxOf(bmp.width, bmp.height)
            if (m > maxSide) {
                val sc = maxSide.toFloat() / m
                val nb = Bitmap.createScaledBitmap(bmp, Math.max(1, (bmp.width * sc).toInt()), Math.max(1, (bmp.height * sc).toInt()), true)
                if (nb !== bmp) bmp.recycle()
                bmp = nb
            }
            val bos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, bos)
            bmp.recycle()
            "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w("AdKiosk", "ny photo preprocess failed", e)
            "data:image/jpeg;base64," + raw
        }
    }

    private fun downloadNyImage(url: String, cookie: String): String {
        val full = if (url.startsWith("http")) url else cloudBase + url
        val u = if (full.contains("sharecode=")) full else full + (if (full.contains("?")) "&" else "?") + "sharecode=" + cloudShare
        val conn = URL(u).openConnection() as HttpURLConnection
        Tls.apply(conn)
        val bytes: ByteArray
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 15000
            conn.readTimeout = 120000
            conn.setRequestProperty("X-Dev-Id", devId)
            conn.setRequestProperty("Cookie", cookie)
            val code = conn.responseCode
            if (code != 200) throw RuntimeException("下载生成图失败(" + code + ")")
            bytes = readStream(conn.inputStream)
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
        try {
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bmp != null) {
                val bos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 86, bos)
                val jpg = bos.toByteArray()
                bmp.recycle()
                return Base64.encodeToString(jpg, Base64.NO_WRAP)
            }
        } catch (_: Exception) {}
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    /** 跨年玩法出图：复用孪生台 /api/ai/tryon 任务接口（提交 → 轮询 → 下载），不依赖登录态 */
    private fun generateNyImage(prompt: String, size: String, imageBase64: String): String {
        var cookie = try { ensureSession() } catch (e: Exception) { "" }
        val images = JSONArray()
        if (imageBase64.isNotEmpty()) {
            val du = nyPhotoDataUrl(imageBase64)
            if (du != null) images.put(du)
        }
        val req = JSONObject().put("n", 1).put("size", size).put("prompt", prompt)
        if (images.length() > 0) req.put("image", images)
        val body = req.toString()

        var submit = ""
        var submitErr = ""
        var attempt = 0
        while (attempt < 2 && submit.isEmpty()) {
            attempt++
            try {
                submit = cloudPost("/api/ai/tryon?sharecode=" + cloudShare, body, cookie)
                if (submit.contains("NEED_LOGIN")) {
                    prefs.edit().remove("cloud_cookie").apply()
                    cookie = deviceLogin()
                    submit = cloudPost("/api/ai/tryon?sharecode=" + cloudShare, body, cookie)
                }
            } catch (e: Exception) {
                submitErr = e.message ?: "net"
                submit = ""
                try { Thread.sleep(1500) } catch (_: Exception) {}
            }
        }
        var jobId = ""
        var apiErr = ""
        try { jobId = JSONObject(submit).optString("id", "") } catch (_: Exception) { jobId = "" }
        if (jobId.isEmpty()) {
            try { apiErr = JSONObject(submit).optString("error", "") } catch (_: Exception) {}
            throw RuntimeException(if (apiErr.isNotEmpty()) apiErr else submitErr.ifBlank { "服务未返回任务编号" })
        }
        Log.i("AdKiosk", "ny job submitted id=" + jobId + " size=" + size + " hasImg=" + (images.length() > 0) + " bodyKB=" + (body.length / 1024))
        val deadline = System.currentTimeMillis() + 240000L
        var firstPoll = true
        var polls = 0
        var pollFails = 0
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(if (firstPoll) 800L else 1500L)
            firstPoll = false
            polls++
            val stateText = try {
                cloudGet("/api/ai/tryon?id=" + jobId + "&sharecode=" + cloudShare, cookie, 30000)
            } catch (e: Exception) {
                pollFails++
                if (pollFails >= 6) throw RuntimeException("状态查询失败，请稍后重试")
                ""
            }
            if (stateText.isEmpty()) continue
            val st = try { JSONObject(stateText) } catch (e: Exception) {
                pollFails++
                if (pollFails >= 6) throw RuntimeException("状态解析失败")
                continue
            }
            when (st.optString("state", "")) {
                "done" -> {
                    val u = st.optString("url", "")
                    if (u.isEmpty()) throw RuntimeException("生成完成但没有图片地址")
                    var b64 = ""
                    var lastErr = ""
                    var dlTry = 0
                    while (dlTry < 3 && b64.isEmpty()) {
                        dlTry++
                        try {
                            b64 = downloadNyImage(u, cookie)
                        } catch (e: Exception) {
                            lastErr = e.message ?: "download"
                            try { Thread.sleep(1500) } catch (_: Exception) {}
                        }
                    }
                    if (b64.isEmpty()) throw RuntimeException("结果下载失败: " + lastErr.take(60))
                    Log.i("AdKiosk", "ny done job=" + jobId + " polls=" + polls + " b64=" + b64.length)
                    return b64
                }
                "error" -> throw RuntimeException(st.optString("error", "出图服务暂不可用"))
            }
        }
        throw RuntimeException("生成超时，请稍后重试")
    }

    // ===== 开源独立版：独立后台连接配置 / 运行时权限（Android 6+） =====

    /** 加载页面并把本机配置的服务器地址 / 分享码 / 商家后台地址传给前端（用 query 传参，兼容旧 WebView） */
    private fun loadWeb() {
        val base = cloudBase
        val sc = cloudShare
        val biz = prefs.getString("bizUrl", "") ?: ""
        val sb = StringBuilder("file:///android_asset/www/index.html")
        sb.append("?server=").append(Uri.encode(base))
            .append("&sharecode=").append(Uri.encode(sc))
            .append("&sc=").append(Uri.encode(sc))
            .append("&biz=").append(Uri.encode(biz))
        try { web.loadUrl(sb.toString()) } catch (_: Exception) { web.loadUrl("file:///android_asset/www/index.html") }
    }

    /** 原生服务器设置弹窗：服务器地址 + 分享码 + 设备令牌 + 商家后台地址 */
    private fun showServerSettingsDialog(firstRun: Boolean) {
        try {
            val pad = (16 * resources.displayMetrics.density).toInt()
            val box = LinearLayout(this)
            box.orientation = LinearLayout.VERTICAL
            box.setPadding(pad, pad / 2, pad, 0)
            fun addField(hint: String, value: String, type: Int): EditText {
                val et = EditText(this)
                et.hint = hint
                et.setText(value)
                et.inputType = type
                et.setSingleLine(true)
                box.addView(et)
                return et
            }
            val etBase = addField("服务器地址，如 https://your-domain 或 http://192.168.1.10:3000", cloudBase, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            val etShare = addField("分享码 sharecode（见服务器 server/config.json 的 share_code）", cloudShare, InputType.TYPE_CLASS_TEXT)
            val etToken = addField("设备令牌 kiosk_token（config.json 的 kiosk_token，远程运维用，可留空）", ServerConfig.kioskToken(this), InputType.TYPE_CLASS_TEXT)
            val etBiz = addField("商家后台地址（可选，默认用服务器首页）", prefs.getString("bizUrl", "") ?: "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            val dlg = AlertDialog.Builder(this)
                .setTitle(if (firstRun) "连接你自己的独立后台（首次设置）" else "广告机服务器设置")
                .setView(box)
                .setCancelable(!firstRun)
                .setPositiveButton("保存并连接") { _, _ ->
                    ServerConfig.save(this, etBase.text.toString(), etShare.text.toString(), etToken.text.toString(), etBiz.text.toString())
                    prefs.edit().remove("cloud_cookie").apply()
                    loadWeb()
                    handler.postDelayed({ try { updateManager?.check() } catch (_: Exception) {} }, 3000)
                }
                .setNegativeButton(if (firstRun) "稍后设置" else "取消", null)
                .create()
            dlg.show()
        } catch (e: Exception) { Log.w("AdKiosk", "settings dialog failed: " + e.message) }
    }

    private fun hasAudioPermission(): Boolean =
        Build.VERSION.SDK_INT < 23 || checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestAudioPermission() {
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_PERMS)
        }
    }

    private fun ensurePermissions() {
        if (Build.VERSION.SDK_INT >= 23) {
            val need = ArrayList<String>()
            if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) need.add(android.Manifest.permission.CAMERA)
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) need.add(android.Manifest.permission.RECORD_AUDIO)
            if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), REQ_PERMS)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            handler.postDelayed({ if (camera == null && !cameraOpening) openCamera() }, 300)
        }
    }

    private fun callJs(fn: String, vararg args: String) {
        val sb = StringBuilder()
        sb.append("javascript:try{window.").append(fn).append("(")
        for (i in args.indices) {
            if (i > 0) sb.append(",")
            sb.append("'").append(jsEscape(args[i])).append("'")
        }
        sb.append(")}catch(e){}")
        handler.post {
            try { web.evaluateJavascript(sb.toString(), null) }
            catch (_: Exception) {
                try { web.loadUrl(sb.toString()) } catch (_: Exception) {}
            }
        }
    }

    private fun jsEscape(s: String): String {
        // 无特殊字符时直接返回原串，避免 4 次全串复制（状态/人脸消息高频调用）
        if (s.indexOf('\\') < 0 && s.indexOf('\'') < 0 && s.indexOf('\n') < 0 && s.indexOf('\r') < 0) return s
        return s.replace("\\", "\\\\").replace("'", "\\'")
            .replace("\n", "\\n").replace("\r", "")
    }

    private fun status(msg: String) = callJs("onStatus", msg)

    private fun hideSystemBars() {
        try {
            val v = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            window.decorView.systemUiVisibility = v
            actionBar?.hide()
        } catch (_: Exception) {}
    }

    private fun displayRotationDegrees(): Int {
        return when (windowManager.defaultDisplay.rotation) {
            android.view.Surface.ROTATION_90 -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun findCamera(): Int {
        val info = Camera.CameraInfo()
        val n = try { Camera.getNumberOfCameras() } catch (_: Exception) { 0 }
        for (i in 0 until n) {
            try {
                Camera.getCameraInfo(i, info)
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) return i
            } catch (_: Exception) {}
        }
        return -1
    }

    private fun openCamera() {
        if (camera != null || cameraOpening) return
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA, android.Manifest.permission.RECORD_AUDIO), REQ_PERMS)
            return
        }
        cameraOpening = true
        cameraOpenStartAt = SystemClock.elapsedRealtime()
        status("正在启动摄像头…")
        val ids = mutableListOf<Int>()
        val front = findCamera()
        if (front >= 0) ids.add(front)
        val back = try {
            val info = Camera.CameraInfo()
            var found = -1
            for (i in 0 until Camera.getNumberOfCameras()) {
                Camera.getCameraInfo(i, info)
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) { found = i; break }
            }
            found
        } catch (_: Exception) { -1 }
        if (back >= 0 && !ids.contains(back)) ids.add(back)
        for (i in 0 until (try { Camera.getNumberOfCameras() } catch (_: Exception) { 0 })) {
            if (!ids.contains(i)) ids.add(i)
        }
        if (ids.isEmpty()) {
            cameraOpening = false
            handler.post {
                status("未检测到 USB 摄像头，请检查连接后重试")
            }
            return
        }
        Thread {
            var opened: Camera? = null
            var openedId = -1
            for (id in ids) {
                var c: Camera? = null
                try {
                    c = Camera.open(id)
                    val params = c.parameters
                    val sizes = params.supportedPreviewSizes
                    // v3.8.2 清晰度：优先 1280x720（大屏全屏足够清晰且编码开销可控），
                    // 不支持时依次降级 960x720 / 640x480，避免选到过低分辨率导致发糊。
                    var target: Camera.Size? = null
                    val preferred = listOf(1280 to 720, 960 to 720, 1280 to 768, 640 to 480)
                    if (sizes != null && sizes.isNotEmpty()) {
                        for (cand in preferred) {
                            for (sz in sizes) {
                                if (sz.width == cand.first && sz.height == cand.second) { target = sz; break }
                            }
                            if (target != null) break
                        }
                        if (target == null) {
                            // 没有精确匹配：在不超过 1280x720 附近优先选面积更大的 16:9
                            target = sizes.filter { it.width <= 1280 && it.height <= 960 }
                                .maxByOrNull { it.width.toLong() * it.height }
                                ?: sizes.minByOrNull {
                                    kotlin.math.abs(it.width - 1280) + kotlin.math.abs(it.height - 720)
                                }
                        }
                        Log.i("AdKiosk", "supported preview sizes=" + sizes.joinToString { it.width.toString() + "x" + it.height })
                    }
                    if (target != null) {
                        params.setPreviewSize(target.width, target.height)
                        previewW = target.width
                        previewH = target.height
                    }

                    // 对焦：优先连续拍照对焦（静止站立更锐利），其次自动对焦，最后连续视频对焦
                    try {
                        val modes = params.supportedFocusModes
                        val focus = when {
                            modes != null && modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE) ->
                                Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                            modes != null && modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO) ->
                                Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO
                            modes != null && modes.contains(Camera.Parameters.FOCUS_MODE_AUTO) ->
                                Camera.Parameters.FOCUS_MODE_AUTO
                            else -> null
                        }
                        if (focus != null) params.focusMode = focus
                        Log.i("AdKiosk", "focus modes=" + modes?.joinToString() + " chosen=" + focus)
                    } catch (_: Exception) {}

                    // 画质相关：JPEG 质量在编码阶段设置；NV21 是 YuvImage 直转 JPEG 的最稳路径
                    try { params.previewFormat = ImageFormat.NV21 } catch (_: Exception) {}
                    // 暗光场景：尽量把硬件曝光补偿拉满（有些 UVC 摄像头支持）
                    try {
                        val maxExp = params.maxExposureCompensation
                        if (maxExp > 0 && params.exposureCompensation < maxExp) {
                            params.exposureCompensation = maxExp
                            Log.i("AdKiosk", "exposure compensation set to max=" + maxExp)
                        }
                    } catch (_: Exception) {}
                    c.parameters = params
                    cameraId = id
                    val info = Camera.CameraInfo()
                    Camera.getCameraInfo(id, info)
                    cameraFront = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT
                    cameraFacingFront = cameraFront
                    val displayDegrees = displayRotationDegrees()
                    val orient = if (cameraFront) {
                        var r = (info.orientation + displayDegrees) % 360
                        (360 - r) % 360
                    } else {
                        (info.orientation - displayDegrees + 360) % 360
                    }
                    cameraRotation = orient
                    c.setDisplayOrientation(orient)
                    Log.i("AdKiosk", "camera opened id=$id front=$cameraFront orient=$orient size=${previewW}x${previewH} facing=${info.facing} sensorOrientation=${info.orientation} format=${params.previewFormat}")
                    opened = c
                    openedId = id
                    break
                } catch (e: Exception) {
                    Log.w("AdKiosk", "camera $id unavailable: " + e.message)
                    try { c?.release() } catch (_: Exception) {}
                }
            }
            val c = opened
            if (c == null) {
                cameraOpening = false
                // v3.8.6：开机早期 camera service 可能未就绪，看门狗会自动重试；
                // 措辞用"正在重试"避免用户误以为摄像头坏了（画面恢复后由帧回调清除）。
                handler.post {
                    status("摄像头启动中，正在重试…")
                }
                return@Thread
            }
            try {
                // 预览回调放到独立 HandlerThread，避免 NV21→JPEG 编码与主线程抢资源造成画面延迟
                val cbThread = HandlerThread("kiosk-cam-cb")
                cbThread.start()
                camThread = cbThread
                camera = c
                cameraId = openedId
                cameraOpening = false
                running = true
                busy = false
                faceSeenAt = 0L
                lastDetectAt = 0L
                lastFrameAt = 0L
                camOpenedAt = SystemClock.elapsedRealtime()
                Handler(cbThread.looper).post {
                    try {
                        // v3.8.12：复用 NV21 缓冲，避免 Camera1 每帧分配 460KB byte[] 造成 GC 停顿与卡顿
                        val bufSize = previewW * previewH * 3 / 2
                        c.setPreviewCallbackWithBuffer { data, cam -> onPreviewFrame(data, cam) }
                        repeat(2) { try { c.addCallbackBuffer(ByteArray(bufSize)) } catch (_: Exception) {} }
                        try { c.startPreview() } catch (_: Exception) {}
                        // 静止站立场景：单次自动对焦能显著提升人像锐度（连续对焦模式下无副作用）
                        try {
                            val fm = c.parameters.focusMode
                            if (fm == Camera.Parameters.FOCUS_MODE_AUTO) {
                                c.autoFocus { _, _ -> }
                            }
                        } catch (_: Exception) {}
                    } catch (e: Exception) {
                        Log.e("AdKiosk", "preview start failed", e)
                        cameraOpening = false
                        try { c.release() } catch (_: Exception) {}
                    }
                }
                handler.post { status("摄像头已就绪，请站到框内") }
            } catch (e: Exception) {
                Log.e("AdKiosk", "preview start failed", e)
                cameraOpening = false
                try { c.release() } catch (_: Exception) {}
                handler.post { status("摄像头预览启动中，正在重试…") }
            }
        }.start()
    }

    /** v3.8.9：标题长按 3 秒确认退出。关闭程序并回到系统首页；记录标记让看门狗不再自动拉起。 */
    private fun exitKiosk() {
        Log.i("AdKiosk", "user confirmed exit -> go home")
        try { prefs.edit().putBoolean("userExited", true).apply() } catch (_: Exception) {}
        alive = false
        try { handler.removeCallbacks(healthCheck) } catch (_: Exception) {}
        try { releaseCamera() } catch (_: Exception) {}
        try { voice?.destroy() } catch (_: Exception) {}
        voice = null
        // 先拉起系统首页（桌面），再结束自身；随后退出进程
        try {
            val home = Intent(Intent.ACTION_MAIN)
            home.addCategory(Intent.CATEGORY_HOME)
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(home)
        } catch (e: Exception) {
            Log.w("AdKiosk", "launch home failed: " + e.message)
        }
        try { finish() } catch (_: Exception) {}
        handler.postDelayed({
            try { android.os.Process.killProcess(android.os.Process.myPid()) } catch (_: Exception) {}
        }, 500)
    }

    private fun releaseCamera() {
        running = false
        val c = camera
        camera = null
        cameraOpening = false
        faceSeenAt = 0L
        frameInFlight = false
        cachedDetector = null
        cachedDetectorKey = ""
        val t = camThread
        camThread = null
        Thread {
            try { c?.setPreviewCallbackWithBuffer(null) } catch (_: Exception) {}
            try { c?.setPreviewCallback(null) } catch (_: Exception) {}
            try { c?.stopPreview() } catch (_: Exception) {}
            try { c?.release() } catch (_: Exception) {}
            try { t?.quitSafely() } catch (_: Exception) {}
        }.start()
    }

    private fun onPreviewFrame(data: ByteArray?, cam: Camera?) {
        try {
            if (data == null || !running) return
            val w = previewW
            val h = previewH
            if (w <= 0 || h <= 0) return
            val now = SystemClock.elapsedRealtime()
            if (busy) return
            val detectDue = lastDetectAt == 0L || now - lastDetectAt >= DETECT_INTERVAL_MS
            val frameDue = lastFrameAt == 0L || now - lastFrameAt >= FRAME_INTERVAL_MS
            if (!frameDue && !detectDue) return

            // 预览与人脸检测共用同一帧、同一次 JPEG 编码，避免重复压缩；
            // 检测帧兼作 AI 捕捉候选帧，使用最高质量（92）保证清晰度。
            if (SHARPEN_PREVIEW) enhancePreviewLuma(data, w, h, SHARPEN_STRENGTH)
            val jpeg = nv21ToJpeg(data, w, h, if (detectDue) JPEG_Q_CAPTURE else JPEG_Q_PREVIEW) ?: return
            if (frameDue) { try { remote?.uploadCamFrame(jpeg) } catch (_: Exception) {} }
            // v3.8.20：无人时宣传轮播覆盖画面，无需向 WebView 推帧；
            // 只在有人活动（检测到人脸后 12 秒内）或刚开摄像头时推帧，消除持续
            // base64 编码 + evaluateJavascript 造成的 GC 抖动与内存峰值。
            val activeView = faceSeenAt > 0L || (lastFaceSeenAt > 0L && now - lastFaceSeenAt < ACTIVE_FRAME_WINDOW_MS) ||
                previewPushCount < 3 || newYearMode
            // v3.9.0 跨年新年季：页面点「拍一张」时，下一帧高清 JPEG 直接回传页面（不要求画面有人脸）
            if (newYearMode && nyShotPending && !busy) {
                nyShotPending = false
                busy = true
                lastPersonJpeg = jpeg
                val shotB64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
                Log.i("AdKiosk", "ny shot jpegBytes=" + jpeg.size)
                UpdateManager.reportEvent(this@MainActivity, "ny_shot", "bytes=" + jpeg.size)
                callJs("onNyPhoto", shotB64)
                releaseCamera()
                return
            }
            if (frameDue) lastFrameAt = now
            if (frameDue && activeView) {
                if (DEBUG_SAVE_PREVIEW && !debugFrameSaved) {
                    debugFrameSaved = true
                    try {
                        java.io.File(filesDir, "preview_debug.jpg").writeBytes(jpeg)
                        Log.i("AdKiosk", "debug preview saved bytes=" + jpeg.size + " " + w + "x" + h)
                    } catch (_: Exception) {}
                }
                pushCameraFrame(jpeg)
                previewPushCount++
                if (previewPushCount % 100 == 0) {
                    val rt = Runtime.getRuntime()
                    Log.i("AdKiosk", "preview pushed=$previewPushCount jpegBytes=${jpeg.size} heapUsed=${(rt.totalMemory() - rt.freeMemory()) / 1048576}MB")
                }
            }
            if (!detectDue) return
            lastDetectAt = now
            // v3.9.0：跨年玩法期间只做实时预览，绝不自动拍照/触发试衣
            if (newYearMode) return
            // 直接以 RGB_565 解码用于 FaceDetector，省去 Bitmap.copy + Matrix.createBitmap 两次大图分配
            val opts = BitmapFactory.Options().apply {
                inSampleSize = if (w >= 640) 2 else 1
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return
            try {
                detectFace(bmp, now, jpeg)
            } catch (e: Exception) {
                Log.w("AdKiosk", "detect failed: " + e.message)
            } finally {
                try { bmp.recycle() } catch (_: Exception) {}
            }
        } finally {
            // 使用 setPreviewCallbackWithBuffer 时，无论本帧是否处理都必须归还缓冲，否则预览立即停帧
            if (running && data != null) {
                try { cam?.addCallbackBuffer(data) } catch (_: Exception) {}
            }
        }
    }

    /** 主界面帧推送：in-flight 保护，避免 H3 上 JS 解码慢于采集导致队列无限积压 */
    private fun pushCameraFrame(jpeg: ByteArray) {
        if (frameInFlight) return
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        // base64 仅含 A-Za-z0-9+/=，无需逐字符转义，省去 4 次全串复制
        val script = "javascript:try{window.onCameraFrame('$b64')}catch(e){}"
        frameInFlight = true
        handler.post {
            try {
                try { web.evaluateJavascript(script, null) }
                catch (_: Exception) { try { web.loadUrl(script) } catch (_: Exception) {} }
            } finally {
                frameInFlight = false
            }
        }
    }

    private fun detectFace(rawSmall: Bitmap, now: Long, jpeg: ByteArray) {
        val maxFaces = 8
        val bw = rawSmall.width
        val bh = rawSmall.height
        val key = "${bw}x${bh}"
        // 复用 FaceDetector：原先每 320ms 新建一次 Native 对象，长跑数分钟即累积到 OOM/原生崩溃
        var detector = cachedDetector
        if (detector == null || cachedDetectorKey != key) {
            detector = try { FaceDetector(bw, bh, maxFaces) } catch (_: Exception) { null }
            cachedDetector = detector
            cachedDetectorKey = key
        }
        if (detector == null) return
        val faces = arrayOfNulls<FaceDetector.Face>(maxFaces)
        val count = try { detector.findFaces(rawSmall, faces) } catch (_: Exception) {
            cachedDetector = null
            0
        }

        // 距离摄像头最近 = 画面中人脸最大（眼睛间距 eyesDistance 最大）
        var nearestEye = 0f
        var rawX = 0f
        var rawY = 0f
        if (count > 0) {
            val pt = PointF()
            for (i in 0 until count) {
                val f = faces[i] ?: continue
                if (f.confidence() < 0.15f) continue
                val eye = f.eyesDistance()
                if (eye > nearestEye) {
                    nearestEye = eye
                    f.getMidPoint(pt)
                    rawX = pt.x
                    rawY = pt.y
                }
            }
        }

        if (nearestEye <= 0f) {
            faceSeenAt = 0L
            callJs("onFaceState", "false", "0", "未检测到人脸 · AI 试衣宣传轮播中")
            return
        }
        // v3.8.20：记录最近一次看到人脸（用于唤醒占空比与实时推帧）
        lastFaceSeenAt = now
        if (idleDuty) {
            idleDuty = false
            Log.i("AdKiosk", "person detected -> exit idle duty")
            UpdateManager.reportEvent(this, "idle_wake", "faceEye=${nearestEye.toInt()}")
        }

        // 将相机原始帧坐标映射到屏幕显示坐标（旋转 + 前置镜像），不再创建旋转后的大 Bitmap
        val rot = ((cameraRotation % 360) + 360) % 360
        val swap = rot == 90 || rot == 270
        val outW = if (swap) bh else bw
        val outH = if (swap) bw else bh
        val rx = when (rot) {
            90 -> (bh - rawY).toFloat()
            180 -> (bw - rawX).toFloat()
            270 -> rawY
            else -> rawX
        }
        val ry = when (rot) {
            90 -> rawX
            180 -> (bh - rawY).toFloat()
            270 -> (bw - rawX).toFloat()
            else -> rawY
        }
        val ptX = if (cameraFacingFront) outW - rx else rx
        val ptY = ry

        val faceW = nearestEye * 2.25f
        // 多人场景放宽位置限制：最近的人即使不在正中也可体验；仅要求人脸不过小、未贴边
        val good = faceW >= outW * 0.08f &&
            ptX > outW * 0.08f && ptX < outW * 0.92f &&
            ptY > outH * 0.06f && ptY < outH * 0.80f

        if (!good) {
            faceSeenAt = 0L
            callJs("onFaceState", "false", "0", "请站到框内，正对摄像头")
            return
        }
        if (faceSeenAt == 0L) faceSeenAt = now
        val dwell = now - faceSeenAt
        if (dwell >= FACE_DWELL_MS) {
            faceSeenAt = 0L
            busy = true
            Log.i("AdKiosk", "face confirmed after ${dwell}ms, auto shutter jpegBytes=" + jpeg.size)
            // 完整高质量帧留给 AI（画像识别 + 双图试穿）
            lastPersonJpeg = jpeg
            val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
            // 先定格到屏幕 2 秒，页面端再回调 analyzePhoto 开始 AI 适配
            callJs("onFaceCapture", b64)
            releaseCamera()
        } else {
            val left = (FACE_DWELL_MS - dwell + 999) / 1000
            val msg = if (count > 1) "已锁定最近的人，${left} 秒后激活 AI 试衣…" else "已检测到人脸，${left} 秒后激活 AI 试衣…"
            callJs("onFaceState", "true", count.toString(), msg, left.toString())
        }
    }

    /**
     * 从整帧中裁剪出距离摄像头最近的人（以人脸为锚点，向下扩展出上半身区域）。
     * 输出为竖版人像 JPEG，供结果页展示。
     */
    private fun cropNearestPerson(jpeg: ByteArray, center: PointF, eye: Float): ByteArray {
        var src: Bitmap? = null
        var cropped: Bitmap? = null
        try {
            src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
            val w = src.width
            val h = src.height
            val faceW = eye * 2.25f
            // 人像框：宽度约为脸宽的 2.6 倍，高度按竖版 3:4 取；以人脸中心为上部锚点
            var cw = (faceW * 2.6f).toInt()
            if (cw < w / 3) cw = w / 3
            if (cw > w) cw = w
            var ch = (cw * 4f / 3f).toInt()
            if (ch > h) {
                ch = h
                cw = (ch * 3f / 4f).toInt()
                if (cw > w) cw = w
            }
            var left = (center.x - cw / 2f).toInt()
            var top = (center.y - faceW * 0.55f).toInt()
            if (left < 0) left = 0
            if (top < 0) top = 0
            if (left + cw > w) left = w - cw
            if (top + ch > h) top = h - ch
            cropped = Bitmap.createBitmap(src, left, top, cw, ch)
            val out = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, 88, out)
            val result = out.toByteArray()
            if (result.isNotEmpty()) return result
        } catch (e: Exception) {
            Log.w("AdKiosk", "crop nearest failed", e)
        } finally {
            try { cropped?.recycle() } catch (_: Exception) {}
            try { src?.recycle() } catch (_: Exception) {}
        }
        return jpeg
    }

    /**
     * NV21 亮度平面增强：暗光自适应提亮 + 轻量锐化（unsharp mask）。
     * - 只处理前 w*h 字节的 Y 分量，色度 UV 保持不变，避免色偏；
     * - 先按平均亮度生成 gamma LUT，暗光更强提亮、亮光几乎不干预；
     * - 暗光时降低锐化幅度以免放大噪点；
     * - 就地计算，不额外分配大数组，640x480 每帧开销可控（几毫秒）。
     */
    private fun enhancePreviewLuma(data: ByteArray, w: Int, h: Int, strength: Int) {
        val yLen = w * h
        if (data.size < yLen) return
        try {
            // 1) 采样估算平均亮度（每 16 像素取 1 个，降低成本）
            var sum = 0L
            var cnt = 0
            var s = 0
            while (s < yLen) {
                sum += data[s].toInt() and 0xFF
                cnt++
                s += 16
            }
            val avgLuma = if (cnt > 0) (sum / cnt).toInt() else 96

            // 2) gamma LUT：按亮度档缓存，避免每帧做 256 次 Math.pow（H3 上明显省 CPU）
            val bucket = when {
                avgLuma < 45 -> 0
                avgLuma < 70 -> 1
                avgLuma < 100 -> 2
                avgLuma < 140 -> 3
                else -> 4
            }
            var lut = gammaLuts[bucket]
            if (lut == null) {
                val gamma = when (bucket) {
                    0 -> 0.45f
                    1 -> 0.60f
                    2 -> 0.78f
                    3 -> 0.92f
                    else -> 1.0f
                }
                lut = IntArray(256)
                for (i in 0..255) {
                    // gamma<1 提亮：output = 255*(i/255)^gamma
                    val g = Math.pow(i / 255.0, gamma.toDouble()) * 255.0
                    lut[i] = if (g > 255.0) 255 else g.toInt()
                }
                gammaLuts[bucket] = lut
            }

            // 3) 暗光降低锐化幅度，避免放大噪点
            val amt = (strength / 100.0f) * if (avgLuma < 70) 0.45f else 1.0f

            // 4) 逐像素：先锐化再查表提亮，边界裁剪
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val i = row + x
                    val c = data[i].toInt() and 0xFF
                    val blur = ((data[i - 1].toInt() and 0xFF) +
                        (data[i + 1].toInt() and 0xFF) +
                        (data[i - w].toInt() and 0xFF) +
                        (data[i + w].toInt() and 0xFF) + 2) shr 2
                    var v = c + amt * (c - blur)
                    if (v < 0f) v = 0f else if (v > 255f) v = 255f
                    data[i] = lut[v.toInt()].toByte()
                }
            }
        } catch (_: Exception) {}
    }

    private fun nv21ToJpeg(data: ByteArray, w: Int, h: Int, quality: Int): ByteArray? {
        return try {
            val yuv = YuvImage(data, ImageFormat.NV21, w, h, null)
            val out = ByteArrayOutputStream()
            yuv.compressToJpeg(android.graphics.Rect(0, 0, w, h), quality, out)
            out.toByteArray()
        } catch (_: Exception) { null }
    }

    private fun buildStatMeta(): JSONObject {
        val o = JSONObject()
        try {
            o.put("ver", UpdateManager.versionNameOf(this))
            o.put("verCode", UpdateManager.versionCodeOf(this))
            o.put("did", UpdateManager.deviceId(this))
            val rt = Runtime.getRuntime()
            o.put("heapUsedMb", ((rt.totalMemory() - rt.freeMemory()) / 1048576).toInt())
            o.put("heapMaxMb", (rt.maxMemory() / 1048576).toInt())
            try { o.put("nativeHeapMb", (Debug.getNativeHeapAllocatedSize() / 1048576).toInt()) } catch (_: Exception) {}
            try {
                val b = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                if (b != null) {
                    val lvl = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                    if (lvl >= 0 && scale > 0) o.put("battery", lvl * 100 / scale)
                    val status = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    o.put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
                    val mv = b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
                    if (mv > 0) o.put("batteryMv", mv)
                    val temp = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
                    if (temp > 0) o.put("batteryTempC", temp / 10.0)
                    o.put("batteryHealth", b.getIntExtra(BatteryManager.EXTRA_HEALTH, -1))
                    o.put("plugged", b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0))
                }
            } catch (_: Exception) {}
            try {
                val sf = StatFs(filesDir.path)
                @Suppress("DEPRECATION")
                o.put("storageFreeMb", (sf.availableBlocks.toLong() * sf.blockSize / 1048576).toInt())
                @Suppress("DEPRECATION")
                o.put("storageTotalMb", (sf.blockCount.toLong() * sf.blockSize / 1048576).toInt())
            } catch (_: Exception) {}
            val up = SystemClock.elapsedRealtime() / 1000L
            o.put("uptimeSec", up)
            val launchAt = prefs.getLong("lastLaunchAt", 0L)
            if (launchAt > 0L) o.put("appUpSec", ((SystemClock.elapsedRealtime() - launchAt) / 1000L).toInt())
            o.put("camOpen", camera != null)
            o.put("camId", cameraId)
            o.put("camFront", cameraFront)
            o.put("busy", busy)
            o.put("idleDuty", idleDuty)
            o.put("newYear", newYearMode)
            o.put("remoteCam", remote?.isRemoteCamActive == true)
            o.put("previewPushes", previewPushCount)
            if (camOpenedAt > 0L && camera != null)
                o.put("camUpSec", ((SystemClock.elapsedRealtime() - camOpenedAt) / 1000L).toInt())
            if (lastFrameAt > 0L)
                o.put("lastFrameAgoSec", ((SystemClock.elapsedRealtime() - lastFrameAt) / 1000L).toInt())
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                @Suppress("DEPRECATION")
                val ni = cm?.activeNetworkInfo
                o.put("netConnected", ni?.isConnected == true)
                o.put("netType", ni?.typeName ?: "none")
            } catch (_: Exception) {}
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                @Suppress("DEPRECATION")
                o.put("screenOn", pm?.isScreenOn == true)
            } catch (_: Exception) {}
            val dm = resources.displayMetrics
            o.put("screenW", dm.widthPixels)
            o.put("screenH", dm.heightPixels)
        } catch (_: Exception) {}
        return o
    }

    private fun statSummary(m: JSONObject): String {
        return "battery=" + m.optInt("battery", -1) + "% charging=" + m.optBoolean("charging") +
            " heap=" + m.optInt("heapUsedMb") + "/" + m.optInt("heapMaxMb") + "MB" +
            " native=" + m.optInt("nativeHeapMb") + "MB" +
            " storageFree=" + m.optInt("storageFreeMb") + "MB" +
            " cam=" + m.optBoolean("camOpen") + " idle=" + m.optBoolean("idleDuty") +
            " remoteCam=" + m.optBoolean("remoteCam") +
            " net=" + m.optString("netType") + " up=" + m.optLong("uptimeSec") + "s"
    }

    private fun restartAppProcess() {
        UpdateManager.reportEvent(this, "remote_restart_app", "did=" + UpdateManager.deviceId(this))
        Thread {
            try {
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c",
                    "monkey -p " + packageName + " -c android.intent.category.LAUNCHER 1"))
                p.waitFor()
            } catch (e: Exception) { Log.w("AdKiosk", "remote restart failed: " + e.message) }
        }.start()
    }

    private fun rebootDeviceProcess() {
        UpdateManager.reportEvent(this, "remote_reboot", "did=" + UpdateManager.deviceId(this))
        Thread {
            try {
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "svc power reboot || reboot"))
                p.waitFor()
            } catch (e: Exception) { Log.w("AdKiosk", "remote reboot failed: " + e.message) }
        }.start()
    }

    private fun startHealth() {
        handler.removeCallbacks(healthCheck)
        healthCheck = Runnable {
            val now = SystemClock.elapsedRealtime()
            // v3.11.0 远程实时摄像头：保持摄像头打开，不进入无人释放占空比
            if (remote?.isRemoteCamActive == true && idleDuty) idleDuty = false
            // v3.8.3 死锁守护：Camera.open() 可能因 camera service 未就绪而阻塞不返回，
            // 导致 cameraOpening 永久卡在 true、看门狗条件 !cameraOpening 永不满足。
            // 超过阈值仍未拿到 camera 时，强制复位标志并重新尝试（重开时 Camera.open 会重新走 binder）。
            if (cameraOpening && camera == null && cameraOpenStartAt > 0L &&
                now - cameraOpenStartAt > CAMERA_OPEN_TIMEOUT_MS) {
                Log.w("AdKiosk", "camera open stuck for ${now - cameraOpenStartAt}ms, force reset & retry")
                cameraOpening = false
                cameraOpenStartAt = 0L
                try { camThread?.quitSafely() } catch (_: Exception) {}
                camThread = null
                callJs("onStatus", "摄像头启动超时，正在重试…")
            }
            // v3.8.12 预览停滞检测：USB 摄像头偶发停帧但句柄仍在，主动释放重开恢复画面
            if (running && camera != null && lastFrameAt > 0L && now - lastFrameAt > 8000L) {
                Log.w("AdKiosk", "camera preview stalled for ${now - lastFrameAt}ms, reopening")
                UpdateManager.reportEvent(this, "preview_stall", "stalled=${now - lastFrameAt}ms")
                releaseCamera()
            }
            // v3.8.19 周期性换刀：camera.octopus.so HAL 连续运行约 28 分钟必原生崩溃（表现为整机重启）。
            // 不再等它崩，而是每 18 分钟主动 release + reopen 一次，把 HAL 生命周期始终压在崩溃窗以内。
            if (running && camera != null && camOpenedAt > 0L && now - camOpenedAt > CAMERA_MAX_UPTIME_MS) {
                Log.i("AdKiosk", "camera uptime ${now - camOpenedAt}ms exceeded cycle window, proactive reopen")
                UpdateManager.reportEvent(this, "cam_cycle", "uptime=${(now - camOpenedAt) / 1000}s")
                releaseCamera()
            }
            // v3.8.20 占空比：长时间无人 → 释放摄像头进入低频探测窗（开 6s / 歇 20s），
            // 避免 UVC HAL 与 WebView 7×24 高负荷；一旦探测到人脸立即恢复正常连续预览。
            if (idleDuty && running && camera != null && camOpenedAt > 0L &&
                now - camOpenedAt >= IDLE_PROBE_OPEN_MS) {
                releaseCamera()
            }
            if (!idleDuty && !newYearMode && remote?.isRemoteCamActive != true && running && camera != null && !busy &&
                lastFaceSeenAt > 0L && now - lastFaceSeenAt > IDLE_ENTER_MS) {
                idleDuty = true
                lastProbeAt = now
                Log.i("AdKiosk", "idle for ${(now - lastFaceSeenAt) / 1000}s -> release camera, duty cycle")
                UpdateManager.reportEvent(this, "idle_release", "idle=${(now - lastFaceSeenAt) / 1000}s")
                releaseCamera()
            }
            if (!running && camera == null && !cameraOpening && !busy) {
                if (idleDuty) {
                    if (now - lastProbeAt >= IDLE_PROBE_INTERVAL_MS) {
                        lastProbeAt = now
                        openCamera()
                    }
                } else {
                    callJs("onStatus", "摄像头已断开，正在重连…")
                    openCamera()
                }
            }
            // 60 秒心跳 + 结构化监测：用于远程区分外部强杀/原生崩溃/Java 崩溃，并查看电量、内存、存储、网络、摄像头状态
            if (now - lastHeartbeatAt >= 60000L) {
                lastHeartbeatAt = now
                val rt = Runtime.getRuntime()
                UpdateManager.reportEvent(this, "hb",
                    "heap=${(rt.totalMemory() - rt.freeMemory()) / 1048576}MB idle=$idleDuty cam=${camera != null} remoteCam=${remote?.isRemoteCamActive == true}")
                try {
                    val meta = buildStatMeta()
                    remote?.sendStat(meta, statSummary(meta))
                } catch (_: Exception) {}
            }
            handler.postDelayed(healthCheck, 5000)
        }
        handler.postDelayed(healthCheck, 5000)
    }

    override fun onResume() {
        super.onResume()
        alive = true
        hideSystemBars()
        if (!busy) {
            handler.postDelayed({
                if (!busy && camera == null && !cameraOpening) openCamera()
            }, 300)
        }
    }

    override fun onPause() {
        // v3.8.12：仅 onDestroy 才置 alive=false。onPause 只是临时失去焦点（弹窗/切后台），
        // 若此处置 false，30 秒看门狗会重复拉起一个仍在栈内的 Activity，表现为"自动重启"。
        super.onPause()
    }

    override fun onDestroy() {
        alive = false
        handler.removeCallbacks(healthCheck)
        try { remote?.stop() } catch (_: Exception) {}
        releaseCamera()
        try { voice?.destroy() } catch (_: Exception) {}
        super.onDestroy()
    }

    companion object {
        @Volatile var alive = false
        private const val REQ_PERMS = 1001
    }
}
