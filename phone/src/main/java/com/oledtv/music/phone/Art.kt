package com.oledtv.music.phone

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.oledtv.music.data.NavidromeRepository
import com.oledtv.music.data.ServerConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** One shared repository (and so one set of caches) for the screens and the Android Auto service. */
object Repos {
    private var cur: Pair<ServerConfig, NavidromeRepository>? = null
    @Synchronized
    fun get(ctx: Context, cfg: ServerConfig): NavidromeRepository {
        cur?.let { if (it.first == cfg) return it.second }
        val dir = File(ctx.applicationContext.filesDir, "lib_" + MessageDigest.getInstance("MD5")
            .digest((cfg.url + cfg.username).toByteArray()).joinToString("") { "%02x".format(it) }.take(8))
        return NavidromeRepository(cfg, dir).also { cur = cfg to it }
    }
    fun get(ctx: Context): NavidromeRepository? = Prefs.load(ctx)?.let { get(ctx, it) }
}

/** Stream quality chosen in Settings: 0 = original file, otherwise an MP3 at that bit rate. */
object StreamQuality {
    @Volatile var kbps = 0
    fun label(k: Int) = when (k) { 0 -> "Original (best quality)"; 320 -> "High (MP3 320 kbps)"; else -> "Light (MP3 $k kbps)" }
    val options = listOf(0, 320, 192)
}

class PhoneApplication : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        StreamQuality.kbps = Prefs.quality(this)
        // Warm the artist list in the background so the first screen is instant.
        Thread { try { kotlinx.coroutines.runBlocking { Repos.get(this@PhoneApplication)?.warm() } } catch (_: Exception) { } }.start()
    }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient(ArtHttp.client)
        .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.20).build() }
        .diskCache { DiskCache.Builder().directory(File(cacheDir, "img")).maxSizeBytes(150L * 1024 * 1024).build() }
        .respectCacheHeaders(false) // cover URLs never change, so never re-ask the server
        .crossfade(false)
        .build()
}

object ArtHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .addInterceptor { chain ->
            var attempt = 0
            while (true) {
                try { return@addInterceptor chain.proceed(chain.request()) }
                catch (e: IOException) {
                    if (chain.call().isCanceled() || ++attempt >= 3) throw e
                    try { Thread.sleep(250L * attempt) } catch (_: InterruptedException) { throw e }
                }
            }
            @Suppress("UNREACHABLE_CODE") throw IOException("unreachable")
        }
        .build()
}

/**
 * Hands small cover images to Android Auto (and the notification) as content:// files read from OUR process.
 * Auto then never has to fetch from the server itself (slow, unauthenticated-looking, often times out - the
 * "blank squares"); each cover is downloaded once at a small size, cached on disk and retried on failure.
 */
class ArtProvider : ContentProvider() {
    companion object {
        const val AUTH = "com.oledtv.music.phone.art"
        fun uri(coverId: String?, size: Int): Uri? =
            coverId?.takeIf { it.isNotBlank() }?.let {
                Uri.Builder().scheme("content").authority(AUTH).appendPath(it).appendQueryParameter("s", size.toString()).build()
            }
    }

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = context ?: throw FileNotFoundException()
        val id = uri.lastPathSegment ?: throw FileNotFoundException()
        val size = (uri.getQueryParameter("s")?.toIntOrNull() ?: 300).coerceIn(64, 1000)
        val dir = File(ctx.cacheDir, "art").apply { mkdirs() }
        val name = MessageDigest.getInstance("MD5").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
        val f = File(dir, "${name}_$size.jpg")
        if (!f.exists() || f.length() == 0L) {
            val repo = Repos.get(ctx) ?: throw FileNotFoundException()
            val url = repo.coverArtUrl(id, size) ?: throw FileNotFoundException()
            try {
                ArtHttp.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (!r.isSuccessful) throw FileNotFoundException("HTTP ${r.code}")
                    val tmp = File(dir, "$name.$size.tmp")
                    tmp.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
                    if (tmp.length() == 0L || !tmp.renameTo(f)) throw FileNotFoundException()
                }
            } catch (e: IOException) { throw FileNotFoundException(e.message) }
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "image/jpeg"
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}
