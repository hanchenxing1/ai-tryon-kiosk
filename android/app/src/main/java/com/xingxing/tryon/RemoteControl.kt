package com.xingxing.tryon

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * v3.11.0 远程运维通道
 *  - 每 4 秒拉取一次云端指令：ping / cam_on / restart_app / reboot / update
 *  - 预览帧上传（默认 15 秒一张；远程实时查看开启后 0.8 秒一张）→ 后台可看实时摄像头
 *  - 试穿成品图上传 → 后台可远程获取顾客试穿图片
 *  - 所有请求带 X-Voice-Token；执行结果 ack 回服务端
 */
class RemoteControl(
    private val ctx: Context,
    private val handler: Handler,
    private val onCamOn: (Int) -> Unit,
    private val onRestartApp: () -> Unit,
    private val onRebootDevice: () -> Unit,
    private val onUpdateNow: (Boolean) -> Unit
) {
    companion object {
        private const val TAG = "AdKioskRemote"
    }

    // 服务器地址 / 分享码 / 设备令牌均在运行时从本机配置读取（每位部署者连接自己的独立后台）
    private val enabled: Boolean get() = ServerConfig.configured(ctx) && ServerConfig.kioskToken(ctx).isNotEmpty()
    private fun apiUrl(path: String): String =
        ServerConfig.base(ctx) + path + "?sharecode=" + android.net.Uri.encode(ServerConfig.share(ctx))

    @Volatile private var started = false
    @Volatile private var lastCamAt = 0L
    @Volatile private var remoteCamUntil = 0L
    private val polling = AtomicBoolean(false)
    private val camBusy = AtomicBoolean(false)
    private val io = Executors.newSingleThreadExecutor()
    private val seenCmds = object : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            val ok = super.add(element)
            if (size > 300) {
                val it = iterator()
                if (it.hasNext()) { it.next(); it.remove() }
            }
            return ok
        }
    }

    val isRemoteCamActive: Boolean
        get() = SystemClock.elapsedRealtime() <= remoteCamUntil

    fun start() {
        if (started) return
        started = true
        Thread {
            Log.i(TAG, "remote control loop started did=" + UpdateManager.deviceId(ctx))
            while (started) {
                try {
                    if (polling.compareAndSet(false, true)) pollOnce()
                } catch (e: Exception) {
                    Log.w(TAG, "poll error: " + (e.message ?: ""))
                } finally {
                    polling.set(false)
                }
                try { Thread.sleep(4000L) } catch (_: InterruptedException) { break }
            }
        }.apply { isDaemon = true; name = "remote-poll"; start() }
    }

    fun stop() {
        started = false
    }

    private fun pollOnce() {
        if (!enabled) return
        val body = JSONObject()
            .put("did", UpdateManager.deviceId(ctx))
            .put("ver", UpdateManager.versionNameOf(ctx))
            .put("local", UpdateManager.versionCodeOf(ctx))
        val raw = postJson(apiUrl("/app/cmd/poll"), body, 6000, 8000) ?: return
        val res = try { JSONObject(raw) } catch (_: Exception) { return }
        val cmds: JSONArray = res.optJSONArray("cmds") ?: return
        for (i in 0 until cmds.length()) {
            val c = cmds.optJSONObject(i) ?: continue
            val id = c.optString("id", "")
            val action = c.optString("action", "")
            if (id.isEmpty() || action.isEmpty()) continue
            val fresh = synchronized(seenCmds) { seenCmds.add(id) }
            if (!fresh) continue
            val payload = c.optJSONObject("payload") ?: JSONObject()
            handleCommand(id, action, payload)
        }
    }

    private fun handleCommand(id: String, action: String, payload: JSONObject) {
        Log.i(TAG, "cmd " + action + " id=" + id)
        when (action) {
            "ping" -> {
                ackAsync(id, true, "pong")
            }
            "cam_on" -> {
                val seconds = Math.max(10, Math.min(payload.optInt("seconds", 120), 900))
                remoteCamUntil = SystemClock.elapsedRealtime() + seconds * 1000L
                lastCamAt = 0L
                ackAsync(id, true, "cam_on ${seconds}s")
                handler.post { try { onCamOn(seconds) } catch (_: Exception) {} }
            }
            "restart_app" -> {
                ackAsync(id, true, "restarting app")
                handler.postDelayed({ try { onRestartApp() } catch (_: Exception) {} }, 300)
            }
            "reboot" -> {
                ackAsync(id, true, "rebooting device")
                handler.postDelayed({ try { onRebootDevice() } catch (_: Exception) {} }, 500)
            }
            "update" -> {
                val force = payload.optBoolean("force", false)
                ackAsync(id, true, if (force) "force update" else "checking update")
                handler.postDelayed({ try { onUpdateNow(force) } catch (_: Exception) {} }, 300)
            }
            else -> ackAsync(id, false, "unknown action")
        }
    }

    private fun ackAsync(id: String, ok: Boolean, result: String) {
        io.execute {
            try {
                val body = JSONObject()
                    .put("did", UpdateManager.deviceId(ctx))
                    .put("id", id)
                    .put("ok", ok)
                    .put("result", result.take(200))
                postJson(apiUrl("/app/cmd/ack"), body, 4000, 5000)
            } catch (_: Exception) {}
        }
    }

    /** 预览帧上传：远程实时查看期间约 0.8s/张，平时 15s/张，给后台留最近画面 */
    fun uploadCamFrame(jpeg: ByteArray) {
        if (jpeg.isEmpty() || !enabled) return
        val now = SystemClock.elapsedRealtime()
        val active = isRemoteCamActive
        val interval = if (active) 800L else 15000L
        if (now - lastCamAt < interval) return
        if (!camBusy.compareAndSet(false, true)) return
        lastCamAt = now
        val copy = jpeg.copyOf()
        io.execute {
            try {
                val body = JSONObject()
                    .put("did", UpdateManager.deviceId(ctx))
                    .put("img", Base64.encodeToString(copy, Base64.NO_WRAP))
                    .put("live", active)
                postJson(apiUrl("/app/cam/frame"), body, 5000, 10000)
            } catch (_: Exception) {
            } finally {
                camBusy.set(false)
            }
        }
    }

    /** 试穿结果图 / 新年玩法成品图上传，后台可按时间线远程查看与下载 */
    fun uploadTryon(b64: String, garmentId: String, garmentName: String, scene: String,
                     shareUrl: String = "", kind: String = "tryon") {
        if (b64.isEmpty() || !enabled) return
        io.execute {
            try {
                val body = JSONObject()
                    .put("did", UpdateManager.deviceId(ctx))
                    .put("kind", kind)
                    .put("garmentId", garmentId.take(80))
                    .put("garmentName", garmentName.take(120))
                    .put("scene", scene.take(40))
                    .put("shareUrl", shareUrl.take(400))
                    .put("img", b64)
                val raw = postJson(apiUrl("/app/tryon"), body, 8000, 30000)
                Log.i(TAG, "tryon uploaded " + (raw ?: "").take(120))
            } catch (e: Exception) {
                Log.w(TAG, "tryon upload failed: " + (e.message ?: ""))
            }
        }
    }

    /** 结构化监测数据上报（每 60 秒一次 + 启动/远程操作时） */
    fun sendStat(meta: JSONObject, detail: String) {
        try {
            UpdateManager.reportEvent(ctx, "stat", detail, meta)
        } catch (_: Exception) {}
    }

    fun executeRoot(cmd: String): String {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val out = p.inputStream.bufferedReader().use { it.readText() }
            val err = p.errorStream.bufferedReader().use { it.readText() }
            p.waitFor()
            (out + err).trim()
        } catch (e: Exception) {
            "root exec failed: " + (e.message ?: "?")
        }
    }

    private fun postJson(urlStr: String, obj: JSONObject, connectMs: Int, readMs: Int): String? {
        Tls.init(ctx)
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        Tls.apply(conn)
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = connectMs
            conn.readTimeout = readMs
            conn.doOutput = true
            conn.setRequestProperty("X-Voice-Token", ServerConfig.kioskToken(ctx))
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            val bytes = obj.toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            return stream?.use { String(it.readBytes(), Charsets.UTF_8) }
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }
}
