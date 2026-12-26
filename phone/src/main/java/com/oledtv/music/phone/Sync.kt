package com.oledtv.music.phone

import android.content.Context
import android.net.ConnectivityManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Saves the whole browse tree (artists, albums, tracks) and every cover on the phone, so browsing - in the app and
 * in the car - comes from local storage and never waits on the connection. Runs by itself about once a day when on
 * an unmetered network, or on demand from Settings.
 */
object LibrarySync {
    var status by mutableStateOf("")
        private set
    @Volatile private var running = false

    fun startIfDue(ctx: Context) {
        val app = ctx.applicationContext
        if (System.currentTimeMillis() - Prefs.lastSync(app) < 24L * 3600_000) return
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (cm.isActiveNetworkMetered) return
        start(app)
    }

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        if (running) return
        running = true
        Thread {
            try { runBlocking(Dispatchers.IO) { run(app) } }
            catch (e: Exception) { status = "Saving stopped: ${e.message ?: "connection problem"} - it will continue next time" }
            finally { running = false }
        }.start()
    }

    private suspend fun run(ctx: Context) {
        val repo = Repos.get(ctx) ?: return
        val gate = Semaphore(4)
        status = "Saving library: artists…"
        val artists = repo.artists()
        val albums = ArrayList<com.oledtv.music.data.AlbumDto>()
        val done = AtomicInteger()
        coroutineScope {
            artists.map { a ->
                async { gate.withPermit {
                    try { val got = repo.albumsOf(a.id); synchronized(albums) { albums += got } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
                    val n = done.incrementAndGet()
                    if (n % 10 == 0) status = "Saving library: albums $n/${artists.size} artists"
                } }
            }.awaitAll()
        }
        val ids = LinkedHashSet<String>()
        artists.forEach { a -> a.coverArt?.let { ids += it } }
        albums.forEach { a -> a.coverArt?.let { ids += it } }
        done.set(0)
        coroutineScope {
            ids.map { id ->
                async { gate.withPermit {
                    try { CoverStore.get(ctx, repo, id, ArtProvider.SIZE) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
                    val n = done.incrementAndGet()
                    if (n % 20 == 0) status = "Saving library: covers $n/${ids.size}"
                } }
            }.awaitAll()
        }
        done.set(0)
        coroutineScope {
            albums.map { al ->
                async { gate.withPermit {
                    try { repo.songsOf(al.id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
                    val n = done.incrementAndGet()
                    if (n % 20 == 0) status = "Saving library: tracks $n/${albums.size} albums"
                } }
            }.awaitAll()
        }
        Prefs.setLastSync(ctx, System.currentTimeMillis())
        status = "Library saved on this phone: ${artists.size} artists, ${albums.size} albums"
    }
}
