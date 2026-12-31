package com.example.m3u8downloader.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.example.m3u8downloader.R
import com.example.m3u8downloader.core.DownloadTask

/**
 * 下载列表适配器。按任务 id 精准更新对应 item，避免整表刷新闪烁。
 */
class TaskAdapter(
    private val onCancel: (Long) -> Unit
) : RecyclerView.Adapter<TaskAdapter.VH>() {

    private val items = mutableListOf<DownloadTask>()

    fun submit(newList: List<DownloadTask>) {
        items.clear()
        items.addAll(newList)
        notifyDataSetChanged()
    }

    fun upsert(task: DownloadTask) {
        val idx = items.indexOfFirst { it.id == task.id }
        if (idx >= 0) {
            items[idx] = task
            notifyItemChanged(idx)
        } else {
            items.add(0, task)
            notifyItemInserted(0)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_task, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position], onCancel)
    }

    override fun getItemCount(): Int = items.size

    class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val name: TextView = itemView.findViewById(R.id.tv_name)
        private val status: TextView = itemView.findViewById(R.id.tv_status)
        private val progress: ProgressBar = itemView.findViewById(R.id.progress)
        private val btnCancel: TextView = itemView.findViewById(R.id.btn_cancel)

        fun bind(task: DownloadTask, onCancel: (Long) -> Unit) {
            name.text = task.fileName
            status.text = buildStatus(task)
            progress.progress = task.progress

            val running = task.status == DownloadTask.Status.QUEUED ||
                    task.status == DownloadTask.Status.DOWNLOADING ||
                    task.status == DownloadTask.Status.MERGING
            btnCancel.visibility = if (running) View.VISIBLE else View.GONE
            btnCancel.setOnClickListener { onCancel(task.id) }
        }

        private fun buildStatus(task: DownloadTask): String {
            val base = when (task.status) {
                DownloadTask.Status.QUEUED -> "排队中"
                DownloadTask.Status.DOWNLOADING -> "${task.progress}% · ${task.message} · ${task.speed}"
                DownloadTask.Status.MERGING -> task.message
                DownloadTask.Status.SUCCESS -> "✓ 完成"
                DownloadTask.Status.FAILED -> "✕ ${task.message}"
            }
            return base
        }
    }
}