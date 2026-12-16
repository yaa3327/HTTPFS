package com.yaa3327.httpfs

import java.io.*
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 请求体：支持 Content-Length 与 chunked */
class LimitedInput(private val src: InputStream, private var remaining: Long) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0) return -1
        val b = src.read()
        if (b >= 0) remaining--
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0) return -1
        val n = src.read(b, off, minOf(len.toLong(), remaining).toInt())
        if (n > 0) remaining -= n
        return n
    }
}

class ChunkedInput(private val src: InputStream) : InputStream() {
    private var left = 0L
    private var done = false

    private fun nextChunk(): Boolean {
        if (done) return false
        val line = readLine() ?: return false
        val size = line.split(';')[0].trim().toLongOrNull(16) ?: 0
        if (size <= 0) { done = true; readLine(); return false }
        left = size
        return true
    }

    private fun readLine(): String? {
        val sb = StringBuilder()
        while (true) {
            val b = src.read()
            if (b < 0) return null
            if (b == '\r'.code) { src.read(); return sb.toString() }
            if (b == '\n'.code) return sb.toString()
            sb.append(b.toChar())
        }
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        while (left == 0L) {
            if (!nextChunk()) return -1
        }
        val n = src.read(b, off, minOf(len.toLong(), left).toInt())
        if (n > 0) left -= n
        return n
    }
}

class Req(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    private val input: InputStream
) {
    fun header(n: String): String = headers[n.lowercase()] ?: ""

    fun q(n: String): String = query[n] ?: ""

    fun body(): InputStream {
        val te = header("transfer-encoding")
        if (te.contains("chunked", true)) return ChunkedInput(input)
        val len = header("content-length").toLongOrNull() ?: 0L
        return LimitedInput(input, len)
    }
}

class HttpServer(
    private val cfg: SrvConfig,
    private val loader: (String) -> ByteArray?
) {
    @Volatile
    var running = false
        private set
    var boundPort = 0
        private set

    private var ss: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val rootFile = File(cfg.root)
    private val rootCanon: File = try { rootFile.canonicalFile } catch (e: Exception) { rootFile }
    private val rootPath: String = rootCanon.path

    fun start(): Int {
        var p = cfg.port
        var last = ""
        for (i in 0 until 20) {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress(p), 100)
                ss = s
                boundPort = p
                running = true
                Thread({ acceptLoop(s) }, "httpfs-accept").apply { isDaemon = true }.start()
                if (i > 0) Logs.add("端口 ${cfg.port} 被占用，已自动改用 $p")
                Logs.add("服务已启动 0.0.0.0:$p，目录 ${cfg.root}")
                return p
            } catch (e: Exception) {
                last = e.message ?: e.toString()
                Logs.add("端口 $p 绑定失败：$last")
                p++
            }
        }
        throw IOException(last)
    }

    fun stop() {
        running = false
        runCatching { ss?.close() }
        ss = null
        runCatching { pool.shutdownNow() }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running) {
            val c = try {
                s.accept()
            } catch (e: Exception) {
                break
            }
            runCatching { pool.execute { handle(c) } }.onFailure { runCatching { c.close() } }
        }
    }

    private fun handle(s: Socket) {
        ServerState.transfers++
        try {
            s.soTimeout = 120000
            s.tcpNoDelay = true
            val inp = BufferedInputStream(s.getInputStream(), 32768)
            val out = BufferedOutputStream(s.getOutputStream(), 65536)
            val req = readReq(inp) ?: return
            ServerState.requests++
            route(req, out)
            out.flush()
        } catch (e: Exception) {
            // 客户端中断正常，忽略
        } finally {
            ServerState.transfers--
            runCatching { s.close() }
        }
    }

    private fun readReq(inp: InputStream): Req? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b < 0) return null
            sb.append(b.toChar())
            val n = sb.length
            if (n >= 4 && sb[n - 4] == '\r' && sb[n - 3] == '\n' && sb[n - 2] == '\r' && sb[n - 1] == '\n') break
            if (n > 32768) return null
        }
        val lines = sb.toString().split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val parts = lines[0].split(" ")
        if (parts.size < 2) return null
        val method = parts[0].uppercase(Locale.US)
        var rawPath = parts[1]
        val query = HashMap<String, String>()
        val qi = rawPath.indexOf('?')
        if (qi >= 0) {
            val qs = rawPath.substring(qi + 1)
            rawPath = rawPath.substring(0, qi)
            for (pair in qs.split('&')) {
                if (pair.isEmpty()) continue
                val e = pair.indexOf('=')
                val k = if (e < 0) pair else pair.substring(0, e)
                val v = if (e < 0) "" else pair.substring(e + 1)
                query[dec(k)] = dec(v)
            }
        }
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) headers[lines[i].substring(0, idx).trim().lowercase(Locale.US)] =
                lines[i].substring(idx + 1).trim()
        }
        return Req(method, dec(rawPath), query, headers, inp)
    }

    private fun route(req: Req, out: BufferedOutputStream) {
        if (!checkAuth(req)) {
            val body = "401 Unauthorized".toByteArray()
            val h = head(401, "Unauthorized", "text/plain; charset=utf-8", body.size.toLong(),
                extra = "WWW-Authenticate: Basic realm=\"HTTPFS\", charset=\"UTF-8\"\r\n")
            out.write(h.toByteArray())
            out.write(body)
            return
        }
        if (req.method == "OPTIONS") { sendOptions(out); return }

        val p = req.path
        if (p == "/" || p.isEmpty()) {
            sendRedirect(out, if (cfg.files) "/files/" else "/webdav/")
            return
        }
        if (cfg.dav && (p == "/webdav" || p.startsWith("/webdav/"))) { handleDav(req, out); return }
        if (cfg.files && p == "/files") { sendRedirect(out, "/files/"); return }
        if (cfg.files && p.startsWith("/files")) { handleWeb(req, out); return }
        sendEmpty(out, 404, "Not Found")
    }

    private fun checkAuth(req: Req): Boolean {
        if (cfg.pass.isBlank()) return true
        val auth = req.header("authorization")
        if (!auth.startsWith("Basic ")) return false
        val raw = try {
            String(android.util.Base64.decode(auth.substring(6).trim(), android.util.Base64.DEFAULT))
        } catch (e: Exception) {
            return false
        }
        val expected = cfg.user + ":" + cfg.pass
        return raw == expected
    }

    // ---------------- 网页端 ----------------

    private fun handleWeb(req: Req, out: BufferedOutputStream) {
        val sub = req.path.removePrefix("/files")
        try {
            when {
                sub.isEmpty() || sub == "/" -> sendAsset(out, "index.html", "text/html; charset=utf-8")
                sub == "/style.css" -> sendAsset(out, "style.css", "text/css; charset=utf-8")
                sub == "/app.js" -> sendAsset(out, "app.js", "application/javascript; charset=utf-8")
                sub == "/api/list" -> listJson(req, out)
                sub == "/api/media" -> mediaJson(req, out)
                sub == "/api/put" -> upload(req, out)
                sub == "/api/mkdir" -> mkdir(req, out)
                sub == "/api/del" -> deleteItem(req, out)
                sub == "/api/zip" -> zipDownload(req, out)
                sub == "/player.html" -> sendAsset(out, "player.html", "text/html; charset=utf-8")
                sub == "/hls.min.js" -> sendAsset(out, "hls.min.js", "application/javascript; charset=utf-8")
                sub == "/hls.m3u8" -> hlsPlaylist(req, out)
                sub == "/hls.ts" -> hlsSegment(req, out)
                sub == "/raw" -> {
                    val f = resolve(req.q("path"))
                    if (f == null || !f.exists() || f.isDirectory) sendEmpty(out, 404, "Not Found")
                    else serveFile(req, f, out, download = false)
                }
                else -> sendEmpty(out, 404, "Not Found")
            }
        } catch (e: Exception) {
            Logs.add("网页端异常：${e.message}")
            runCatching { sendEmpty(out, 500, "Server Error") }
        }
    }

    // ---------------- 边转边播（HLS） ----------------

    private fun hlsPlaylist(req: Req, out: BufferedOutputStream) {
        val rel = req.q("path")
        val f = resolve(rel)
        if (f == null || !f.isFile) { sendEmpty(out, 404, "Not Found"); return }
        val h = req.q("h").toIntOrNull() ?: 720
        val job = HlsManager.obtain(f, h)
        if (job == null) { sendEmpty(out, 503, "Unavailable"); return }
        val text = HlsManager.playlist(job, rel)
        val b = text.toByteArray(Charsets.UTF_8)
        out.write(head(200, "OK", "application/vnd.apple.mpegurl", b.size.toLong(),
            extra = "Cache-Control: no-store\r\n").toByteArray())
        out.write(b)
    }

    private fun hlsSegment(req: Req, out: BufferedOutputStream) {
        val rel = req.q("path")
        val f = resolve(rel)
        if (f == null || !f.isFile) { sendEmpty(out, 404, "Not Found"); return }
        val h = req.q("h").toIntOrNull() ?: 720
        val n = req.q("n").toIntOrNull() ?: -1
        val job = HlsManager.obtain(f, h)
        if (job == null) { sendEmpty(out, 503, "Unavailable"); return }
        // 还没转出来的分片挂起等待（最长 60 秒），避免拖到未转区间直接报错
        val seg = HlsManager.awaitSegment(job, n, 60_000L)
        if (seg == null) { sendEmpty(out, 404, "Not Ready"); return }
        serveFile(req, seg, out, download = false)
    }

    private fun sendAsset(out: BufferedOutputStream, name: String, mime: String) {
        val bytes = loader(name)
        if (bytes == null) { sendEmpty(out, 404, "Not Found"); return }
        out.write(head(200, "OK", mime, bytes.size.toLong(),
            extra = "Cache-Control: no-store\r\n").toByteArray())
        out.write(bytes)
    }

    /** /files/api/media?path= → {"w":,"h":,"dur":}，供播放页决定档位 */
    private fun mediaJson(req: Req, out: BufferedOutputStream) {
        val f = resolve(req.q("path"))
        if (f == null || !f.isFile) { sendJson(out, 404, "{\"error\":\"文件不存在\"}"); return }
        val p = HlsManager.probe(f)
        val rotated = p[2] == 90 || p[2] == 270
        val w = if (rotated) p[1] else p[0]
        val h = if (rotated) p[0] else p[1]
        sendJson(out, 200, "{\"w\":$w,\"h\":$h,\"dur\":${p[3]}}")
    }

    private fun listJson(req: Req, out: BufferedOutputStream) {
        val rel = req.q("path")
        val dir = resolve(rel)
        if (dir == null || !dir.isDirectory) { sendJson(out, 404, "{\"error\":\"目录不存在\"}"); return }
        val arr = dir.listFiles()?.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
            ?: emptyList()
        val sb = StringBuilder()
        sb.append("{\"path\":\"").append(js(rel)).append("\",\"items\":[")
        arr.forEachIndexed { i, f ->
            if (i > 0) sb.append(',')
            sb.append("{\"name\":\"").append(js(f.name)).append("\",\"dir\":").append(f.isDirectory)
                .append(",\"size\":").append(if (f.isDirectory) 0L else f.length())
                .append(",\"mtime\":").append(f.lastModified()).append("}")
        }
        sb.append("]}")
        sendJson(out, 200, sb.toString())
    }

    private fun upload(req: Req, out: BufferedOutputStream) {
        if (cfg.readonly || !cfg.allowUpload) { sendJson(out, 403, "{\"error\":\"当前为只读模式\"}"); return }
        val dir = resolve(req.q("dir"))
        val name = req.q("name").replace('/', '_').replace('\\', '_')
        if (dir == null || name.isBlank()) { sendJson(out, 400, "{\"error\":\"参数错误\"}"); return }
        if (!dir.exists()) dir.mkdirs()
        val target = File(dir, name)
        val tmp = File(dir, ".$name.httpfs-tmp")
        var total = 0L
        try {
            FileOutputStream(tmp).use { fos ->
                val ins = req.body()
                val buf = ByteArray(65536)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    fos.write(buf, 0, n)
                    total += n
                }
                fos.flush()
                fos.fd.sync()
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, true)
                tmp.delete()
            }
            Logs.add("上传完成 $name  ${fmtSize(total)}")
            sendJson(out, 200, "{\"ok\":true,\"size\":$total}")
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            Logs.add("上传失败 $name：${e.message}")
            sendJson(out, 500, "{\"error\":\"${js(e.message ?: "写入失败")}\"}")
        }
    }

    private fun mkdir(req: Req, out: BufferedOutputStream) {
        if (cfg.readonly) { sendJson(out, 403, "{\"error\":\"只读模式\"}"); return }
        val parent = resolve(req.q("dir"))
        val name = req.q("name").replace('/', '_')
        if (parent == null || name.isBlank()) { sendJson(out, 400, "{\"error\":\"参数错误\"}"); return }
        val d = File(parent, name)
        if (d.exists()) { sendJson(out, 409, "{\"error\":\"已存在\"}"); return }
        if (d.mkdirs()) sendJson(out, 200, "{\"ok\":true}") else sendJson(out, 500, "{\"error\":\"创建失败\"}")
    }

    private fun deleteItem(req: Req, out: BufferedOutputStream) {
        if (cfg.readonly) { sendJson(out, 403, "{\"error\":\"只读模式\"}"); return }
        val f = resolve(req.q("path"))
        if (f == null || !f.exists()) { sendJson(out, 404, "{\"error\":\"不存在\"}"); return }
        val ok = f.deleteRecursively()
        sendJson(out, if (ok) 200 else 500, if (ok) "{\"ok\":true}" else "{\"error\":\"删除失败\"}")
    }

    private fun zipDownload(req: Req, out: BufferedOutputStream) {
        val f = resolve(req.q("path"))
        if (f == null || !f.exists()) { sendEmpty(out, 404, "Not Found"); return }
        val name = if (f.isDirectory) f.name + ".zip" else f.name + ".zip"
        val h = head(200, "OK", "application/zip", -1,
            extra = "Content-Disposition: attachment; filename*=UTF-8''${enc(name)}\r\nTransfer-Encoding: chunked\r\n")
        out.write(h.toByteArray())
        val cos = ChunkedOutputStream(out)
        ZipOutputStream(cos, Charsets.UTF_8).use { zos ->
            val base = if (f.isDirectory) f else f.parentFile
            val files = if (f.isDirectory) f.walkTopDown().filter { it.isFile }.toList() else listOf(f)
            for (item in files) {
                val rel = item.absolutePath.removePrefix(base!!.absolutePath).trimStart(File.separatorChar)
                zos.putNextEntry(ZipEntry(rel))
                FileInputStream(item).use { it.copyTo(zos, 65536) }
                zos.closeEntry()
            }
        }
        cos.finish()
    }

    // ---------------- WebDAV ----------------

    private fun handleDav(req: Req, out: BufferedOutputStream) {
        val rel = req.path.removePrefix("/webdav")
        val f = resolve(if (rel.isEmpty()) "/" else rel)
        if (f == null) { sendEmpty(out, 403, "Forbidden"); return }
        when (req.method) {
            "PROPFIND" -> davPropfind(req, f, out)
            "PROPPATCH" -> sendXml(out, 207, "Multi-Status",
                "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">" +
                        "<D:response><D:href>" + enc(davHref(rel)) + "</D:href>" +
                        "<D:propstat><D:prop/><D:status>HTTP/1.1 200 OK</D:status></D:propstat>" +
                        "</D:response></D:multistatus>")
            "LOCK" -> {
                val h = head(200, "OK", "application/xml; charset=utf-8", 0,
                    extra = "Lock-Token: <opaquelocktoken:httpfs-lock>\r\n" +
                            "Timeout: Second-3600\r\n")
                out.write(h.toByteArray())
            }
            "UNLOCK" -> sendEmpty(out, 204, "No Content")
            "MKCOL" -> {
                if (cfg.readonly) sendEmpty(out, 403, "Forbidden")
                else if (f.mkdirs()) sendEmpty(out, 201, "Created") else sendEmpty(out, 405, "Method Not Allowed")
            }
            "GET", "HEAD" -> {
                if (f.isDirectory) davPropfind(req, f, out)
                else serveFile(req, f, out, download = false)
            }
            "PUT" -> {
                if (cfg.readonly || !cfg.allowUpload) { sendEmpty(out, 403, "Forbidden"); return }
                f.parentFile?.mkdirs()
                var total = 0L
                FileOutputStream(f).use { fos ->
                    val ins = req.body()
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        fos.write(buf, 0, n)
                        total += n
                    }
                }
                Logs.add("WebDAV 写入 ${f.name} ${fmtSize(total)}")
                sendEmpty(out, if (f.exists()) 201 else 204, "Created")
            }
            "DELETE" -> {
                if (cfg.readonly) { sendEmpty(out, 403, "Forbidden"); return }
                if (f.deleteRecursively()) sendEmpty(out, 204, "No Content") else sendEmpty(out, 404, "Not Found")
            }
            "COPY", "MOVE" -> davCopyMove(req, f, out)
            else -> sendEmpty(out, 405, "Method Not Allowed")
        }
    }

    private fun davCopyMove(req: Req, src: File, out: BufferedOutputStream) {
        if (cfg.readonly && req.method == "MOVE") { sendEmpty(out, 403, "Forbidden"); return }
        val dest = req.header("destination")
        if (dest.isBlank()) { sendEmpty(out, 400, "Bad Request"); return }
        val path = try {
            val u = java.net.URI(dest)
            u.path ?: ""
        } catch (e: Exception) {
            dest
        }
        val rel = dec(path).removePrefix("/webdav")
        val dst = resolve(rel) ?: run { sendEmpty(out, 403, "Forbidden"); return }
        try {
            if (dst.exists()) dst.deleteRecursively()
            if (req.method == "MOVE") {
                if (!src.renameTo(dst)) { src.copyRecursively(dst, true); src.deleteRecursively() }
            } else {
                if (src.isDirectory) src.copyRecursively(dst, true) else src.copyTo(dst, true)
            }
            sendEmpty(out, 201, "Created")
        } catch (e: Exception) {
            Logs.add("WebDAV ${req.method} 失败：${e.message}")
            sendEmpty(out, 500, "Server Error")
        }
    }

    private fun davPropfind(req: Req, f: File, out: BufferedOutputStream) {
        val depth = req.header("depth").ifEmpty { "1" }
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        sb.append("<D:multistatus xmlns:D=\"DAV:\">\n")
        appendProp(sb, f)
        if (f.isDirectory && depth != "0") {
            f.listFiles()?.forEach { appendProp(sb, it) }
        }
        sb.append("</D:multistatus>")
        sendXml(out, 207, "Multi-Status", sb.toString())
    }

    private fun appendProp(sb: StringBuilder, f: File) {
        val rel = f.path.removePrefix(rootPath).trimStart(File.separatorChar)
        val href = davHref(rel)
        sb.append("<D:response>")
        sb.append("<D:href>").append(segEnc(if (f.isDirectory && !href.endsWith("/")) "$href/" else href)).append("</D:href>")
        sb.append("<D:propstat><D:prop>")
        sb.append("<D:displayname>").append(xml(f.name.ifEmpty { "root" })).append("</D:displayname>")
        if (f.isDirectory) {
            sb.append("<D:resourcetype><D:collection/></D:resourcetype>")
            sb.append("<D:getcontentlength>0</D:getcontentlength>")
            sb.append("<D:getcontenttype>httpd/unix-directory</D:getcontenttype>")
        } else {
            sb.append("<D:resourcetype/>")
            sb.append("<D:getcontentlength>").append(f.length()).append("</D:getcontentlength>")
            sb.append("<D:getcontenttype>").append(mimeOf(f.name)).append("</D:getcontenttype>")
        }
        sb.append("<D:getlastmodified>").append(httpDate(f.lastModified())).append("</D:getlastmodified>")
        sb.append("<D:creationdate>").append(isoDate(f.lastModified())).append("</D:creationdate>")
        sb.append("<D:supportedlock><D:lockentry><D:lockscope><D:exclusive/></D:lockscope>")
            .append("<D:locktype><D:write/></D:locktype></D:lockentry></D:supportedlock>")
        sb.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>")
        sb.append("</D:response>\n")
    }

    private fun davHref(rel: String): String {
        val clean = rel.replace('\\', '/')
        val withSlash = if (clean.startsWith("/")) clean else "/$clean"
        return "/webdav" + (if (withSlash == "/") "/" else withSlash)
    }

    // ---------------- 文件输出 ----------------

    private fun serveFile(req: Req, f: File, out: BufferedOutputStream, download: Boolean) {
        val len = f.length()
        val rangeHeader = req.header("range")
        val mime = mimeOf(f.name)
        val disposition = if (download) "attachment" else "inline"
        val range = if (rangeHeader.isNotEmpty()) parseRange(rangeHeader, len) else null

        if (range == null) {
            val h = head(200, "OK", mime, len,
                extra = "Accept-Ranges: bytes\r\nContent-Disposition: $disposition; filename*=UTF-8''${enc(f.name)}\r\n")
            out.write(h.toByteArray())
            if (req.method != "HEAD") copyFile(f, out, 0, len)
        } else {
            val (s, e) = range
            val length = e - s + 1
            val h = head(206, "Partial Content", mime, length,
                extra = "Accept-Ranges: bytes\r\nContent-Range: bytes $s-$e/$len\r\n" +
                        "Content-Disposition: $disposition; filename*=UTF-8''${enc(f.name)}\r\n")
            out.write(h.toByteArray())
            if (req.method != "HEAD") copyFile(f, out, s, length)
        }
    }

    private fun copyFile(f: File, out: OutputStream, start: Long, length: Long) {
        RandomAccessFile(f, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(65536)
            var left = length
            while (left > 0) {
                val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break
                out.write(buf, 0, n)
                left -= n
                ServerState.bytesOut += n
            }
        }
    }

    private fun parseRange(h: String, len: Long): Pair<Long, Long>? {
        if (!h.startsWith("bytes=")) return null
        val spec = h.removePrefix("bytes=").split(",")[0].trim()
        val i = spec.indexOf('-')
        if (i < 0) return null
        val a = spec.substring(0, i).trim()
        val b = spec.substring(i + 1).trim()
        var start: Long
        var end: Long
        if (a.isEmpty()) {
            val n = b.toLongOrNull() ?: return null
            start = maxOf(0L, len - n)
            end = len - 1
        } else {
            start = a.toLongOrNull() ?: return null
            end = if (b.isEmpty()) len - 1 else minOf(b.toLongOrNull() ?: (len - 1), len - 1)
        }
        if (start > end || start >= len) return null
        return start to end
    }

    // ---------------- 响应辅助 ----------------

    private fun head(code: Int, msg: String, mime: String, len: Long, extra: String = ""): String {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(msg).append("\r\n")
        sb.append("Server: HTTPFS/1.0\r\n")
        sb.append("Date: ").append(httpDate(System.currentTimeMillis())).append("\r\n")
        sb.append("Content-Type: ").append(mime).append("\r\n")
        if (len >= 0) sb.append("Content-Length: ").append(len).append("\r\n")
        sb.append("Connection: close\r\n")
        if (extra.isNotEmpty()) sb.append(extra)
        sb.append("\r\n")
        return sb.toString()
    }

    private fun sendOptions(out: BufferedOutputStream) {
        val h = head(200, "OK", "text/plain", 0,
            extra = "DAV: 1,2\r\nMS-Author-Via: DAV\r\n" +
                    "Allow: OPTIONS, GET, HEAD, POST, PUT, DELETE, PROPFIND, PROPPATCH, MKCOL, COPY, MOVE, LOCK, UNLOCK\r\n")
        out.write(h.toByteArray())
    }

    private fun sendRedirect(out: BufferedOutputStream, to: String) {
        out.write(head(302, "Found", "text/plain", 0, extra = "Location: $to\r\n").toByteArray())
    }

    private fun sendEmpty(out: BufferedOutputStream, code: Int, msg: String) {
        out.write(head(code, msg, "text/plain; charset=utf-8", 0).toByteArray())
    }

    private fun sendJson(out: BufferedOutputStream, code: Int, json: String) {
        val b = json.toByteArray(Charsets.UTF_8)
        out.write(head(code, if (code == 200) "OK" else "Error", "application/json; charset=utf-8", b.size.toLong(),
            extra = "Cache-Control: no-store\r\n").toByteArray())
        out.write(b)
    }

    private fun sendXml(out: BufferedOutputStream, code: Int, msg: String, xml: String) {
        val b = xml.toByteArray(Charsets.UTF_8)
        out.write(head(code, msg, "application/xml; charset=utf-8", b.size.toLong()).toByteArray())
        out.write(b)
    }

    // ---------------- 工具 ----------------

    fun resolve(rel: String): File? {
        val root = rootCanon
        val q = rel.replace('\\', '/').trim()
        // 允许客户端直接传绝对路径（WebDAV / 外部脚本常用），落在根目录内就认
        if (q.startsWith("/")) {
            val abs = try { File(q).canonicalFile } catch (e: Exception) { null }
            if (abs != null && (abs.path == root.path || abs.path.startsWith(root.path + File.separator))) return abs
        }
        val clean = q.trim('/')
        val f = try { File(root, clean).canonicalFile } catch (e: Exception) { return null }
        return if (f.path == root.path || f.path.startsWith(root.path + File.separator)) f else null
    }

    private fun dec(s: String): String = try { URLDecoder.decode(s, "UTF-8") } catch (e: Exception) { s }

    private fun enc(s: String): String = try {
        URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    } catch (e: Exception) {
        s
    }

    /** 按路径分段编码，保留 / 分隔符（WebDAV href 必须这样） */
    private fun segEnc(path: String): String =
        path.split('/').joinToString("/") { seg ->
            try {
                URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
            } catch (e: Exception) {
                seg
            }
        }

    private fun js(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").replace("\r", "")

    private fun xml(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun httpDate(t: Long): String {
        val f = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        f.timeZone = TimeZone.getTimeZone("GMT")
        return f.format(Date(t))
    }

    private fun isoDate(t: Long): String {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("GMT")
        return f.format(Date(t))
    }

    fun fmtSize(n: Long): String = mimeSize(n)

    companion object {
        fun mimeSize(n: Long): String = when {
            n >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", n / 1073741824.0)
            n >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", n / 1048576.0)
            n >= 1024 -> String.format(Locale.US, "%.0f KB", n / 1024.0)
            else -> "$n B"
        }

        fun mimeOf(name: String): String {
            val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
            return when (ext) {
                "html", "htm" -> "text/html; charset=utf-8"
                "css" -> "text/css; charset=utf-8"
                "js" -> "application/javascript; charset=utf-8"
                "json" -> "application/json; charset=utf-8"
                "txt", "log", "md" -> "text/plain; charset=utf-8"
                "xml" -> "application/xml; charset=utf-8"
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "gif" -> "image/gif"
                "webp" -> "image/webp"
                "bmp" -> "image/bmp"
                "svg" -> "image/svg+xml"
                "mp4", "m4v" -> "video/mp4"
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "avi" -> "video/x-msvideo"
                "mov" -> "video/quicktime"
                "ts" -> "video/mp2t"
                "m3u8" -> "application/vnd.apple.mpegurl"
                "mp3" -> "audio/mpeg"
                "flac" -> "audio/flac"
                "wav" -> "audio/wav"
                "m4a" -> "audio/mp4"
                "ogg" -> "audio/ogg"
                "aac" -> "audio/aac"
                "apk" -> "application/vnd.android.package-archive"
                "zip" -> "application/zip"
                "7z" -> "application/x-7z-compressed"
                "rar" -> "application/x-rar-compressed"
                "pdf" -> "application/pdf"
                "doc", "docx" -> "application/msword"
                "xls", "xlsx" -> "application/vnd.ms-excel"
                "ppt", "pptx" -> "application/vnd.ms-powerpoint"
                else -> "application/octet-stream"
            }
        }
    }
}

/** chunked 输出包装 */
class ChunkedOutputStream(private val out: OutputStream) : OutputStream() {
    private var closed = false

    override fun write(b: Int) {
        write(byteArrayOf(b.toByte()), 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        out.write(Integer.toHexString(len).toByteArray())
        out.write("\r\n".toByteArray())
        out.write(b, off, len)
        out.write("\r\n".toByteArray())
    }

    override fun flush() = out.flush()

    fun finish() {
        if (closed) return
        closed = true
        out.write("0\r\n\r\n".toByteArray())
        out.flush()
    }

    override fun close() {
        finish()
    }
}
