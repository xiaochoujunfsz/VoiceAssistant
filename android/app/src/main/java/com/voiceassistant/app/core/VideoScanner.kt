package com.voiceassistant.app.core

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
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
 * 安卓视频扫描器（MediaStore + 全目录/大屏 U 盘多路径双引擎）：
 * - 优先通过 MediaStore 扫描本机已索引视频（content:// URI）
 * - 同时扫描内部存储根目录、Movies/Download/DCIM、配置目录、StorageManager 存储卷及国产大屏常见 U 盘挂载点
 * - 支持精确文件名匹配与模糊关键词匹配，带深度与超时保护防止大屏卡顿
 */
object VideoScanner {
    private data class DirectoryListing(val modified: Long, val scannedAt: Long, val children: List<File>)
    private data class VideoListing(val roots: String, val refreshedAt: Long, val files: List<VideoItem>)
    private val directoryListings = LinkedHashMap<File, DirectoryListing>()
    @Volatile private var lastListing: VideoListing? = null
    @Volatile private var revision = 0L
    val indexedCount: Int get() = lastListing?.files?.size ?: 0

    fun invalidate() {
        synchronized(directoryListings) {
            revision++
            lastListing = null
            directoryListings.clear()
        }
    }

    private fun directoryEntries(directory: File): List<File> {
        val now = System.nanoTime()
        val modified = directory.lastModified()
        val cached = synchronized(directoryListings) { directoryListings[directory] }
        // 某些外接存储设备的目录时间戳不精确，定期重新读取。
        if (cached != null && cached.modified == modified && now - cached.scannedAt < 60_000_000_000) {
            return cached.children
        }
        val version = revision
        val listing = directory.listFiles()?.toList().orEmpty()
        synchronized(directoryListings) {
            if (version == revision) {
                if (directoryListings.size >= 4096) directoryListings.remove(directoryListings.keys.first())
                directoryListings[directory] = DirectoryListing(modified, now, listing)
            }
        }
        return listing
    }

    fun industryDirectories(root: File): List<File> =
        directoryEntries(root).filter { it.isDirectory && !it.name.startsWith(".") }

    private val videoExts = setOf("mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "m4v", "ts", "3gp", "rmvb", "mpg", "mpeg")
    private val skipDirs = setOf(
        "android", "dcim/.thumbnails", ".thumbnails", ".trash", "cache",
        "miui", "tencent", "baidu", "alipaysdk", "autonavi", "lost.dir", "system volume information"
    )

    fun scanDir(
        dir: File, maxDepth: Int = 3, maxFiles: Int = 2500, cancelled: () -> Boolean = { false }
    ): List<VideoItem> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val result = mutableListOf<VideoItem>()
        val deadline = System.nanoTime() + 3_000_000_000L
        var visited = 0

        val seen = HashSet<String>()
        fun walk(cur: File, depth: Int) {
            if (depth > maxDepth || visited >= maxFiles || Thread.currentThread().isInterrupted || cancelled() || System.nanoTime() > deadline) return
            if (!seen.add(runCatching { cur.canonicalPath }.getOrDefault(cur.absolutePath))) return
            val children = directoryEntries(cur)
            for (child in children) {
                if (visited >= maxFiles || Thread.currentThread().isInterrupted || cancelled() || System.nanoTime() > deadline) return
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
    fun scanMediaStore(context: Context, cancelled: () -> Boolean = { false }): List<VideoItem> {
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

                while (!cancelled() && !Thread.currentThread().isInterrupted && cursor.moveToNext()) {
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

    fun getSearchRoots(context: Context, config: AppConfig): List<File> {
        val roots = mutableListOf<File>()
        val seen = HashSet<String>()
        fun addIfValid(file: File?) {
            if (file == null || !file.exists() || !file.isDirectory) return
            val key = try {
                file.canonicalPath.lowercase()
            } catch (_: Exception) {
                file.absolutePath.lowercase()
            }
            if (seen.add(key)) roots.add(file)
        }

        // 1. 用户配置的视频总目录及各行业专属目录
        if (config.videoRootDir.isNotBlank()) addIfValid(File(config.videoRootDir))
        for (ind in config.industries) {
            if (ind.path.isNotBlank()) addIfValid(File(ind.path))
        }

        // 2. 系统常见媒体目录 + 内部存储根目录（展厅大屏常直接把视频文件夹放根目录）
        addIfValid(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES))
        addIfValid(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
        addIfValid(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM))
        addIfValid(Environment.getExternalStorageDirectory())

        // 3. 通过 Android StorageManager 获取所有挂载存储卷（含外接 U 盘 / TF 卡）
        try {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && sm != null) {
                sm.storageVolumes.forEach { vol ->
                    addIfValid(vol.directory)
                }
            }
        } catch (_: Exception) {
        }

        // 4. 兼容国产展厅大屏/电视盒常见 U 盘挂载目录（海信/MAXHUB/希沃/RK3588/晶晨等）
        val usbParents = listOf(
            "/storage",
            "/mnt/usb_storage",
            "/mnt/usb",
            "/mnt/usbhost",
            "/mnt/media_rw",
            "/mnt/external_sd",
            "/mnt/udisk",
            "/udisk"
        )
        for (basePath in usbParents) {
            val baseDir = File(basePath)
            if (!baseDir.exists() || !baseDir.isDirectory) continue
            val children = baseDir.listFiles()
            if (basePath == "/storage") {
                children?.forEach { vol ->
                    val n = vol.name.lowercase()
                    if (vol.isDirectory && n != "emulated" && n != "self") {
                        addIfValid(vol)
                    }
                }
            } else {
                addIfValid(baseDir)
                children?.forEach { sub ->
                    if (sub.isDirectory && !sub.name.startsWith(".")) {
                        addIfValid(sub)
                    }
                }
            }
        }

        return roots
    }

    fun scanAllVideos(context: Context, config: AppConfig, cancelled: () -> Boolean = { false }): List<VideoItem> {
        val key = (listOf(config.videoRootDir) + config.industries.map { it.path }).joinToString("\u0000")
        val version = revision
        val cache = lastListing
        if (cache != null && cache.roots == key && System.nanoTime() - cache.refreshedAt < 15_000_000_000) {
            return cache.files
        }
        val allVideos = mutableListOf<VideoItem>()
        val seenKeys = HashSet<String>()

        // 1. 优先加入 MediaStore 结果（带 content:// URI，权限最稳）
        for (v in scanMediaStore(context, cancelled)) {
            val pathKey = v.file?.absolutePath ?: v.uri.toString()
            if (seenKeys.add(pathKey)) {
                allVideos.add(v)
            }
        }

        // 2. 补充扫描本地目录与外接 U 盘（未被 MediaStore 索引到的文件）
        for (root in getSearchRoots(context, config)) {
            if (Thread.currentThread().isInterrupted || cancelled()) return allVideos
            val depth = if (root.absolutePath == Environment.getExternalStorageDirectory().absolutePath) 2 else 3
            for (v in scanDir(root, maxDepth = depth, cancelled = cancelled)) {
                val pathKey = v.file?.absolutePath ?: v.uri.toString()
                if (seenKeys.add(pathKey)) {
                    allVideos.add(v)
                }
            }
        }
        synchronized(directoryListings) {
            if (revision == version && !cancelled() && !Thread.currentThread().isInterrupted) lastListing = VideoListing(key, System.nanoTime(), allVideos)
        }
        return allVideos
    }

    fun searchByKeywords(
        context: Context, config: AppConfig, keywords: List<String>, cancelled: () -> Boolean = { false }
    ): List<VideoItem> {
        val cleanKws = keywords.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (cleanKws.isEmpty()) return emptyList()

        val allVideos = scanAllVideos(context, config, cancelled)
        if (cancelled()) return emptyList()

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
                if (kw.length < 2) continue
                val overlap = kw.toSet().intersect(stem.toSet()).size.toDouble() / maxOf(1, kw.length)
                if (overlap > best) best = overlap
            }
            if (best >= 0.6) best to v else null
        }.sortedByDescending { it.first }.map { it.second }

        return fuzzy
    }

    /**
     * 生成大屏视频扫描诊断报告，方便现场 10 秒排查路径与权限问题
     */
    fun buildDiagnostics(context: Context, config: AppConfig): String {
        val sb = StringBuilder()
        val hasAllFiles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
        sb.append("【权限状态】所有文件访问权限：")
            .append(if (hasAllFiles) "已开启 ✅" else "未开启 ❌（大屏读根目录/U盘必须开启）")
            .append("\n\n")

        val roots = getSearchRoots(context, config)
        sb.append("【已检测到的扫描目录 (${roots.size}个)】\n")
        for (r in roots) {
            val cnt = r.listFiles()?.size ?: -1
            val readable = if (cnt >= 0) "可读($cnt 项)" else "无权读取/空"
            sb.append("• ${r.absolutePath} [$readable]\n")
        }

        val videos = scanAllVideos(context, config)
        sb.append("\n【当前共扫描到视频：${videos.size} 个】\n")
        if (videos.isEmpty()) {
            sb.append("（未扫描到任何视频，请先点击下方“开启所有文件权限”，或检查视频是否在 U 盘/Movies/Download 目录中）")
        } else {
            videos.take(20).forEachIndexed { idx, v ->
                val loc = v.file?.absolutePath ?: v.uri.toString()
                sb.append("${idx + 1}. ${v.name}\n   $loc\n")
            }
            if (videos.size > 20) {
                sb.append("... 还有 ${videos.size - 20} 个视频未展开\n")
            }
        }
        return sb.toString()
    }
}
