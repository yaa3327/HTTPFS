package com.yaa3327.httpfs

import android.content.Context
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** 转码任务池：同一个文件 + 同一个分辨率只跑一份 */
object HlsManager {

    class Job(val src: File, val height: Int, val dir: File) {
        val segments = CopyOnWriteArrayList<File>()

        @Volatile
        var error: String? = null

        @Volatile
        var done = false

        @Volatile
        var durationUs = 0L

        @Volatile
        var progress = 0f

        @Volatile
        var lastAccess = System.currentTimeMillis()

        /** 转码代次：起新的转码任务时自增，旧任务看到不一致就自己退出 */
        @Volatile
        var gen = 0

        /** 下一个即将产出的分片序号 */
        @Volatile
        var nextIndex = 0

        /** 待切转的目标分片（多个并发请求合并成一个） */
        @Volatile
        var pending = -1

        /** 上次切转时间，冷却用 */
        @Volatile
        var lastSwitch = 0L
    }

    private val jobs = ConcurrentHashMap<String, Job>()
    private val srcProbe = ConcurrentHashMap<String, IntArray>()
    private var ctx: Context? = null

    /** 转码缓存空闲多久后删除（毫秒） */
    private const val CACHE_TTL_MS = 30 * 60 * 1000L

    private const val SEG_US = 4_000_000L

    /** 两次跳转切转之间的最小间隔，防止并发请求把任务反复重启 */
    private const val SWITCH_COOLDOWN_MS = 2500L

    fun init(c: Context) {
        ctx = c.applicationContext
        // 启动时清掉上次残留
        runCatching { File(c.cacheDir, "hls").deleteRecursively() }
    }

    /** 探测源视频：[宽, 高, 旋转角, 时长毫秒]，失败返回全 0 */
    fun probe(src: File): IntArray {
        srcProbe[src.absolutePath]?.let { return it }
        val r = runCatching {
            val mmr = android.media.MediaMetadataRetriever()
            try {
                mmr.setDataSource(src.absolutePath)
                val w = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val h = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rot = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                val dur = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
                intArrayOf(w, h, rot, dur)
            } finally {
                runCatching { mmr.release() }
            }
        }.getOrDefault(intArrayOf(0, 0, 0, 0))
        srcProbe[src.absolutePath] = r
        return r
    }

    /** 读取源视频的显示高度（已考虑旋转），失败返回 0 */
    fun sourceHeight(src: File): Int {
        val p = probe(src)
        val (w, h, rot) = Triple(p[0], p[1], p[2])
        return if (rot == 90 || rot == 270) w else h
    }

    fun obtain(src: File, height: Int): Job? {
        val c = ctx ?: return null
        cleanupExpired()
        val tier = when {
            height >= 1080 -> 1080
            height >= 720 -> 720
            else -> 480
        }
        // 不允许放大：请求高度超过源高度时按源高度转，避免同一源重复生成多份相同内容
        val srcH = sourceHeight(src)
        var h = if (srcH > 0 && srcH < tier) srcH else tier
        if (h % 2 == 1) h -= 1
        val key = src.absolutePath + "|" + h
        jobs[key]?.let {
            it.lastAccess = System.currentTimeMillis()
            return it
        }
        evictIfNeeded()
        val dir = File(c.cacheDir, "hls/" + Integer.toHexString(key.hashCode()))
        dir.mkdirs()
        dir.listFiles()?.forEach { it.delete() }
        val job = Job(src, h, dir)
        jobs[key] = job
        startWorker(job, 0)
        Logs.add("开始转码 ${src.name} → ${h}p")
        return job
    }

    /** 起一个从 index 段开始的转码任务，旧任务因 gen 变化自动退出 */
    @Synchronized
    private fun startWorker(job: Job, index: Int) {
        job.gen += 1
        job.nextIndex = index
        job.done = false
        Thread({
            HlsTranscoder(job, index, job.gen).run()
        }, "hls-${job.src.name}-${job.height}-$index").apply { isDaemon = true }.start()
    }

    /**
     * 跳转优先：要的分片离当前进度太远（或往回跳发现没有），就放弃当前这段线性转码，
     * 从目标分片所在的关键帧重新起转，不用等前面全部转完。
     * 关键：并发来的多个请求只登记目标，冷却时间内统一合并成一次切转，
     * 否则一次拖动会触发七八次重启，解码器反复初始化，什么都转不出来。
     */
    fun ensureFrom(job: Job, index: Int) {
        if (index < 0 || job.error != null) return
        if (File(job.dir, "seg$index.ts").exists()) return
        if (!job.done && index <= job.nextIndex + 1 && index >= job.nextIndex - 1) return
        job.pending = index
        maybeSwitch(job)
    }

    /** 冷却时间过后把登记的目标落成一次切转 */
    fun maybeSwitch(job: Job) {
        val now = System.currentTimeMillis()
        val target = job.pending
        if (target < 0) return
        if (now - job.lastSwitch < SWITCH_COOLDOWN_MS) return
        synchronized(job) {
            val t = job.pending
            if (t < 0) return
            job.pending = -1
            if (job.error != null) return
            if (File(job.dir, "seg$t.ts").exists()) return
            if (!job.done && t <= job.nextIndex + 1 && t >= job.nextIndex - 1) return
            job.lastSwitch = now
            Logs.add("跳转优先：从第 ${t + 1} 段起转")
            startWorker(job, t)
        }
    }

    fun touch(job: Job) {
        job.lastAccess = System.currentTimeMillis()
    }

    fun playlist(job: Job, rel: String): String {
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        sb.append("#EXT-X-VERSION:3\n")
        sb.append("#EXT-X-TARGETDURATION:4\n")
        sb.append("#EXT-X-MEDIA-SEQUENCE:0\n")
        // 声明成 VOD 并始终带 ENDLIST：否则 hls.js 把列表当成"直播"，
        // 一打开就从片尾附近找起，表现成一直转圈、不播已经转好的开头
        sb.append("#EXT-X-PLAYLIST-TYPE:VOD\n")
        // 按源片总时长一次列全分片，播放器进度条一开始就是原片长度；
        // 还没转出来的分片由 hls.ts 接口挂起等待
        val totalUs = probe(job.src)[3].toLong() * 1000
        val estimate = if (totalUs > 0) ((totalUs + SEG_US - 1) / SEG_US).toInt() else 0
        val count = if (estimate > 0) estimate else job.segments.size
        for (i in 0 until count) {
            val extinf = if (totalUs > 0 && i == count - 1) {
                val last = (totalUs - (count - 1) * SEG_US).coerceAtLeast(500_000L)
                String.format(java.util.Locale.US, "%.3f", last / 1_000_000.0)
            } else "4.000"
            sb.append("#EXTINF:").append(extinf).append(",\n")
            sb.append("hls.ts?path=").append(enc(rel))
                .append("&h=").append(job.height)
                .append("&n=").append(i).append('\n')
        }
        sb.append("#EXT-X-ENDLIST\n")
        return sb.toString()
    }

    fun segment(job: Job, index: Int): File? {
        if (index < 0) return null
        val f = File(job.dir, "seg$index.ts")
        return if (f.exists()) f else null
    }

    /** 等分片转出来，最长 waitMs；返回分片文件或 null */
    fun awaitSegment(job: Job, index: Int, waitMs: Long): File? {
        segment(job, index)?.let { return it }
        ensureFrom(job, index)
        val deadline = System.currentTimeMillis() + waitMs
        var rechecked = false
        while (System.currentTimeMillis() < deadline) {
            if (job.done || job.error != null) break
            touch(job)
            // 冷却期过了就把登记的跳转目标落下去，否则等在冷却里的请求没人推进
            maybeSwitch(job)
            runCatching { Thread.sleep(100) }
            segment(job, index)?.let { return it }
            // 转码任务已经越过这个分片（比如刚跳过）却没产出，再触发一次定向重转
            if (!rechecked && index < job.nextIndex - 1) {
                rechecked = true
                ensureFrom(job, index)
            }
        }
        return segment(job, index)
    }

    fun stopAll() {
        val c = ctx ?: return
        jobs.values.forEach { it.lastAccess = 0 }
        jobs.clear()
        runCatching { File(c.cacheDir, "hls").deleteRecursively() }
    }

    /** 已完成/失败且空闲超过 TTL 的任务整目录删除 */
    private fun cleanupExpired() {
        val now = System.currentTimeMillis()
        val expired = jobs.entries.filter {
            (it.value.done || it.value.error != null) && now - it.value.lastAccess > CACHE_TTL_MS
        }
        expired.forEach {
            runCatching { it.value.dir.deleteRecursively() }
            jobs.remove(it.key)
        }
    }

    private fun evictIfNeeded() {
        if (jobs.size < 6) return
        val old = jobs.entries
            .filter { it.value.done || it.value.error != null }
            .sortedBy { it.value.lastAccess }
            .take(3)
        old.forEach {
            runCatching { it.value.dir.deleteRecursively() }
            jobs.remove(it.key)
        }
    }

    private fun enc(s: String): String =
        try {
            URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        } catch (e: Exception) {
            s
        }
}