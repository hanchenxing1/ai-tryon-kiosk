package com.xingxing.tryon

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

/**
 * 独立后台连接配置（开源版）
 * 每位部署者使用自己部署的 server/server.py 后台：填写 服务器地址 + 分享码 sharecode（+ 可选设备令牌 kiosk_token）。
 * 配置保存在本机 SharedPreferences("adkiosk") 中，首次启动弹窗填写，之后可在广告机设置面板或原生长按弹窗修改。
 */
object ServerConfig {
    private const val PREFS = "adkiosk"
    private const val K_BASE = "serverBase"
    private const val K_SHARE = "shareCode"
    private const val K_TOKEN = "kioskToken"
    private const val K_DEVKEY = "devKey"

    fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun normBase(raw: String?): String {
        var s = (raw ?: "").trim().trimEnd('/')
        if (s.isEmpty()) return ""
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://" + s
        return s
    }

    /** 服务器根地址，如 http://192.168.1.10:3000 或 https://tryon.example.com（不带末尾 /） */
    fun base(ctx: Context): String = normBase(prefs(ctx).getString(K_BASE, ""))

    /** 独立后台分享码（服务端 server/config.json 的 share_code，首次启动自动生成） */
    fun share(ctx: Context): String = (prefs(ctx).getString(K_SHARE, "") ?: "").trim()

    /** 广告机设备令牌（服务端 config.json 的 kiosk_token，用于远程更新 / 远程运维上报等接口） */
    fun kioskToken(ctx: Context): String = (prefs(ctx).getString(K_TOKEN, "") ?: "").trim()

    fun configured(ctx: Context): Boolean = base(ctx).isNotEmpty() && share(ctx).isNotEmpty()

    fun save(ctx: Context, base: String, share: String, token: String, bizUrl: String) {
        prefs(ctx).edit()
            .putString(K_BASE, normBase(base))
            .putString(K_SHARE, share.trim())
            .putString(K_TOKEN, token.trim())
            .putString("bizUrl", bizUrl.trim())
            .apply()
    }

    /** 每台设备首次使用随机生成的设备密钥（服务端不校验固定值，用于设备登录标识） */
    fun devKey(ctx: Context): String {
        val p = prefs(ctx)
        var k = p.getString(K_DEVKEY, "") ?: ""
        if (k.isEmpty()) {
            val r = SecureRandom()
            val b = ByteArray(24)
            r.nextBytes(b)
            val sb = StringBuilder()
            for (x in b) sb.append(String.format("%02x", x.toInt() and 0xFF))
            k = sb.toString()
            p.edit().putString(K_DEVKEY, k).apply()
        }
        return k
    }
}
