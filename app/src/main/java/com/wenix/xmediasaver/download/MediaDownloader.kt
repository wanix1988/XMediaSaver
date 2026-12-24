package com.wenix.xmediasaver.download

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.wenix.xmediasaver.resolver.ArticleData
import com.wenix.xmediasaver.resolver.MediaItem
import com.wenix.xmediasaver.resolver.MediaKind
import com.wenix.xmediasaver.resolver.TweetData
import com.wenix.xmediasaver.resolver.TweetResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.File
import java.io.OutputStream
import kotlin.coroutines.coroutineContext

/**
 * 媒体下载器：视频存到 Movies/XMediaSaver，图片存到 Pictures/XMediaSaver。
 * API 29+ 走 MediaStore（免存储权限、相册直接可见）；
 * API 26-28 兜底写应用外部私有目录 + MediaScanner 收录。
 */
class MediaDownloader(
    private val context: Context,
    private val client: OkHttpClient,
) {

    data class SavedFile(
        val displayName: String,
        val uriString: String,
        val mimeType: String,
        val kind: MediaKind,
        val sizeBytes: Long,
        val alreadyExisted: Boolean,
    )

    data class Progress(
        val finishedFiles: Int,
        val totalFiles: Int,
        val bytesDone: Long,
        val bytesTotal: Long?, // null 表示总大小未知
    )

    suspend fun downloadAll(
        tweet: TweetData,
        onProgress: (Progress) -> Unit,
    ): List<SavedFile> = withContext(Dispatchers.IO) {
        val saved = mutableListOf<SavedFile>()
        val lengths = HashMap<Int, Long>()
        val total = tweet.media.size
        fun totalOrNull(): Long? = if (lengths.size == total) lengths.values.sum() else null

        tweet.media.forEachIndexed { index, item ->
            val base = saved.sumOf { it.sizeBytes }
            val file = downloadItem(tweet, index, item) { copied, length ->
                length?.let { lengths[index] = it }
                onProgress(Progress(saved.size, total, base + copied, totalOrNull()))
            }
            saved += file
            onProgress(Progress(saved.size, total, base + file.sizeBytes, totalOrNull()))
        }
        saved.toList()
    }

    /** 纯文本推文（无媒体）也能走存档流程 */
    suspend fun downloadMediaOrEmpty(tweet: TweetData, onProgress: (Progress) -> Unit): List<SavedFile> =
        if (tweet.media.isEmpty()) emptyList() else downloadAll(tweet, onProgress)

    private suspend fun downloadItem(
        tweet: TweetData,
        index: Int,
        item: MediaItem,
        onCopy: (bytesCopied: Long, contentLength: Long?) -> Unit,
    ): SavedFile {
        val request = Request.Builder()
            .url(item.url)
            .header("User-Agent", TweetResolver.BROWSER_UA)
            .header("Referer", "https://x.com/")
            .build()
        val response = client.newCall(request).execute()
        try {
            if (!response.isSuccessful) error("下载失败：HTTP ${response.code}")
            val body = response.body ?: error("下载失败：空响应")
            val mime = normalizeMime(response.header("Content-Type"), item.url)
            val gifSource = item.kind == MediaKind.GIF
                && (mime == "image/gif" || item.url.substringBefore('?').endsWith(".gif", ignoreCase = true))
            val finalMime = if (item.kind == MediaKind.GIF && !gifSource) "image/gif" else mime
            val ext = if (item.kind == MediaKind.GIF) "gif" else extensionFor(mime, item.url)
            val displayName = buildDisplayName(tweet, index, ext)
            val isImage = item.kind == MediaKind.PHOTO || item.kind == MediaKind.GIF
            val isVideo = !isImage

            // 同名文件已存在：跳过重复下载，直接复用
            findExisting(item, displayName, finalMime)?.let { existing ->
                onCopy(existing.sizeBytes, existing.sizeBytes)
                return existing
            }

            val length = body.contentLength().takeIf { it > 0 }

            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val wantsGifTranscode = item.kind == MediaKind.GIF && !gifSource
                // 先把 MP4 下载到临时文件（转码源，或转码失败时的降级产物）
                val mp4File = if (wantsGifTranscode) downloadToTemp(body, length, onCopy) else null
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                        put(MediaStore.MediaColumns.MIME_TYPE, finalMime)
                        put(
                            MediaStore.MediaColumns.RELATIVE_PATH,
                            if (isVideo) RELATIVE_VIDEO_PATH else RELATIVE_IMAGE_PATH,
                        )
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val collection = if (isVideo) {
                        MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    } else {
                        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    }
                    val uri = resolver.insert(collection, values)
                        ?: error("无法创建媒体文件（存储空间不足？）")
                    try {
                        resolver.openOutputStream(uri, "w")?.use { out ->
                            if (mp4File != null) {
                                encodeGif(mp4File, out)
                            } else {
                                copyWithProgress(body, out, length, onCopy)
                            }
                        } ?: error("无法打开输出流")
                        values.clear()
                        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                        resolver.update(uri, values, null, null)
                    } catch (e: Exception) {
                        runCatching { resolver.delete(uri, null, null) }
                        throw e
                    }
                    SavedFile(displayName, uri.toString(), finalMime, item.kind, querySize(uri), false)
                } catch (e: Exception) {
                    if (mp4File != null) {
                        // GIF 转码失败：降级保存原始 MP4，保证用户拿到可播放的动图
                        android.util.Log.w("XMediaResolver", "GIF 转码失败，降级保存 MP4", e)
                        saveFallbackMp4(displayName, mp4File, item)
                    } else {
                        throw e
                    }
                } finally {
                    mp4File?.delete()
                }
            } else {
                // API 26-28：应用外部私有目录 + MediaScanner 收录
                val dirType = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
                val parent = File(context.getExternalFilesDir(dirType), "XMediaSaver")
                parent.mkdirs()
                val wantsGifTranscode = item.kind == MediaKind.GIF && !gifSource
                val mp4File = if (wantsGifTranscode) downloadToTemp(body, length, onCopy) else null
                val target = File(parent, displayName)
                try {
                    target.outputStream().use { out ->
                        if (mp4File != null) {
                            encodeGif(mp4File, out)
                        } else {
                            copyWithProgress(body, out, length, onCopy)
                        }
                    }
                } catch (e: Exception) {
                    target.delete()
                    if (mp4File != null) {
                        android.util.Log.w("XMediaResolver", "GIF 转码失败，降级保存 MP4", e)
                        return saveFallbackMp4Legacy(displayName, mp4File, item)
                    }
                    throw e
                } finally {
                    mp4File?.delete()
                }
                MediaScannerConnection.scanFile(
                    context, arrayOf(target.absolutePath), arrayOf(finalMime), null,
                )
                SavedFile(
                    displayName, Uri.fromFile(target).toString(), finalMime, item.kind, target.length(), false,
                )
            }
        } finally {
            response.close()
        }
    }

    private suspend fun copyWithProgress(
        body: ResponseBody,
        out: OutputStream,
        length: Long?,
        onCopy: (Long, Long?) -> Unit,
    ) {
        val input = body.byteStream()
        val buffer = ByteArray(BUFFER_SIZE)
        var copied = 0L
        while (true) {
            coroutineContext.ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
            copied += read
            onCopy(copied, length)
        }
        out.flush()
        if (length != null && copied != length) {
            error("下载不完整：预期 $length 字节，实际 $copied 字节")
        }
    }

    private suspend fun downloadToTemp(
        body: ResponseBody,
        length: Long?,
        onCopy: (Long, Long?) -> Unit,
    ): File {
        val mp4 = File.createTempFile("xmedia_gif_", ".mp4", context.cacheDir)
        try {
            mp4.outputStream().use { out -> copyWithProgress(body, out, length, onCopy) }
        } catch (e: Exception) {
            mp4.delete()
            throw e
        }
        return mp4
    }

    /** GIF 转码失败后的降级：把临时 MP4 保存为普通视频（API 29+，MediaStore） */
    private fun saveFallbackMp4(gifDisplayName: String, mp4: File, item: MediaItem): SavedFile {
        val videoName = gifDisplayName.removeSuffix(".gif") + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, videoName)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_VIDEO_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: error("降级保存 MP4 失败")
        try {
            resolver.openOutputStream(uri, "w")?.use { out ->
                mp4.inputStream().use { it.copyTo(out) }
            } ?: error("无法打开输出流")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return SavedFile(videoName, uri.toString(), "video/mp4", item.kind, querySize(uri), false)
    }

    /** 同上，API 26-28 兜底路径 */
    private fun saveFallbackMp4Legacy(gifDisplayName: String, mp4: File, item: MediaItem): SavedFile {
        val videoName = gifDisplayName.removeSuffix(".gif") + ".mp4"
        val parent = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "XMediaSaver")
        parent.mkdirs()
        val target = File(parent, videoName)
        mp4.inputStream().use { input -> target.outputStream().use { input.copyTo(it) } }
        MediaScannerConnection.scanFile(
            context, arrayOf(target.absolutePath), arrayOf("video/mp4"), null,
        )
        return SavedFile(
            videoName, Uri.fromFile(target).toString(), "video/mp4", item.kind, target.length(), false,
        )
    }

    private suspend fun encodeGif(mp4: File, out: OutputStream) = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            // 路径式 setDataSource 在部分机型（如 vivo）上对应用私有目录文件
            // 会静默解析失败（所有 extractMetadata/getFrameAtTime 返回 null），
            // 文件描述符方式更可靠，先试 fd 再退回路径。
            try {
                mp4.inputStream().use { fis ->
                    retriever.setDataSource(fis.fd)
                }
            } catch (e: Exception) {
                android.util.Log.w("XMediaResolver", "setDataSource(fd) failed, fallback to path", e)
                retriever.setDataSource(mp4.absolutePath)
            }
            val durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION,
            )?.toLongOrNull() ?: 0L
            val durationUs = durationMs * 1000L
            val width = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH,
            )?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT,
            )?.toIntOrNull() ?: 0
            android.util.Log.d(
                "XMediaResolver",
                "encodeGif: file=${mp4.name} size=${mp4.length()} durMs=$durationMs " +
                    "w=$width h=$height",
            )
            if (durationUs <= 0L || width <= 0 || height <= 0) {
                // 元数据提取失败的兜底：逐帧拉取并用首帧尺寸
                val probe = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (probe != null && probe.width > 0 && probe.height > 0) {
                    encodeGifFromFrames(retriever, out, widthHint = 0, heightHint = 0)
                    return@withContext
                }
                probe?.recycle()
                error("无法解码 GIF 动图视频（时长=${durationMs}ms 宽=${width} 高=${height}）")
            }

            val scale = minOf(1.0, 480.0 / maxOf(width, height).toDouble())
            val targetFrameCount = minOf(150, maxOf(1, ((durationUs / 1000L) / 100L).toInt()))
            val intervalUs = durationUs / targetFrameCount
            val delayMs = maxOf(20, ((intervalUs / 1000L)).toInt())
            val scaledWidth = maxOf(1, (width * scale).toInt())
            val scaledHeight = maxOf(1, (height * scale).toInt())
            val encoder = GifWriter(out)
            encoder.start(scaledWidth, scaledHeight)
            var frameCount = 0

            repeat(targetFrameCount) { index ->
                coroutineContext.ensureActive()
                val frame = retriever.getFrameAtTime(
                    index * intervalUs,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                ) ?: return@repeat
                val scaled = if (scaledWidth == width && scaledHeight == height) {
                    frame
                } else {
                    android.graphics.Bitmap.createScaledBitmap(frame, scaledWidth, scaledHeight, true)
                        .also { if (it !== frame) frame.recycle() }
                }
                encoder.addFrame(scaled, delayMs)
                frameCount++
                if (scaled !== frame) scaled.recycle()
                else frame.recycle()
            }
            if (frameCount == 0) error("GIF 动图没有可编码的视频帧")
            encoder.finish()
        } finally {
            retriever.release()
        }
    }

    /**
     * 元数据缺失时的兜底路径：拉取一个「同步帧窗口」的帧序列，
     * 没有可用帧时回退为单帧 GIF（静态图）。
     */
    private fun encodeGifFromFrames(
        retriever: MediaMetadataRetriever,
        out: OutputStream,
        @Suppress("UNUSED_PARAMETER") widthHint: Int,
        @Suppress("UNUSED_PARAMETER") heightHint: Int,
    ) {
        val probe = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?: throw IllegalStateException("GIF 动图没有可解码的视频帧")
        val width = probe.width
        val height = probe.height
        val scale = minOf(1.0, 480.0 / maxOf(width, height).toDouble())
        val scaledWidth = maxOf(1, (width * scale).toInt())
        val scaledHeight = maxOf(1, (height * scale).toInt())
        val encoder = GifWriter(out)
        encoder.start(scaledWidth, scaledHeight)

        var frameCount = 0
        // 没有时长信息：按 100ms 间隔尝试拉帧，最多 3 秒内容量
        var timeUs = 0L
        while (timeUs <= 3_000_000L) {
            val frame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
            if (frame == null) break
            val scaled = if (scaledWidth == width && scaledHeight == height) {
                frame
            } else {
                android.graphics.Bitmap.createScaledBitmap(frame, scaledWidth, scaledHeight, true)
                    .also { if (it !== frame) frame.recycle() }
            }
            encoder.addFrame(scaled, 100)
            frameCount++
            if (scaled !== frame) scaled.recycle() else frame.recycle()
            timeUs += 100_000L
        }
        if (frameCount == 0) {
            // 连 OPTION_CLOSEST 都拉不出后续帧：至少把首帧写成单帧 GIF
            val scaledProbe = if (scaledWidth == width && scaledHeight == height) {
                probe
            } else {
                android.graphics.Bitmap.createScaledBitmap(probe, scaledWidth, scaledHeight, true)
                    .also { if (it !== probe) probe.recycle() }
            }
            encoder.addFrame(scaledProbe, 100)
            frameCount = 1
            if (scaledProbe !== probe) scaledProbe.recycle() else probe.recycle()
        } else {
            probe.recycle()
        }
        android.util.Log.d("XMediaResolver", "encodeGifFromFrames: $frameCount frames ${width}x$height")
        encoder.finish()
    }

    private fun findExisting(
        item: MediaItem,
        displayName: String,
        mime: String,
    ): SavedFile? {
        val isImage = item.kind == MediaKind.PHOTO || item.kind == MediaKind.GIF
        val isVideo = !isImage
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = if (isVideo) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(displayName),
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val uri = ContentUris.withAppendedId(collection, cursor.getLong(0))
                    SavedFile(displayName, uri.toString(), mime, item.kind, querySize(uri), true)
                } else null
            }
        } else {
            val dirType = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
            val target = File(File(context.getExternalFilesDir(dirType), "XMediaSaver"), displayName)
            if (target.exists()) {
                SavedFile(displayName, Uri.fromFile(target).toString(), mime, item.kind, target.length(), true)
            } else null
        }
    }

    private fun querySize(uri: Uri): Long =
        context.contentResolver
            .query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            ?: 0L

    private fun buildDisplayName(tweet: TweetData, index: Int, ext: String): String {
        val handle = tweet.authorHandle.filter { it.isLetterOrDigit() || it == '_' }.take(24).ifEmpty { "user" }
        val title = titleFromText(tweet.text)
        return "${title}_${handle}_${tweet.id}_${index + 1}.$ext"
    }

    private fun normalizeMime(contentType: String?, url: String): String {
        val raw = contentType?.substringBefore(';')?.trim()?.lowercase()
        if (!raw.isNullOrBlank() && raw != "application/octet-stream" && raw != "binary/octet-stream") {
            return raw
        }
        return guessMimeFromUrl(url) ?: if (url.substringBefore('?').endsWith(".mp4")) "video/mp4" else "application/octet-stream"
    }

    private fun guessMimeFromUrl(url: String): String? {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".mp4") -> "video/mp4"
            path.endsWith(".jpg") || path.endsWith(".jpeg") -> "image/jpeg"
            path.endsWith(".png") -> "image/png"
            path.endsWith(".webp") -> "image/webp"
            path.endsWith(".gif") -> "image/gif"
            else -> null
        }
    }

    private fun extensionFor(mime: String, url: String): String {
        val fromMime = when (mime) {
            "video/mp4" -> "mp4"
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            else -> null
        }
        if (fromMime != null) return fromMime
        val path = url.substringBefore('?')
        val dot = path.lastIndexOf('.')
        return if (dot in (path.length - 5) until path.length) path.substring(dot + 1).lowercase() else "bin"
    }

    companion object {
        private const val RELATIVE_VIDEO_PATH = "Movies/XMediaSaver"
        private const val RELATIVE_IMAGE_PATH = "Pictures/XMediaSaver"
        private const val RELATIVE_DOC_PATH = "Documents/XMediaSaver"
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_TITLE_LEN = 50
    }

    /** 从推文正文提取标题：首行非空文本，去掉 URL 与 t.co 尾链 */
    private fun titleFromText(text: String): String {
        val line = text.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("http") }
            ?: text.lineSequence().firstOrNull { it.isNotBlank() }
            ?: "X"
        return sanitizeFileName(line).take(MAX_TITLE_LEN).ifEmpty { "X" }
    }

    /** 文件名合法化：去路径/控制字符/全角空格，折叠空白 */
    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw
            .replace(Regex("https?://\\S+"), "") // 链接整体去掉
            .replace(Regex("[\\p{Cc}\\p{Zl}\\p{Zp}]"), " ") // 控制字符
            .replace('/', ' ').replace('\\', ' ')
            .replace(':', ' ').replace('*', ' ').replace('?', ' ')
            .replace('"', ' ').replace('<', ' ').replace('>', ' ')
            .replace('|', ' ').replace('　', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('.', ' ') // 防止结尾点号导致 Windows 式扩展名混淆
        return cleaned
    }

    // ---------------- 文章 PDF ----------------

    /** 文章保存为 PDF：Documents/XMediaSaver/ 下，返回文件信息 */
    suspend fun saveArticlePdf(article: ArticleData): SavedFile = withContext(Dispatchers.IO) {
        val displayName = buildPdfName(article)

        findExistingPdf(displayName)?.let { existing ->
            return@withContext existing.copy(kind = MediaKind.PHOTO)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
                put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_DOC_PATH)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val resolver = context.contentResolver
            val uri = resolver.insert(collection, values) ?: error("无法创建 PDF 文件")
            try {
                resolver.openOutputStream(uri, "w")?.use { out ->
                    ArticlePdfRenderer(client).render(article, out)
                } ?: error("无法打开输出流")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                SavedFile(displayName, uri.toString(), "application/pdf", MediaKind.PHOTO, querySize(uri), false)
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        } else {
            val parent = File(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), "XMediaSaver")
            parent.mkdirs()
            val target = File(parent, displayName)
            target.outputStream().use { out -> ArticlePdfRenderer(client).render(article, out) }
            SavedFile(
                displayName, Uri.fromFile(target).toString(), "application/pdf", MediaKind.PHOTO,
                target.length(), false,
            )
        }
    }

    private fun buildPdfName(article: ArticleData): String {
        val handle = article.authorHandle.filter { it.isLetterOrDigit() || it == '_' }.take(24).ifEmpty { "user" }
        val title = sanitizeFileName(article.title).take(MAX_TITLE_LEN).ifEmpty { "X_Article" }
        return "${title}_${handle}_${article.id}.pdf"
    }

    // ---------------- 推文文本存档 ----------------

    /**
     * 推文导出为 txt：Documents/XMediaSaver/ 下。
     * 所有推文（含带媒体的）都会存档：作者、发布时间、正文、推文链接、媒体清单。
     */
    suspend fun saveTweetText(tweet: TweetData, mediaFiles: List<SavedFile>): SavedFile =
        withContext(Dispatchers.IO) {
            val displayName = buildTxtName(tweet)
            val content = buildTweetTxt(tweet, mediaFiles)

            findExistingPdf(displayName)?.let { existing ->
                // 同名已存在：内容一致（按 id 命名），直接复用
                return@withContext existing.copy(mimeType = "text/plain")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_DOC_PATH)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val resolver = context.contentResolver
                val uri = resolver.insert(collection, values) ?: error("无法创建 txt 文件")
                try {
                    resolver.openOutputStream(uri, "w")?.use { out ->
                        out.write(content.toByteArray(Charsets.UTF_8))
                    } ?: error("无法打开输出流")
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    SavedFile(displayName, uri.toString(), "text/plain", MediaKind.PHOTO, querySize(uri), false)
                } catch (e: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
            } else {
                val parent = File(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), "XMediaSaver")
                parent.mkdirs()
                val target = File(parent, displayName)
                target.writeText(content, Charsets.UTF_8)
                SavedFile(
                    displayName, Uri.fromFile(target).toString(), "text/plain", MediaKind.PHOTO,
                    target.length(), false,
                )
            }
        }

    private fun buildTxtName(tweet: TweetData): String {
        val handle = tweet.authorHandle.filter { it.isLetterOrDigit() || it == '_' }.take(24).ifEmpty { "user" }
        val title = titleFromText(tweet.text).ifEmpty { "X_Tweet" }
        return "${title}_${handle}_${tweet.id}.txt"
    }

    /** 生成存档正文：作者 / 发布时间 / 正文 / 链接 / 媒体清单 */
    private fun buildTweetTxt(tweet: TweetData, mediaFiles: List<SavedFile>): String = buildString {
        appendLine("作者: ${tweet.authorName} (@${tweet.authorHandle})")
        appendLine("发布时间: ${tweet.createdAt ?: "未知"}")
        appendLine("推文链接: ${tweet.url ?: "https://x.com/${tweet.authorHandle}/status/${tweet.id}"}")
        if (mediaFiles.isNotEmpty()) {
            appendLine("媒体文件: ${mediaFiles.size} 个")
            mediaFiles.forEach { appendLine("  - ${it.displayName}（${it.kind}，${it.sizeBytes} 字节）") }
        } else {
            appendLine("媒体文件: 无")
        }
        appendLine()
        appendLine("--- 正文 ---")
        appendLine(tweet.text)
        appendLine("--- 保存于 ${System.currentTimeMillis()} ---")
    }

    private fun findExistingPdf(displayName: String): SavedFile? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.MIME_TYPE}=?",
                arrayOf(displayName, "application/pdf"),
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val uri = ContentUris.withAppendedId(collection, cursor.getLong(0))
                    SavedFile(displayName, uri.toString(), "application/pdf", MediaKind.PHOTO, querySize(uri), true)
                } else null
            }
        } else {
            val parent = File(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), "XMediaSaver")
            val target = File(parent, displayName)
            if (target.exists()) {
                SavedFile(displayName, Uri.fromFile(target).toString(), "application/pdf", MediaKind.PHOTO, target.length(), true)
            } else null
        }
    }
}