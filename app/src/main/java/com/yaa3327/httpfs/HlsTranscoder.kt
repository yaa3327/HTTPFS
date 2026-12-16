package com.yaa3327.httpfs

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Bundle
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * 源视频硬解 → GL 缩放到目标高度 → 硬编 H.264 → 切成 MPEG-TS 分片。
 * 音频直接复制源里的 AAC 样本，不重编码。
 */
class HlsTranscoder(
    private val job: HlsManager.Job,
    private val startIndex: Int = 0,
    private val gen: Int = 0
) {

    private var extractor: MediaExtractor? = null
    private var decoder: MediaCodec? = null
    private var encoder: MediaCodec? = null
    private var gl: GlPipeline? = null

    private var writer: TsWriter? = null
    private var partFile: File? = null

    private var encFormat: MediaFormat? = null
    private var csd: ByteArray? = null
    private var audioFormat: MediaFormat? = null
    private var aRate = 44100
    private var aCh = 2

    private var segIndex = 0
    private var segStartUs = 0L
    private var wantSync = false

    private var aExtractor: MediaExtractor? = null
    private val aPending = ArrayDeque<Pair<Long, ByteArray>>()
    private var aEos = false

    private val segUs = 4_000_000L

    private class Cancelled : Exception("superseded")

    /** 被新的转码任务顶替时立刻退出，别和后来者抢分片文件 */
    private fun checkGen() {
        if (job.gen != gen) throw Cancelled()
    }

    fun run() {
        try {
            transcode()
            job.done = true
        } catch (e: Cancelled) {
            // 被后来的跳转任务取代，什么都不用做
        } catch (e: Exception) {
            job.error = e.message ?: e.toString()
            Logs.add("转码失败 ${job.src.name}：${job.error}")
        } finally {
            releaseAll()
            HlsManager.touch(job)
        }
    }

    private fun transcode() {
        val vx = MediaExtractor()
        extractor = vx
        vx.setDataSource(job.src.absolutePath)

        var vIndex = -1
        var vFormat: MediaFormat? = null
        var aIndex = -1
        for (i in 0 until vx.trackCount) {
            val f = vx.getTrackFormat(i)
            val m = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (vIndex < 0 && m.startsWith("video/")) {
                vIndex = i
                vFormat = f
            } else if (aIndex < 0 && m.startsWith("audio/")) {
                aIndex = i
            }
        }
        if (vIndex < 0 || vFormat == null) throw IOException("文件里没有视频轨道")
        vx.selectTrack(vIndex)

        // 跳转优先：从第 startIndex 段对应的位置起转（对齐前一个关键帧）
        segIndex = startIndex
        job.nextIndex = startIndex
        val seekTo = startIndex * segUs
        if (seekTo > 0) runCatching { vx.seekTo(seekTo, MediaExtractor.SEEK_TO_PREVIOUS_SYNC) }

        var srcW = vFormat.getInteger(MediaFormat.KEY_WIDTH)
        var srcH = vFormat.getInteger(MediaFormat.KEY_HEIGHT)
        val rot = if (vFormat.containsKey("rotation-degrees"))
            runCatching { vFormat.getInteger("rotation-degrees") }.getOrDefault(0) else 0
        if (rot == 90 || rot == 270) {
            val t = srcW
            srcW = srcH
            srcH = t
        }
        if (vFormat.containsKey(MediaFormat.KEY_DURATION)) job.durationUs = vFormat.getLong(MediaFormat.KEY_DURATION)

        val outH = minOf(job.height, srcH)
        val outW = ((srcW.toLong() * outH / srcH).toInt() / 2 * 2).coerceAtLeast(2)
        val outHeight = (outH / 2 * 2).coerceAtLeast(2)

        val bitrate = when {
            outHeight >= 1080 -> 6_000_000
            outHeight >= 720 -> 2_800_000
            else -> 1_300_000
        }
        val enc = MediaCodec.createEncoderByType("video/avc")
        encoder = enc
        val ef = MediaFormat.createVideoFormat("video/avc", outW, outHeight)
        ef.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        ef.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
        ef.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        ef.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        ef.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val encSurface = enc.createInputSurface()

        val pipeline = GlPipeline(outW, outHeight, encSurface)
        pipeline.setup(srcW, srcH)
        gl = pipeline

        val dec = MediaCodec.createDecoderByType(vFormat.getString(MediaFormat.KEY_MIME)!!)
        decoder = dec
        dec.configure(vFormat, pipeline.inputSurface(), null, 0)

        if (aIndex >= 0) {
            val af = vx.getTrackFormat(aIndex)
            val am = af.getString(MediaFormat.KEY_MIME) ?: ""
            if (am == "audio/mp4a-latm") {
                audioFormat = af
                aRate = if (af.containsKey(MediaFormat.KEY_SAMPLE_RATE)) af.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
                aCh = if (af.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) af.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
                val ax = MediaExtractor()
                ax.setDataSource(job.src.absolutePath)
                ax.selectTrack(aIndex)
                if (seekTo > 0) runCatching { ax.seekTo(seekTo, MediaExtractor.SEEK_TO_PREVIOUS_SYNC) }
                aExtractor = ax
            }
        }

        dec.start()
        enc.start()

        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false

        while (!outputDone) {
            checkGen()
            if (!inputDone) {
                val inIdx = dec.dequeueInputBuffer(10000)
                if (inIdx >= 0) {
                    val buf = dec.getInputBuffer(inIdx)
                    val n = if (buf != null) vx.readSampleData(buf, 0) else -1
                    if (n < 0) {
                        dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        dec.queueInputBuffer(inIdx, 0, n, vx.sampleTime, 0)
                        vx.advance()
                    }
                }
            }

            val outIdx = dec.dequeueOutputBuffer(info, 10000)
            if (outIdx >= 0) {
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (!eos) {
                    dec.releaseOutputBuffer(outIdx, true)
                    if (pipeline.awaitFrame(500)) pipeline.draw(info.presentationTimeUs)
                } else {
                    dec.releaseOutputBuffer(outIdx, false)
                    runCatching { enc.signalEndOfInputStream() }
                }
            }

            outputDone = drainEncoder(false)
        }

        drainEncoder(true)
        finishSegment()
        job.progress = 1f
    }

    private fun drainEncoder(endOfStream: Boolean): Boolean {
        val enc = encoder ?: return true
        val info = MediaCodec.BufferInfo()
        while (true) {
            val idx = enc.dequeueOutputBuffer(info, if (endOfStream) 20000 else 0)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    encFormat = enc.outputFormat
                    csd = readCsd(enc.outputFormat)
                }
                idx >= 0 -> {
                    val buf = enc.getOutputBuffer(idx)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && buf != null) {
                        val bytes = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        buf.get(bytes, 0, info.size)
                        writeVideo(bytes, info)
                    }
                    enc.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
            }
        }
    }

    private fun writeVideo(bytes: ByteArray, info: MediaCodec.BufferInfo) {
        val pts = info.presentationTimeUs
        val sync = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0

        if (writer == null) {
            startSegment(pts)
        } else if (sync && pts - segStartUs >= segUs) {
            finishSegment()
            startSegment(pts)
        } else if (!sync && pts - segStartUs >= segUs && !wantSync) {
            wantSync = true
            runCatching {
                val b = Bundle()
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                encoder?.setParameters(b)
            }
        }

        // 编码器不会把 SPS/PPS 塞进码流，TS 里必须自带，否则 hls.js 建不出 init 段
        val data = if (sync && !startsWithSps(bytes)) {
            val c = csd
            if (c != null) {
                val b = ByteArray(c.size + bytes.size)
                System.arraycopy(c, 0, b, 0, c.size)
                System.arraycopy(bytes, 0, b, c.size, bytes.size)
                b
            } else bytes
        } else bytes

        pumpAudio(pts)
        // 时间轴跨分片连续（标准 HLS TS 做法）：分片内 PTS 归零会让后续分片与上一段
        // 音频时间重叠，hls.js 会把重叠的音频整段丢掉
        writer?.writeVideo(data, pts)
        flushAudio(pts)

        if (job.durationUs > 0) job.progress = (pts.toFloat() / job.durationUs).coerceIn(0f, 1f)
    }

    private fun startsWithSps(b: ByteArray): Boolean {
        var i = 0
        if (b.size > 4 && b[0] == 0.toByte() && b[1] == 0.toByte() && b[2] == 0.toByte() && b[3] == 1.toByte()) i = 4
        else if (b.size > 3 && b[0] == 0.toByte() && b[1] == 0.toByte() && b[2] == 1.toByte()) i = 3
        else return false
        return b.size > i && (b[i].toInt() and 0x1F) == 7
    }

    /** 编码器 csd-0/csd-1 里的 SPS/PPS，拼成 Annex-B */
    private fun readCsd(f: MediaFormat): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        for (k in arrayOf("csd-0", "csd-1")) {
            val bb = runCatching { f.getByteBuffer(k) }.getOrNull() ?: continue
            val a = ByteArray(bb.remaining())
            bb.get(a)
            if (a.size < 4) continue
            val sc3 = a[0] == 0.toByte() && a[1] == 0.toByte() && a[2] == 1.toByte()
            val sc4 = a[0] == 0.toByte() && a[1] == 0.toByte() && a[2] == 0.toByte() && a[3] == 1.toByte()
            if (!sc3 && !sc4) out.write(byteArrayOf(0, 0, 0, 1))
            out.write(a)
        }
        val r = out.toByteArray()
        return if (r.isEmpty()) null else r
    }

    private fun startSegment(startUs: Long) {
        if (encFormat == null) return
        segStartUs = startUs
        wantSync = false
        job.nextIndex = segIndex
        val f = File(job.dir, "seg$segIndex.ts.part")
        partFile = f
        writer = TsWriter(f, true, audioFormat != null, aRate, aCh)
    }

    private fun finishSegment() {
        val w = writer ?: return
        // 收尾：把读进来但还没写的音频补进当前段，否则每个分片边界丢 1~2 帧，累积成音画不同步
        if (audioFormat != null) {
            while (aPending.isNotEmpty()) {
                val item = aPending.removeFirst()
                if (item.first < segStartUs) continue
                runCatching { w.writeAudio(item.second, item.first) }
            }
        }
        runCatching { w.close() }
        writer = null
        val f = partFile
        if (f != null) {
            val finalFile = File(job.dir, "seg$segIndex.ts")
            if (f.renameTo(finalFile)) {
                job.segments.add(finalFile)
                segIndex++
            } else {
                f.delete()
            }
        }
        partFile = null
    }

    private fun pumpAudio(untilUs: Long) {
        val ax = aExtractor ?: return
        while (!aEos && (aPending.isEmpty() || aPending.last().first < untilUs)) {
            val buf = ByteBuffer.allocate(256 * 1024)
            val n = ax.readSampleData(buf, 0)
            if (n < 0) {
                aEos = true
                break
            }
            val pts = ax.sampleTime
            val bytes = ByteArray(n)
            buf.position(0)
            buf.get(bytes, 0, n)
            aPending.addLast(pts to bytes)
            ax.advance()
        }
    }

    private fun flushAudio(uptoUs: Long) {
        if (audioFormat == null) {
            aPending.clear()
            return
        }
        val w = writer ?: return
        while (aPending.isNotEmpty() && aPending.first().first <= uptoUs) {
            val item = aPending.removeFirst()
            if (item.first < segStartUs) continue
            w.writeAudio(item.second, item.first)
        }
    }

    private fun releaseAll() {
        runCatching { writer?.close() }
        writer = null
        runCatching { decoder?.stop() }
        runCatching { decoder?.release() }
        decoder = null
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        runCatching { gl?.release() }
        gl = null
        runCatching { extractor?.release() }
        extractor = null
        runCatching { aExtractor?.release() }
        aExtractor = null
    }
}