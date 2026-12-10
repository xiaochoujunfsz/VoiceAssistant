package com.voiceassistant.app.core

import android.os.Environment
import com.voiceassistant.app.model.AppConfig
import java.io.File

/**
 * 安卓视频扫描器：
 * - 优先扫描行业专属目录
 * - 自动兜底扫描配置的视频总目录、系统 Movies、Download 及外接 U 盘中的视频文件
 * - 支持精确文件名匹配与模糊关键词匹配，带深度与超时保护防止大屏卡顿
 */
object VideoScanner {
    private val videoExts = setOf("mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "m4v", "ts", "3gp")
    private val skipDirs = setOf("android", "dcim/.thumbnails", ".thumbnails", ".trash", "cache")

    fun scanDir(dir: File, maxDepth: Int = 3, maxFiles: Int = 1500): List<File> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val result = mutableListOf<File>()
        val deadline = System.currentTimeMillis() + 2000L
        var visited = 0

        fun walk(cur: File, depth: Int) {
            if (depth > maxDepth || visited >= maxFiles || System.currentTimeMillis() > deadline) return
            val children = cur.listFiles() ?: return
            for (child in children) {
                if (visited >= maxFiles || System.currentTimeMillis() > deadline) return
                visited++
                val nameLower = child.name.lowercase()
                if (child.isDirectory) {
                    if (!nameLower.startsWith(".") && nameLower !in skipDirs) {
                        walk(child, depth + 1)
                    }
                } else if (child.isFile) {
                    val ext = child.extension.lowercase()
                    if (ext in videoExts) result.add(child)
                }
            }
        }

        walk(dir, 0)
        return result.sortedBy { it.name.lowercase() }
    }

    fun getSearchRoots(config: AppConfig): List<File> {
        val roots = mutableListOf<File>()
        val seen = HashSet<String>()
        fun addIfValid(file: File?) {
            if (file == null || !file.exists() || !file.isDirectory) return
            val key = file.absolutePath.lowercase()
            if (seen.add(key)) roots.add(file)
        }

        if (config.videoRootDir.isNotBlank()) addIfValid(File(config.videoRootDir))
        addIfValid(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES))
        addIfValid(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))

        // 自动检测外接 U 盘 / SD 卡（常见于安卓展厅大屏）
        val storageDir = File("/storage")
        storageDir.listFiles()?.forEach { vol ->
            val n = vol.name.lowercase()
            if (vol.isDirectory && n != "emulated" && n != "self") {
                addIfValid(vol)
            }
        }
        return roots
    }

    fun searchByKeywords(config: AppConfig, keywords: List<String>): List<File> {
        val cleanKws = keywords.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (cleanKws.isEmpty()) return emptyList()

        val allVideos = mutableListOf<File>()
        val seenPaths = HashSet<String>()
        for (root in getSearchRoots(config)) {
            for (v in scanDir(root, maxDepth = 3)) {
                if (seenPaths.add(v.absolutePath.lowercase())) {
                    allVideos.add(v)
                }
            }
        }

        // 1. 文件名或父目录名包含关键词
        val exact = allVideos.filter { v ->
            val stem = v.nameWithoutExtension.lowercase()
            val parent = v.parentFile?.name?.lowercase() ?: ""
            cleanKws.any { kw -> kw in stem || kw in parent }
        }
        if (exact.isNotEmpty()) return exact

        // 2. 模糊字面重合匹配（容忍个别语音识别错字）
        val fuzzy = allVideos.mapNotNull { v ->
            val stem = v.nameWithoutExtension.lowercase()
            var best = 0.0
            for (kw in cleanKws) {
                val overlap = kw.toSet().intersect(stem.toSet()).size.toDouble() / maxOf(1, kw.length)
                if (overlap > best) best = overlap
            }
            if (best >= 0.6) best to v else null
        }.sortedByDescending { it.first }.map { it.second }

        return fuzzy
    }
}
