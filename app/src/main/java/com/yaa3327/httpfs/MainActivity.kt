package com.yaa3327.httpfs

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var cfg: Cfg
    private lateinit var ring: RingView
    private lateinit var addrText: TextView
    private lateinit var addrSub: TextView
    private lateinit var qrImage: ImageView
    private lateinit var qrCard: View
    private lateinit var infoBody: TextView
    private lateinit var logBody: TextView
    private lateinit var logScroll: ScrollView

    private val pages = ArrayList<View>()
    private val navItems = ArrayList<LinearLayout>()
    private var current = 0
    private var lastQrKey = ""

    private val ticker = Handler(Looper.getMainLooper())
    private val tickRun = object : Runnable {
        override fun run() {
            updateUi()
            ticker.postDelayed(this, 1000)
        }
    }

    private val bgColor = 0xFF10131A.toInt()
    private val cardColor = 0xFF171C26.toInt()
    private val textMain = 0xFFE8ECF4.toInt()
    private val textSub = 0xFF8A94A6.toInt()
    private val accent = 0xFF4C9AFF.toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cfg = Cfg(this)
        setContentView(buildRoot())
        ensurePermissions()
        // 打开 App 就自动跑起来，不用再点圆环；手动停掉后不再自动拉起
        if (!ServerState.running) {
            Handler(Looper.getMainLooper()).postDelayed({
                if (!ServerState.running && ServerState.lastError.isEmpty()) ServerService.start(this)
            }, 600L)
        }
        ticker.post(tickRun)
    }

    override fun onDestroy() {
        ticker.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    // ---------------- 骨架 ----------------

    private fun buildRoot(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
        }
        val content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))

        pages.add(buildHome())
        pages.add(buildSettings())
        pages.add(buildInfo())
        pages.add(buildLogs())
        pages.forEach { content.addView(it, FrameLayout.LayoutParams(-1, -1)) }

        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF0C0F14.toInt())
            setPadding(dp(6f), dp(8f), dp(6f), dp(8f))
        }
        val titles = listOf("首页", "设置", "信息", "日志")
        val icons = listOf(R.drawable.ic_home, R.drawable.ic_settings, R.drawable.ic_info, R.drawable.ic_logs)
        for (i in 0 until 4) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                setPadding(0, dp(4f), 0, dp(4f))
            }
            val ic = ImageView(this).apply {
                setImageResource(icons[i])
                setColorFilter(textSub)
            }
            item.addView(ic, LinearLayout.LayoutParams(dp(23f), dp(23f)))
            val tv = TextView(this).apply {
                text = titles[i]
                textSize = 11f
                setTextColor(textSub)
                gravity = Gravity.CENTER
            }
            item.addView(tv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3f) })
            item.setOnClickListener { showPage(i) }
            nav.addView(item, LinearLayout.LayoutParams(0, -2, 1f))
            navItems.add(item)
        }
        root.addView(nav, LinearLayout.LayoutParams(-1, dp(62f)))

        showPage(0)
        return root
    }

    private fun showPage(i: Int) {
        current = i
        pages.forEachIndexed { idx, v -> v.visibility = if (idx == i) View.VISIBLE else View.GONE }
        navItems.forEachIndexed { idx, item ->
            val ic = item.getChildAt(0) as ImageView
            val tv = item.getChildAt(1) as TextView
            val c = if (idx == i) accent else textSub
            ic.setColorFilter(c)
            tv.setTextColor(c)
        }
        updateUi()
    }

    // ---------------- 首页 ----------------

    private fun buildHome(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20f), dp(42f), dp(20f), dp(20f))
        }
        scroll.addView(col, ViewGroup.LayoutParams(-1, -2))

        ring = RingView(this)
        col.addView(ring, LinearLayout.LayoutParams(dp(236f), dp(236f)))
        ring.setOnClickListener { toggleServer() }

        addrText = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 15f
            setTextColor(textSub)
            gravity = Gravity.CENTER
            text = "未启动"
        }
        col.addView(addrText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18f) })

        addrSub = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 13f
            setTextColor(0xFF6F7C90.toInt())
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        col.addView(addrSub, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4f) })

        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        tools.addView(iconButton(R.drawable.ic_refresh) { updateUi(); toast("已刷新地址") })
        tools.addView(iconButton(R.drawable.ic_edit) { addressMenu() })
        tools.addView(iconButton(R.drawable.ic_copy) { copyUrl() })
        tools.addView(iconButton(R.drawable.ic_qr) { showQrDialog() })
        tools.addView(iconButton(R.drawable.ic_share) { shareUrl() })
        col.addView(tools, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) })
        qrCard = FrameLayout(this).apply {
            background = rounded(cardColor, 18f)
            setPadding(dp(14f), dp(14f), dp(14f), dp(14f))
        }
        qrImage = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        (qrCard as FrameLayout).addView(qrImage, FrameLayout.LayoutParams(dp(196f), dp(196f), Gravity.CENTER))
        col.addView(qrCard, LinearLayout.LayoutParams(dp(224f), dp(224f)).apply { topMargin = dp(16f) })
        qrCard.visibility = View.GONE

        return scroll
    }

    private fun iconButton(res: Int, onClick: () -> Unit): View {
        val iv = ImageView(this)
        iv.setImageResource(res)
        iv.setColorFilter(textSub)
        iv.setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
        iv.setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(dp(52f), dp(52f))
        lp.marginEnd = dp(2f)
        iv.layoutParams = lp
        return iv
    }

    private fun toggleServer() {
        if (ServerState.running) {
            ServerService.stop(this)
            toast("正在停止…")
        } else {
            ServerState.lastError = ""
            ServerService.start(this)
            toast("正在启动…")
        }
    }

    private fun serverUrl(ip: String = NetUtil.primaryIp()): String = "http://$ip:${cfg.port}/files/"

    /** mDNS 主机名（不带 .local）：优先用配置里的名字，改名后界面立即跟着变 */
    private fun mdnsHost(): String {
        return cfg.lanName.ifBlank {
            ServerState.mdnsName.ifBlank { NetUtil.deviceName() }
        }
    }

    private fun mdnsUrl(): String = "http://${mdnsHost()}.local:${cfg.port}/files/"

    private fun mdnsUp(): Boolean =
        ServerState.running && cfg.mdns && mdnsHost().isNotBlank()

    private fun copyUrl() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val ipUrl = serverUrl()
        val text = if (mdnsUp()) "$ipUrl\n${mdnsUrl()}" else ipUrl
        cm.setPrimaryClip(ClipData.newPlainText("url", text))
        toast("已复制：" + text.replace("\n", "  /  "))
    }

    private fun addressMenu() {
        val items = arrayOf("修改端口（当前 ${cfg.port}）", "修改设备名（当前 ${mdnsHost()}）")
        AlertDialog.Builder(this)
            .setTitle("访问地址")
            .setItems(items) { _, which ->
                if (which == 0) editPort() else editDeviceName()
            }
            .show()
    }

    private fun editDeviceName() {
        val cur = cfg.lanName.ifBlank { NetUtil.deviceName() }
        inputDialog("设备名", cur, "只允许字母、数字、短横线，例如 yaa-tablet") { v ->
            val clean = sanitizeName(v)
            if (clean.isEmpty()) { toast("名字不能为空"); return@inputDialog }
            cfg.lanName = clean
            ServerState.mdnsName = ""
            val wasRunning = ServerState.running
            if (cfg.mdns.not() && !wasRunning) {
                toast("已保存，打开设备名广播后生效")
            } else {
                toast("已改为 $clean，地址已刷新")
            }
            restartIfRunning()
            refreshSettings()
            updateUi()
        }
    }

    private fun sanitizeName(v: String): String =
        v.trim().lowercase().replace(Regex("[^a-z0-9-]"), "-").trim('-').take(32)

    private fun shareUrl() {
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(
                Intent.EXTRA_TEXT,
                if (mdnsUp()) serverUrl() + "\n" + mdnsUrl() else serverUrl()
            )
        }
        startActivity(Intent.createChooser(i, "分享地址"))
    }

    private fun editPort() {
        inputDialog("端口", cfg.port.toString(), "端口范围 1024-65535") { v ->
            val p = v.toIntOrNull()
            if (p == null || p !in 1024..65535) { toast("端口无效"); return@inputDialog }
            cfg.port = p
            restartIfRunning()
            updateUi()
        }
    }

    private fun restartIfRunning() {
        if (ServerState.running) {
            ServerService.stop(this)
            ticker.postDelayed({ ServerService.start(this) }, 800)
        }
    }

    private fun showQrDialog() {
        val url = serverUrl()
        val img = ImageView(this).apply {
            setImageBitmap(qrBitmap(url, 640))
            setPadding(dp(16f), dp(16f), dp(16f), dp(16f))
        }
        AlertDialog.Builder(this)
            .setTitle(url)
            .setView(img)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun qrBitmap(text: String, size: Int): Bitmap {
        val hints = HashMap<EncodeHintType, Any>()
        hints[EncodeHintType.MARGIN] = 1
        hints[EncodeHintType.CHARACTER_SET] = "UTF-8"
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        for (y in 0 until size) for (x in 0 until size) {
            bmp.setPixel(x, y, if (m[x, y]) Color.BLACK else Color.WHITE)
        }
        return bmp
    }

    // ---------------- 设置 ----------------

    private fun buildSettings(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(16f), dp(16f), dp(24f))
        }
        scroll.addView(col, ViewGroup.LayoutParams(-1, -2))
        settingsCol = col
        fillSettings(col)
        return scroll
    }

    private fun fillSettings(col: LinearLayout) {
        col.removeAllViews()
        col.addView(sectionTitle("服务"))
        col.addView(row("端口", { cfg.port.toString() }) { editPort() })
        col.addView(row("共享目录", { cfg.root }) { editRoot() })
        col.addView(row("访问用户名", { cfg.user.ifBlank { "未设置" } }) {
            inputDialog("用户名", cfg.user, "留空表示不校验用户名") { v -> cfg.user = v.trim(); restartIfRunning(); refreshSettings() }
        })
        col.addView(row("访问密码", { if (cfg.pass.isBlank()) "未设置（无密码）" else "已设置" }) { editPassword() })
        col.addView(row("设备名", { mdnsHost() }) { editDeviceName() })

        col.addView(sectionTitle("功能开关"))
        col.addView(switchRow("网页文件管理", { cfg.filesUi }) { cfg.filesUi = it; restartIfRunning() })
        col.addView(switchRow("WebDAV", { cfg.dav }) { cfg.dav = it; restartIfRunning() })
        col.addView(switchRow("允许上传", { cfg.allowUpload }) { cfg.allowUpload = it; restartIfRunning() })
        col.addView(switchRow("只读模式", { cfg.readonly }) { cfg.readonly = it; restartIfRunning() })
        col.addView(switchRow("局域网设备名广播", { cfg.mdns }) { cfg.mdns = it; restartIfRunning() })
        col.addView(switchRow("开机自启", { cfg.bootStart }) { cfg.bootStart = it })

        col.addView(sectionTitle("其他"))
        col.addView(row("存储权限", { "点击申请所有文件访问" }) { openAllFilesSettings() })
        col.addView(row("清空日志", { "" }) { Logs.clear(); updateUi(); toast("已清空") })
        col.addView(row("退出服务并关闭", { "" }) {
            ServerService.stop(this); finish()
        })

        val tip = TextView(this).apply {
            text = "WebDAV 地址：http://${NetUtil.primaryIp()}:${cfg.port}/webdav/"
            textSize = 12f
            setTextColor(textSub)
            setPadding(dp(4f), dp(18f), dp(4f), 0)
        }
        col.addView(tip)
    }

    private var settingsCol: LinearLayout? = null

    private fun refreshSettings() {
        settingsCol?.let { fillSettings(it) }
    }

    private fun editRoot() {
        pickFolder(cfg.root) { path ->
            cfg.root = path
            restartIfRunning()
            refreshSettings()
            toast("共享目录：$path")
        }
    }

    /** 目录选择器：一层层点进去选，不用手打路径 */
    private fun pickFolder(start: String, onPick: (String) -> Unit) {
        val base = Environment.getExternalStorageDirectory()
        var cur = File(start.ifBlank { base.path })
        if (!cur.isDirectory || !cur.canRead()) cur = base

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val pathView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextColor(textSub)
            setPadding(dp(20f), dp(14f), dp(20f), dp(6f))
        }
        box.addView(pathView)

        val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(listCol, LinearLayout.LayoutParams(-1, -2)) }
        box.addView(scroll, LinearLayout.LayoutParams(-1, dp(320f)))

        var fillImpl: ((File) -> Unit)? = null

        fun entry(label: String, target: File?, dim: Boolean) {
            val tv = TextView(this).apply {
                text = label
                textSize = 15f
                setTextColor(if (dim) textSub else Color.WHITE)
                setPadding(dp(20f), dp(12f), dp(20f), dp(12f))
                setBackgroundColor(if (dim) 0xFF171C26.toInt() else cardColor)
            }
            if (target != null) tv.setOnClickListener { fillImpl?.invoke(target) }
            listCol.addView(tv, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2f) })
        }

        fillImpl = { dir ->
            cur = dir
            pathView.text = dir.path
            listCol.removeAllViews()
            val parent = dir.parentFile
            if (parent != null && parent.canRead()) entry("⬆  上一级", parent, false)
            val subs = dir.listFiles()
                ?.filter { it.isDirectory && it.canRead() }
                ?.sortedBy { it.name.lowercase() }
                ?: emptyList()
            if (subs.isEmpty()) entry("（没有子文件夹）", null, true)
            subs.forEach { entry("📁  " + it.name, it, false) }
            scroll.post { scroll.scrollTo(0, 0) }
        }
        fillImpl.invoke(cur)

        AlertDialog.Builder(this)
            .setTitle("选择共享目录")
            .setView(box)
            .setPositiveButton("用这个目录") { _, _ -> onPick(cur.path) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun editPassword() {
        inputDialog("访问密码", cfg.pass, "留空表示不启用密码（Basic 认证）") { v ->
            cfg.pass = v.trim()
            if (cfg.user.isBlank()) cfg.user = "admin"
            restartIfRunning()
            refreshSettings()
        }
    }

    // ---------------- 信息 / 日志 ----------------

    private fun buildInfo(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(18f), dp(18f), dp(18f))
        }
        scroll.addView(col, ViewGroup.LayoutParams(-1, -2))
        infoBody = TextView(this).apply {
            textSize = 14f
            setTextColor(textMain)
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(6f).toFloat(), 1f)
        }
        col.addView(infoBody)
        return scroll
    }

    private fun buildLogs(): View {
        logScroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(14f), dp(16f), dp(16f))
        }
        logBody = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFB9C4D4.toInt())
            typeface = Typeface.MONOSPACE
        }
        col.addView(logBody)
        logScroll.addView(col, ViewGroup.LayoutParams(-1, -2))
        return logScroll
    }

    private fun updateUi() {
        if (::ring.isInitialized) ring.running = ServerState.running
        if (::addrText.isInitialized) {
            addrText.text = if (ServerState.running) {
                val ip = NetUtil.primaryIp()
                "http://$ip:${ServerState.port}"
            } else if (ServerState.lastError.isNotEmpty()) {
                ServerState.lastError
            } else "未启动"
            addrText.setTextColor(if (ServerState.lastError.isNotEmpty() && !ServerState.running) 0xFFFF6B6B.toInt() else textSub)
        }
        if (::addrSub.isInitialized) {
            val showName = mdnsUp()
            if (showName) {
                addrSub.visibility = View.VISIBLE
                addrSub.text = "http://${mdnsHost()}.local:${ServerState.port}"
            } else {
                addrSub.visibility = View.GONE
            }
        }
        if (::qrCard.isInitialized) {
            if (ServerState.running) {
                qrCard.visibility = View.VISIBLE
                val key = serverUrl()
                if (key != lastQrKey) {
                    lastQrKey = key
                    qrImage.setImageBitmap(qrBitmap(key, 520))
                }
            } else {
                qrCard.visibility = View.GONE
                lastQrKey = ""
            }
        }
        if (current == 2 && ::infoBody.isInitialized) infoBody.text = infoText()
        if (current == 3 && ::logBody.isInitialized) {
            val txt = Logs.dump()
            if (logBody.text.toString() != txt) {
                logBody.text = txt
                logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    private fun infoText(): String {
        val up = if (ServerState.startAt > 0) (System.currentTimeMillis() - ServerState.startAt) / 1000 else 0
        val hms = String.format(Locale.US, "%02d:%02d:%02d", up / 3600, up % 3600 / 60, up % 60)
        val stat = try { android.os.StatFs(cfg.root) } catch (e: Exception) { null }
        val free = (stat?.availableBytes ?: 0L) / 1024 / 1024
        val total = (stat?.totalBytes ?: 0L) / 1024 / 1024
        val ips = NetUtil.ipByIface().joinToString("\n") { "  ${it.first}  (${it.second})" }
        return buildString {
            appendLine("状态      " + if (ServerState.running) "运行中" else "已停止")
            appendLine("端口      " + if (ServerState.running) ServerState.port.toString() else "-")
            appendLine("设备名    " + mdnsHost())
            appendLine("运行时长  $hms")
            appendLine("请求数    ${ServerState.requests}")
            appendLine("活跃连接  ${ServerState.transfers}")
            appendLine("已发送    ${HttpServer.mimeSize(ServerState.bytesOut)}")
            appendLine("根目录    ${cfg.root}")
            appendLine("剩余空间  ${free} MB / ${total} MB")
            appendLine()
            appendLine("网卡地址")
            append(ips.ifBlank { "  无" })
        }
    }

    // ---------------- 组件助手 ----------------

    private fun sectionTitle(t: String): TextView = TextView(this).apply {
        text = t
        textSize = 12f
        setTextColor(accent)
        setPadding(dp(4f), dp(18f), dp(4f), dp(6f))
        letterSpacing = 0.08f
    }

    private fun row(title: String, value: () -> String, onClick: () -> Unit): View {
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cardColor, 12f)
            setPadding(dp(14f), dp(13f), dp(14f), dp(13f))
            isClickable = true
            setOnClickListener { onClick() }
        }
        val t = TextView(this).apply { text = title; textSize = 14f; setTextColor(textMain) }
        val v = TextView(this).apply {
            text = value(); textSize = 13f; setTextColor(textSub)
            gravity = Gravity.END
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.START
        }
        ll.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        ll.addView(v, LinearLayout.LayoutParams(0, -2, 1.4f))
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(3f), 0, dp(3f))
            addView(ll, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun switchRow(title: String, get: () -> Boolean, set: (Boolean) -> Unit): View {
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cardColor, 12f)
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            isClickable = true
        }
        val t = TextView(this).apply { text = title; textSize = 14f; setTextColor(textMain) }
        val sw = android.widget.Switch(this).apply {
            isChecked = get()
            setOnCheckedChangeListener { _, b -> set(b) }
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
        }
        ll.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        ll.addView(sw)
        ll.setOnClickListener { sw.isChecked = !sw.isChecked }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(3f), 0, dp(3f))
            addView(ll, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun inputDialog(title: String, current: String, hint: String, onOk: (String) -> Unit) {
        val et = EditText(this).apply {
            setText(current)
            setHint(hint)
            setSingleLine()
            setTextColor(textMain)
            setHintTextColor(textSub)
            setPadding(dp(20f), dp(8f), dp(20f), dp(8f))
        }
        if (title.contains("端口")) et.inputType = InputType.TYPE_CLASS_NUMBER
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(et)
            .setPositiveButton("确定") { _, _ -> onOk(et.text.toString()) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun rounded(color: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun ensurePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) openAllFilesSettings()
        }
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 9) }
        }
    }

    private fun openAllFilesSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }
    }
}
