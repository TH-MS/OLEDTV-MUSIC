@file:OptIn(UnstableApi::class)

package com.oledtv.music.phone

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.oledtv.music.data.ServerConfig
import kotlinx.coroutines.cancel
import com.oledtv.music.data.AlbumDto
import com.oledtv.music.data.NavidromeRepository
import com.oledtv.music.data.SongDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** App-wide singleton that owns the one ExoPlayer; plays one album queue at a time. */
class PhonePlayer private constructor(private val ctx: Context) {

    companion object {
        const val KEY_COVER = "cover"
        const val KEY_TRACK_NO = "trackNo"
        const val KEY_TRACK_TOTAL = "trackTotal"
        const val KEY_DURATION_SEC = "durSec"
        fun buildItems(repo: NavidromeRepository, album: AlbumDto, songs: List<SongDto>, numbered: Boolean = false): List<MediaItem> =
            songs.mapIndexed { idx, s ->
                val cover = s.coverArt ?: album.coverArt ?: album.id.takeIf { it.isNotBlank() }?.let { "al-$it" }
                MediaItem.Builder()
                    .setMediaId(s.id)
                    .setUri(repo.streamUrl(s.id, StreamQuality.kbps))
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(s.title)
                            .setArtist(s.artist?.takeIf { it.isNotBlank() } ?: album.artist)
                            .setAlbumTitle(s.album?.takeIf { it.isNotBlank() } ?: album.name)
                            .setArtworkUri(if (numbered) ArtProvider.numberUri(idx + 1) else ArtProvider.uri(cover, ArtProvider.NOW))
                            .setIsPlayable(true)
                            .setIsBrowsable(false)
                            .setExtras(Bundle().apply {
                                putString(KEY_COVER, cover)
                                putInt(KEY_TRACK_NO, idx + 1)
                                putInt(KEY_TRACK_TOTAL, songs.size)
                                putInt(KEY_DURATION_SEC, s.duration ?: 0)
                            })
                            .build(),
                    )
                    .build()
            }
        @Volatile private var inst: PhonePlayer? = null
        fun get(c: Context): PhonePlayer =
            inst ?: synchronized(this) { inst ?: PhonePlayer(c.applicationContext).also { inst = it } }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var retryCount = 0
    val player: ExoPlayer

    /** Snapshot state the UI reads. */
    var item by mutableStateOf<MediaItem?>(null)
        private set
    var playWhenReady by mutableStateOf(false)
        private set
    var shuffled by mutableStateOf(false)
        private set
    var nowAlbumId by mutableStateOf<String?>(null)
        private set

    val hasQueue: Boolean get() = player.mediaItemCount > 0
    val nowSongId: String? get() = item?.mediaId

    init {
        // One pooled OkHttp client (kept-alive connections, no new TCP/TLS handshake per song) with short timeouts,
        // so a dead connection is replaced in seconds rather than after 15-20 s.
        val streamClient = ArtHttp.client.newBuilder().connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS).readTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build()
        val http = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(streamClient)
        val sources = DefaultMediaSourceFactory(DefaultDataSource.Factory(ctx, http))
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(10))
        // Start quickly and stop hoarding bandwidth after ~40 s of audio, so browsing and cover art are not starved.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 40_000, 1_000, 2_500)
            .setBackBuffer(0, false)
            .build()
        player = ExoPlayer.Builder(ctx)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(sources)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        player.addListener(object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                item = p.currentMediaItem
                playWhenReady = p.playWhenReady
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) retryCount = 0
            }

            override fun onPlayerError(error: PlaybackException) {
                // I/O errors (network drop, timeouts): retry with back-off.
                if (error.errorCode in 2000..2999 && retryCount < 30) {
                    retryCount++
                    scope.launch {
                        delay((retryCount * 2_000L).coerceAtMost(10_000L))
                        player.prepare()
                        player.play()
                    }
                }
            }
        })
    }

    fun play(repo: NavidromeRepository, album: AlbumDto, songs: List<SongDto>, startIndex: Int) {
        val items = buildItems(repo, album, songs)
        retryCount = 0
        player.setMediaItems(items, startIndex.coerceIn(0, items.lastIndex), 0L)
        player.prepare()
        player.play()
        shuffled = false
        nowAlbumId = album.id
        item = player.currentMediaItem
        try { ctx.startService(Intent(ctx, PlaybackService::class.java)) } catch (_: Exception) { }
    }

    fun togglePlay() {
        if (!hasQueue) return
        if (player.playbackState == Player.STATE_ENDED) { player.seekTo(0, 0L); player.play() }
        else if (player.playWhenReady) player.pause() else player.play()
    }

    fun next() { if (player.hasNextMediaItem()) player.seekToNextMediaItem() }

    /** Spotify / Apple behaviour: more than 3 s in (or first track) restarts the song, otherwise previous track. */
    fun previous() {
        if (player.currentPosition > 3_000 || !player.hasPreviousMediaItem()) player.seekTo(0)
        else player.seekToPreviousMediaItem()
    }

    /**
     * ON : shuffles only the tracks still to come (the current one keeps playing).
     * OFF: restores album order around the current track.
     */
    fun toggleShuffle() {
        val cur = player.currentMediaItemIndex
        val last = player.mediaItemCount - 1
        if (cur < 0) return
        fun orderOf(m: MediaItem) = m.mediaMetadata.extras?.getInt(KEY_TRACK_NO, 0) ?: 0
        if (!shuffled) {
            if (last <= cur) return
            val rest = (cur + 1..last).map { player.getMediaItemAt(it) }
            player.replaceMediaItems(cur + 1, last + 1, rest.shuffled())
        } else {
            val curOrder = orderOf(player.getMediaItemAt(cur))
            val others = (0..last).filter { it != cur }.map { player.getMediaItemAt(it) }
            val after = others.filter { orderOf(it) > curOrder }.sortedBy { orderOf(it) }
            val before = others.filter { orderOf(it) < curOrder }.sortedBy { orderOf(it) }
            if (last > cur || after.isNotEmpty()) player.replaceMediaItems(cur + 1, last + 1, after)
            if (cur > 0 || before.isNotEmpty()) player.replaceMediaItems(0, cur, before)
        }
        shuffled = !shuffled
    }
}

/**
 * Foreground media service: keeps playing with the screen off, shows notification + lock-screen controls,
 * and exposes a browsable Artists > Albums > Tracks tree so Android Auto (and other media browsers) can list and play.
 */
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val albumById = java.util.concurrent.ConcurrentHashMap<String, AlbumDto>()
    private val albumOfSong = java.util.concurrent.ConcurrentHashMap<String, AlbumDto>()
    private fun repo(): NavidromeRepository? = Repos.get(this)

    private fun folder(id: String, title: String, subtitle: String?, art: String?, type: Int) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title).setArtist(subtitle).setSubtitle(subtitle)
                .setArtworkUri(art?.let { Uri.parse(it) })
                .setIsBrowsable(true).setIsPlayable(false).setMediaType(type)
                .build(),
        ).build()

    private val callback = object : MediaLibrarySession.Callback {
        override fun onGetLibraryRoot(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: MediaLibraryService.LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(
            LibraryResult.ofItem(folder("root", "OLED Music", null, null, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED), params),
        )

        override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(folder(mediaId, mediaId, null, null, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED), null))

        override fun onGetChildren(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String,
            page: Int, pageSize: Int, params: MediaLibraryService.LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val out = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            val repo = repo()
            if (repo == null) { out.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_SESSION_SETUP_REQUIRED)); return out }
            scope.launch {
                try {
                    val items: List<MediaItem> = when {
                        parentId == "root" -> repo.artists().map {
                            folder("artist:${it.id}", it.name, it.albumCount?.let { n -> "$n albums" }, it.coverArt?.let { c -> ArtProvider.uri(c, ArtProvider.SIZE)?.toString() }, MediaMetadata.MEDIA_TYPE_ARTIST)
                        }
                        parentId.startsWith("artist:") -> repo.albumsOf(parentId.removePrefix("artist:")).onEach { albumById[it.id] = it }.map {
                            folder("album:${it.id}", it.name, it.artist, it.coverArt?.let { c -> ArtProvider.uri(c, ArtProvider.SIZE)?.toString() }, MediaMetadata.MEDIA_TYPE_ALBUM)
                        }
                        parentId.startsWith("album:") -> {
                            val id = parentId.removePrefix("album:")
                            val album = albumById[id] ?: AlbumDto(id = id, name = "")
                            val songs = repo.songsOf(id)
                            songs.forEach { albumOfSong[it.id] = album }
                            PhonePlayer.buildItems(repo, album, songs, numbered = true)
                        }
                        else -> emptyList()
                    }
                    // Hand Auto the thumbnails themselves (from our saved files) rather than only an address to fetch;
                    // any that are not saved yet are downloaded now for next time.
                    val missing = ArrayList<String>()
                    val withArt = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        items.map { m ->
                            val uri = m.mediaMetadata.artworkUri
                            val bytes = savedArtBytes(this@PlaybackService, uri)
                            if (bytes != null) {
                                m.buildUpon().setMediaMetadata(m.mediaMetadata.buildUpon().setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER).build()).build()
                            } else {
                                val seg = uri?.pathSegments
                                if (seg != null && seg.size >= 2 && seg[0] == "c") missing += seg[1]
                                m
                            }
                        }
                    }
                    if (missing.isNotEmpty()) scope.launch(Dispatchers.IO) {
                        missing.distinct().take(120).forEach { id -> try { CoverStore.get(this@PlaybackService, repo, id, ArtProvider.SIZE) } catch (_: Exception) { } }
                    }
                    val from = (page * pageSize).coerceAtMost(withArt.size)
                    val to = if (pageSize <= 0) withArt.size else (from + pageSize).coerceAtMost(withArt.size)
                    out.set(LibraryResult.ofItemList(ImmutableList.copyOf(withArt.subList(from, to)), params))
                } catch (e: Exception) {
                    out.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN))
                }
            }
            return out
        }

        /** A controller (Android Auto, Assistant) picked a track: queue the whole album from that track. */
        override fun onSetMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val out = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            val repo = repo()
            val first = mediaItems.firstOrNull()
            val album = first?.let { albumOfSong[it.mediaId] }
            if (repo == null || first == null || album == null || mediaItems.size != 1) {
                out.set(MediaSession.MediaItemsWithStartPosition(resolve(repo, mediaItems), startIndex, startPositionMs))
                return out
            }
            scope.launch {
                try {
                    val songs = repo.songsOf(album.id)
                    val idx = songs.indexOfFirst { it.id == first.mediaId }.coerceAtLeast(0)
                    out.set(MediaSession.MediaItemsWithStartPosition(PhonePlayer.buildItems(repo, album, songs), idx, 0L))
                } catch (e: Exception) {
                    out.set(MediaSession.MediaItemsWithStartPosition(resolve(repo, mediaItems), startIndex, startPositionMs))
                }
            }
            return out
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(resolve(repo(), mediaItems).toMutableList())
    }

    /** Items from other apps may carry only an id; give them a stream URL. */
    private fun resolve(repo: NavidromeRepository?, items: List<MediaItem>): List<MediaItem> =
        items.map { m ->
            if (repo != null && m.localConfiguration == null && !m.mediaId.contains(':'))
                m.buildUpon().setUri(repo.streamUrl(m.mediaId, StreamQuality.kbps)).build()
            else m
        }

    override fun onCreate() {
        super.onCreate()
        StreamQuality.kbps = Prefs.quality(this)
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaLibrarySession.Builder(this, PhonePlayer.get(this).player, callback).setBitmapLoader(ArtBitmapLoader(this)).setSessionActivity(open).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        PhonePlayer.get(this).player.pause()
        stopSelf()
    }

    override fun onDestroy() {
        session?.release()
        session = null
        scope.cancel()
        super.onDestroy()
    }
}
