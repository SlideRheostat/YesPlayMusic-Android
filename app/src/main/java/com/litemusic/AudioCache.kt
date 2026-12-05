package com.litemusic

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 音频磁盘缓存（LRU，上限由设置页"缓存体积上限(MB)"控制）。
 *
 * 修复异常流量核心：此前 MediaPlayer 直接流式播放网络 URL，切歌/循环/重播都会
 * 整首重新下载；播放失败时后台还会无限跳歌循环请求。现在每首歌只下载一次，
 * 命中缓存后完全零流量本地播放。
 *
 * 目录放在 filesDir 而不是 cacheDir：cacheDir 会被系统按缓存配额或 ROM
 * 清理工具整体回收，导致"已缓存的歌"在使用一段时间后整批消失。
 *
 * 同时在音频文件旁保存同名的 .meta 元数据（歌名/歌手/专辑/封面等），
 * 供设置页"已缓存的歌"离线列表展示，无需联网即可还原歌曲信息。
 */
object AudioCache {
    private val executor = Executors.newSingleThreadExecutor()
    private var dir: File? = null
    /** 旧版本使用的 cacheDir/audio，仅用于升级迁移与清理 */
    private var legacyDir: File? = null

    /** 一个缓存音频文件；id 从文件名解析，level 为该文件缓存时的音质 */
    data class Entry(val file: File, val id: Long, val level: String)

    fun init(ctx: Context) {
        val d = File(ctx.filesDir, "audio")
        d.mkdirs()
        legacyDir = File(ctx.cacheDir, "audio")
        migrateLegacy(legacyDir!!, d)
        // 清理上次未下完的临时文件，以及对应音频已不存在的孤儿元数据
        d.listFiles()?.forEach { f ->
            when {
                f.name.endsWith(".tmp") -> f.delete()
                f.name.endsWith(".meta") &&
                    !File(d, f.name.removeSuffix(".meta")).isFile -> f.delete()
            }
        }
        dir = d
    }

    /** 把旧版本位于 cacheDir/audio 的缓存搬到 filesDir/audio；迁移失败的文件留在原处 */
    private fun migrateLegacy(from: File, to: File) {
        if (!from.isDirectory) return
        from.listFiles()?.forEach { f ->
            if (f.name.endsWith(".tmp")) {
                f.delete()
                return@forEach
            }
            val target = File(to, f.name)
            if (target.exists()) {
                f.delete()
            } else {
                f.renameTo(target)
            }
        }
    }

    /** 缓存键含音质等级，切换音质不会误用旧文件 */
    private fun fileFor(id: Long): File? = dir?.let { File(it, "$id-${Prefs.level}.aud") }

    /** 命中返回本地文件（并刷新 LRU 时间），未命中返回 null */
    fun cached(id: Long): File? =
        fileFor(id)?.takeIf { it.isFile && it.length() > 0 }
            ?.apply { setLastModified(System.currentTimeMillis()) }

    /** 任意音质等级的本地缓存（离线播放缓存列表时使用，不再重新下载） */
    fun cachedAny(id: Long): File? =
        entries().firstOrNull { it.id == id }?.file
            ?.apply { setLastModified(System.currentTimeMillis()) }

    /** 全部缓存文件，按最近使用时间倒序 */
    fun entries(): List<Entry> {
        val d = dir ?: return emptyList()
        return d.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".aud") && it.length() > 0 }
            ?.mapNotNull { f ->
                val base = f.name.removeSuffix(".aud")
                val dash = base.indexOf('-')
                if (dash <= 0) return@mapNotNull null
                val id = base.substring(0, dash).toLongOrNull() ?: return@mapNotNull null
                Entry(f, id, base.substring(dash + 1))
            }
            ?.sortedByDescending { it.file.lastModified() }
            ?: emptyList()
    }

    /** 缓存歌曲数量与总占用字节数 */
    fun summary(): Pair<Int, Long> {
        val d = dir ?: return 0 to 0L
        val files = d.listFiles()?.filter { it.isFile && it.name.endsWith(".aud") } ?: return 0 to 0L
        return files.size to files.sumOf { it.length() }
    }

    /** 每首歌缓存占用的字节数（同一首歌可能有多个音质文件，合并计算） */
    fun sizesById(): Map<Long, Long> {
        val out = HashMap<Long, Long>()
        for (e in entries()) {
            out[e.id] = (out[e.id] ?: 0L) + e.file.length()
        }
        return out
    }

    /** 立即删除某首歌的全部缓存文件（含 .meta），不影响其他歌曲。调用方需在后台线程执行 */
    fun deleteSongNow(id: Long) {
        for (d in listOfNotNull(dir, legacyDir)) {
            d.listFiles()?.forEach { f ->
                if (f.name.substringBefore('-').toLongOrNull() == id) f.delete()
            }
        }
    }

    private fun metaFile(f: File) = File(f.parentFile, f.name + ".meta")

    /** 读取缓存文件旁保存的歌曲元数据；老版本缓存没有元数据时返回 null */
    fun readMeta(f: File): Song? {
        val mf = metaFile(f)
        if (!mf.isFile) return null
        return try {
            val o = JSONObject(mf.readText())
            val artists = ArrayList<Pair<Long, String>>()
            val arr = o.optJSONArray("artistList")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val a = arr.optJSONArray(i) ?: continue
                    val aid = a.optLong(0)
                    val aname = a.optString(1)
                    if (aid > 0 && aname.isNotEmpty()) artists.add(aid to aname)
                }
            }
            Song(
                id = o.optLong("id"),
                name = o.optString("name"),
                artists = o.optString("artists"),
                artistId = o.optLong("artistId"),
                artistList = artists,
                album = o.optString("album"),
                albumId = o.optLong("albumId"),
                duration = o.optLong("duration"),
                cover = o.optString("cover").takeIf { it.isNotEmpty() },
                fee = o.optInt("fee"),
                offline = false,
            ).takeIf { it.id > 0 }
        } catch (_: Exception) {
            null
        }
    }

    private fun writeMeta(f: File, song: Song) {
        try {
            val o = JSONObject()
                .put("id", song.id)
                .put("name", song.name)
                .put("artists", song.artists)
                .put("artistId", song.artistId)
                .put("album", song.album)
                .put("albumId", song.albumId)
                .put("duration", song.duration)
                .put("cover", song.cover ?: "")
                .put("fee", song.fee)
            val arr = JSONArray()
            for (a in song.artistList) arr.put(JSONArray().put(a.first).put(a.second))
            o.put("artistList", arr)
            metaFile(f).writeText(o.toString())
        } catch (_: Exception) {
        }
    }

    /** 为某首歌的全部缓存文件补写元数据（老的、无元数据的缓存文件补齐信息时使用） */
    fun writeMetaFor(id: Long, song: Song) {
        for (e in entries()) {
            if (e.id == id) writeMeta(e.file, song)
        }
    }

    /** 设置页修改缓存上限后按新上限回收；[keepId] 对应的歌曲文件保留（通常是正在播放的歌） */
    fun applyLimit(keepId: Long? = null) {
        executor.execute {
            val keep = keepId?.let { id -> entries().firstOrNull { it.id == id }?.file }
            trim(keep)
        }
    }

    /** 清除全部歌曲缓存；[keepId] 对应的歌曲文件保留（正在播放的歌不会被打断） */
    fun clearAll(keepId: Long? = null, cb: (() -> Unit)? = null) {
        executor.execute {
            for (d in listOfNotNull(dir, legacyDir)) {
                d.listFiles()?.forEach { f ->
                    if (keepId != null && keepId > 0 && f.name.substringBefore('-').toLongOrNull() == keepId) {
                        return@forEach
                    }
                    f.delete()
                }
            }
            cb?.invoke()
        }
    }

    /**
     * 边下边播。
     *
     * 先下载约 20 秒的字节量，随后立即回调 [onReady]（本地回环代理地址）开始播放；
     * 剩余部分继续在后台下载，完成后校验长度与音频头并落盘为正式缓存，再回调 [onComplete]。
     * 服务器未返回 Content-Length 时退化为完整下载后再播放。
     *
     * [isCancelled] 返回 true（如已切歌）时中止下载：起播前删除临时文件；
     * 起播后保留到下次启动清理，避免删除播放器仍打开的文件。
     */
    fun stream(
        song: Song,
        url: String,
        isCancelled: () -> Boolean,
        onReady: (String) -> Unit,
        onComplete: (File?) -> Unit,
    ) {
        val id = song.id
        executor.execute {
            val target = fileFor(id)
            if (target == null) {
                onComplete(null)
                return@execute
            }
            cached(id)?.let { file ->
                if (!metaFile(file).isFile) writeMeta(file, song)
                onReady(file.absolutePath)
                onComplete(file)
                return@execute
            }
            downloadStreaming(song, url, target, isCancelled, onReady, onComplete)
        }
    }

    private fun downloadStreaming(
        song: Song,
        url: String,
        target: File,
        isCancelled: () -> Boolean,
        onReady: (String) -> Unit,
        onComplete: (File?) -> Unit,
    ) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        var conn: HttpURLConnection? = null
        var session: AudioStreamProxy.Session? = null
        var output: FileOutputStream? = null
        var ready = false
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                onComplete(null)
                return
            }
            val total = conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull() ?: -1L
            tmp.delete()
            val fos = FileOutputStream(tmp)
            output = fos
            var downloaded = 0L
            val prefix = if (total > 0) prefixBytes(total, song.duration) else -1L
            val canStream = total > 0 && prefix > 0L && prefix < total
            if (canStream) {
                session = AudioStreamProxy.start(tmp, total)
            }

            val input = conn.inputStream
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (isCancelled()) {
                    session?.markCancelled()
                    session?.let { AudioStreamProxy.release(it) }
                    tmp.delete()
                    onComplete(null)
                    return
                }
                val read = input.read(buffer)
                if (read <= 0) break
                fos.write(buffer, 0, read)
                downloaded += read
                session?.advance(read.toLong())

                if (session != null && !ready && downloaded >= prefix) {
                    val mime = sniffMime(tmp)
                    if (mime == null) {
                        session.markFailed()
                        AudioStreamProxy.release(session)
                        tmp.delete()
                        onComplete(null)
                        return
                    }
                    session.mime = mime
                    ready = true
                    onReady(AudioStreamProxy.url(session))
                }
            }
            fos.flush()
            fos.close()
            output = null

            if (isCancelled()) {
                session?.markCancelled()
                session?.let { AudioStreamProxy.release(it) }
                tmp.delete()
                onComplete(null)
                return
            }
            if (total > 0 && downloaded != total) {
                // 长度不一致视为未完整下载：起播前删除；起播后保留给播放器读完剩余字节
                session?.markFailed()
                if (!ready) {
                    tmp.delete()
                    session?.let { AudioStreamProxy.release(it) }
                }
                onComplete(null)
                return
            }
            if (sniffMime(tmp) == null) {
                session?.markFailed()
                if (!ready) {
                    tmp.delete()
                    session?.let { AudioStreamProxy.release(it) }
                }
                onComplete(null)
                return
            }

            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                session?.markFailed()
                if (!ready) {
                    tmp.delete()
                    session?.let { AudioStreamProxy.release(it) }
                }
                onComplete(null)
                return
            }
            writeMeta(target, song)
            session?.markComplete(target)
            trim(keep = target)
            if (!ready) {
                // 小文件或未知长度：完整下载后才可播放
                onReady(target.absolutePath)
            }
            onComplete(target)
        } catch (_: Exception) {
            session?.markFailed()
            if (!ready) {
                tmp.delete()
                session?.let { AudioStreamProxy.release(it) }
            }
            onComplete(null)
        } finally {
            try { output?.close() } catch (_: Exception) {}
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /** 约 20 秒对应的字节量；至少 256KB，且不超过文件总长 */
    private fun prefixBytes(total: Long, durationMs: Long): Long {
        if (durationMs <= 0) return minOf(total, 1024L * 1024L).coerceAtLeast(1L)
        val estimate = (total.toDouble() * 20_000.0 / durationMs).toLong()
        val min = minOf(total, 256L * 1024L)
        return estimate.coerceIn(min, total)
    }

    /** 音频头嗅探：过滤 HTML/损坏文件，并决定代理返回的 MIME */
    private fun sniffMime(file: File): String? {
        if (!file.isFile || file.length() < 4) return null
        val head = ByteArray(12)
        val read = try {
            RandomAccessFile(file, "r").use { it.read(head) }
        } catch (_: Exception) {
            return null
        }
        if (read <= 0) return null
        val text = String(head, 0, read, Charsets.ISO_8859_1)
        return when {
            text.startsWith("ID3") -> "audio/mpeg"
            head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0 -> "audio/mpeg"
            text.startsWith("fLaC") -> "audio/flac"
            text.startsWith("OggS") -> "audio/ogg"
            text.startsWith("RIFF") -> "audio/wav"
            read >= 8 && text.regionMatches(4, "ftyp", 0, 4) -> "audio/mp4"
            else -> null
        }
    }

    /**
     * 超出体积上限时按最久未使用淘汰。
     * [keep] 为刚下载完成或正在播放的文件，不参与上限计算：
     * 其他缓存仍按上限回收，避免单曲体积大于上限时把其余缓存一次性清空；
     * 此时缓存最多临时超出上限一首歌的体积。
     */
    private fun trim(keep: File? = null) {
        val d = dir ?: return
        val maxBytes = Prefs.cacheMB.coerceAtLeast(1) * 1024L * 1024L
        val files = d.listFiles()?.filter { it.isFile && it.name.endsWith(".aud") }
            ?.sortedByDescending { it.lastModified() } ?: return
        val keepLength = if (keep != null && keep.isFile) keep.length() else 0L
        var total = files.sumOf { it.length() } - keepLength
        for (f in files.asReversed()) {
            if (total <= maxBytes) break
            if (keep != null && f.absolutePath == keep.absolutePath) continue
            val len = f.length()
            if (f.delete()) {
                total -= len
                if (f.name.endsWith(".aud")) metaFile(f).delete()
            }
        }
    }
}
