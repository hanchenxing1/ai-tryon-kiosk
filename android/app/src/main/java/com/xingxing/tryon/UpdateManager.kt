package com.xingxing.tryon

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 远程更新管理器（v3.8.5+）
 * - 启动时后台检查服务端版本，发现新版本自动下载并 root 静默安装，安装后重启
 * - 全程通过 callback(fn, args) 回调到 WebView 显示状态
 * - 所有网络操作在后台线程，回调切回主线程（由外部 callback 保证）
 */
class UpdateManager(
    private val ctx: Context,
    private val callback: (String, Array<String>) -> Unit
) {
    /** 远程诊断上报：把更新各阶段结果发到服务端日志，便于远程定位（失败不影响主流程） */
    private fun report(event: String, detail: String = "") {
        reportEvent(ctx, event, detail)
    }

    companion object {
        private const val TAG = "AdKioskUpdate"
        // 开源独立版：更新服务器就是部署者自己的后台（server/server.py 自带 /app/version|download|report）。
        // 服务器地址 / 分享码 / 设备令牌均在运行时从本机配置读取。
        private const val TMP_APK = "/data/local/tmp/kiosk_update.apk"

        private fun baseUrl(ctx: Context): String = ServerConfig.base(ctx)
        private fun shareOf(ctx: Context): String = ServerConfig.share(ctx)
        private fun tokenOf(ctx: Context): String = ServerConfig.kioskToken(ctx)
        private fun versionUrl(ctx: Context): String = baseUrl(ctx) + "/app/version?sharecode=" + android.net.Uri.encode(shareOf(ctx))
        private fun downloadUrl(ctx: Context): String = baseUrl(ctx) + "/app/download?sharecode=" + android.net.Uri.encode(shareOf(ctx))
        private fun reportUrl(ctx: Context): String = baseUrl(ctx) + "/app/report?sharecode=" + android.net.Uri.encode(shareOf(ctx))

        /** v3.11.0：稳定设备标识（型号 + Android ID 尾号），用于多广告机远程区分与分组 */
        fun deviceId(ctx: Context): String {
            val aid = try {
                android.provider.Settings.Secure.getString(ctx.contentResolver,
                    android.provider.Settings.Secure.ANDROID_ID) ?: ""
            } catch (_: Exception) { "" }
            val model = (android.os.Build.MODEL ?: "android")
                .replace(Regex("[^A-Za-z0-9_-]"), "").take(16).ifEmpty { "android" }
            val tail = if (aid.length >= 6) aid.takeLast(6)
            else Integer.toHexString((model + aid).hashCode()).takeLast(6)
            return (model + "-" + tail).lowercase()
        }

        fun versionNameOf(ctx: Context): String {
            return try {
                val p = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                p.versionName ?: ""
            } catch (_: Exception) { "" }
        }

        private fun buildReport(event: String, detail: String, local: Int, ctx: Context,
                                meta: org.json.JSONObject?): org.json.JSONObject {
            val o = org.json.JSONObject()
            o.put("event", event)
            o.put("detail", detail.take(800))
            o.put("local", local)
            o.put("did", deviceId(ctx))
            o.put("ver", versionNameOf(ctx))
            o.put("model", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim())
            o.put("sdk", android.os.Build.VERSION.SDK_INT)
            o.put("client_ts", System.currentTimeMillis() / 1000)
            if (meta != null) o.put("meta", meta)
            return o
        }

        /** 静态上报：允许 Activity / Watchdog / 崩溃处理器在没有 UpdateManager 实例时上报 */
        @JvmStatic
        fun reportEvent(ctx: Context, event: String, detail: String = "", meta: org.json.JSONObject? = null) {
            try {
                if (baseUrl(ctx).isEmpty() || shareOf(ctx).isEmpty() || tokenOf(ctx).isEmpty()) return
                Tls.init(ctx)
                Thread {
                    try {
                        val conn = URL(reportUrl(ctx)).openConnection() as HttpURLConnection
                        Tls.apply(conn)
                        try {
                            conn.requestMethod = "POST"
                            conn.connectTimeout = 4000
                            conn.readTimeout = 4000
                            conn.doOutput = true
                            conn.setRequestProperty("X-Voice-Token", tokenOf(ctx))
                            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                            val o = buildReport(event, detail, versionCodeOf(ctx), ctx, meta)
                            val bytes = o.toString().toByteArray(Charsets.UTF_8)
                            conn.outputStream.use { it.write(bytes) }
                            conn.inputStream.use { it.readBytes() }
                        } finally {
                            try { conn.disconnect() } catch (_: Exception) {}
                        }
                    } catch (_: Exception) {}
                }.start()
            } catch (_: Exception) {}
        }

        /** 崩溃同步上报：进程即将结束，必须同步发完再退出 */
        @JvmStatic
        fun reportEventSync(ctx: Context, event: String, detail: String = "", meta: org.json.JSONObject? = null) {
            try {
                if (baseUrl(ctx).isEmpty() || shareOf(ctx).isEmpty() || tokenOf(ctx).isEmpty()) return
                Tls.init(ctx)
                val conn = URL(reportUrl(ctx)).openConnection() as HttpURLConnection
                Tls.apply(conn)
                try {
                    conn.requestMethod = "POST"
                    conn.connectTimeout = 1500
                    conn.readTimeout = 1500
                    conn.doOutput = true
                    conn.setRequestProperty("X-Voice-Token", tokenOf(ctx))
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    val o = buildReport(event, detail, versionCodeOf(ctx), ctx, meta)
                    val bytes = o.toString().toByteArray(Charsets.UTF_8)
                    conn.outputStream.use { it.write(bytes) }
                    conn.inputStream.use { it.readBytes() }
                } finally {
                    try { conn.disconnect() } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
        }

        @JvmStatic
        fun versionCodeOf(ctx: Context): Int {
            return try {
                val p = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                @Suppress("DEPRECATION") p.versionCode
            } catch (_: Exception) { -1 }
        }
    }

    private var checking = false

    // ===== 安卓全版本安装适配：优先 root 静默安装；无 root 走系统安装器（API 21+ PackageInstaller，19/20 走 ACTION_VIEW） =====
    private val installReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: android.content.Intent?) {
            if (intent == null) return
            val st = intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -1)
            when (st) {
                android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    try {
                        @Suppress("DEPRECATION")
                        val i = intent.getParcelableExtra<android.content.Intent>(android.content.Intent.EXTRA_INTENT)
                        if (i != null) {
                            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            ctx.startActivity(i)
                        }
                    } catch (_: Exception) {}
                }
                android.content.pm.PackageInstaller.STATUS_SUCCESS -> {
                    status("installed", "安装完成，正在重启")
                    report("installed_nonroot", "ok")
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ restartApp() }, 1200)
                }
                else -> {
                    val msg = intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
                    report("install_nonroot_fail", "status=" + st + " " + msg.take(120))
                    status("error", "安装未完成（" + st + "）" + msg.take(60))
                }
            }
        }
    }

    init {
        try {
            val filter = android.content.IntentFilter("com.xingxing.tryon.INSTALL_RESULT")
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(installReceiver, filter, 4 /* RECEIVER_NOT_EXPORTED */)
            } else if (android.os.Build.VERSION.SDK_INT >= 21) {
                ctx.registerReceiver(installReceiver, filter)
            }
        } catch (_: Exception) {}
    }

    private fun hasRoot(): Boolean {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            val out = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor()
            out.contains("uid=0")
        } catch (_: Exception) { false }
    }

    private fun tryRootInstall(out: File): Boolean {
        return try {
            val cpRes = if (out.absolutePath == TMP_APK) "already at tmp" else
                runRoot("cp ${out.absolutePath} $TMP_APK && chmod 644 $TMP_APK && ls -l $TMP_APK")
            Log.i(TAG, "copy to tmp: $cpRes")
            report("copy", cpRes)
            Log.i(TAG, "installing via root pm install -r $TMP_APK")
            var result = runRoot("pm install -r $TMP_APK")
            Log.i(TAG, "pm install result: $result")
            report("install_result", result)
            if (!result.contains("Success", ignoreCase = true)) {
                val r2 = runRoot("pm install -r ${out.absolutePath}")
                Log.i(TAG, "pm install fallback result: $r2")
                report("install_fallback", r2)
                result = result + " | fallback: " + r2
            }
            result.contains("Success", ignoreCase = true)
        } catch (e: Exception) {
            report("install_root_fail", (e.message ?: "?").take(160))
            false
        }
    }

    private fun installViaPackageInstaller(out: File) {
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            if (android.os.Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
                status("installing", "请在系统设置中允许本应用安装未知来源应用，然后重新检查更新")
                try {
                    val i = android.content.Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:" + ctx.packageName))
                    i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(i)
                } catch (_: Exception) {}
                throw RuntimeException("需要授予「安装未知应用」权限")
            }
            val installer = ctx.packageManager.packageInstaller
            val params = android.content.pm.PackageInstaller.SessionParams(
                android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(ctx.packageName)
            val sessionId = installer.createSession(params)
            val session = installer.openSession(sessionId)
            try {
                session.openWrite("base.apk", 0, out.length()).use { os ->
                    out.inputStream().use { it.copyTo(os) }
                    session.fsync(os)
                }
                val intent = android.content.Intent("com.xingxing.tryon.INSTALL_RESULT").setPackage(ctx.packageName)
                val flags = if (android.os.Build.VERSION.SDK_INT >= 31)
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE
                else android.app.PendingIntent.FLAG_UPDATE_CURRENT
                val pi = android.app.PendingIntent.getBroadcast(ctx, sessionId, intent, flags)
                session.commit(pi.intentSender)
                report("install_nonroot_start", "session=" + sessionId)
            } finally {
                try { session.close() } catch (_: Exception) {}
            }
        } else {
            // Android 4.4 (API 19/20)：系统安装器不支持 PackageInstaller Session，直接 ACTION_VIEW 安装
            val i = android.content.Intent(android.content.Intent.ACTION_VIEW)
            i.setDataAndType(android.net.Uri.fromFile(out), "application/vnd.android.package-archive")
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ctx.startActivity(i)
            report("install_nonroot_start", "action_view")
        }
    }

    /** 当前 APP 的 versionCode（从 PackageManager 读取，不依赖 BuildConfig） */
    private fun currentVersionCode(): Int {
        return try {
            val p = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                p.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                p.versionCode
            }
        } catch (e: Exception) {
            Log.w(TAG, "currentVersionCode failed: " + e.message)
            -1
        }
    }

    private fun status(state: String, msg: String) {
        callback("onUpdateStatus", arrayOf(state, msg))
    }

    @Volatile private var forcePending = false

    /** 启动更新检查（后台线程）；force=true 时即使版本号相同也重新下载安装当前线上包 */
    fun check(force: Boolean = false) {
        if (!ServerConfig.configured(ctx) || ServerConfig.kioskToken(ctx).isEmpty()) {
            status("error", "尚未配置独立后台（服务器地址 / 分享码 / 设备令牌）")
            return
        }
        if (force) forcePending = true
        if (checking) return
        checking = true
        Thread {
            try {
                val f = forcePending
                forcePending = false
                checkInternal(f)
            } catch (e: Exception) {
                Log.w(TAG, "check failed: " + e.message, e)
            } finally {
                checking = false
            }
        }.start()
    }

    private fun checkInternal(force: Boolean = false) {
        val body = httpGet(versionUrl(ctx)) ?: run {
            Log.w(TAG, "version check: no response")
            status("error", "版本检查失败")
            return
        }
        val o = org.json.JSONObject(body)
        val remoteCode = o.optInt("versionCode", -1)
        val remoteName = o.optString("versionName", "")
        val changelog = o.optString("changelog", "")
        val md5 = o.optString("md5", "")
        val size = o.optLong("size", 0)
        val local = currentVersionCode()
        Log.i(TAG, "version check: local=$local remote=$remoteCode name=$remoteName size=$size")
        report("check", "local=$local remote=$remoteCode name=$remoteName")

        if (remoteCode <= 0 || remoteCode < local || (remoteCode == local && !force)) {
            status("latest", if (remoteCode == local) "已是最新版本" else "线上版本低于本机，跳过更新")
            return
        }

        status("found", if (remoteCode == local) "强制重装 $remoteName" else "发现新版本 $remoteName")
        Log.i(TAG, "new version found: $remoteName ($changelog)")
        downloadAndInstall(remoteName, md5, size)
    }

    private fun downloadAndInstall(versionName: String, md5: String, expectedSize: Long) {
        // v3.8.14 断点续传下载：设备进程约每 210~570 秒会被外部杀掉一轮，10MB 包不可能一次下完。
        // v3.8.17 修正：code44 实测 /data/local/tmp 属 shell:shell 0771，app 进程 open 报 EACCES，
        // 断点文件改放 app 私有 filesDir（跨进程重启仍保留）；安装时由 su cp 到 /data/local/tmp 再 pm install。
        val resumeDir = ctx.filesDir
        val out = try {
            File(resumeDir, "kiosk_dl_$versionName.apk")
        } catch (_: Exception) { File(ctx.cacheDir, "update.apk") }
        try {
            status("downloading", "正在下载新版本 $versionName")
            var have = if (out.exists()) out.length() else 0L
            if (expectedSize > 0 && have > expectedSize) {
                // 残留的脏文件（上次版本不同或超出大小）直接清掉重下
                try { out.delete() } catch (_: Exception) {}
                have = 0L
            }
            if (expectedSize > 0 && have > 0 && have < expectedSize) {
                report("dl_resume_start", "have=" + have + "/" + expectedSize)
            }
            var attempts = 0
            while (expectedSize <= 0 || have < expectedSize) {
                attempts++
                if (attempts > 8) throw RuntimeException("续传尝试过多仍未完成 have=" + have)
                // 部分反向代理/网关会忽略 Range 头并回全量 200，
                // 续传统一改用 ?offset= 参数（服务端返回 206 片段）。
                val dlUrl = if (have > 0) downloadUrl(ctx) + "&offset=" + have else downloadUrl(ctx)
                val conn = URL(dlUrl).openConnection() as HttpURLConnection
                Tls.apply(conn)
                var read = 0L
                try {
                    conn.requestMethod = "GET"
                    conn.connectTimeout = 15000
                    conn.readTimeout = 60000
                    conn.setRequestProperty("X-Voice-Token", tokenOf(ctx))
                    val code = conn.responseCode
                    if (code == 416) {
                        // 服务器说偏移已越界：文件其实已齐或脏了，交给后面 MD5 校验裁决
                        report("dl_resume_416", "have=" + have)
                        break
                    }
                    if (code == 200 && have > 0) {
                        // 兜底：服务器/网关没走 offset，从头重下
                        have = 0L
                    }
                    if (code !in 200..299) throw RuntimeException("HTTP $code")
                    val totalHdr = conn.getHeaderField("X-Total-Size")
                    val total: Long = if (totalHdr != null && totalHdr.isNotEmpty())
                        totalHdr.toLong() else conn.contentLength.toLong()
                    conn.inputStream.use { input ->
                        // append=true 配合 Range 续传；从头重下时截断
                        java.io.FileOutputStream(out, have > 0).use { outStream ->
                            val buf = ByteArray(32768)
                            var n: Int
                            var lastReport = have
                            while (true) {
                                n = input.read(buf)
                                if (n < 0) break
                                outStream.write(buf, 0, n)
                                read += n
                                have += n
                                if (total > 0 && expectedSize <= 0) {
                                    val pct = (have * 100 / total).toInt()
                                    if (pct.toLong() / 10 != lastReport / 10) status("downloading", "下载中 $pct%")
                                } else if (expectedSize > 0) {
                                    val pct = (have * 100 / expectedSize).toInt()
                                    if (pct.toLong() / 10 != lastReport / 10) status("downloading", "下载中 $pct%")
                                }
                                if (have - lastReport >= 262144L) {
                                    lastReport = have
                                    report("dl_progress", "have=" + have + "/" + expectedSize)
                                }
                            }
                        }
                    }
                    report("dl_chunk_done", "read=" + read + " have=" + have + "/" + expectedSize + " code=" + code)
                    if (read <= 0) break // 没有增量了，交给 MD5 校验
                    if (expectedSize <= 0 && have >= total) break
                } catch (e: Exception) {
                    report("dl_chunk_fail", "have=" + have + " read=" + read + " err=" + (e.message ?: "?").take(120))
                    if (read <= 0) throw e // 完全没有进展才真正失败
                } finally {
                    try { conn.disconnect() } catch (_: Exception) {}
                }
            }

            val actual = out.length()
            Log.i(TAG, "downloaded bytes=$actual expected=$expectedSize")
            if (actual <= 0) throw RuntimeException("empty apk")
            if (expectedSize > 0 && actual != expectedSize) {
                throw RuntimeException("size mismatch $actual != $expectedSize")
            }
            if (md5.isNotEmpty()) {
                val actualMd5 = md5OfFile(out)
                Log.i(TAG, "md5 actual=$actualMd5 expected=$md5")
                if (!actualMd5.equals(md5, ignoreCase = true)) {
                    try { out.delete() } catch (_: Exception) {}
                    throw RuntimeException("md5 mismatch (resume file dirty, will re-download)")
                }
            }

            status("installing", "正在安装新版本")
            report("download_done", "bytes=$actual md5=$md5")
            // 优先 root 静默安装；无 root 设备自动改用系统安装器（Android 5.0+ 免存储权限，4.4 走 ACTION_VIEW）
            if (hasRoot() && tryRootInstall(out)) {
                status("installed", "安装完成，正在重启")
                report("installed", "versionName=$versionName")
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    restartApp()
                }, 1200)
            } else {
                report("install_nonroot", "root=" + hasRoot())
                installViaPackageInstaller(out)
            }
        } catch (e: Exception) {
            Log.w(TAG, "update failed: " + e.message, e)
            report("error", (e.message ?: "unknown").take(300))
            status("error", "更新失败：" + (e.message ?: "未知错误"))
            try { out.delete() } catch (_: Exception) {}
        }
    }

    private fun httpGet(urlStr: String): String? {
        Tls.init(ctx)
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        Tls.apply(conn)
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 12000
            conn.readTimeout = 15000
            conn.setRequestProperty("X-Voice-Token", tokenOf(ctx))
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else return null
            return stream.use { String(it.readBytes(), Charsets.UTF_8) }
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    private fun md5OfFile(f: File): String {
        val md = MessageDigest.getInstance("MD5")
        f.inputStream().use { input ->
            val buf = ByteArray(16384)
            var n: Int
            while (true) {
                n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val sb = StringBuilder()
        for (b in md.digest()) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    /** 通过 root 执行命令（设备已 root，shell 即 root） */
    private fun runRoot(cmd: String): String {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val out = p.inputStream.bufferedReader().use { it.readText() }
            val err = p.errorStream.bufferedReader().use { it.readText() }
            p.waitFor()
            (out + err).trim()
        } catch (e: Exception) {
            throw RuntimeException("root exec failed: " + e.message)
        }
    }

    /** 重启 APP：用 root 的 am 命令完全在进程外完成，避免 force-stop 杀掉自身后回调不执行 */
    private fun restartApp() {
        if (hasRoot()) {
            try {
                // monkey 启动 launcher activity，等价于用户点击图标，全部在独立进程执行
                runRoot("monkey -p ${ctx.packageName} -c android.intent.category.LAUNCHER 1")
                return
            } catch (e: Exception) {
                Log.w(TAG, "root restart failed: " + e.message)
            }
        }
        // 无 root 兜底：从应用内重新拉起入口 Activity，再结束旧进程
        try {
            val i = android.content.Intent(ctx, MainActivity::class.java)
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ctx.startActivity(i)
        } catch (e: Exception) {
            Log.w(TAG, "restart activity failed: " + e.message)
        }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            try { android.os.Process.killProcess(android.os.Process.myPid()) } catch (_: Exception) {}
        }, 400)
    }
}
