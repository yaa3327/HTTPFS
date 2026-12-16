package com.yaa3327.httpfs

import android.content.Context
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress

/**
 * 自带 mDNS 应答器（不依赖系统 NsdManager）。
 *
 * 系统 NsdManager 只能注册服务名，主机名由系统决定（通常是 Android.local），
 * 所以「用户设的名字.local」解析不到。这里直接在 5353 上自己应答：
 *   A    <名字>.local              -> 本机当前 IPv4
 *   PTR  _http._tcp.local          -> <名字>._http._tcp.local
 *   SRV  <名字>._http._tcp.local   -> 端口 + <名字>.local
 *   TXT  <名字>._http._tcp.local   -> path=/files/
 * 并定期主动广播，IP 变了自动重播。
 */
class MdnsAdvertiser(private val ctx: Context) {

    companion object {
        private const val GROUP = "224.0.0.251"
        private const val PORT = 5353
        private const val TTL_HOST = 120
        private const val TTL_OTHER = 4500
        private const val T_A = 1
        private const val T_PTR = 12
        private const val T_TXT = 16
        private const val T_SRV = 33
        private const val T_ANY = 255
        private const val SERVICE_TYPE = "_http._tcp.local"
        private const val ENUM_TYPE = "_services._dns-sd._udp.local"
    }

    @Volatile private var running = false
    private var sock: MulticastSocket? = null
    private var worker: Thread? = null
    private var watchdog: Thread? = null
    private var lock: android.net.wifi.WifiManager.MulticastLock? = null

    @Volatile private var host = "httpfs"
    @Volatile private var httpPort = 8080
    @Volatile private var ip = "127.0.0.1"

    var registeredName: String = ""
        private set

    fun start(name: String, port: Int) {
        stop()
        host = name.ifBlank { NetUtil.deviceName() }
        httpPort = port
        ip = NetUtil.primaryIp()
        registeredName = host
        try {
            lock = NetUtil.multicastLock(ctx)
            val s = MulticastSocket(null)
            s.reuseAddress = true
            s.bind(InetSocketAddress(PORT))
            s.timeToLive = 255
            attachInterface(s)
            joinGroups(s)
            sock = s
            running = true
            worker = Thread({ loop() }, "mdns-rx").apply { isDaemon = true; start() }
            watchdog = Thread({ watch() }, "mdns-wd").apply { isDaemon = true; start() }
            announce(3, false)
            ServerState.mdnsName = host
            Logs.add("mDNS 已就绪：http://$host.local:$port")
        } catch (e: Exception) {
            running = false
            ServerState.mdnsName = ""
            Logs.add("mDNS 启动失败：${e.message}（设备名不可用，用 IP 访问）")
        }
    }

    fun stop() {
        val was = running
        running = false
        if (was) runCatching { announce(1, true) }
        runCatching { sock?.close() }
        sock = null
        runCatching { worker?.join(400) }
        worker = null
        runCatching { watchdog?.interrupt() }
        watchdog = null
        runCatching { lock?.release() }
        lock = null
        registeredName = ""
        ServerState.mdnsName = ""
    }

    // ---------------- 网络准备 ----------------

    private fun attachInterface(s: MulticastSocket) {
        try {
            val nif = NetworkInterface.getByInetAddress(InetAddress.getByName(ip))
            if (nif != null) s.networkInterface = nif
        } catch (e: Exception) {
        }
    }

    private fun joinGroups(s: MulticastSocket) {
        val group = InetAddress.getByName(GROUP)
        val sa = InetSocketAddress(group, PORT)
        var ok = 0
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback || !nif.supportsMulticast()) continue
                if (nif.name.startsWith("rmnet") || nif.name.startsWith("dummy")) continue
                try {
                    s.joinGroup(sa, nif)
                    ok++
                } catch (e: Exception) {
                }
            }
        } catch (e: Exception) {
        }
        if (ok == 0) runCatching { s.joinGroup(group) }
    }

    // ---------------- 收发 ----------------

    private fun loop() {
        val buf = ByteArray(9000)
        while (running) {
            try {
                val p = DatagramPacket(buf, buf.size)
                val s = sock ?: break
                s.receive(p)
                handle(p)
            } catch (e: Exception) {
                if (!running) break
                try {
                    Thread.sleep(150)
                } catch (ie: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun watch() {
        var tick = 0
        while (running) {
            try {
                Thread.sleep(10_000)
            } catch (e: InterruptedException) {
                break
            }
            if (!running) break
            tick++
            val now = NetUtil.primaryIp()
            if (now != ip) {
                ip = now
                Logs.add("IP 变化，重新广播设备名：$now")
                try {
                    sock?.let {
                        attachInterface(it)
                        joinGroups(it)
                    }
                } catch (e: Exception) {
                }
                announce(2, false)
            } else if (tick % 6 == 0) {
                announce(1, false)
            }
        }
    }

    private fun handle(p: DatagramPacket) {
        val d = p.data
        val len = p.length
        if (len < 12) return
        val flags = ((d[2].toInt() and 0xFF) shl 8) or (d[3].toInt() and 0xFF)
        if (flags and 0x8000 != 0) return
        if (((flags shr 11) and 0xF) != 0) return
        val qd = u16(d, 4)
        if (qd <= 0) return

        var off = 12
        val names = ArrayList<String>()
        val types = ArrayList<Int>()
        var unicast = false
        var i = 0
        while (i < qd && off < len) {
            val r = readName(d, off, len) ?: return
            off = r.second
            if (off + 4 > len) break
            names.add(r.first.lowercase())
            types.add(u16(d, off))
            if (u16(d, off + 2) and 0x8000 != 0) unicast = true
            off += 4
            i++
        }
        if (names.isEmpty()) return

        val an = ByteArrayOutputStream()
        val ar = ByteArrayOutputStream()
        var anCount = 0
        var arCount = 0

        for (k in names.indices) {
            val nm = names[k]
            val type = types[k]
            when {
                nm == "$host.local" -> {
                    if (type == T_A || type == T_ANY) {
                        writeA(an, TTL_HOST)
                        anCount++
                    }
                }
                nm == SERVICE_TYPE -> {
                    if (type == T_PTR || type == T_ANY) {
                        writePtr(an, TTL_OTHER)
                        anCount++
                        writeSrv(ar, TTL_HOST)
                        writeTxt(ar, TTL_OTHER)
                        writeA(ar, TTL_HOST)
                        arCount += 3
                    }
                }
                nm == ENUM_TYPE -> {
                    if (type == T_PTR || type == T_ANY) {
                        name(an, SERVICE_TYPE)
                        u16(an, T_PTR)
                        u16(an, 0x0001)
                        u32(an, TTL_OTHER)
                        val rd = ByteArrayOutputStream().also { name(it, SERVICE_TYPE) }
                        u16(an, rd.size())
                        an.write(rd.toByteArray())
                        anCount++
                    }
                }
                nm == "$host.$SERVICE_TYPE" -> {
                    if (type == T_SRV || type == T_ANY) {
                        writeSrv(an, TTL_HOST)
                        anCount++
                        writeTxt(ar, TTL_OTHER)
                        writeA(ar, TTL_HOST)
                        arCount += 2
                    }
                    if (type == T_TXT || type == T_ANY) {
                        writeTxt(an, TTL_OTHER)
                        anCount++
                    }
                }
            }
        }
        if (anCount == 0) return

        val out = ByteArrayOutputStream()
        header(out, u16(d, 0), anCount, arCount)
        an.writeTo(out)
        ar.writeTo(out)
        // 非 5353 端口的旧式查询（含部分 Windows 行为）一律单播回去
        val legacy = p.port != PORT
        send(out.toByteArray(), if (unicast || legacy) p.socketAddress else null)
    }

    private fun announce(times: Int, goodbye: Boolean) {
        Thread {
            val ttlA = if (goodbye) 0 else TTL_HOST
            val ttlO = if (goodbye) 0 else TTL_OTHER
            for (n in 0 until times) {
                if (!running && !goodbye) break
                try {
                    val body = ByteArrayOutputStream()
                    writePtr(body, ttlO)
                    writeSrv(body, ttlA)
                    writeTxt(body, ttlO)
                    writeA(body, ttlA)
                    val out = ByteArrayOutputStream()
                    header(out, 0, 4, 0)
                    body.writeTo(out)
                    send(out.toByteArray(), null)
                } catch (e: Exception) {
                }
                if (n < times - 1) try {
                    Thread.sleep(900)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun send(data: ByteArray, target: SocketAddress?) {
        try {
            val s = sock ?: return
            if (target != null) {
                s.send(DatagramPacket(data, data.size, target))
            } else {
                s.send(DatagramPacket(data, data.size, InetAddress.getByName(GROUP), PORT))
            }
        } catch (e: Exception) {
        }
    }

    // ---------------- 报文构造 ----------------

    private fun header(o: ByteArrayOutputStream, id: Int, an: Int, ar: Int) {
        u16(o, id)
        u16(o, 0x8400) // QR=1, AA=1
        u16(o, 0)
        u16(o, an)
        u16(o, 0)
        u16(o, ar)
    }

    private fun writeA(o: ByteArrayOutputStream, ttl: Int) {
        name(o, "$host.local")
        u16(o, T_A)
        u16(o, 0x8001)
        u32(o, ttl)
        val raw = try {
            InetAddress.getByName(ip).address
        } catch (e: Exception) {
            byteArrayOf(127, 0, 0, 1)
        }
        u16(o, raw.size)
        o.write(raw)
    }

    private fun writePtr(o: ByteArrayOutputStream, ttl: Int) {
        name(o, SERVICE_TYPE)
        u16(o, T_PTR)
        u16(o, 0x0001)
        u32(o, ttl)
        val rd = ByteArrayOutputStream().also { name(it, "$host.$SERVICE_TYPE") }
        u16(o, rd.size())
        o.write(rd.toByteArray())
    }

    private fun writeSrv(o: ByteArrayOutputStream, ttl: Int) {
        name(o, "$host.$SERVICE_TYPE")
        u16(o, T_SRV)
        u16(o, 0x8001)
        u32(o, ttl)
        val rd = ByteArrayOutputStream()
        u16(rd, 0)
        u16(rd, 0)
        u16(rd, httpPort)
        name(rd, "$host.local")
        u16(o, rd.size())
        o.write(rd.toByteArray())
    }

    private fun writeTxt(o: ByteArrayOutputStream, ttl: Int) {
        name(o, "$host.$SERVICE_TYPE")
        u16(o, T_TXT)
        u16(o, 0x8001)
        u32(o, ttl)
        val rd = ByteArrayOutputStream()
        for (s in listOf("path=/files/", "app=httpfs")) {
            val b = s.toByteArray(Charsets.UTF_8)
            rd.write(b.size)
            rd.write(b)
        }
        u16(o, rd.size())
        o.write(rd.toByteArray())
    }

    private fun name(o: ByteArrayOutputStream, full: String) {
        val clean = full.trimEnd('.')
        if (clean.isNotEmpty()) {
            for (label in clean.split('.')) {
                val b = label.toByteArray(Charsets.UTF_8)
                o.write(b.size)
                o.write(b)
            }
        }
        o.write(0)
    }

    private fun u16(o: ByteArrayOutputStream, v: Int) {
        o.write((v shr 8) and 0xFF)
        o.write(v and 0xFF)
    }

    private fun u32(o: ByteArrayOutputStream, v: Int) {
        o.write((v shr 24) and 0xFF)
        o.write((v shr 16) and 0xFF)
        o.write((v shr 8) and 0xFF)
        o.write(v and 0xFF)
    }

    private fun u16(d: ByteArray, off: Int): Int {
        if (off + 1 >= d.size) return 0
        return ((d[off].toInt() and 0xFF) shl 8) or (d[off + 1].toInt() and 0xFF)
    }

    /** 解析域名，支持压缩指针；返回 (名字, 下一个读取位置) */
    private fun readName(d: ByteArray, start: Int, limit: Int): Pair<String, Int>? {
        val sb = StringBuilder()
        var off = start
        var ret = start
        var jumped = false
        var guard = 0
        while (off < limit && guard++ < 128) {
            val l = d[off].toInt() and 0xFF
            if (l == 0) {
                if (!jumped) ret = off + 1
                break
            }
            if (l and 0xC0 == 0xC0) {
                if (off + 1 >= limit) return null
                val ptr = ((l and 0x3F) shl 8) or (d[off + 1].toInt() and 0xFF)
                if (!jumped) ret = off + 2
                jumped = true
                if (ptr >= limit) return null
                off = ptr
                continue
            }
            if (off + 1 + l > limit) return null
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(d, off + 1, l, Charsets.UTF_8))
            off += 1 + l
        }
        return sb.toString() to ret
    }
}