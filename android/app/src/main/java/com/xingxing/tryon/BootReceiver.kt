package com.xingxing.tryon

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val a = intent.action ?: return
        if (a == Intent.ACTION_BOOT_COMPLETED ||
            a == "android.intent.action.QUICKBOOT_POWERON" ||
            a == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // 开机/更新安装后恢复自启动，清除之前的"用户退出"标记
            try {
                context.getSharedPreferences("adkiosk", Context.MODE_PRIVATE)
                    .edit().putBoolean("userExited", false).apply()
            } catch (_: Exception) {}
            try { WatchdogReceiver.schedule(context) } catch (_: Exception) {}
            try {
                val i = Intent(context, MainActivity::class.java)
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(i)
            } catch (_: Exception) {}
        }
    }
}
