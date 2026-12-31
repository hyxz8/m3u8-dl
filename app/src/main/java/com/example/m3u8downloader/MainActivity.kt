package com.example.m3u8downloader

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.m3u8downloader.core.DownloadManager
import com.example.m3u8downloader.core.SettingsRepo
import com.example.m3u8downloader.ui.TaskAdapter

class MainActivity : AppCompatActivity() {

    private lateinit var etUrl: EditText
    private lateinit var btnDownload: Button
    private lateinit var btnSettings: ImageView
    private lateinit var rvTasks: RecyclerView

    private lateinit var adapter: TaskAdapter
    private lateinit var manager: DownloadManager

    // 应用内维护的任务列表，用于重建 adapter 数据
    private val taskList = mutableListOf<com.example.m3u8downloader.core.DownloadTask>()

    // 请求外部存储写权限（Android 6~9 需要）
    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Toast.makeText(this, "未授予存储权限，将保存到应用内部目录", Toast.LENGTH_SHORT).show()
            }
        }

    // 系统目录选择器（SAF，Android 11+ 无需权限直达公共目录）
    private val dirLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                val path = uriToPath(uri) ?: uri.toString()
                val finalPath = resolveWritablePath(uri)
                // 优先使用可写入的真实路径；拿不到则保留 uri 字符串（逻辑仍可写）
                SettingsRepo.setSaveDir(this, finalPath ?: path)
                Toast.makeText(this, "已设置保存目录", Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupRecycler()
        setupManager()
        setupListeners()
        pasteFromClipboard()

        // 需要写外部存储时动态请求
        maybeRequestStoragePermission()
    }

    private fun bindViews() {
        etUrl = findViewById(R.id.et_url)
        btnDownload = findViewById(R.id.btn_download)
        btnSettings = findViewById(R.id.btn_settings)
        rvTasks = findViewById(R.id.rv_tasks)
    }

    private fun setupRecycler() {
        adapter = TaskAdapter { id -> manager.cancel(id) }
        rvTasks.layoutManager = LinearLayoutManager(this)
        rvTasks.adapter = adapter
    }

    private fun setupManager() {
        manager = DownloadManager(object : com.example.m3u8downloader.core.TaskListener {
            override fun onTaskUpdate(task: com.example.m3u8downloader.core.DownloadTask) {
                runOnUiThread {
                    val idx = taskList.indexOfFirst { it.id == task.id }
                    if (idx >= 0) taskList[idx] = task else taskList.add(0, task)
                    adapter.upsert(task)
                }
            }
        })
    }

    private fun setupListeners() {
        btnDownload.setOnClickListener {
            val url = etUrl.text.toString().trim()
            if (!isValidM3u8(url)) {
                Toast.makeText(this, "请输入有效的 m3u8 链接", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val fileName = deriveFileName(url)
            val saveDir = SettingsRepo.getSaveDir(this)
            val task = manager.submit(url, fileName, saveDir)
            taskList.add(0, task)
            etUrl.setText("")
        }

        btnSettings.setOnClickListener { showSettingsDialog() }
    }

    private fun showSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val tvDir = view.findViewById<TextView>(R.id.tv_dir)
        val btnChoose = view.findViewById<Button>(R.id.btn_choose)
        val btnDefault = view.findViewById<Button>(R.id.btn_default)

        tvDir.text = SettingsRepo.getSaveDir(this)

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .create()

        btnChoose.setOnClickListener {
            dialog.dismiss()
            dirLauncher.launch(null)
        }
        btnDefault.setOnClickListener {
            val def = SettingsRepo.defaultDir(this)
            SettingsRepo.setSaveDir(this, def)
            tvDir.text = def
            Toast.makeText(this, "已恢复默认目录", Toast.LENGTH_SHORT).show()
        }

        dialog.show()
    }

    /**
     * 从剪贴板读取一个链接自动填入（若剪贴板是 m3u8 链接）。
     */
    private fun pasteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text != null && text.contains(".m3u8", ignoreCase = true)) {
            etUrl.setText(text.trim())
        }
    }

    private fun isValidM3u8(url: String): Boolean {
        return url.startsWith("http://") || url.startsWith("https://")
    }

    /**
     * 从链接里推导输出 mp4 文件名（含时间戳，避免同名覆盖）。
     */
    private fun deriveFileName(url: String): String {
        val raw = url.substringBefore('?').substringAfterLast('/')
        val base = raw.substringBeforeLast('.')
            .takeIf { it.isNotBlank() } ?: "video"
        val safeBase = base.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val ts = System.currentTimeMillis()
        return "${safeBase}_${ts}.mp4"
    }

    /**
     * ActivityResult 的 uri 转真实文件路径（尽力而为）。
     */
    private fun resolveWritablePath(uri: Uri): String? {
        val docId = DocumentsContract.getTreeDocumentId(uri) ?: return null
        // 处理主存储与 SD 卡两种前缀
        val paths = listOf(
            "primary:", "home:", "download:"
        )
        val id = paths.firstOrNull { docId.startsWith(it) }
            ?.let { docId.removePrefix(it) } ?: docId.substringAfter(':')

        val candidates = listOf(
            "${android.os.Environment.getExternalStorageDirectory().absolutePath}/$id",
            "/storage/emulated/0/$id"
        )
        candidates.forEach { c ->
            val f = java.io.File(c)
            if (f.exists()) return f.absolutePath
        }
        return null
    }

    private fun uriToPath(uri: Uri): String? {
        // 简化版：仅作展示兜底
        val last = uri.lastPathSegment ?: return null
        return "/storage/emulated/0/$last"
    }

    private fun maybeRequestStoragePermission() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(
                    this, Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    100
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        manager.destroy()
    }
}