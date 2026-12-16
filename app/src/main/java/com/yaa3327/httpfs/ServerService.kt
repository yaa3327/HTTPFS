package com.yaa3327.httpfs

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

class ServerService : Service() {

    companion object {
        const val ACTION_START = "com.httpfs.action.START"
        const val ACTION_STOP = "com.httpfs.action.STOP"
        private const val CH_ID = "httpfs_server"
        private const val NOTI_ID = 1001

        @Volatile
        var alive = false
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, ServerService::class.java).setAction(ACTION_START)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
                else ctx.startService(i)
            } catch (e: Exception) {
                Logs.add("启动服务失败：${e.message}")
                ServerState.lastError = "启动失败：${e.message}"
            }
        }

        fun stop(ctx: Context) {
            val i = Intent(ctx, ServerService::class.java).setAction(ACTION_STOP)
            try {
                ctx.startService(i)
            } catch (e: Exception) {
                ctx.stopService(Intent(ctx, ServerService::class.java))
            }
        }
    }

    private var server: HttpServer? = null
    private var mdns: MdnsAdvertiser? = null
    private var attempts = 0
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var cfg: Cfg

    override fun onCreate() {
        super.onCreate()
        cfg = Cfg(this)
        HlsManager.init(this)
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTI_ID,
                    buildNotification("正在启动…"),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTI_ID, buildNotification("正在启动…"))
            }
        } catch (e: Exception) {
            Logs.add("前台通知创建失败：${e.message}")
        }
        if (!alive) boot()
        return START_STICKY
    }

    private fun boot() {
        alive = true
        attempts++
        ServerState.lastError = ""
        Thread {
            try {
                val c = cfg.snapshot()
                val srv = HttpServer(c) { name -> readAsset(name) }
                val p = srv.start()
                server = srv
                ServerState.running = true
                ServerState.port = p
                ServerState.startAt = System.currentTimeMillis()
                attempts = 0
                if (cfg.mdns) {
                    val name = cfg.lanName.ifBlank { NetUtil.deviceName() }
                    mdns = MdnsAdvertiser(this)
                    mdns?.start(name, p)
                }
                notifyState()
                Logs.add("服务就绪：http://${NetUtil.primaryIp()}:$p/")
            } catch (e: Exception) {
                ServerState.running = false
                ServerState.lastError = "启动失败：${e.message}"
                Logs.add("启动失败（第 $attempts 次）：${e.message}")
                notifyState()
                if (attempts <= 5) {
                    val delay = 1000L * attempts * attempts
                    Logs.add("${delay / 1000} 秒后自动重试")
                    handler.postDelayed({
                        if (alive) {
                            runCatching { server?.stop() }
                            boot()
                        }
                    }, delay)
                }
            }
        }.start()
    }

    private fun readAsset(name: String): ByteArray? = try {
        assets.open("web/$name").use { it.readBytes() }
    } catch (e: Exception) {
        null
    }

    private fun shutdown() {
        alive = false
        handler.removeCallbacksAndMessages(null)
        runCatching { mdns?.stop() }
        mdns = null
        runCatching { server?.stop() }
        server = null
        runCatching { HlsManager.stopAll() }
        ServerState.running = false
        Logs.add("服务已停止")
        notifyState()
        runCatching {
            stopForeground(STOP_FOREGROUND_REMOVE)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTI_ID)
        }
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun notifyState() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val text = when {
            ServerState.running -> "http://${NetUtil.primaryIp()}:${ServerState.port}  （点击查看）"
            ServerState.lastError.isNotEmpty() -> ServerState.lastError
            else -> "已停止"
        }
        runCatching { nm.notify(NOTI_ID, buildNotification(text)) }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CH_ID) == null) {
                val ch = NotificationChannel(CH_ID, "文件服务", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "HTTPFS 服务运行状态"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CH_ID)
        else
            Notification.Builder(this)
        return b.setContentTitle("HTTPFS")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "停止", stop).build())
            .build()
    }
}
