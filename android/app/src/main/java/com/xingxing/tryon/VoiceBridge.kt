package com.xingxing.tryon

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * AI 试衣台 · 语音助手原生桥
 * 负责：麦克风采集(16k/mono/s16le) -> WAV -> 语音服务 /ask -> {question,answer,audio}
 * 通过回调把文本/状态送回 WebView，并用喇叭播放返回的 MP3。
 */
class VoiceBridge(
    private val context: Context,
    private val js: (String, Array<String>) -> Unit
) {
    companion object {
        private const val TAG = "KioskVoice"
        private const val SAMPLE_RATE = 16000
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val MAX_RECORD_MS = 15000
    }

    // 语音服务（/ask /chat /tts 由部署者的后台或配套语音服务提供）；地址与令牌运行时从本机配置读取
    private val server: String get() = ServerConfig.base(context)
    private val token: String get() = ServerConfig.kioskToken(context)
    private fun voiceReady(): Boolean = server.isNotEmpty() && token.isNotEmpty()

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var recording = false
    @Volatile private var recordThread: Thread? = null
    @Volatile private var player: android.media.MediaPlayer? = null
    @Volatile private var busy = false
    private val pcm = ByteArrayOutputStream()
    private var recStart = 0L

    private fun cb(fn: String, vararg args: String) {
        main.post { js(fn, args as Array<String>) }
    }

    private fun state(s: String, msg: String = "") = cb("onVoiceState", s, msg)

    fun isRecording(): Boolean = recording
    fun isBusy(): Boolean = busy || recording

    /** 开始录音（点按麦克风按钮） */
    fun startRecord() {
        if (busy || recording) {
            state("busy", "助手正在处理，请稍候")
            return
        }
        stopPlayback()
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
        if (minBuf <= 0) {
            state("error", "麦克风不可用")
            return
        }
        val r = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, CHANNEL, ENCODING, minBuf * 4)
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord init failed", e)
            state("error", "麦克风初始化失败")
            return
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            state("error", "麦克风初始化失败，请检查权限")
            try { r.release() } catch (_: Exception) {}
            return
        }
        recorder = r
        pcm.reset()
        recording = true
        recStart = System.currentTimeMillis()
        try { r.startRecording() } catch (e: Exception) {
            recording = false
            state("error", "录音启动失败")
            return
        }
        state("listening", "正在听，请说话…")
        val t = Thread {
            val buf = ByteArray(minBuf * 2)
            try {
                while (recording) {
                    val n = r.read(buf, 0, buf.size)
                    if (n > 0) synchronized(pcm) { pcm.write(buf, 0, n) }
                    if (System.currentTimeMillis() - recStart > MAX_RECORD_MS) break
                }
            } catch (e: Exception) {
                Log.w(TAG, "record loop", e)
            }
            Log.i(TAG, "recorded bytes=" + pcm.size())
        }
        recordThread = t
        t.start()
    }

    /** 停止录音并发送 /ask：ASR -> LLM -> TTS -> 播放 */
    fun stopRecordAndAsk() {
        if (!recording) {
            state("idle", "")
            return
        }
        recording = false
        try { recorder?.stop() } catch (_: Exception) {}
        val data: ByteArray
        synchronized(pcm) { data = pcm.toByteArray() }
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        if (data.size < 3200) { // < 0.1s
            state("idle", "没听到声音，再点一次试试")
            return
        }
        if (!voiceReady()) { state("error", "语音服务未配置（需填写服务器地址与设备令牌）"); return }
        val wav = buildWav(data)
        val b64 = Base64.encodeToString(wav, Base64.NO_WRAP)
        state("thinking", "正在理解你的问题…")
        busy = true
        Thread {
            try {
                val body = JSONObject()
                    .put("audio", b64)
                    .put("ctx", currentCtx())
                    .toString()
                val resp = postJson(server + "/ask", body)
                val obj = JSONObject(resp)
                val question = obj.optString("question", "")
                val answer = obj.optString("answer", "")
                val audioB64 = obj.optString("audio", "")
                cb("onVoiceResult", question, answer)
                if (audioB64.isNotEmpty()) {
                    state("speaking", "")
                    val mp3 = Base64.decode(audioB64, Base64.NO_WRAP)
                    playMp3(mp3)
                } else {
                    state("idle", "")
                    busy = false
                }
            } catch (e: Exception) {
                Log.w(TAG, "ask failed", e)
                cb("onVoiceResult", "", "网络有点忙，请稍后再问我")
                state("error", "语音服务暂不可用")
                busy = false
            }
        }.start()
    }

    /** 文本直问（无麦克风调试 / 前端快捷问题） */
    fun askText(question: String) {
        if (busy) { state("busy", "助手正在处理，请稍候"); return }
        if (!voiceReady()) { state("error", "语音服务未配置（需填写服务器地址与设备令牌）"); return }
        stopPlayback()
        state("thinking", "正在理解你的问题…")
        busy = true
        Thread {
            try {
                val body = JSONObject()
                    .put("question", question)
                    .put("ctx", currentCtx())
                    .toString()
                val resp = postJson(server + "/chat", body)
                val obj = JSONObject(resp)
                val answer = obj.optString("answer", "")
                cb("onVoiceResult", question, answer)
                // /chat 不返回语音，再请求一次 /tts
                try {
                    val ttsBody = JSONObject().put("text", answer).toString()
                    val mp3 = postBytes(server + "/tts", ttsBody)
                    state("speaking", "")
                    playMp3(mp3)
                } catch (e: Exception) {
                    state("idle", "")
                    busy = false
                }
            } catch (e: Exception) {
                Log.w(TAG, "askText failed", e)
                cb("onVoiceResult", question, "网络有点忙，请稍后再问我")
                state("error", "语音服务暂不可用")
                busy = false
            }
        }.start()
    }

    /** 让上下文 JS 填充：profile/phase/garment。默认空 JSON。 */
    @Volatile private var ctxJson = "{}"
    fun setContext(json: String) { ctxJson = json }
    private fun currentCtx(): JSONObject = try { JSONObject(ctxJson) } catch (_: Exception) { JSONObject() }

    private fun playMp3(bytes: ByteArray) {
        try {
            val f = File(context.cacheDir, "voice_answer.mp3")
            f.writeBytes(bytes)
            val mp = android.media.MediaPlayer()
            player = mp
            mp.setDataSource(f.absolutePath)
            mp.setAudioStreamType(android.media.AudioManager.STREAM_MUSIC)
            mp.setOnPreparedListener {
                mp.start()
                state("speaking", "")
            }
            mp.setOnCompletionListener {
                state("idle", "")
                busy = false
                try { mp.release() } catch (_: Exception) {}
                if (player === mp) player = null
            }
            mp.setOnErrorListener { _, _, _ ->
                state("idle", "")
                busy = false
                true
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            Log.w(TAG, "play failed", e)
            state("idle", "")
            busy = false
        }
    }

    fun stopPlayback() {
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
        busy = false
    }

    fun cancel() {
        recording = false
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        stopPlayback()
        state("idle", "")
    }

    fun destroy() {
        cancel()
        recordThread?.interrupt()
    }

    private fun buildWav(pcm: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        val n = pcm.size
        val rate = SAMPLE_RATE
        val bits = 16
        val ch = 1
        val byteRate = rate * ch * bits / 8
        val blockAlign = ch * bits / 8
        fun le(v: Int, n: Int) {
            for (i in 0 until n) bos.write((v shr (i * 8)) and 0xFF)
        }
        val dataLen = n
        bos.write("RIFF".toByteArray(Charsets.US_ASCII)); le(36 + dataLen, 4)
        bos.write("WAVE".toByteArray(Charsets.US_ASCII))
        bos.write("fmt ".toByteArray(Charsets.US_ASCII)); le(16, 4)
        le(1, 2); le(ch, 2); le(rate, 4); le(byteRate, 4); le(blockAlign, 2); le(bits, 2)
        bos.write("data".toByteArray(Charsets.US_ASCII)); le(dataLen, 4)
        bos.write(pcm)
        return bos.toByteArray()
    }

    private fun postJson(url: String, body: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 90000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("X-Voice-Token", token)
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = if (stream != null) String(stream.readBytes(), Charsets.UTF_8) else ""
            if (code !in 200..299) throw RuntimeException("HTTP " + code + " " + text.take(120))
            return text
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    private fun postBytes(url: String, body: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("X-Voice-Token", token)
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = if (stream != null) stream.readBytes() else ByteArray(0)
            if (code !in 200..299) throw RuntimeException("HTTP " + code)
            return bytes
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }
}
