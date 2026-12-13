package com.hongguotv.phone.core

import android.content.Context
import com.hongguotv.phone.AppLog
import com.hongguotv.phone.DeviceSettings
import dev.openhongguo.ClientOptions
import dev.openhongguo.ErrorCode
import dev.openhongguo.OpenhongguoClient
import dev.openhongguo.OpenhongguoException
import dev.openhongguo.Stream
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * openhongguo SDK 桥接层：搜索 / 分集 / 取流统一走官方非官方 SDK。
 * 签名、设备注册、匿名限流换机均由 SDK 内部处理（deviceResets）。
 */
object OpenhongguoBridge {
    private val clientRef = AtomicReference<OpenhongguoClient?>(null)
    @Volatile private var appCtx: Context? = null

    @JvmStatic
    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        ensureClient()
    }

    private fun ensureClient(): OpenhongguoClient {
        clientRef.get()?.let { return it }
        synchronized(this) {
            clientRef.get()?.let { return it }
            val ctx = appCtx ?: throw IllegalStateException("OpenhongguoBridge 未 init（需 Application）")
            val c = OpenhongguoClient.create(
                ctx,
                ClientOptions(
                    retryAttempts = 3,
                    deviceResets = 8, // 匿名限流时自动换设备
                    logger = { msg -> AppLog.i("ohg $msg") },
                ),
            )
            clientRef.set(c)
            AppLog.i("openhongguo Client 已创建")
            return c
        }
    }

    @JvmStatic
    fun resetDevice() {
        runBlocking {
            try {
                ensureClient().resetDevice()
                AppLog.i("ohg resetDevice")
            } catch (e: Exception) {
                AppLog.w("ohg resetDevice: ${e.message}")
            }
        }
    }

    /** 搜索短剧，返回与旧 HongguoClient.search 兼容的 JSONArray */
    @JvmStatic
    fun search(keyword: String): JSONArray = runBlocking {
        val kw = keyword.trim()
        if (kw.isEmpty()) return@runBlocking JSONArray()
        val c = ensureClient()
        // 先普通 search，空则再试一次（偶发空页）
        var page = c.search(kw)
        if (page.items.isEmpty()) {
            AppLog.w("ohg search empty, retry once")
            kotlinx.coroutines.delay(300)
            page = c.search(kw)
        }
        val arr = JSONArray()
        for (s in page.items) {
            if (s.id.isBlank() || s.title.isBlank()) continue
            arr.put(
                JSONObject()
                    .put("seriesId", s.id)
                    .put("bookId", s.id)
                    .put("title", s.title)
                    .put("cover", s.coverUrl)
                    .put("episodeCnt", s.episodeCount)
                    .put("intro", s.description)
                    .put("source", "openhongguo"),
            )
        }
        AppLog.i("ohg search q=$kw n=${arr.length()} hasMore=${page.hasMore}")
        arr
    }

    /** 详情 + 全部分集（数字 episode id） */
    @JvmStatic
    fun detail(seriesId: String): JSONObject = runBlocking {
        val c = ensureClient()
        val series = try {
            c.getSeries(seriesId)
        } catch (e: Exception) {
            AppLog.w("ohg getSeries: ${e.message}")
            null
        }
        val page = c.listEpisodes(seriesId)
        // 尽量拉全部分集
        val all = page.items.toMutableList()
        var cursor = page.cursor
        var hasMore = page.hasMore
        var guard = 0
        while (hasMore && cursor.isNotEmpty() && guard < 40) {
            guard++
            val next = c.listEpisodes(seriesId, dev.openhongguo.EpisodeOptions(cursor = cursor))
            all += next.items
            cursor = next.cursor
            hasMore = next.hasMore
        }
        val episodes = JSONArray()
        for (ep in all.sortedBy { it.number }) {
            episodes.put(
                JSONObject()
                    .put("episode", ep.number)
                    .put("vid", ep.id)
                    .put("title", ep.title.ifBlank { "第${ep.number}集" })
                    .put("url", "")
                    .put("quality", "")
                    .put("locked", !ep.playable)
                    .put("playable", ep.playable)
                    .put("cover", ep.coverUrl)
                    .put("seriesId", seriesId),
            )
        }
        val title = series?.title ?: "剧集 $seriesId"
        val cover = series?.coverUrl ?: ""
        val cnt = series?.episodeCount?.takeIf { it > 0 } ?: episodes.length()
        AppLog.i("ohg detail series=$seriesId episodes=${episodes.length()} cnt=$cnt")
        JSONObject()
            .put("seriesId", seriesId)
            .put("title", title)
            .put("cover", cover)
            .put("episodeCnt", cnt)
            .put("accessible", episodes.length())
            .put("sourceChannel", "openhongguo")
            .put("note", "openhongguo SDK · 分集 ${episodes.length()}")
            .put("episodes", episodes)
    }

    /**
     * 取流：返回与 AppPlayClient 相同结构的 JSONObject
     * {url, quality, height, source, encrypted, spadeA?, contentKey?, file?}
     */
    /** 全局串行：避免并发踩设备；失败快速返回，不做刷屏式换机 */
    private val playLock = Any()

    @JvmStatic
    @JvmOverloads
    fun fetchEpisode(vid: String, preferredQuality: String?, decrypt: Boolean = true): JSONObject =
        synchronized(playLock) {
            runBlocking {
                AppLog.i("ohg resolvePlayback vid=$vid pref=$preferredQuality")
                val c = ensureClient()
                // 只试 1 次：新设备立刻 empty = 签名被拒，再换机也无用
                try {
                    val result = c.resolvePlayback(vid)
                    val keyHex = result.contentKey?.key
                    if (result.contentKeyError != null) {
                        AppLog.w("ohg contentKeyError: ${result.contentKeyError?.message}")
                    }
                    if (result.playback.streams.isEmpty()) {
                        throw IllegalStateException("ohg streams 空")
                    }
                    AppLog.i("ohg streams=${result.playback.streams.size} key=${!keyHex.isNullOrBlank()}")
                    return@runBlocking pickAndMaybeDecrypt(
                        result.playback.streams, keyHex, preferredQuality, decrypt,
                    )
                } catch (e: OpenhongguoException) {
                    AppLog.e("ohg ${e.code}: ${e.message}")
                    // 限流时再换一次设备试一次（最多共 2 次请求）
                    if (e.code == ErrorCode.ANONYMOUS_LIMITED || e.code == ErrorCode.DEVICE_REJECTED) {
                        try {
                            c.resetDevice()
                            val result = c.resolvePlayback(vid)
                            if (result.playback.streams.isNotEmpty()) {
                                AppLog.i("ohg 换机后成功 streams=${result.playback.streams.size}")
                                return@runBlocking pickAndMaybeDecrypt(
                                    result.playback.streams,
                                    result.contentKey?.key,
                                    preferredQuality,
                                    decrypt,
                                )
                            }
                        } catch (e2: Exception) {
                            AppLog.e("ohg 换机后仍失败: ${e2.message}")
                        }
                    }
                    throw IllegalStateException("ohg 取流失败: ${e.code} ${e.message}", e)
                }
            }
        }


    private fun pickAndMaybeDecrypt(
        streams: List<Stream>,
        keyHex: String?,
        preferredQuality: String?,
        decrypt: Boolean,
    ): JSONObject {
        if (streams.isEmpty()) throw IllegalStateException("ohg 无可用码流")
        val pref = preferredQuality?.ifBlank { null } ?: "1080p"
        val allowFb = DeviceSettings.INSTANCE.allowQualityFallback
        val ranked = rankStreams(streams, pref)
        val wantH = heightOfLabel(pref)
        val candidates = if (!allowFb) {
            val exact = ranked.filter { matchesPref(it, pref, wantH) }
            if (exact.isEmpty()) {
                throw IllegalStateException("无匹配清晰度 $pref（已关闭降级）")
            }
            exact
        } else ranked

        var last: Exception? = null
        for (s in candidates) {
            val codec = s.codec.lowercase()
            if (codec.contains("bytevc2") || codec.contains("bvc2")) {
                AppLog.w("跳过 ByteVC2 ${s.definition} ${s.codec}")
                continue
            }
            if (s.url.isBlank()) continue
            try {
                val qLabel = s.definition.ifBlank { s.quality }.ifBlank { pref }
                var playUrl = s.url
                var source = "openhongguo"
                if (decrypt && s.protected && !keyHex.isNullOrBlank()) {
                    val f = PlaintextCache.ensurePlainFileWithRawKey(s.url, keyHex)
                    playUrl = "file://${f.absolutePath}"
                    source = "openhongguo-plain"
                    AppLog.i("ohg 解密完成 ${f.name} size=${f.length()}")
                } else if (decrypt && s.protected && keyHex.isNullOrBlank()) {
                    AppLog.w("ohg 受保护但无 contentKey，尝试直链")
                }
                return JSONObject()
                    .put("url", playUrl)
                    .put("quality", qLabel)
                    .put("height", s.height)
                    .put("width", s.width)
                    .put("codec", s.codec)
                    .put("source", source)
                    .put("encrypted", s.protected)
                    .put("contentKey", keyHex ?: "")
                    .put("backupUrl", s.backupUrl)
            } catch (e: Exception) {
                last = e
                AppLog.w("ohg 档位失败 ${s.definition}: ${e.message}")
            }
        }
        throw IllegalStateException("ohg 全部清晰度失败: ${last?.message}")
    }

    private fun rankStreams(streams: List<Stream>, pref: String): List<Stream> {
        val want = heightOfLabel(pref)
        return streams.sortedWith(
            compareBy<Stream> {
                val h = if (it.height > 0) it.height else heightOfLabel(it.definition)
                val dist = kotlin.math.abs(h - want)
                if (h >= want) dist else dist + 50
            }
                .thenBy { if (it.protected) 0 else 1 }
                .thenByDescending { it.height },
        )
    }

    private fun heightOfLabel(label: String): Int {
        val m = Regex("(\\d{3,4})").find(label) ?: return 1080
        return m.groupValues[1].toIntOrNull() ?: 1080
    }

    private fun matchesPref(s: Stream, pref: String, wantH: Int): Boolean {
        val def = s.definition.lowercase()
        val q = s.quality.lowercase()
        val p = pref.lowercase()
        if (def.contains(p.removeSuffix("p")) || q.contains(p)) return true
        val h = if (s.height > 0) s.height else heightOfLabel(s.definition)
        return kotlin.math.abs(h - wantH) <= 40
    }
}
