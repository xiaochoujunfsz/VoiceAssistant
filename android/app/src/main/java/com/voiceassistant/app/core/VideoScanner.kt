package com.voiceassistant.app.core

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.voiceassistant.app.model.AppConfig
import java.io.File

data class VideoItem(
    val name: String,
    val uri: Uri,
    val file: File?,
    val parentName: String,
    val lastModified: Long,
    val mimeType: String = "video/*"
) {
    val stemLower: String
        get() = name.substringBeforeLast('.').lowercase()
}

/**
 * 安卓视频扫描器（MediaStore + 文件系统双引擎）：
 * - 优先通过 MediaStore 扫描本机全部视频（自动拿到 content:// URI，兼容 Android 13/14 分区存储）
 * - 同时扫描自定义目录、Movies、Download 及外接 U 盘中的视频文件
 * - 支持精确文件名匹配与模糊关键词匹配，带深度与超时保护防止大屏卡顿
 */
object VideoScanner {
    private val videoExts = setOf("mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "m4v", "ts", "3gp", "rmvb", "mpg", "mpeg")
    private val skipDirs = setOf("android", "dcim/.thumbnails", ".thumbnails", ".trash", "cache")

    fun scanDir(dir: File, maxDepth: Int = 3, maxFiles: Int = 1500): List<VideoItem> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val result = mutableListOf<VideoItem>()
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
                    if (ext in videoExts) {
                        result.add(
                            VideoItem(
                                name = child.name,
                                uri = Uri.fromFile(child),
                                file = child,
                                parentName = child.parentFile?.name ?: "",
                                lastModified = child.lastModified()
                            )
                        )
                    }
                }
            }
        }

        walk(dir, 0)
        return result.sortedBy { it.name.lowercase() }
    }

    /**
     * 通过系统 MediaStore 查询所有已索引视频（Android 11+ 最稳定的视频读取方式）
     */
    fun scanMediaStore(context: Context): List<VideoItem> {
        val list = mutableListOf<VideoItem>()
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val projection = mutableListOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.MIME_TYPE,
            MediaStore.Video.Media.DATA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection.add(MediaStore.Video.Media.RELATIVE_PATH)
        }

        try {
            context.contentResolver.query(
                collection,
                projection.toTypedArray(),
                null,
                null,
                "${MediaStore.Video.Media.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val modCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.MIME_TYPE)
                val dataCol = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
                val relCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)
                } else -1

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: continue
                    val mod = cursor.getLong(modCol) * 1000L
                    val mime = cursor.getString(mimeCol) ?: "video/*"
                    val path = if (dataCol >= 0) cursor.getString(dataCol) else null
                    val rel = if (relCol >= 0) cursor.getString(relCol) else null
                    val file = if (!path.isNullOrBlank()) File(path) else null
                    val parent = file?.parentFile?.name
                        ?: rel?.trimEnd('/')?.substringAfterLast('/')
                        ?: ""
                    val uri = ContentUris.withAppendedId(collection, id)
                    list.add(
                        VideoItem(
                            name = name,
                            uri = uri,
                            file = file,
                            parentName = parent,
                            lastModified = mod,
                            mimeType = mime
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        return list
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
        addIfValid(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM))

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

    fun scanAllVideos(context: Context, config: AppConfig): List<VideoItem> {
        val allVideos = mutableListOf<VideoItem>()
        val seenKeys = HashSet<String>()

        // 1. 优先加入 MediaStore 结果（带 content:// URI，权限最稳）
        for (v in scanMediaStore(context)) {
            val key = (v.file?.absolutePath ?: v.name).lowercase()
            if (seenKeys.add(key)) {
                allVideos.add(v)
            }
        }

        // 2. 补充扫描本地目录与外接 U 盘（未被 MediaStore 索引到的文件）
        for (root in getSearchRoots(config)) {
            for (v in scanDir(root, maxDepth = 3)) {
                val key = (v.file?.absolutePath ?: v.name).lowercase()
                if (seenKeys.add(key)) {
                    allVideos.add(v)
                }
            }
        }
        return allVideos
    }

    fun searchByKeywords(context: Context, config: AppConfig, keywords: List<String>): List<VideoItem> {
        val cleanKws = keywords.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (cleanKws.isEmpty()) return emptyList()

        val allVideos = scanAllVideos(context, config)

        // 1. 文件名或父目录名包含关键词
        val exact = allVideos.filter { v ->
            val stem = v.stemLower
            val parent = v.parentName.lowercase()
            cleanKws.any { kw -> kw in stem || kw in parent }
        }
        if (exact.isNotEmpty()) return exact

        // 2. 模糊字面重合匹配（容忍个别语音识别错字）
        val fuzzy = allVideos.mapNotNull { v ->
            val stem = v.stemLower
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
