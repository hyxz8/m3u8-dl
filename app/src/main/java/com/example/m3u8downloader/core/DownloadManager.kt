package com.example.m3u8downloader.core

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 下载管理器：负责多任务队列调度与单一任务的实际下载流程。
 * 使用协程 + 轻量级信号量实现同时下载多个链接（默认并发 2），
 * 每个任务内部：拉取 m3u8 -> 下载全部分片 -> 调 ffmpeg 合并 mp4。
 */
class DownloadManager(
    private val listener: TaskListener,
    private val concurrency: Int = 2
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val semaphore = Semaphore(concurrency)

    // 任务注册表，供取消查询等使用
    private val tasks = mutableMapOf<Long, DownloadTask>()
    private val cancelFlags = mutableMapOf<Long, AtomicBoolean>()

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

        /** 生成新任务 id */
        fun newId() = System.currentTimeMillis()
    }

    /**
     * 提交一个下载任务，立即返回。真正的下载在后台协程里执行。
     */
    fun submit(url: String, fileName: String, saveDir: String): DownloadTask {
        val task = DownloadTask(newId(), url, fileName, saveDir)
        tasks[task.id] = task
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

    /** 取消指定任务（尽力而为：停止后续分片与合并） */
    fun cancel(id: Long) {
        cancelFlags[id]?.set(true)
    }

    /** 释放全部资源 */
    fun destroy() {
        cancelFlags.values.forEach { it.set(true) }
        scope.cancel()
    }

    /**
     * 单个任务的完整流程。
     */
    private suspend fun runTask(task: DownloadTask) = withContext(Dispatchers.IO) {
        val cancel = cancelFlags[task.id] ?: return@withContext
        val workDir = File(task.saveDir, ".tmp_${task.id}")
        try {
            // 1. 校验保存目录
            if (!ensureSaveDir(task.saveDir)) {
                fail(task, "保存目录不可用")
                return@withContext
            }

            update(task, DownloadTask.Status.DOWNLOADING, 0, "解析 m3u8…")

            // 2. 拉取并解析 m3u8（含 master 递归）
            val segments = try {
                fetchAndResolveSegments(task.url, workDir, cancel)
            } catch (e: Exception) {
                fail(task, "拉取播放列表失败: ${buildErrorMessage(e)}")
                cleanup(workDir)
                return@withContext
            }
            if (cancel.get()) {
                fail(task, "已取消")
                return@withContext
            }
            if (segments.isEmpty()) {
                fail(task, "解析不到有效的视频分片")
                return@withContext
            }

            // 3. 逐个下载分片
            val total = segments.size
            var downloadedBytes = 0L
            val startTime = System.currentTimeMillis()

            val localSegments = mutableListOf<String>()
            for ((index, url) in segments.withIndex()) {
                if (cancel.get()) {
                    fail(task, "已取消")
                    return@withContext
                }
                val outFile = File(workDir, "seg_${index.toString().padStart(5, '0')}.ts")
                val bytes = try {
                    downloadSegment(url, outFile, task.url)
                } catch (e: Exception) {
                    fail(task, "下载分片 ${index + 1}/$total 失败: ${buildErrorMessage(e)}")
                    cleanup(workDir)
                    return@withContext
                }
                downloadedBytes += bytes

                val pct = ((index + 1) * 100 / total).coerceAtMost(100)
                val elapsed = (System.currentTimeMillis() - startTime).coerceAtLeast(1)
                val speed = formatSpeed(downloadedBytes, elapsed)
                update(task, DownloadTask.Status.DOWNLOADING, pct, "已下载 ${index + 1}/$total", speed)

                localSegments.add(outFile.absolutePath)
            }

            // 4. ffmpeg 合并
            if (cancel.get()) {
                fail(task, "已取消")
                return@withContext
            }
            update(task, DownloadTask.Status.MERGING, 99, "合并 mp4…")

            val output = File(task.saveDir, task.fileName)
            val merged = mergeToMp4(localSegments, output.absolutePath)
            if (!merged) {
                fail(task, "合并失败")
                return@withContext
            }

            update(task, DownloadTask.Status.SUCCESS, 100, "完成", "—")
            cleanup(workDir)

        } catch (e: Exception) {
            val reason = buildErrorMessage(e)
            fail(task, "出错: $reason")
            cleanup(workDir)
        }
    }

    /**
     * 拉取 m3u8 文本；若是 master playlist 则递归选最优二级地址再解析。
     * @return 最终的分片完整地址列表
     */
    private fun fetchAndResolveSegments(
        url: String,
        workDir: File,
        cancel: AtomicBoolean
    ): List<String> {
        var currentUrl = url
        var depth = 0
        while (depth < 3) { // 最多往下追两级，防空指针/循环
            depth++
            val text = fetchText(currentUrl, url)
            if (cancel.get()) return emptyList()
            val parsed = M3u8Parser.parse(text, currentUrl)
            if (parsed.segmentUrls.isNotEmpty() &&
                parsed.keyUrl == null &&
                parsed.segmentUrls.size == 1 &&
                parsed.segmentUrls[0].endsWith(".m3u8")
            ) {
                // 是 master 选中的二级 m3u8，继续解析
                currentUrl = parsed.segmentUrls[0]
                continue
            }
            return parsed.segmentUrls
        }
        return emptyList()
    }

    /** GET 请求并返回文本，带常见浏览器 headers */
    private fun fetchText(url: String, referer: String): String {
        val conn = open(url, referer)
        return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    /** 下载单个分片到本地文件，返回已下载字节数 */
    private fun downloadSegment(url: String, outFile: File, referer: String): Long {
        val conn = open(url, referer)
        var bytes = 0L
        conn.inputStream.use { input ->
            outFile.outputStream().use { output ->
                val buf = ByteArray(64 * 1024)
                var n = input.read(buf)
                while (n != -1) {
                    output.write(buf, 0, n)
                    bytes += n
                    n = input.read(buf)
                }
            }
        }
        return bytes
    }

    /** 建立带 UA 与超时的连接 */
    private fun open(url: String, referer: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.setRequestProperty("Accept", "*/*")
        conn.setRequestProperty("Referer", referer)
        conn.setRequestProperty("Origin", originOf(referer))
        conn.instanceFollowRedirects = true
        // 检查状态码，非 2xx 直接抛出明确异常，避免后续 inputStream 抛空信息异常
        val code = conn.responseCode
        if (code !in 200..299) {
            throw java.io.IOException("HTTP $code ${conn.responseMessage}")
        }
        return conn
    }

    /** 从 url 提取 origin（协议 + 主机），用于 Origin 头 */
    private fun originOf(url: String): String {
        return try {
            val u = URL(url)
            "${u.protocol}://${u.host}" + (if (u.port != -1) ":${u.port}" else "")
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * 用 ffmpeg 将本地 ts 分片合并为 mp4。
     * 通过生成 concat 文件列表避免命令行超长。
     */
    private fun mergeToMp4(segments: List<String>, output: String): Boolean {
        if (segments.isEmpty()) return false
        if (segments.size == 1) {
            // 只有一个分片且可能是 mp4 时，直接改名即可；否则仍需转封装
            val f = File(segments[0])
            return f.renameTo(File(output)) || runFfmpeg(listOf("-i", segments[0], "-c", "copy", output))
        }

        val concatFile = File(segments[0]).parentFile?.let { File(it, "concat.txt") } ?: return false
        concatFile.writeText(
            segments.joinToString("\n") { "file '${it.replace("'", "'\\''")}'" }
        )
        val ok = runFfmpeg(
            listOf(
                "-f", "concat", "-safe", "0",
                "-i", concatFile.absolutePath,
                "-c", "copy",
                "-movflags", "+faststart",
                output
            )
        )
        concatFile.delete()
        return ok
    }

    /**
     * 同步执行 ffmpeg 命令。使用 -y 避免交互卡死。
     */
    private fun runFfmpeg(args: List<String>): Boolean {
        return try {
            // ffmpeg-kit 的 execute 接收完整命令字符串（不是参数数组）
            val fullArgs = listOf("-y", "-loglevel", "error") + args
            val cmd = fullArgs.joinToString(" ") { quoteArg(it) }
            val rc = com.arthenica.ffmpegkit.FFmpegKit.execute(cmd)
            rc.returnCode.value == com.arthenica.ffmpegkit.ReturnCode.SUCCESS
        } catch (e: Throwable) {
            false
        }
    }

    /** 命令行参数加引号，防含空格路径被拆开 */
    private fun quoteArg(arg: String): String {
        return if (arg.contains(" ")) "\"$arg\"" else arg
    }

    private fun ensureSaveDir(dir: String): Boolean {
        val f = File(dir)
        if (f.exists()) return f.isDirectory
        return f.mkdirs()
    }

    private fun cleanup(workDir: File) {
        try {
            workDir.deleteRecursively()
        } catch (_: Exception) {
        }
    }

    /** 拼装人类可读的错误信息，覆盖 message 为 null 的 IO 异常 */
    private fun buildErrorMessage(e: Exception): String {
        return when (e) {
            is java.io.FileNotFoundException -> "找不到文件或地址无效（404）"
            is java.net.SocketTimeoutException -> "连接超时"
            is java.net.UnknownHostException -> "域名解析失败，请检查网络"
            is java.net.ConnectException -> "连接被拒绝"
            is java.net.SocketException -> "网络连接中断: ${e.message ?: "未知"}"
            else -> e.message ?: e.javaClass.simpleName
        }
    }

    private fun formatSpeed(bytes: Long, elapsedMs: Long): String {
        val perSec = bytes.toDouble() / (elapsedMs / 1000.0)
        return when {
            perSec >= 1024 * 1024 -> String.format("%.2f MB/s", perSec / 1024 / 1024)
            perSec >= 1024 -> String.format("%.0f KB/s", perSec / 1024)
            else -> String.format("%.0f B/s", perSec)
        }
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