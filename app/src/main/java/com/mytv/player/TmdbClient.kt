package com.mytv.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

data class TmdbMovieInfo(
    val matched: Boolean,
    val title: String = "",
    val originalTitle: String = "",
    val year: String = "",
    val rating: Double = 0.0,
    val overview: String = "",
    val posterPath: String = "",
    val fetchedAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("matched", matched)
        put("title", title)
        put("originalTitle", originalTitle)
        put("year", year)
        put("rating", rating)
        put("overview", overview)
        put("posterPath", posterPath)
        put("fetchedAt", fetchedAt)
    }

    companion object {
        fun fromJson(obj: JSONObject): TmdbMovieInfo {
            return TmdbMovieInfo(
                matched = obj.optBoolean("matched", false),
                title = obj.optString("title", ""),
                originalTitle = obj.optString("originalTitle", ""),
                year = obj.optString("year", ""),
                rating = obj.optDouble("rating", 0.0),
                overview = obj.optString("overview", ""),
                posterPath = obj.optString("posterPath", ""),
                fetchedAt = obj.optLong("fetchedAt", 0L)
            )
        }
    }
}

object MovieNameCleaner {
    data class QueryCandidate(val title: String, val year: String?)

    // 明显属于剧集/番剧的文件名，不做电影刮削
    private val TV_SERIES_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(S\d{1,2}E\d{1,3}|EP?\d{2,3}|第\d{1,3}[集话期])""")
    private val YEAR_REGEX = Regex("""(?:^|[^0-9])(19\d{2}|20[0-3]\d)(?:[^0-9]|$)""")
    private val BRACKET_REGEX = Regex("""(\[[^\]]*\]|【[^】]*】|\([^\)]*\)|（[^）]*）)""")
    private val TECH_CUT_REGEX = Regex(
        """(?i)(?:^|[\s._\-])(2160p|1080p|720p|480p|4k|uhd|bluray|blu-ray|bdrip|remux|web-dl|webdl|webrip|hdtv|hdr\d*|dv|dolby|atmos|x264|x265|h\.?264|h\.?265|hevc|avc|10bit|aac|ac3|eac3|ddp|dts|truehd|flac|国粤双语|国粤|国语|粤语|中文字幕|简繁|特效字幕|双语|测试片段).*$"""
    )
    private val CJK_PREFIX_REGEX = Regex("""^([\u4e00-\u9fa5][\u4e00-\u9fa50-9：:·\-—\s]{0,24})\s*([A-Za-z][A-Za-z0-9'&:\-\s]{2,})$""")

    fun isLikelySeries(name: String): Boolean = TV_SERIES_REGEX.containsMatchIn(name)

    fun extractCandidates(fileName: String, parentFolderName: String = ""): List<QueryCandidate> {
        val base = MediaFormats.baseNameOf(fileName)
        if (isLikelySeries(base)) return emptyList()

        val result = linkedSetOf<QueryCandidate>()
        collectFromRaw(base, result)

        // 若文件名过于笼统（如 00001.m2ts），退而解析上级文件夹名
        if (result.isEmpty() && parentFolderName.isNotBlank() && !isLikelySeries(parentFolderName)) {
            collectFromRaw(parentFolderName, result)
        }
        return result.toList()
    }

    private fun collectFromRaw(rawName: String, out: MutableSet<QueryCandidate>) {
        val year = YEAR_REGEX.find(rawName)?.groupValues?.getOrNull(1)
        var cleaned = rawName.replace(BRACKET_REGEX, " ")
        if (year != null) {
            val yIdx = cleaned.indexOf(year)
            if (yIdx > 1) cleaned = cleaned.substring(0, yIdx)
        }
        cleaned = cleaned.replace(TECH_CUT_REGEX, " ")
        cleaned = cleaned.replace(Regex("""[._]+"""), " ")
            .replace(Regex("""\s*-\s*$"""), "")
            .replace(Regex("""\s{2,}"""), " ")
            .trim(' ', '-', '_', '£')

        if (cleaned.length < 2 || cleaned.all { it.isDigit() }) return

        // 处理常见中英连写片名（如：海云台 Tidal Wave / 雷霆特攻队Thunderbolts / 长空之王 Born to Fly）
        val mixed = CJK_PREFIX_REGEX.find(cleaned)
        if (mixed != null) {
            val cn = mixed.groupValues[1].trim(' ', '-', '·', ':')
            val en = mixed.groupValues[2].trim(' ', '-', '·', ':')
            if (cn.length >= 2) out.add(QueryCandidate(cn, year))
            if (en.length >= 2) out.add(QueryCandidate(en, year))
            if (cn.length >= 2 && year != null) out.add(QueryCandidate(cn, null))
            if (en.length >= 2 && year != null) out.add(QueryCandidate(en, null))
        } else {
            out.add(QueryCandidate(cleaned, year))
            if (year != null) out.add(QueryCandidate(cleaned, null))
        }
    }
}

object TmdbClient {

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private const val NEGATIVE_CACHE_TTL_MS = 24L * 3600 * 1000

    /**
     * 按需查询电影信息（优先读 50MB 限额本地缓存，绝不阻塞视频浏览与播放）
     */
    fun lookupMovie(
        context: Context,
        fileName: String,
        parentFolderName: String = ""
    ): TmdbMovieInfo? {
        val apiKey = AppStore.effectiveTmdbApiKey(context)
        if (apiKey.isBlank()) return null

        val candidates = MovieNameCleaner.extractCandidates(fileName, parentFolderName)
        if (candidates.isEmpty()) return null

        val cacheKey = "v1_${candidates.first().title}_${candidates.first().year ?: ""}"
        val cacheFile = TempCacheManager.fileFor(context, cacheKey, "json", prefix = "tmdb")

        if (cacheFile.exists() && cacheFile.length() > 4) {
            try {
                val cached = TmdbMovieInfo.fromJson(JSONObject(cacheFile.readText(Charsets.UTF_8)))
                TempCacheManager.touch(cacheFile)
                if (cached.matched) return cached
                if (System.currentTimeMillis() - cached.fetchedAt < NEGATIVE_CACHE_TTL_MS) return null
            } catch (_: Exception) {
            }
        }

        val apiBase = resolveApiBase(AppStore.getSettings(context).tmdbProxyHost)
        var best: TmdbMovieInfo? = null

        for (cand in candidates.take(4)) {
            best = searchOnce(apiBase, apiKey, cand.title, cand.year)
            if (best != null) break
        }

        val toSave = best ?: TmdbMovieInfo(matched = false)
        try {
            cacheFile.writeText(toSave.toJson().toString(), Charsets.UTF_8)
            TempCacheManager.enforceLimit(context)
        } catch (_: Exception) {
        }
        return best
    }

    fun loadPosterBitmap(context: Context, posterPath: String): Bitmap? {
        if (posterPath.isBlank()) return null
        val file = TempCacheManager.fileFor(context, posterPath, "jpg", prefix = "poster")
        if (file.exists() && file.length() > 256) {
            TempCacheManager.touch(file)
            return decodeSampled(file)
        }

        val proxyHost = AppStore.getSettings(context).tmdbProxyHost.trim()
        val urls = mutableListOf("https://image.tmdb.org/t/p/w342$posterPath")
        if (proxyHost.isNotBlank()) {
            val base = normalizeHost(proxyHost)
            urls.add(0, "$base/t/p/w342$posterPath")
        }

        for (u in urls) {
            try {
                val req = Request.Builder().url(u).get().build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val bytes = resp.body?.bytes()
                        if (bytes != null && bytes.size > 256) {
                            file.writeBytes(bytes)
                            TempCacheManager.enforceLimit(context)
                            return decodeSampled(file)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun decodeSampled(file: File): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (_: Throwable) {
            null
        }
    }

    private fun searchOnce(apiBase: String, apiKey: String, query: String, year: String?): TmdbMovieInfo? {
        return try {
            val q = URLEncoder.encode(query, "UTF-8")
            val yParam = if (!year.isNullOrBlank()) "&year=$year" else ""
            val url = "$apiBase/3/search/movie?api_key=$apiKey&language=zh-CN&include_adult=false&query=$q$yParam"
            val req = Request.Builder().url(url).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val results = JSONObject(body).optJSONArray("results") ?: return null
                if (results.length() == 0) return null

                val obj = results.getJSONObject(0)
                val title = obj.optString("title").ifBlank { obj.optString("original_title") }
                if (title.isBlank()) return null
                val relDate = obj.optString("release_date", "")
                val relYear = if (relDate.length >= 4) relDate.substring(0, 4) else ""
                val overview = obj.optString("overview", "").trim()

                TmdbMovieInfo(
                    matched = true,
                    title = title,
                    originalTitle = obj.optString("original_title", ""),
                    year = relYear,
                    rating = obj.optDouble("vote_average", 0.0),
                    overview = overview,
                    posterPath = obj.optString("poster_path", "")
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveApiBase(proxyHost: String): String {
        val p = proxyHost.trim()
        return if (p.isBlank()) "https://api.themoviedb.org" else normalizeHost(p)
    }

    private fun normalizeHost(raw: String): String {
        val clean = raw.trim().trimEnd('/')
        return if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) {
            clean
        } else {
            "https://$clean"
        }
    }
}
