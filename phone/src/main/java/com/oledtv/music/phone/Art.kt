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
        return NavidromeRepository(cfg, dir, Endpoint.interceptor).also { cur = cfg to it }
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
        // The car service can start without the app screen ever opening, so apply the mobile-data-only choice here too.
        NetPolicy.apply(this, Prefs.mobileOnly(this))
        Endpoint.configure(this)
        LibrarySync.startIfDue(this)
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
        .addInterceptor(Endpoint.interceptor)
        .build()
}

/**
 * Hands small cover images to Android Auto (and the notification) as content:// files read from OUR process.
 * Auto then never has to fetch from the server itself (slow, unauthenticated-looking, often times out - the
 * "blank squares"); each cover is downloaded once at a small size, cached on disk and retried on failure.
 */
object CoverStore {
    private val gate = java.util.concurrent.Semaphore(6)

    fun file(ctx: Context, id: String, size: Int): File {
        val dir = File(ctx.cacheDir, "art").apply { mkdirs() }
        val name = MessageDigest.getInstance("MD5").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, "${name}_$size.jpg")
    }

    /** The cached cover, downloading it first if needed. Throws IOException when it cannot be had. */
    fun get(ctx: Context, repo: NavidromeRepository, id: String, size: Int): File {
        val f = file(ctx, id, size)
        if (f.exists() && f.length() > 0L) return f
        val url = repo.coverArtUrl(id, size) ?: throw FileNotFoundException()
        gate.acquire()
        try {
            if (f.exists() && f.length() > 0L) return f
            ArtHttp.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) throw FileNotFoundException("HTTP ${r.code}")
                val tmp = File.createTempFile("dl", ".tmp", f.parentFile)
                try {
                    tmp.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
                    if (tmp.length() == 0L || !tmp.renameTo(f)) throw FileNotFoundException()
                } finally { tmp.delete() }
            }
        } finally { gate.release() }
        return f
    }
}

/**
 * Hands small cover images to Android Auto (and the notification) as content:// files read from OUR process.
 * Covers are downloaded once at one small size, kept on disk and retried on failure. Track lists use generated
 * number tiles (/num/N) instead, which need no network at all.
 */
class ArtProvider : ContentProvider() {
    companion object {
        const val AUTH = "com.oledtv.music.phone.art"
        /** Small thumbnails (fast, ~6 KB) for every list; NOW is for the playing track, shown instantly from the thumbnail if the big one is not saved yet. */
        const val SIZE = 160
        const val NOW = 320
        fun uri(coverId: String?, size: Int = SIZE): Uri? =
            coverId?.takeIf { it.isNotBlank() }?.let {
                Uri.Builder().scheme("content").authority(AUTH).appendPath("c").appendPath(it).appendQueryParameter("s", size.toString()).build()
            }
        fun numberUri(n: Int): Uri = Uri.Builder().scheme("content").authority(AUTH).appendPath("num").appendPath(n.toString()).build()
    }

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = context ?: throw FileNotFoundException()
        return ParcelFileDescriptor.open(artFileFor(ctx, uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "image/*"
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}

// ───────────── shared by the content provider, the session's bitmap loader and the browse lists ─────────────

internal fun numberFile(ctx: Context, n: Int): File {
    val f = File(File(ctx.cacheDir, "art").apply { mkdirs() }, "num_$n.png")
    if (!f.exists() || f.length() == 0L) {
        val px = 160
        val bmp = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        c.drawColor(0xFF2B2B2B.toInt())
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt(); textAlign = android.graphics.Paint.Align.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            textSize = if (n < 100) px * 0.55f else px * 0.4f
        }
        c.drawText(n.toString(), px / 2f, px / 2f - (paint.descent() + paint.ascent()) / 2f, paint)
        val tmp = File.createTempFile("num", ".tmp", f.parentFile)
        tmp.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        tmp.renameTo(f)
    }
    return f
}

/** A plain tile, so a failed download never leaves Auto showing the previous (wrong) cover. */
internal fun placeholderFile(ctx: Context): File {
    val f = File(File(ctx.cacheDir, "art").apply { mkdirs() }, "placeholder.png")
    if (!f.exists() || f.length() == 0L) {
        val bmp = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(bmp).drawColor(0xFF2B2B2B.toInt())
        val tmp = File.createTempFile("ph", ".tmp", f.parentFile)
        tmp.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        tmp.renameTo(f)
    }
    return f
}

/** Resolves one of our art URIs to a local image file (downloading if needed); never throws for a bad cover. */
internal fun artFileFor(ctx: Context, uri: Uri): File {
    val seg = uri.pathSegments
    return try {
        when {
            seg.size >= 2 && seg[0] == "num" -> numberFile(ctx, seg[1].toIntOrNull() ?: 0)
            seg.size >= 2 && seg[0] == "c" -> {
                val size = (uri.getQueryParameter("s")?.toIntOrNull() ?: ArtProvider.SIZE).coerceIn(64, 1000)
                val repo = Repos.get(ctx) ?: throw FileNotFoundException()
                val big = CoverStore.file(ctx, seg[1], size)
                val small = CoverStore.file(ctx, seg[1], ArtProvider.SIZE)
                if (size > ArtProvider.SIZE && !(big.exists() && big.length() > 0L) && small.exists() && small.length() > 0L) {
                    Thread { try { CoverStore.get(ctx, repo, seg[1], size) } catch (_: Exception) { } }.start()
                    small
                } else CoverStore.get(ctx, repo, seg[1], size)
            }
            else -> throw FileNotFoundException()
        }
    } catch (e: IOException) { placeholderFile(ctx) }
}

/** Bytes of an already-saved image for a browse item (no network), or null if it is not saved yet. */
internal fun savedArtBytes(ctx: Context, uri: Uri?): ByteArray? {
    val seg = uri?.pathSegments ?: return null
    val f = when {
        seg.size >= 2 && seg[0] == "num" -> numberFile(ctx, seg[1].toIntOrNull() ?: 0)
        seg.size >= 2 && seg[0] == "c" -> CoverStore.file(ctx, seg[1], ArtProvider.SIZE)
        else -> return null
    }
    return try { if (f.exists() && f.length() in 1..60_000) f.readBytes() else null } catch (_: IOException) { null }
}

/**
 * Gives the media session its images straight from our own files, in-process. Android Auto's Now Playing and the
 * notification then get a ready bitmap instead of having to fetch a URI themselves.
 */
@androidx.media3.common.util.UnstableApi
class ArtBitmapLoader(private val ctx: Context) : androidx.media3.common.util.BitmapLoader {
    private val exec = java.util.concurrent.Executors.newFixedThreadPool(3)

    private fun run(block: () -> android.graphics.Bitmap): com.google.common.util.concurrent.ListenableFuture<android.graphics.Bitmap> {
        val fut = com.google.common.util.concurrent.SettableFuture.create<android.graphics.Bitmap>()
        exec.execute { try { fut.set(block()) } catch (t: Throwable) { fut.setException(t) } }
        return fut
    }

    override fun supportsMimeType(mimeType: String) = mimeType.startsWith("image/")

    override fun decodeBitmap(data: ByteArray) = run {
        android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size) ?: throw IOException("Could not decode image")
    }

    override fun loadBitmap(uri: Uri) = run {
        val f = if (uri.authority == ArtProvider.AUTH) artFileFor(ctx, uri) else throw IOException("Unsupported image address")
        android.graphics.BitmapFactory.decodeFile(f.path) ?: throw IOException("Could not decode image")
    }
}
