package com.yaa3327.httpfs

import java.io.File
import java.io.FileOutputStream

/**
 * 最小可用的 MPEG-TS 封装：PAT + PMT + H.264(0x1B) + AAC ADTS(0x0F)。
 * Android 的 MediaMuxer 不支持 TS 输出，所以这里自己写 188 字节包。
 */
class TsWriter(
    file: File,
    private val hasVideo: Boolean,
    private val hasAudio: Boolean,
    private val sampleRate: Int,
    private val channels: Int
) {
    private val out = FileOutputStream(file, false)
    private val pkt = ByteArray(188)
    private var ccPat = 0
    private var ccPmt = 0
    private var ccV = 0
    private var ccA = 0
    private var lastPcr = -1L

    init {
        writePat()
        writePmt()
    }

    fun writeVideo(data: ByteArray, ptsUs: Long) {
        val pts = ptsUs * 90L / 1000L
        val pes = pesHeader(0xE0, pts, data.size, video = true)
        val payload = ByteArray(pes.size + data.size)
        System.arraycopy(pes, 0, payload, 0, pes.size)
        System.arraycopy(data, 0, payload, pes.size, data.size)
        val needPcr = lastPcr < 0 || pts - lastPcr >= 18000L
        if (needPcr) lastPcr = pts
        ccV = emit(PID_V, ccV, true, payload, if (needPcr) pts else null)
    }

    fun writeAudio(data: ByteArray, ptsUs: Long) {
        val pts = ptsUs * 90L / 1000L
        val adts = adtsHeader(data.size)
        val frame = ByteArray(adts.size + data.size)
        System.arraycopy(adts, 0, frame, 0, adts.size)
        System.arraycopy(data, 0, frame, adts.size, data.size)
        val pes = pesHeader(0xC0, pts, frame.size, video = false)
        val all = ByteArray(pes.size + frame.size)
        System.arraycopy(pes, 0, all, 0, pes.size)
        System.arraycopy(frame, 0, all, pes.size, frame.size)
        ccA = emit(PID_A, ccA, true, all, null)
    }

    fun close() {
        runCatching { out.flush() }
        runCatching { out.close() }
    }

    // ---------------- 内部 ----------------

    private fun adtsHeader(len: Int): ByteArray {
        val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
        var sfi = 4
        for (i in rates.indices) if (rates[i] == sampleRate) { sfi = i; break }
        val ch = channels.coerceIn(1, 7)
        val size = len + 7
        val h = ByteArray(7)
        h[0] = 0xFF.toByte()
        h[1] = 0xF1.toByte()
        h[2] = ((1 shl 6) or (sfi shl 2) or (ch shr 2)).toByte()
        h[3] = (((ch and 3) shl 6) or ((size shr 11) and 0x03)).toByte()
        h[4] = ((size shr 3) and 0xFF).toByte()
        h[5] = (((size and 7) shl 5) or 0x1F).toByte()
        h[6] = 0xFC.toByte()
        return h
    }

    private fun pesHeader(streamId: Int, pts: Long, payloadLen: Int, video: Boolean): ByteArray {
        val h = ByteArray(14)
        h[0] = 0
        h[1] = 0
        h[2] = 1
        h[3] = streamId.toByte()
        val pesLen = if (video) 0 else 8 + payloadLen
        h[4] = ((pesLen shr 8) and 0xFF).toByte()
        h[5] = (pesLen and 0xFF).toByte()
        h[6] = 0x84.toByte()
        h[7] = 0x80.toByte()
        h[8] = 5
        val p = pts and 0x1FFFFFFFFL
        h[9] = (((p shr 29) and 0x0E) or 0x21).toByte()
        h[10] = ((p shr 22) and 0xFF).toByte()
        h[11] = (((p shr 14) and 0xFE) or 0x01).toByte()
        h[12] = ((p shr 7) and 0xFF).toByte()
        h[13] = (((p shl 1) and 0xFE) or 0x01).toByte()
        return h
    }

    private fun emit(pid: Int, cc: Int, pusi: Boolean, data: ByteArray, pcr: Long?): Int {
        var pos = 0
        var first = true
        var cont = cc
        while (true) {
            val remain = data.size - pos
            val pcrBytes = if (pcr != null && first) 8 else 0
            val cap = 184 - pcrBytes
            val take = minOf(remain, cap)
            val stuff = cap - take
            val afPresent = pcrBytes > 0 || stuff > 0
            val afLen = if (pcrBytes > 0) 7 + stuff else if (stuff > 0) stuff - 1 else 0

            java.util.Arrays.fill(pkt, 0xFF.toByte())
            pkt[0] = 0x47
            var b1 = (pid shr 8) and 0x1F
            if (pusi && first) b1 = b1 or 0x40
            pkt[1] = b1.toByte()
            pkt[2] = (pid and 0xFF).toByte()
            val afc = if (afPresent) 0x30 else 0x10
            pkt[3] = (afc or (cont and 0x0F)).toByte()

            var idx = 4
            if (afPresent) {
                pkt[idx++] = afLen.toByte()
                if (pcrBytes > 0) {
                    pkt[idx++] = 0x10
                    val base = pcr!! and 0x1FFFFFFFFL
                    pkt[idx++] = ((base shr 25) and 0xFF).toByte()
                    pkt[idx++] = ((base shr 17) and 0xFF).toByte()
                    pkt[idx++] = ((base shr 9) and 0xFF).toByte()
                    pkt[idx++] = ((base shr 1) and 0xFF).toByte()
                    pkt[idx++] = (((base and 1) shl 7) or 0x7E).toByte()
                    pkt[idx++] = 0x00
                } else if (afLen >= 1) {
                    // 纯填充也必须写标志位，否则后续 0xFF 会被当成 PCR 数据
                    pkt[idx++] = 0x00
                }
                while (idx < 4 + 1 + afLen) pkt[idx++] = 0xFF.toByte()
            }
            if (take > 0) {
                System.arraycopy(data, pos, pkt, idx, take)
                pos += take
            }
            runCatching { out.write(pkt) }
            first = false
            cont = (cont + 1) and 0x0F
            if (pos >= data.size) break
        }
        return cont
    }

    private fun sectionPayload(body: ByteArray): ByteArray {
        val c = crc32(body)
        val sec = ByteArray(body.size + 4)
        System.arraycopy(body, 0, sec, 0, body.size)
        sec[body.size] = ((c shr 24) and 0xFF).toByte()
        sec[body.size + 1] = ((c shr 16) and 0xFF).toByte()
        sec[body.size + 2] = ((c shr 8) and 0xFF).toByte()
        sec[body.size + 3] = (c and 0xFF).toByte()
        val payload = ByteArray(1 + sec.size)
        payload[0] = 0
        System.arraycopy(sec, 0, payload, 1, sec.size)
        return payload
    }

    private fun writePat() {
        val body = byteArrayOf(
            0x00, 0xB0.toByte(), 0x0D,
            0x00, 0x01,
            0xC1.toByte(),
            0x00, 0x00,
            0x00, 0x01,
            (0xE0 or ((PID_PMT shr 8) and 0x1F)).toByte(), (PID_PMT and 0xFF).toByte()
        )
        ccPat = emit(PID_PAT, ccPat, true, sectionPayload(body), null)
    }

    private fun writePmt() {
        val streamCount = (if (hasVideo) 1 else 0) + (if (hasAudio) 1 else 0)
        // section_length 必须把结尾 4 字节 CRC 算进去
        val secLen = 13 + streamCount * 5
        val body = ByteArray(3 + secLen)
        body[0] = 0x02
        body[1] = (0xB0.toInt() or ((secLen shr 8) and 0x0F)).toByte()
        body[2] = (secLen and 0xFF).toByte()
        body[3] = 0x00
        body[4] = 0x01
        body[5] = 0xC1.toByte()
        body[6] = 0x00
        body[7] = 0x00
        // PCR_PID：有视频就指向视频轨，否则 0x1FFF
        val pcrPid = if (hasVideo) PID_V else 0x1FFF
        body[8] = (0xE0 or ((pcrPid shr 8) and 0x1F)).toByte()
        body[9] = (pcrPid and 0xFF).toByte()
        body[10] = 0xF0.toByte()
        body[11] = 0x00
        var i = 12
        if (hasVideo) {
            body[i] = 0x1B
            body[i + 1] = (0xE0 or ((PID_V shr 8) and 0x1F)).toByte()
            body[i + 2] = (PID_V and 0xFF).toByte()
            body[i + 3] = 0xF0.toByte()
            body[i + 4] = 0x00
            i += 5
        }
        if (hasAudio) {
            body[i] = 0x0F
            body[i + 1] = (0xE0 or ((PID_A shr 8) and 0x1F)).toByte()
            body[i + 2] = (PID_A and 0xFF).toByte()
            body[i + 3] = 0xF0.toByte()
            body[i + 4] = 0x00
        }
        ccPmt = emit(PID_PMT, ccPmt, true, sectionPayload(body), null)
    }

    private fun crc32(data: ByteArray): Int {
        var crc = 0xFFFFFFFF.toInt()
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xFF) shl 24)
            for (j in 0 until 8) {
                crc = if (crc and 0x80000000.toInt() != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1
            }
        }
        return crc
    }

    companion object {
        private const val PID_PAT = 0
        private const val PID_PMT = 0x1000
        private const val PID_V = 0x100
        private const val PID_A = 0x101
    }
}