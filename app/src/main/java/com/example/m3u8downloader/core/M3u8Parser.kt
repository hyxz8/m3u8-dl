package com.example.m3u8downloader.core

import java.io.File

/**
 * m3u8 播放列表解析器。
 * 负责从 m3u8 文本中提取媒体分片（.ts 等）地址，并处理：
 * 1. 相对地址 -> 绝对地址
 * 2. 嵌套的 master playlist（指向多码率二级 m3u8）
 * 3. AES-128 加密分片的密钥信息
 */
object M3u8Parser {

    /** 解析结果 */
    data class Result(
        val segmentUrls: List<String>,          // 分片完整地址列表
        val keyUrl: String?,                    // AES 密钥地址（无加密则为 null）
        val keyIv: ByteArray?                   // 初始向量（无则为 null）
    )

    /**
     * 解析 m3u8 文本。推荐先传入整个文本，由本方法判断是否为 master playlist。
     */
    fun parse(content: String, baseUrl: String): Result {
        val lines = content.lines().map { it.trim() }

        // 找到第一个媒体分片类标签判断 master/slave
        val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF") }
        if (isMaster) {
            // master playlist：挑选码率最高的一条二级 m3u8
            val subUrl = pickBestVariant(lines, baseUrl)
            return Result(listOf(subUrl), null, null) // 由下载器二次拉取并递归解析
        }
        return parsePlaylist(lines, baseUrl)
    }

    /**
     * 解析普通媒体 playlist（包含分片列表）。
     */
    private fun parsePlaylist(lines: List<String>, baseUrl: String): Result {
        val segments = mutableListOf<String>()
        var keyUrl: String? = null
        var keyIv: ByteArray? = null
        var currentIv: ByteArray? = null

        // 上一个 KEY 的 uri，供后续分片沿用
        var lastKeyUri: String? = null

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-KEY") -> {
                    val uri = extractAttr(line, "URI")
                    if (uri != null) {
                        lastKeyUri = uri.let { resolveUrl(it, baseUrl) }
                        keyUrl = lastKeyUri
                    }
                    // 解析 IV（可能为十六进制字符串）
                    val iv = extractAttr(line, "IV")
                    keyIv = iv?.let { parseIv(it) }
                    currentIv = keyIv
                }
                line.isEmpty() || line.startsWith("#") -> {
                    // 空行或注释/其他标签，跳过
                }
                else -> {
                    // 分片地址
                    val abs = resolveUrl(line, baseUrl)
                    segments.add(abs)
                }
            }
        }
        return Result(segments, keyUrl, currentIv)
    }

    /**
     * master playlist 里选择最高码率的二级地址。
     * 码率从下一个 #EXT-X-BANDWIDTH 标签读取。
     */
    private fun pickBestVariant(lines: List<String>, baseUrl: String): String {
        var bestUrl: String? = null
        var bestBandwidth = 0L
        var pendingBandwidth = 0L

        for (line in lines) {
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pendingBandwidth = extractAttr(line, "BANDWIDTH")?.toLongOrNull() ?: 0L
            } else if (line.isNotEmpty() && !line.startsWith("#")) {
                // 紧跟 STREAM-INF 的 URI
                if (pendingBandwidth > bestBandwidth) {
                    bestBandwidth = pendingBandwidth
                    bestUrl = resolveUrl(line, baseUrl)
                }
                pendingBandwidth = 0L
            }
        }
        return bestUrl ?: resolveUrl(
            lines.firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: "",
            baseUrl
        )
    }

    /** 提取标签属性值，如 URI="xxx"、BANDWIDTH=123 */
    private fun extractAttr(line: String, attr: String): String? {
        val regex = Regex("$attr=\"([^\"]*)\"")
        return regex.find(line)?.groupValues?.getOrNull(1)
    }

    /** 相对地址转绝对地址（用 URI 标准解析，覆盖相对/.././等情形） */
    private fun resolveUrl(segment: String, baseUrl: String): String {
        return try {
            java.net.URI(baseUrl).resolve(segment).toString()
        } catch (e: Exception) {
            // 兜底：简单拼接
            if (segment.startsWith("http")) segment
            else baseUrl.substringBeforeLast('/') + "/" + segment
        }
    }

    /** 解析 IV 十六进制字符串（形如 0x... 或纯 hex） */
    private fun parseIv(iv: String): ByteArray {
        val hex = iv.removePrefix("0x").removePrefix("0X")
        val bytes = ByteArray(hex.length / 2)
        for (i in bytes.indices) {
            bytes[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return bytes
    }
}