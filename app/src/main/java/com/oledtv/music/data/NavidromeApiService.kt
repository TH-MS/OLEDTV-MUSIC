package com.oledtv.music.data

import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.GET
import retrofit2.http.Query
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

// ───────────────────────── Config & auth ─────────────────────────

data class ServerConfig(val url: String, val username: String, val password: String) {
    val baseUrl: String
        get() {
            var u = url.trim()
            if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
            if (!u.endsWith("/")) u += "/"
            return u
        }
}

/** Subsonic token auth: t = md5(password + salt). */
object SubsonicAuth {
    fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    fun randomSalt(): String {
        val b = ByteArray(8); SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    fun params(user: String, password: String, salt: String = randomSalt()): Map<String, String> = mapOf(
        "u" to user,
        "t" to md5(password + salt),
        "s" to salt,
        "v" to "1.16.1",
        "c" to "OLEDTVMusic",
        "f" to "json",
    )
}

// ───────────────────────── DTOs ─────────────────────────

interface SubsonicBody { val status: String?; val error: SubsonicError? }
data class SubsonicError(val code: Int?, val message: String?)
data class SubsonicResponse<T>(@SerializedName("subsonic-response") val response: T?)

data class PingBody(override val status: String?, override val error: SubsonicError?) : SubsonicBody

data class ArtistsBody(override val status: String?, override val error: SubsonicError?, val artists: ArtistsDto?) : SubsonicBody
data class ScanBody(override val status: String?, override val error: SubsonicError?, val scanStatus: ScanDto?) : SubsonicBody
data class ScanDto(val scanning: Boolean?, val count: Long?)
data class ArtistsDto(val index: List<IndexDto>?)
data class IndexDto(val name: String?, val artist: List<ArtistDto>?)
// Every parameter has a default so a field missing from the server response can never leave a null in a non-null property.
data class ArtistDto(val id: String = "", val name: String = "", val albumCount: Int? = null, val coverArt: String? = null)

data class ArtistBody(override val status: String?, override val error: SubsonicError?, val artist: ArtistWithAlbums?) : SubsonicBody
data class ArtistWithAlbums(val id: String?, val name: String?, val album: List<AlbumDto>?)

data class AlbumList2Body(override val status: String?, override val error: SubsonicError?, val albumList2: AlbumList2Dto?) : SubsonicBody
data class AlbumList2Dto(val album: List<AlbumDto>?)

data class AlbumDto(
    val id: String = "", val name: String = "", val artist: String? = null, val artistId: String? = null,
    val year: Int? = null, val coverArt: String? = null, val songCount: Int? = null, val duration: Int? = null,
    val sortName: String? = null,
)

data class AlbumBody(override val status: String?, override val error: SubsonicError?, val album: AlbumWithSongs?) : SubsonicBody
data class AlbumWithSongs(val id: String?, val name: String?, val artist: String?, val year: Int?, val coverArt: String?, val song: List<SongDto>?, val sortName: String? = null)
data class SongDto(
    val id: String = "", val title: String = "", val album: String? = null, val artist: String? = null, val albumId: String? = null,
    val track: Int? = null, val discNumber: Int? = null, val duration: Int? = null, val coverArt: String? = null,
    val path: String? = null,
)

data class LyricsBody(override val status: String?, override val error: SubsonicError?, val lyrics: LegacyLyrics?) : SubsonicBody
data class LegacyLyrics(val artist: String?, val title: String?, val value: String?)

data class LyricsListBody(override val status: String?, override val error: SubsonicError?, val lyricsList: LyricsListDto?) : SubsonicBody
data class LyricsListDto(val structuredLyrics: List<StructuredLyrics>?)
data class StructuredLyrics(val lang: String?, val synced: Boolean?, val offset: Long?, val line: List<StructuredLine>?)
data class StructuredLine(val start: Long?, val value: String?)

// ───────────────────────── Retrofit interface ─────────────────────────

interface NavidromeApiService {
    @GET("rest/ping.view") suspend fun ping(): SubsonicResponse<PingBody>

    /** Navidrome returns Album Artists here. */
    @GET("rest/getArtists.view") suspend fun getArtists(): SubsonicResponse<ArtistsBody>
    @GET("rest/startScan.view") suspend fun startScan(): SubsonicResponse<ScanBody>
    @GET("rest/getScanStatus.view") suspend fun getScanStatus(): SubsonicResponse<ScanBody>

    @GET("rest/getArtist.view") suspend fun getArtist(@Query("id") id: String): SubsonicResponse<ArtistBody>

    @GET("rest/getAlbum.view") suspend fun getAlbum(@Query("id") id: String): SubsonicResponse<AlbumBody>

    @GET("rest/getAlbumList2.view")
    suspend fun getAlbumList2(
        @Query("type") type: String,
        @Query("size") size: Int,
        @Query("offset") offset: Int,
    ): SubsonicResponse<AlbumList2Body>

    /** OpenSubsonic: embedded / sidecar .lrc exposed as structured lyrics (synced when timestamps exist). */
    @GET("rest/getLyricsBySongId.view")
    suspend fun getLyricsBySongId(@Query("id") id: String): SubsonicResponse<LyricsListBody>

    /** Classic Subsonic fallback. */
    @GET("rest/getLyrics.view")
    suspend fun getLyrics(@Query("artist") artist: String, @Query("title") title: String): SubsonicResponse<LyricsBody>
}

// ───────────────────────── Lyrics models & LRC parser ─────────────────────────

data class LyricLine(val timeMs: Long, val text: String)

/** [serverError]: the server could not be asked (network trouble even after retries) - "no lyrics" would be a wrong conclusion. */
data class Lyrics(val synced: List<LyricLine> = emptyList(), val plain: String? = null, val serverError: Boolean = false) {
    val isEmpty get() = synced.isEmpty() && plain.isNullOrBlank()
    companion object { val EMPTY = Lyrics() }
}

object LrcParser {
    private val stamp = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")

    fun parse(text: String): List<LyricLine> {
        val out = ArrayList<LyricLine>()
        for (raw in text.lines()) {
            val matches = stamp.findAll(raw).toList()
            if (matches.isEmpty()) continue
            val body = raw.substring(matches.last().range.last + 1).trim()
            if (body.isEmpty()) continue
            for (m in matches) {
                val min = m.groupValues[1].toLong()
                val sec = m.groupValues[2].toLong()
                val frac = m.groupValues[3]
                val ms = when (frac.length) { 0 -> 0L; 1 -> frac.toLong() * 100; 2 -> frac.toLong() * 10; else -> frac.take(3).toLong() }
                out += LyricLine(min * 60_000 + sec * 1_000 + ms, body)
            }
        }
        return out.sortedBy { it.timeMs }
    }
}

// ───────────────────────── Repository ─────────────────────────

class NavidromeRepository(val config: ServerConfig, private val cacheDir: java.io.File? = null, private val rewrite: Interceptor? = null) {

    /** Retries a failed API call a couple of times with a short pause: mobile links drop single requests. */
    private val retryInterceptor = Interceptor { chain ->
        var attempt = 0
        while (true) {
            try { return@Interceptor chain.proceed(chain.request()) }
            catch (e: IOException) {
                if (chain.call().isCanceled() || ++attempt >= 3) throw e
                try { Thread.sleep(300L * attempt) } catch (_: InterruptedException) { throw e }
            }
        }
        @Suppress("UNREACHABLE_CODE") throw IOException("unreachable")
    }

    private val bg = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private val gson = com.google.gson.Gson()
    private fun safe(id: String) = id.replace(Regex("[^A-Za-z0-9_-]"), "_")
    private fun <T> diskRead(name: String, type: java.lang.reflect.Type): T? {
        val d = cacheDir ?: return null
        return try { val f = java.io.File(d, name); if (f.exists()) gson.fromJson<T>(f.readText(), type) else null } catch (e: Exception) { null }
    }
    private fun diskWrite(name: String, value: Any) {
        val d = cacheDir ?: return
        try { d.mkdirs(); java.io.File(d, name).writeText(gson.toJson(value)) } catch (_: Exception) { }
    }
    private val artistsType = object : com.google.gson.reflect.TypeToken<List<ArtistDto>>() {}.type
    private val albumsType = object : com.google.gson.reflect.TypeToken<List<AlbumDto>>() {}.type
    private val songsType = object : com.google.gson.reflect.TypeToken<List<SongDto>>() {}.type


    private val authInterceptor = Interceptor { chain ->
        val req = chain.request()
        val url = req.url.newBuilder().apply {
            SubsonicAuth.params(config.username, config.password).forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        chain.proceed(req.newBuilder().url(url).build())
    }

    private val http = OkHttpClient.Builder()
        .addInterceptor(retryInterceptor)
        .apply { rewrite?.let { addInterceptor(it) } }
        .addInterceptor(authInterceptor)
        .connectTimeout(if (cacheDir != null) 8 else 15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    val api: NavidromeApiService = Retrofit.Builder()
        .baseUrl(config.baseUrl)
        .client(http)
        .addConverterFactory(GsonConverterFactory.create())
        .build()
        .create(NavidromeApiService::class.java)

    // Small in-memory caches so back-navigation is instant on low-RAM hardware.
    private var artistsCache: List<ArtistDto>? = null
    private val albumsCache = HashMap<String, List<AlbumDto>>()
    private val songsCache = HashMap<String, List<SongDto>>()

    // Synchronous peeks: screens start with cached data already in hand (no "Loading" frame).
    // With a cache folder, a copy kept on the device is shown instantly and quietly refreshed in the background.
    fun cachedArtists(): List<ArtistDto>? = artistsCache ?: diskRead<List<ArtistDto>>("artists.json", artistsType)
        ?.takeIf { it.isNotEmpty() }?.also { artistsCache = it; bg.launch { try { refetchArtists() } catch (_: Exception) { } } }
    fun cachedAlbums(artistId: String): List<AlbumDto>? = albumsCache[artistId]
        ?: diskRead<List<AlbumDto>>("albums_${safe(artistId)}.json", albumsType)?.takeIf { it.isNotEmpty() }
            ?.also { albumsCache[artistId] = it; bg.launch { try { refetchAlbums(artistId) } catch (_: Exception) { } } }
    fun cachedSongs(albumId: String): List<SongDto>? = songsCache[albumId]
        ?: diskRead<List<SongDto>>("songs_${safe(albumId)}.json", songsType)?.takeIf { it.isNotEmpty() }
            ?.also { songsCache[albumId] = it; bg.launch { try { refetchSongs(albumId) } catch (_: Exception) { } } }

    /** Warms the artist list (and its on-device copy) so the first screen is instant. */
    suspend fun warm() { try { artists() } catch (_: Exception) { } }

    private fun <T : SubsonicBody> SubsonicResponse<T>.unwrap(): T {
        val body = response ?: throw IOException("Empty server response")
        if (body.status != "ok") throw IOException(body.error?.message ?: "Server error")
        return body
    }

    suspend fun ping() { api.ping().unwrap() }

    /**
     * Asks the server to look for new files (needs permission on the server; if refused we still re-read what it
     * already has), waits for the scan to finish, then drops every cache. Returns a short status message.
     */
    suspend fun refreshLibrary(): String {
        val before = snapshot()
        var scanned = false
        try {
            api.startScan().unwrap()
            scanned = true
            for (i in 0 until 120) {
                kotlinx.coroutines.delay(1_000)
                if (api.getScanStatus().unwrap().scanStatus?.scanning != true) break
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: IOException) { if (!scanned && isUnreachable(e)) throw e }
        artistsCache = null; albumsCache.clear(); songsCache.clear()
        cacheDir?.listFiles()?.forEach { it.delete() }
        val after = snapshot()
        val parts = ArrayList<String>()
        (after.artists - before.artists).takeIf { it > 0 }?.let { parts += if (it == 1) "1 new artist" else "$it new artists" }
        (after.albums - before.albums).takeIf { it > 0 }?.let { parts += if (it == 1) "1 new album" else "$it new albums" }
        (after.tracks - before.tracks).takeIf { it > 0 }?.let { parts += if (it == 1) "1 new track" else "$it new tracks" }
        return when {
            parts.isNotEmpty() -> "Library updated: " + parts.joinToString(", ")
            scanned -> "No new music found"
            else -> "Library reloaded (server did not allow a scan) - no new music found"
        }
    }

    private class Snapshot(val artists: Int, val albums: Int, val tracks: Int)

    /** Counts of artists, albums and tracks as the server reports them (new tracks in an existing album change the track count). */
    private suspend fun snapshot(): Snapshot {
        val artistCount = api.getArtists().unwrap().artists?.index.orEmpty().sumOf { it.artist.orEmpty().size }
        var albums = 0
        var tracks = 0
        var offset = 0
        while (true) {
            val page = api.getAlbumList2("alphabeticalByName", 500, offset).unwrap().albumList2?.album.orEmpty()
            albums += page.size
            tracks += page.sumOf { it.songCount ?: 0 }
            if (page.size < 500) break
            offset += 500
        }
        return Snapshot(artistCount, albums, tracks)
    }

    /** Album Artists only, alphabetical. */
    suspend fun artists(): List<ArtistDto> {
        cachedArtists()?.let { return it }
        return refetchArtists()
    }

    private suspend fun refetchArtists(): List<ArtistDto> {
        val primary = api.getArtists().unwrap().artists?.index.orEmpty()
            .flatMap { it.artist.orEmpty() }
        val result = primary.ifEmpty { artistsFromAlbumList() }
            .sortedBy { artistSortKey(it.name) }
        artistsCache = result
        diskWrite("artists.json", result)
        return result
    }

    /** Fallback built from getAlbumList2 grouped by album artist. */
    private suspend fun artistsFromAlbumList(): List<ArtistDto> {
        val albums = ArrayList<AlbumDto>()
        var offset = 0
        while (true) {
            val page = api.getAlbumList2("alphabeticalByArtist", 500, offset).unwrap().albumList2?.album.orEmpty()
            albums += page
            if (page.size < 500) break
            offset += 500
        }
        return albums.filter { it.artistId != null && it.artist != null }
            .groupBy { it.artistId!! }
            .map { (id, list) -> ArtistDto(id, list.first().artist!!, list.size, null) }
    }

    /**
     * Albums of one album artist: by release year (unknown last). ONLY albums sharing a year are looked at further:
     * those with a real "Sort Album" tag come first, in that tag's order (e.g. "1969 A" before "1969 B"); the rest
     * follow alphabetically. Albums with a unique year keep their place whatever their Sort Album says.
     */
    suspend fun albumsOf(artistId: String): List<AlbumDto> {
        cachedAlbums(artistId)?.let { return it }
        return refetchAlbums(artistId)
    }

    private val tieGate = kotlinx.coroutines.sync.Semaphore(4)

    private suspend fun refetchAlbums(artistId: String): List<AlbumDto> {
        var albums = api.getArtist(artistId).unwrap().artist?.album.orEmpty()
        val tiedYears = albums.groupBy { it.year }.filterValues { it.size > 1 }.keys
        if (tiedYears.isNotEmpty()) {
            // Some servers leave the sort name out of album LISTS; for the tied albums only, ask the album itself.
            albums = coroutineScope {
                albums.map { a ->
                    if (a.year in tiedYears && a.sortName == null) async {
                        val sn = try { tieGate.withPermit { kotlinx.coroutines.withTimeoutOrNull(5_000) { api.getAlbum(a.id).unwrap().album?.sortName } } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
                        a.copy(sortName = sn ?: "")
                    } else async { a }
                }.awaitAll()
            }
        }
        // "Real" = present and different from the plain name (servers may echo the name when no tag exists).
        fun real(a: AlbumDto) = !a.sortName.isNullOrBlank() && !a.sortName.trim().equals(a.name.trim(), ignoreCase = true)
        val list = albums.sortedWith(
            compareBy<AlbumDto> { it.year ?: Int.MAX_VALUE }
                .thenBy { if (it.year in tiedYears && real(it)) 0 else 1 }
                .thenBy { if (it.year in tiedYears && real(it)) albumSortKey(it.sortName!!) else albumSortKey(it.name) },
        )
        albumsCache[artistId] = list
        diskWrite("albums_${safe(artistId)}.json", list)
        return list
    }

    suspend fun songsOf(albumId: String): List<SongDto> {
        cachedSongs(albumId)?.let { return it }
        return refetchSongs(albumId)
    }

    private suspend fun refetchSongs(albumId: String): List<SongDto> {
        val list = layoutTracks(api.getAlbum(albumId).unwrap().album?.song.orEmpty()).map { it.song }
        songsCache[albumId] = list
        if (list.isNotEmpty()) diskWrite("songs_${safe(albumId)}.json", list)
        return list
    }

    suspend fun lyrics(songId: String, artist: String, title: String): Lyrics {
        var serverError = false
        // A dropped or slow request is retried (0.7 s, then 1.5 s) instead of being mistaken for "this song has no lyrics".
        suspend fun <T> attempt(block: suspend () -> T): T? {
            for (i in 0..2) {
                try { return block() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (!isTransient(e)) return null
                    if (i == 2) serverError = true else kotlinx.coroutines.delay(if (i == 0) 700L else 1_500L)
                }
            }
            return null
        }

        val first = attempt { api.getLyricsBySongId(songId).unwrap().lyricsList?.structuredLyrics.orEmpty() }
        val all = first.orEmpty()
        val synced = all.firstOrNull { it.synced == true && !it.line.isNullOrEmpty() }
        if (synced != null) {
            val off = synced.offset ?: 0L
            return Lyrics(synced = synced.line.orEmpty().map { LyricLine((it.start ?: 0L) + off, it.value.orEmpty().trim()) }
                .filter { it.text.isNotEmpty() }.sortedBy { it.timeMs })
        }
        val plain = all.firstOrNull { !it.line.isNullOrEmpty() }
        if (plain != null) return Lyrics(plain = plain.line.orEmpty().joinToString("\n") { it.value.orEmpty() }.trim())

        // The old by-name call only matters when the modern one is unsupported; if it answered "none", asking again just costs time.
        val v = if (first == null && !serverError) attempt { api.getLyrics(artist, title).unwrap().lyrics?.value } else null
        if (!v.isNullOrBlank()) {
            val parsed = LrcParser.parse(v)
            return if (parsed.isNotEmpty()) Lyrics(synced = parsed) else Lyrics(plain = v.trim())
        }
        return Lyrics(serverError = serverError)
    }

    // URL builders. Cover art uses a deterministic salt so Coil's memory/disk cache keys stay stable.
    private fun urlFor(path: String, params: Map<String, String>, extra: Map<String, String>): String {
        val b = config.baseUrl.toHttpUrl().newBuilder().addPathSegments(path)
        params.forEach { (k, v) -> b.addQueryParameter(k, v) }
        extra.forEach { (k, v) -> b.addQueryParameter(k, v) }
        return b.build().toString()
    }

    /** [maxKbps] > 0 asks the server for an MP3 at that bit rate (lighter on mobile data); 0 = original file. */
    fun streamUrl(songId: String, maxKbps: Int = 0): String =
        urlFor("rest/stream.view", SubsonicAuth.params(config.username, config.password),
            if (maxKbps > 0) mapOf("id" to songId, "maxBitRate" to maxKbps.toString(), "format" to "mp3") else mapOf("id" to songId))

    fun coverArtUrl(coverArtId: String?, sizePx: Int): String? {
        if (coverArtId.isNullOrBlank()) return null
        val salt = SubsonicAuth.md5(config.username).take(12)
        return urlFor("rest/getCoverArt.view", SubsonicAuth.params(config.username, config.password, salt),
            mapOf("id" to coverArtId, "size" to sizePx.toString()))
    }
}


/** A transport failure (timeout, reset, DNS...) as opposed to the server answering with an error. Worth retrying. */
fun isTransient(e: Throwable): Boolean = e is java.io.IOException && e.javaClass != java.io.IOException::class.java

/** True when the failure just means the server cannot be reached (off, wrong address, no network). */
fun isUnreachable(e: Throwable): Boolean =
    e is java.io.IOException && e !is javax.net.ssl.SSLException || (e.cause?.let { isUnreachable(it) } == true)

/** Short, human wording for a failed request. */
fun friendlyError(e: Throwable): String =
    if (isUnreachable(e)) "Server offline / unreachable" else (e.message ?: "Network error")
