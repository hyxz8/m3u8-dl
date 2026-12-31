package com.example.m3u8downloader.core

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.FFmpegSessionCompleteCallback
import com.arthenica.ffmpegkit.LogCallback
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.Statistics
import com.arthenica.ffmpegkit.StatisticsCallback
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay

/**
 * 下载管理器（ffmpeg 直连版）。
 *
 * 核心思路：不手动解析/下载分片，而是把一个真实的网络 m3u8 地址
 * 直接交给 ffmpeg-kit 处理。ffmpeg 内置完整的 HLS 支持，能自动：
 *   - 处理 master playlist（多码率）→ 自动选流
 *   - 处理相对路径 / 跨域分片
 *   - 处理 AES-128 / SAMPLE-AES 加密（自动拉 key、解密）
 *   - 处理 http/https 重定向与防盗链（配合 User-Agent / Referer）
 * 因此对形形色色的 m3u8 都通用，无需针对单一链接写逻辑。
 */
class DownloadManager(
    private val listener: TaskListener,
    private val concurrency: Int = 2
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val semaphore = Semaphore(concurrency)

    private val cancelFlags = mutableMapOf<Long, AtomicBoolean>()
    private val sessions = mutableMapOf<Long, FFmpegSession>()

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

        fun newId() = System.currentTimeMillis()
    }

    /** 提交任务，立即返回；下载在后台协程执行 */
    fun submit(url: String, fileName: String, saveDir: String): DownloadTask {
        val task = DownloadTask(newId(), url, fileName, saveDir)
        cancelFlags[task.id] = AtomicBoolean(false)
        listener.onTaskUpdate(task)

        scope.launch {
            semaphore.acquire()
            try {
                runTask(task)
            } finally {
                semaphore.release()
            }
        }
        return task
    }

    /** 取消任务（调用 ffmpeg 的 cancel 中断当前会话） */
    fun cancel(id: Long) {
        cancelFlags[id]?.set(true)
        sessions[id]?.let { FFmpegKit.cancel(it.sessionId) }
    }

    fun destroy() {
        cancelFlags.values.forEach { it.set(true) }
        sessions.values.forEach { FFmpegKit.cancel(it.sessionId) }
        scope.cancel()
    }

    /**
     * 单个任务流程：校验目录 → ffmpeg 直连下载 → 完成/失败。
     * 由 StatisticsCallback 回调解析进度。
     */
    private suspend fun runTask(task: DownloadTask) = withContext(Dispatchers.IO) {
        val cancel = cancelFlags[task.id] ?: return@withContext

        try {
            if (!ensureSaveDir(task.saveDir)) {
                fail(task, "保存目录不可用")
                return@withContext
            }

            update(task, DownloadTask.Status.DOWNLOADING, 0, "准备下载…")

            // 先请求一次 m3u8 估算总时长，用于进度百分比
            val totalSec = estimateDuration(task.url)

            val output = File(task.saveDir, task.fileName)

            val cmd = buildCommand(task.url, output.absolutePath)

            // 记录本次会话，供取消
            val session = FFmpegKit.executeAsync(
                cmd,
                // 完成回调
                object : FFmpegSessionCompleteCallback {
                    override fun apply(session: FFmpegSession) { /* 轮询 awaitSession 处理 */ }
                },
                // 日志回调（收集，供失败时展示）
                object : LogCallback {
                    override fun apply(log: com.arthenica.ffmpegkit.Log) { /* 可选 */ }
                },
                // 进度统计回调
                object : StatisticsCallback {
                    override fun apply(stats: Statistics) {
                        onProgress(task, stats, totalSec)
                    }
                }
            )
            sessions[task.id] = session

            // 同步等待完成（用轮询，因为 FFmpegSession 未暴露可挂起的 await；这里用 runBlocking 语义包裹）
            val rc = awaitSession(session, cancel)

            sessions.remove(task.id)

            if (cancel.get()) {
                fail(task, "已取消")
                return@withContext
            }

            if (!ReturnCode.isSuccess(rc)) {
                val log = session.output
                    ?.takeLast(1500)
                    ?: "无日志"
                fail(task, "下载失败（退出码 $rc）\n$log")
                return@withContext
            }

            // 校验输出存在且非空
            if (!output.exists() || output.length() == 0L) {
                fail(task, "下载失败：输出文件为空")
                return@withContext
            }

            update(task, DownloadTask.Status.SUCCESS, 100, "完成", "—")
        } catch (e: Exception) {
            fail(task, "出错: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 轮流等待 ffmpeg 会话结束（可被取消） */
    private suspend fun awaitSession(session: FFmpegSession, cancel: AtomicBoolean): ReturnCode {
        while (true) {
            val rc = session.returnCode
            if (rc != null) return rc
            if (cancel.get()) {
                FFmpegKit.cancel(session.sessionId)
            }
            delay(100)
        }
    }

    /** 组装 ffmpeg 命令：流复制到 mp4，加 faststart 使播放器秒开 */
    private fun buildCommand(url: String, output: String): String {
        val headers = "User-Agent: $USER_AGENT\r\nReferer: $url\r\n"
        // -y 覆盖；-c copy 不重新编码（快）；-bsf:a aac_adtstoasc 修复部分 AAC 音频头
        // -movflags +faststart 把 moov 移到文件头
        // -headers 注入 UA/Referer，适配普通防盗链源
        return listOf(
            "-y",
            "-headers", headers,
            "-i", url,
            "-c", "copy",
            "-bsf:a", "aac_adtstoasc",
            "-movflags", "+faststart",
            "-loglevel", "info",
            output
        ).joinToString(" ") { quoteArg(it) }
    }

    /** 解析 ffmpeg statistics 回调，换算进度与速度 */
    private fun onProgress(task: DownloadTask, stats: Statistics, totalSec: Double) {
        val timeMs = stats.time // 已处理时长，单位毫秒（double）
        val pct = if (totalSec > 0) {
            ((timeMs / 1000.0 / totalSec) * 100).toInt().coerceIn(0, 99)
        } else {
            0
        }
        val speedBits = stats.bitrate // 单位 bit/s（double）
        val speed = if (speedBits > 0) formatBitrate(speedBits.toLong()) else ""
        val msg = if (totalSec > 0) "$pct%" else "下载中"
        update(task, DownloadTask.Status.DOWNLOADING, pct, msg, speed)
    }

    /**
     * 估算视频总时长：请求 m3u8，累加 #EXTINF 时长。
     * master playlist 会递归取第一个/最优二级地址。
     * 失败返回 0（此时进度条显示为不确定）。
     */
    private fun estimateDuration(url: String): Double {
        return try {
            var currentUrl = url
            var depth = 0
            while (depth < 3) {
                depth++
                val text = fetchText(currentUrl)
                if (text.contains("#EXT-X-STREAM-INF")) {
                    // master：取第一条二级地址继续
                    val sub = text.lines()
                        .firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                        ?.let { java.net.URI(currentUrl).resolve(it).toString() }
                        ?: return 0.0
                    currentUrl = sub
                    continue
                }
                return sumDurations(text)
            }
            0.0
        } catch (e: Exception) {
            0.0
        }
    }

    /** 累加 m3u8 里所有 #EXTINF 的时长（秒） */
    private fun sumDurations(text: String): Double {
        var total = 0.0
        for (line in text.lines()) {
            val t = line.trim()
            if (t.startsWith("#EXTINF:")) {
                val num = t.substringAfter("#EXTINF:").substringBefore(",").toDoubleOrNull()
                if (num != null) total += num
            }
        }
        return total
    }

    /** GET 文本，带 UA/Referer */
    private fun fetchText(url: String): String {
        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 10000
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.setRequestProperty("Referer", url)
        conn.instanceFollowRedirects = true
        return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun formatBitrate(bitrate: Long): String {
        // bit/s -> 可读
        return when {
            bitrate >= 1024 * 1024 -> String.format("%.1f Mb/s", bitrate / 1024.0 / 1024.0)
            bitrate >= 1024 -> String.format("%.0f Kb/s", bitrate / 1024.0)
            else -> "$bitrate b/s"
        }
    }

    private fun quoteArg(arg: String): String {
        return if (arg.contains(" ")) "\"$arg\"" else arg
    }

    private fun ensureSaveDir(dir: String): Boolean {
        val f = File(dir)
        if (f.exists()) return f.isDirectory
        return f.mkdirs()
    }

    private fun update(task: DownloadTask, status: DownloadTask.Status, progress: Int, message: String, speed: String? = null) {
        task.status = status
        task.progress = progress
        task.message = message
        if (speed != null) task.speed = speed
        listener.onTaskUpdate(task)
    }

    private fun fail(task: DownloadTask, message: String) {
        task.status = DownloadTask.Status.FAILED
        task.message = message
        task.speed = "—"
        listener.onTaskUpdate(task)
    }
}