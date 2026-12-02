package com.oledtv.music.data

import android.content.Context
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Outcome of an online synced-lyrics lookup. */
sealed interface OnlineResult {
    data class Found(val lines: List<LyricLine>, val english: Boolean) : OnlineResult
    data object NotFound : OnlineResult
    /** Network trouble: nothing is remembered, so the next play retries. */
    data object Failed : OnlineResult
}

/**
 * Looks up time-synced lyrics on LRCLIB (lrclib.net: free, no key) for songs that have none on the server.
 * Every answer is remembered on this device (found lyrics, and "nothing found" for 30 days), so a song is
 * never searched twice. Runs entirely off the main thread and is cancelled when the song is skipped.
 */
class OnlineLyrics private constructor(context: Context) {
    private val dir = File(context.applicationContext.filesDir, "lyrics").apply { mkdirs() }
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(7, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS)
        .build()

    private fun key(artist: String, title: String, album: String, durSec: Int): String {
        val raw = "v5|${artist.trim().lowercase()}|${title.trim().lowercase()}|${album.trim().lowercase()}|$durSec"
        return MessageDigest.getInstance("SHA-1").digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    // Lookups run in their own scope so that a song skipped mid-search still finishes (and caches) its answer,
    // and so that the same song is never searched twice at once (e.g. prefetch + the song actually starting).
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inflight = ConcurrentHashMap<String, Deferred<OnlineResult>>()

    /** Fire-and-forget: warms the cache for the song that plays next, so its lyrics are instant. */
    fun prefetch(artist: String, title: String, album: String, durationMs: Long) {
        scope.launch { try { find(artist, title, album, durationMs) } catch (_: Exception) { } }
    }

    suspend fun find(artist: String, title: String, album: String, durationMs: Long): OnlineResult {
        if (title.isBlank()) return OnlineResult.NotFound
        val durSec = (durationMs / 1000).toInt()
        val k = key(artist, title, album, durSec)
        val job = inflight.getOrPut(k) { scope.async { findUncached(artist, title, album, durSec, k) } }
        try { return job.await() } finally { if (job.isCompleted) inflight.remove(k, job) }
    }

    private suspend fun findUncached(artist: String, title: String, album: String, durSec: Int, k: String): OnlineResult {
        val lrc = File(dir, "$k.lrc")
        val none = File(dir, "$k.none")
        val cached = withContext(Dispatchers.IO) {
            when {
                lrc.exists() -> LrcParser.parse(lrc.readText()).takeIf { it.isNotEmpty() }?.let { OnlineResult.Found(it, LyricsLang.looksEnglish(it.joinToString("\n") { l -> l.text })) }
                none.exists() && System.currentTimeMillis() - none.lastModified() < NOT_FOUND_TTL_MS -> OnlineResult.NotFound
                else -> null
            }
        }
        if (cached != null) return cached

        return try {
            val hit = retrying { search(artist, title, album, durSec) }
            if (hit.text == null && hit.uncertain) return OnlineResult.Failed // a provider could not be asked: remember nothing
            withContext(Dispatchers.IO) {
                if (hit.text != null) { lrc.writeText(hit.text); none.delete() }
                else if (durSec > 0) { none.writeText("0") }
                Unit
            }
            val lines = hit.text?.let { LrcParser.parse(it) }.orEmpty()
            if (lines.isNotEmpty()) OnlineResult.Found(lines, LyricsLang.looksEnglish(lines.joinToString("\n") { it.text })) else OnlineResult.NotFound
        } catch (e: CancellationException) { throw e } catch (e: Exception) { OnlineResult.Failed }
    }

    private class Cand(val text: String, val diff: Double, val english: Boolean)
    private class Hit(val text: String?, val uncertain: Boolean)

    private fun pick(c: List<Cand>): String? = (c.filter { it.english }.minByOrNull { it.diff } ?: c.minByOrNull { it.diff })?.text

    private fun cand(o: com.google.gson.JsonObject, durSec: Int): Cand? {
        val s = o.get("syncedLyrics")?.takeIf { !it.isJsonNull }?.asString ?: return null
        if (s.isBlank()) return null
        val d = o.get("duration")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0
        val diff = if (durSec > 0 && d > 0) kotlin.math.abs(d - durSec) else 0.0
        if (durSec > 0 && d > 0 && diff > DUR_TOLERANCE) return null
        return Cand(s, diff, LyricsLang.looksEnglish(LrcParser.parse(s).joinToString("\n") { it.text }))
    }

    private suspend fun lrclibGet(artist: String, t: String, album: String, durSec: Int): List<Cand> {
        val url = "https://lrclib.net/api/get".toHttpUrl().newBuilder()
            .addQueryParameter("artist_name", artist).addQueryParameter("track_name", t)
            .apply { if (album.isNotBlank()) addQueryParameter("album_name", album) }
            .apply { if (durSec > 0) addQueryParameter("duration", durSec.toString()) }.build()
        return call(url.toString()).use { r ->
            if (r.isSuccessful) listOfNotNull(cand(JsonParser.parseString(r.body?.string().orEmpty()).asJsonObject, durSec))
            else if (r.code == 404) emptyList() else throw IOException("HTTP ${r.code}")
        }
    }

    /** [fuzzy] false = send our artist (precise); true = title-only search whose results must overlap our artist name. */
    private suspend fun lrclibSearch(artist: String, t: String, durSec: Int, fuzzy: Boolean = false): List<Cand> {
        val b = "https://lrclib.net/api/search".toHttpUrl().newBuilder().addQueryParameter("track_name", t)
        if (!fuzzy) b.addQueryParameter("artist_name", artist)
        fun norm(x: String) = x.lowercase().replace(Regex("[^a-z0-9 ]"), " ").split(' ').filter { it.isNotBlank() && it != "the" && it != "and" }
        val want = norm(artist).toSet()
        return call(b.build().toString()).use { r ->
            if (r.isSuccessful) {
                JsonParser.parseString(r.body?.string().orEmpty()).asJsonArray.mapNotNull { e ->
                    val o = e.asJsonObject
                    // "Tom Petty" (our library) vs "Tom Petty & The Heartbreakers" (LRCLIB): accept when ours is contained in theirs.
                    if (fuzzy) {
                        val a = o.get("artistName")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                        if (want.isEmpty() || !norm(a).toSet().containsAll(want)) return@mapNotNull null
                    }
                    cand(o, durSec)
                }
            } else if (r.code == 404) emptyList() else throw IOException("HTTP ${r.code}")
        }
    }

    private suspend fun <T> soft(block: suspend () -> T): Result<T> =
        try { Result.success(block()) } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }

    /**
     * Tiered for speed. Tier 1 (the checks that nearly always answer): exact + wider LRCLIB search in parallel.
     * Tier 2, ONLY when tier 1 found nothing: tag-stripped title, fuzzy-artist search and NetEase, all started at
     * once and read in order of reliability, so the first good answer ends the search and the rest are cancelled.
     */
    private suspend fun search(artist: String, title: String, album: String, durSec: Int): Hit = coroutineScope {
        val getJob = async { lrclibGet(artist, title, album, durSec) }
        val searchJob = async { lrclibSearch(artist, title, durSec) }
        val g = getJob.await()
        if (g.any { it.english }) { coroutineContext.cancelChildren(); return@coroutineScope Hit(pick(g), false) }
        val tier1 = g + searchJob.await()
        if (tier1.isNotEmpty()) return@coroutineScope Hit(pick(tier1), false)

        val clean = cleanTitle(title)
        val cleanJob = if (clean != title) async { soft { lrclibGet(artist, clean, album, durSec) + lrclibSearch(artist, clean, durSec) } } else null
        val fuzzyJob = if (durSec > 0) async { soft { lrclibSearch(artist, clean, durSec, fuzzy = true) } } else null
        val neteaseJob = async { soft { fetchNetEase(artist, title, durSec) } }
        var uncertain = false
        val cr = cleanJob?.await()
        if (cr != null) { if (cr.isFailure) uncertain = true else if (cr.getOrThrow().isNotEmpty()) { coroutineContext.cancelChildren(); return@coroutineScope Hit(pick(cr.getOrThrow()), false) } }
        val fr = fuzzyJob?.await()
        if (fr != null) { if (fr.isFailure) uncertain = true else if (fr.getOrThrow().isNotEmpty()) { coroutineContext.cancelChildren(); return@coroutineScope Hit(pick(fr.getOrThrow()), false) } }
        val nr = neteaseJob.await()
        if (nr.isFailure) uncertain = true
        Hit(nr.getOrNull(), uncertain)
    }

    /** One quick retry: the first request after a quiet spell (cold connection) sometimes times out. */
    private suspend fun <T> retrying(block: suspend () -> T): T =
        try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { kotlinx.coroutines.delay(1_000); block() }

    /** NetEase Cloud Music (unofficial, best effort): best length-matched synced lyrics, English preferred; null if none. Throws on network errors. */
    private suspend fun fetchNetEase(artist: String, title: String, durSec: Int): String? {
        val ids = ArrayList<Long>()
        for (t in listOf(title, cleanTitle(title)).distinct()) {
            if (ids.isNotEmpty()) break
            val q = "https://music.163.com/api/search/get".toHttpUrl().newBuilder()
                .addQueryParameter("s", "$artist $t").addQueryParameter("type", "1").addQueryParameter("limit", "6").build()
            call(q.toString(), referer = "https://music.163.com/").use { r ->
                if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                val songs = JsonParser.parseString(r.body?.string().orEmpty()).asJsonObject.getAsJsonObject("result")?.getAsJsonArray("songs")
                if (songs != null) for (e in songs) {
                    val o = e.asJsonObject
                    val d = (o.get("duration")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0) / 1000.0
                    if (durSec > 0 && d > 0 && kotlin.math.abs(d - durSec) > DUR_TOLERANCE) continue
                    ids += o.get("id").asLong
                }
            }
        }
        // The (up to three) candidate lyric files are fetched at the same time.
        val raws = coroutineScope {
            ids.take(3).map { id ->
                async {
                    try {
                        call("https://music.163.com/api/song/lyric?id=$id&lv=1", referer = "https://music.163.com/").use { r ->
                            if (r.isSuccessful) JsonParser.parseString(r.body?.string().orEmpty()).asJsonObject.getAsJsonObject("lrc")?.get("lyric")?.takeIf { !it.isJsonNull }?.asString else null
                        }
                    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                }
            }.awaitAll()
        }
        var bestAny: String? = null
        for (raw in raws) {
            if (raw.isNullOrBlank()) continue
            val lines = LrcParser.parse(raw)
            if (lines.size < 4) continue
            if (LyricsLang.looksEnglish(lines.joinToString("\n") { it.text })) return raw
            if (bestAny == null) bestAny = raw
        }
        return bestAny
    }

    /** Stable fingerprint of a lyric set (used to avoid offering the same version twice). */
    fun signature(lines: List<LyricLine>): Int = lines.joinToString("\n") { "${it.timeMs}|${it.text}" }.hashCode()

    /**
     * "Refresh lyrics": looks for a DIFFERENT version than those already shown (`exclude` = their signatures).
     * Sources, in order of preference: every other length-matched LRCLIB version, then NetEase Cloud Music.
     * English versions win; the chosen one replaces the saved copy, so it is used from then on.
     */
    suspend fun refresh(artist: String, title: String, album: String, durationMs: Long, exclude: Set<Int>): OnlineResult {
        val durSec = (durationMs / 1000).toInt()
        data class C(val lines: List<LyricLine>, val raw: String, val diff: Double, val english: Boolean)
        val all = ArrayList<C>()
        fun add(raw: String, diff: Double) {
            val lines = LrcParser.parse(raw)
            if (lines.size < 4 || signature(lines) in exclude) return
            all += C(lines, raw, diff, LyricsLang.looksEnglish(lines.joinToString("\n") { it.text }))
        }
        var anySuccess = false
        try {
            fun lr(o: com.google.gson.JsonObject) {
                val sl = o.get("syncedLyrics")?.takeIf { !it.isJsonNull }?.asString ?: return
                val d = o.get("duration")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0
                val diff = if (durSec > 0 && d > 0) kotlin.math.abs(d - durSec) else 0.0
                if (durSec > 0 && d > 0 && diff > DUR_TOLERANCE) return
                add(sl, diff)
            }
            for (t in listOf(title, cleanTitle(title)).distinct()) {
                val get = "https://lrclib.net/api/get".toHttpUrl().newBuilder()
                    .addQueryParameter("artist_name", artist).addQueryParameter("track_name", t)
                    .apply { if (album.isNotBlank()) addQueryParameter("album_name", album) }
                    .apply { if (durSec > 0) addQueryParameter("duration", durSec.toString()) }.build()
                call(get.toString()).use { r -> if (r.isSuccessful) { anySuccess = true; lr(JsonParser.parseString(r.body?.string().orEmpty()).asJsonObject) } }
                val search = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
                    .addQueryParameter("track_name", t).addQueryParameter("artist_name", artist).build()
                call(search.toString()).use { r -> if (r.isSuccessful) { anySuccess = true; for (e in JsonParser.parseString(r.body?.string().orEmpty()).asJsonArray) lr(e.asJsonObject) } }
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { }

        // Second source: NetEase Cloud Music (best effort; any failure is simply ignored).
        try {
            val q = "https://music.163.com/api/search/get".toHttpUrl().newBuilder()
                .addQueryParameter("s", "$artist $title").addQueryParameter("type", "1").addQueryParameter("limit", "6").build()
            val ids = ArrayList<Long>()
            call(q.toString(), referer = "https://music.163.com/").use { r ->
                if (r.isSuccessful) {
                    anySuccess = true
                    val songs = JsonParser.parseString(r.body?.string().orEmpty()).asJsonObject.getAsJsonObject("result")?.getAsJsonArray("songs")
                    if (songs != null) for (e in songs) {
                        val o = e.asJsonObject
                        val d = (o.get("duration")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0) / 1000.0
                        if (durSec > 0 && d > 0 && kotlin.math.abs(d - durSec) > DUR_TOLERANCE) continue
                        ids += o.get("id").asLong
                    }
                }
            }
            for (id in ids.take(3)) {
                call("https://music.163.com/api/song/lyric?id=$id&lv=1", referer = "https://music.163.com/").use { r ->
                    if (r.isSuccessful) {
                        val raw = JsonParser.parseString(r.body?.string().orEmpty()).asJsonObject.getAsJsonObject("lrc")?.get("lyric")?.takeIf { !it.isJsonNull }?.asString
                        if (!raw.isNullOrBlank()) add(raw, 1.5)
                    }
                }
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { }

        val best = all.filter { it.english }.minByOrNull { it.diff } ?: all.minByOrNull { it.diff }
        if (best == null) return if (anySuccess) OnlineResult.NotFound else OnlineResult.Failed
        withContext(Dispatchers.IO) { File(dir, "${key(artist, title, album, durSec)}.lrc").writeText(best.raw) }
        return OnlineResult.Found(best.lines, best.english)
    }

    private suspend fun call(url: String, referer: String? = null): Response = suspendCancellableCoroutine { cont ->
        val c = http.newCall(Request.Builder().url(url).header("User-Agent", UA).apply { if (referer != null) header("Referer", referer) }.build())
        cont.invokeOnCancellation { c.cancel() }
        c.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) { if (cont.isActive) cont.resume(response) else response.close() }
        })
    }

    companion object {
        /** Title without trailing tags such as "(Album Version)", "[Explicit]", "- Remastered 2011". */
        fun cleanTitle(t: String): String {
            var s = t.trim()
            while (true) {
                val n = s.replace(Regex("\\s*[\\(\\[][^\\(\\)\\[\\]]*[\\)\\]]\\s*$"), "").trim()
                if (n == s || n.isBlank()) break
                s = n
            }
            s = s.replace(Regex("\\s+-\\s+(?:\\d{4}\\s+)?(?:remaster\\w*|live|single|album|radio|mono|stereo|edit|version|mix|demo|acoustic|bonus|deluxe|explicit)\\b.*$", RegexOption.IGNORE_CASE), "").trim()
            return s.ifBlank { t }
        }

        private const val UA = "OLEDTV-Music/1.0 (https://github.com/TH-MS/OLEDTV-MUSIC)"
        private const val DUR_TOLERANCE = 3.0
        private const val NOT_FOUND_TTL_MS = 30L * 24 * 3600 * 1000
        @Volatile private var inst: OnlineLyrics? = null
        fun get(ctx: Context): OnlineLyrics = inst ?: synchronized(this) { inst ?: OnlineLyrics(ctx).also { inst = it } }
    }
}


/** Very small language sniffing: is a block of lyrics mostly English? (Common English words vs. everything else.) */
object LyricsLang {
    private val common = setOf(
        "the", "and", "you", "your", "i", "i'm", "i'll", "i've", "my", "we", "it", "it's", "is", "of", "to", "that", "this",
        "with", "for", "are", "was", "be", "not", "but", "just", "can", "don't", "all", "have", "from", "they", "what",
        "when", "will", "there", "so", "if", "one", "like", "know", "got", "baby", "love", "me", "he", "she", "her", "him",
        "up", "out", "back", "now", "see", "way", "oh", "yeah", "come", "go", "need", "want", "never", "ever", "been",
    )
    private val split = Regex("[^\\p{L}']+")

    private fun ratio(text: String): Pair<Double, Int> {
        val w = text.lowercase().split(split).filter { it.isNotEmpty() }
        if (w.isEmpty()) return 0.0 to 0
        return w.count { it in common }.toDouble() / w.size to w.size
    }

    fun looksEnglish(text: String): Boolean { val (r, n) = ratio(text); return n < 20 || r >= 0.17 }
    fun clearlyNonEnglish(text: String): Boolean { val (r, n) = ratio(text); return n >= 40 && r < 0.07 }
}
