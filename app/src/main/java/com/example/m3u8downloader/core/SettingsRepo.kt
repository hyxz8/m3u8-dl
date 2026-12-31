package com.example.m3u8downloader.core

import android.content.Context
import android.os.Environment

/**
 * 保存目录偏好管理，默认使用应用专属外部存储目录。
 */
object SettingsRepo {

    private const val PREFS = "settings"
    private const val KEY_SAVE_DIR = "save_dir"

    /** 默认保存目录（外部存储 /Android/data/<包名>/files/Download） */
    fun defaultDir(context: Context): String {
        val ext = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        return ext?.absolutePath ?: context.filesDir.absolutePath
    }

    fun getSaveDir(context: Context): String {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getString(KEY_SAVE_DIR, null) ?: defaultDir(context)
    }

    fun setSaveDir(context: Context, dir: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_SAVE_DIR, dir).apply()
    }
}