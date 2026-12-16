package com.yaa3327.httpfs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        val a = intent?.action ?: return
        val boot = a == Intent.ACTION_BOOT_COMPLETED ||
                a == "android.intent.action.QUICKBOOT_POWERON" ||
                a == "android.intent.action.LOCKED_BOOT_COMPLETED"
        if (!boot) return

        val cfg = Cfg(ctx)
        if (!cfg.bootStart) return
        Logs.add("开机自启，稍后拉起服务")

        // 开机广播到达时网络栈往往还没就绪，等几秒再起；服务内部还有退避重试兜底
        val app = ctx.applicationContext
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                ServerService.start(app)
            } catch (e: Exception) {
                Logs.add("开机自启失败：${e.message}")
            }
        }, 4000L)
    }
}