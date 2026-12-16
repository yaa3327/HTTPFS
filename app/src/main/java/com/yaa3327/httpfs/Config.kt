package com.yaa3327.httpfs

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 日志缓冲（Logs 页 + 通知用） */
object Logs {
    private val buf = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    @Synchronized
    fun add(msg: String) {
        val line = fmt.format(Date()) + "  " + msg
        buf.addLast(line)
        while (buf.size > 800) buf.removeFirst()
    }

    @Synchronized
    fun clear() = buf.clear()

    @Synchronized
    fun dump(): String = buf.joinToString("\n")
}

/** 配置读写 */
class Cfg(ctx: Context) {
    private val sp = ctx.getSharedPreferences("httpfs", Context.MODE_PRIVATE)

    /** 安卓内部存储真实路径（/storage/emulated/0），/sdcard 只是软链，某些机型校验会失效 */
    private val defRoot: String = try {
        android.os.Environment.getExternalStorageDirectory().absolutePath
    } catch (e: Exception) {
        "/sdcard"
    }

    var port: Int
        get() = sp.getInt("port", 8080)
        set(v) = sp.edit().putInt("port", v.coerceIn(1024, 65535)).apply()

    var root: String
        get() {
            val r = sp.getString("root", defRoot) ?: defRoot
            return if (r.isBlank() || r == "/sdcard" || r == "/storage/self/primary" || r == "/storage/emulated/legacy") defRoot else r
        }
        set(v) = sp.edit().putString("root", v).apply()

    var user: String
        get() = sp.getString("user", "") ?: ""
        set(v) = sp.edit().putString("user", v).apply()

    var pass: String
        get() = sp.getString("pass", "") ?: ""
        set(v) = sp.edit().putString("pass", v).apply()

    var readonly: Boolean
        get() = sp.getBoolean("readonly", false)
        set(v) = sp.edit().putBoolean("readonly", v).apply()

    var dav: Boolean
        get() = sp.getBoolean("dav", true)
        set(v) = sp.edit().putBoolean("dav", v).apply()

    var filesUi: Boolean
        get() = sp.getBoolean("files", true)
        set(v) = sp.edit().putBoolean("files", v).apply()

    var allowUpload: Boolean
        get() = sp.getBoolean("upload", true)
        set(v) = sp.edit().putBoolean("upload", v).apply()

    var mdns: Boolean
        get() = sp.getBoolean("mdns", true)
        set(v) = sp.edit().putBoolean("mdns", v).apply()

    var lanName: String
        get() = sp.getString("lanName", "") ?: ""
        set(v) = sp.edit().putString("lanName", v).apply()

    var bootStart: Boolean
        get() = sp.getBoolean("boot", true)
        set(v) = sp.edit().putBoolean("boot", v).apply()

    /** 供服务器线程使用的不可变快照 */
    fun snapshot() = SrvConfig(
        port = port, root = root, user = user, pass = pass,
        readonly = readonly, dav = dav, files = filesUi,
        allowUpload = allowUpload
    )
}

data class SrvConfig(
    val port: Int,
    val root: String,
    val user: String,
    val pass: String,
    val readonly: Boolean,
    val dav: Boolean,
    val files: Boolean,
    val allowUpload: Boolean
)

/** 运行状态 */
object ServerState {
    @Volatile var running = false
    @Volatile var port = 0
    @Volatile var lastError: String = ""
    @Volatile var startAt: Long = 0L
    @Volatile var mdnsName: String = ""
    @Volatile var transfers = 0
    @Volatile var bytesOut = 0L
    @Volatile var requests = 0L
}
