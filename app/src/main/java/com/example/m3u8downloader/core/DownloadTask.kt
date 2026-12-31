package com.example.m3u8downloader.core

/**
 * 单个下载任务的数据模型。
 * 贯穿下载的完整生命周期：排队 -> 下载分片 -> 合并 -> 完成/失败。
 */
data class DownloadTask(
    val id: Long,                        // 唯一任务 id（时间戳）
    val url: String,                     // m3u8 地址
    val fileName: String,                // 输出的 mp4 文件名
    val saveDir: String,                 // 保存目录
    var status: Status = Status.QUEUED,  // 当前状态
    var progress: Int = 0,               // 进度 0~100
    var speed: String = "0 KB/s",        // 当前速度展示文本
    var message: String = "等待中"        // 状态说明
) {
    enum class Status {
        QUEUED,       // 排队中
        DOWNLOADING,  // 正在下载分片
        MERGING,      // 正在合并 mp4
        SUCCESS,      // 完成
        FAILED        // 失败
    }
}

/**
 * 任务状态更新回调，UI 层用它刷新列表。
 */
interface TaskListener {
    fun onTaskUpdate(task: DownloadTask)
}