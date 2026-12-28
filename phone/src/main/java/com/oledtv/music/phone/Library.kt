package com.oledtv.music.phone

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.oledtv.music.data.AlbumDto
import com.oledtv.music.data.ArtistDto
import com.oledtv.music.data.NavidromeRepository
import com.oledtv.music.data.ServerConfig
import com.oledtv.music.data.SongDto
import com.oledtv.music.data.friendlyError
import com.oledtv.music.data.layoutTracks
import com.oledtv.music.data.sameArtist
import com.oledtv.music.data.uniformTrackArtist
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun TopBar(title: String, onBack: (() -> Unit)?, action: String? = null, onAction: () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            Box(Modifier.size(44.dp).clip(CircleShape).clickable { onBack() }, contentAlignment = Alignment.Center) {
                Glyph(GlyphKind.Back, OffWhite, Modifier.size(22.dp))
            }
        } else Spacer(Modifier.width(12.dp))
        Text(title, Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, color = OffWhite)
        if (action != null) TextButton(onClick = onAction) { Text(action, color = Accent) }
    }
}

@Composable
fun Centered(content: @Composable () -> Unit) = Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() }

@Composable
fun ErrorPane(message: String, onRetry: () -> Unit) = Centered {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(message, color = Dim, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 32.dp))
        Button(onClick = onRetry) { Text("Retry") }
    }
}

/** Slim "now playing" bar at the bottom of the browse screens. */
@Composable
fun MiniPlayer(repo: NavidromeRepository, pp: PhonePlayer, onOpen: () -> Unit) {
    val item = pp.item ?: return
    val md = item.mediaMetadata
    Row(
        Modifier.fillMaxWidth().background(Panel).clickable { onOpen() }.padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val cover = md.extras?.getString(PhonePlayer.KEY_COVER)
        Cover(repo.coverArtUrl(cover, 120), md.albumTitle?.toString().orEmpty(), Modifier.size(44.dp), 6.dp)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(md.title?.toString().orEmpty(), color = OffWhite, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(md.artist?.toString().orEmpty(), color = Dim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.size(44.dp).clip(CircleShape).clickable { pp.togglePlay() }, contentAlignment = Alignment.Center) {
            Glyph(if (pp.playWhenReady) GlyphKind.Pause else GlyphKind.Play, OffWhite, Modifier.size(24.dp))
        }
    }
}

// ───────────────────────── Artists ─────────────────────────

@Composable
fun ArtistsScreen(repo: NavidromeRepository, onOpenSettings: () -> Unit, onOpen: (ArtistDto) -> Unit) {
    var reload by remember { mutableIntStateOf(0) }
    val load = rememberLoad("artists", repo.cachedArtists(), reload) { repo.artists() }
    var query by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        TopBar("Artists", null, "Settings", onOpenSettings)
        when (val l = load) {
            Load.Loading -> Centered { CircularProgressIndicator(color = Accent) }
            is Load.Err -> ErrorPane(l.message) { reload++ }
            is Load.Ok -> {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    placeholder = { Text("Search artists", color = Dim) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
                val shown = if (query.isBlank()) l.value else l.value.filter { it.name.contains(query.trim(), ignoreCase = true) }
                LazyColumn(Modifier.fillMaxSize()) {
                    items(shown, key = { it.id }) { a ->
                        Row(Modifier.fillMaxWidth().clickable { onOpen(a) }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Cover(repo.coverArtUrl(a.coverArt, 120), a.name, Modifier.size(48.dp), 24.dp)
                            Column(Modifier.padding(start = 14.dp)) {
                                Text(a.name, color = OffWhite, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                a.albumCount?.let { Text(if (it == 1) "1 album" else "$it albums", color = Dim, fontSize = 13.sp) }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ───────────────────────── Albums of one artist ─────────────────────────

@Composable
fun ArtistScreen(repo: NavidromeRepository, artist: ArtistDto, onBack: () -> Unit, onOpen: (List<AlbumDto>, Int) -> Unit) {
    var reload by remember { mutableIntStateOf(0) }
    val load = rememberLoad(artist.id, repo.cachedAlbums(artist.id), reload) { repo.albumsOf(artist.id) }
    Column(Modifier.fillMaxSize()) {
        TopBar(artist.name, onBack)
        when (val l = load) {
            Load.Loading -> Centered { CircularProgressIndicator(color = Accent) }
            is Load.Err -> ErrorPane(l.message) { reload++ }
            is Load.Ok -> LazyColumn(Modifier.fillMaxSize()) {
                items(l.value.size) { i ->
                    val a = l.value[i]
                    Row(Modifier.fillMaxWidth().clickable { onOpen(l.value, i) }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Cover(repo.coverArtUrl(a.coverArt, 120), a.name, Modifier.size(48.dp), 24.dp)
                        Column(Modifier.padding(start = 14.dp)) {
                            Text(a.name, color = OffWhite, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(a.year?.toString() ?: "Unknown year", color = Dim, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}

// ───────────────────────── Track list ─────────────────────────

@Composable
fun AlbumScreen(
    repo: NavidromeRepository, pp: PhonePlayer, albums: List<AlbumDto>, index: Int, onBack: () -> Unit,
) {
    val album = albums[index]
    var reload by remember { mutableIntStateOf(0) }
    val load = rememberLoad(album.id, repo.cachedSongs(album.id), reload) { repo.songsOf(album.id) }
    Column(Modifier.fillMaxSize()) {
        TopBar(album.name, onBack)
        when (val l = load) {
            Load.Loading -> Centered { CircularProgressIndicator(color = Accent) }
            is Load.Err -> ErrorPane(l.message) { reload++ }
            is Load.Ok -> TrackList(repo, pp, album, l.value)
        }
    }
}

@Composable
private fun TrackList(repo: NavidromeRepository, pp: PhonePlayer, album: AlbumDto, songs: List<SongDto>) {
    if (songs.isEmpty()) { Centered { Text("This album has no tracks.", color = Dim) }; return }
    val rows = remember(songs) { layoutTracks(songs) }
    val ordered = remember(rows) { rows.map { it.song } }
    val albumArtist = album.artist
    // An album artist that differs from a track artist shared by EVERY track shows that track artist instead.
    val headerArtist = remember(songs) { uniformTrackArtist(songs, albumArtist) ?: albumArtist.orEmpty() }
    val showArtist = remember(songs) {
        uniformTrackArtist(songs, albumArtist) == null &&
            !albumArtist.isNullOrBlank() && songs.any { !it.artist.isNullOrBlank() && !sameArtist(it.artist, albumArtist) }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 12.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Cover(repo.coverArtUrl(album.coverArt, 400), album.name, Modifier.size(120.dp))
                Column(Modifier.padding(start = 16.dp)) {
                    Text(album.name, color = OffWhite, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text(headerArtist, color = Color(0xFFBBBBBB), fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(album.year?.toString().orEmpty(), color = Dim, fontSize = 14.sp)
                }
            }
        }
        itemsIndexed(rows, key = { _, r -> r.song.id }) { i, row ->
            val song = row.song
            if (row.header != null) {
                Text(row.header, color = Dim, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 4.dp))
            }
            val playing = pp.nowSongId == song.id
            val shownArtist = song.artist?.takeIf { it.isNotBlank() } ?: albumArtist.orEmpty()
            val redundant = sameArtist(shownArtist, albumArtist)
            Row(
                Modifier.fillMaxWidth().clickable { pp.play(repo, album, ordered, i) }.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(row.num, Modifier.width(36.dp), fontSize = 15.sp, color = if (playing) Accent else Dim, maxLines = 1, softWrap = false)
                Column(Modifier.weight(1f)) {
                    Text(song.title, color = if (playing) Accent else OffWhite, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (showArtist && shownArtist.isNotBlank()) {
                        Text(shownArtist, color = if (redundant) Dimmer else Color(0xFF7E7E7E), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Text(fmt((song.duration ?: 0) * 1000L), color = Dim, fontSize = 14.sp, modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
}

// ───────────────────────── Settings / first-run login ─────────────────────────

@Composable
private fun SectionHeader(text: String) =
    Text(text.uppercase(), color = Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp,
        modifier = Modifier.padding(start = 6.dp, top = 22.dp, bottom = 8.dp))

@Composable
private fun SettingsCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) =
    Column(
        Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(16.dp)).background(Panel).padding(horizontal = 16.dp, vertical = 8.dp),
        content = content,
    )

@Composable
private fun SettingRow(title: String, subtitle: String? = null, note: String? = null, onClick: (() -> Unit)? = null, trailing: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable { onClick() } else Modifier).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, color = OffWhite, fontSize = 16.sp)
            if (subtitle != null) Text(subtitle, color = Dim, fontSize = 12.sp, modifier = Modifier.padding(top = 2.dp))
            if (note != null) Text(note, color = Accent, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
        }
        trailing()
    }
}

@Composable
private fun Divider() = Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF2A2A2A)))

@Composable
fun SettingsScreen(
    initial: ServerConfig?, repo: NavidromeRepository?, mobileOnly: Boolean,
    onMobileOnly: (Boolean) -> Unit, onSaved: (ServerConfig) -> Unit, onBack: (() -> Unit)?,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var home by remember { mutableStateOf(Prefs.home(ctx)) }
    var remote by remember { mutableStateOf(Prefs.remote(ctx)) }
    var user by remember { mutableStateOf(initial?.username.orEmpty()) }
    var pass by remember { mutableStateOf(initial?.password.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var homeTest by remember { mutableStateOf<String?>(null) }
    var remoteTest by remember { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var refreshNote by remember { mutableStateOf<String?>(null) }
    var quality by remember { mutableIntStateOf(Prefs.quality(ctx)) }
    val scope = rememberCoroutineScope()

    suspend fun test(raw: String): String {
        val u = Prefs.normalize(raw)
        return try { NavidromeRepository(ServerConfig(u, user.trim(), pass)).ping(); "Connected" }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { friendlyError(e) }
    }
    fun commit() {
        Prefs.saveConnections(ctx, home, remote, user.trim(), pass)
        onSaved(Prefs.load(ctx)!!)
    }
    val fieldShape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp)

    Column(Modifier.fillMaxSize()) {
        TopBar(if (initial == null) "Connect to Navidrome" else "Settings", onBack)
        Column(
            Modifier.fillMaxSize().verticalScroll(androidx.compose.foundation.rememberScrollState())
                .padding(horizontal = 16.dp).padding(bottom = 32.dp),
        ) {
            SectionHeader("Connection")
            SettingsCard {
                if (Endpoint.label.isNotBlank()) {
                    SettingRow("Currently connected via", note = null) { Text(Endpoint.label, color = Accent, fontWeight = FontWeight.Bold) }
                    Divider()
                }
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(home, { home = it; homeTest = null }, label = { Text("Home address") },
                    placeholder = { Text("192.168.1.18:4533") }, singleLine = true, shape = fieldShape,
                    supportingText = { Text(homeTest ?: "Used on your home Wi-Fi", color = if (homeTest == "Connected") Accent else Dim) },
                    trailingIcon = { if (home.isNotBlank()) TextButton(enabled = user.isNotBlank(), onClick = { scope.launch { homeTest = "Testing…"; homeTest = test(home) } }) { Text("Test") } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(remote, { remote = it; remoteTest = null }, label = { Text("Remote address") },
                    placeholder = { Text("music.example.com") }, singleLine = true, shape = fieldShape,
                    supportingText = { Text(remoteTest ?: "Used everywhere else (mobile data, other Wi-Fi)", color = if (remoteTest == "Connected") Accent else Dim) },
                    trailingIcon = { if (remote.isNotBlank()) TextButton(enabled = user.isNotBlank(), onClick = { scope.launch { remoteTest = "Testing…"; remoteTest = test(remote) } }) { Text("Test") } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(user, { user = it }, label = { Text("Username") }, singleLine = true, shape = fieldShape, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(pass, { pass = it }, label = { Text("Password") }, singleLine = true, shape = fieldShape,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(4.dp))
                Text("Save one address to always use it, or both to use Home on your home Wi-Fi and switch to Remote automatically when you leave.",
                    color = Dim, fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp))
                Button(
                    enabled = !busy && (home.isNotBlank() || remote.isNotBlank()) && user.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    onClick = {
                        busy = true; error = null
                        scope.launch {
                            try {
                                homeTest = if (home.isNotBlank()) test(home) else null
                                remoteTest = if (remote.isNotBlank()) test(remote) else null
                                if (homeTest == "Connected" || remoteTest == "Connected") commit()
                                else error = "Neither address could be reached from here."
                            } finally { busy = false }
                        }
                    },
                ) { Text(if (busy) "Connecting…" else "Save & connect") }
                if (error != null) {
                    Text(error!!, color = Color(0xFFFF6B6B), fontSize = 13.sp)
                    TextButton(onClick = { commit() }) { Text("Save anyway") }
                }
            }

            SectionHeader("Library")
            SettingsCard {
                if (repo != null) {
                    SettingRow(
                        "Refresh library", "Ask the server to scan for new music and reload.",
                        note = refreshNote,
                        onClick = if (refreshing) null else ({
                            refreshing = true; refreshNote = null
                            scope.launch {
                                refreshNote = try { repo.refreshLibrary() }
                                catch (e: CancellationException) { throw e }
                                catch (e: Exception) { "Refresh failed: ${friendlyError(e)}" }
                                finally { refreshing = false }
                            }
                        }),
                    ) { if (refreshing) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Accent) }
                    Divider()
                }
                SettingRow(
                    "Save library on this phone",
                    "Stores every artist, album, track list and cover so the app and Android Auto open instantly, even with poor signal. Repeats daily on Wi-Fi.",
                    note = LibrarySync.status.takeIf { it.isNotBlank() },
                    onClick = { LibrarySync.start(ctx) },
                )
            }

            SectionHeader("Playback & data")
            SettingsCard {
                SettingRow(
                    "Streaming quality", "Lighter settings start sooner on mobile data. Applies to songs queued from now on.",
                    onClick = {
                        val opts = StreamQuality.options
                        quality = opts[(opts.indexOf(quality) + 1) % opts.size]
                        Prefs.setQuality(ctx, quality)
                    },
                ) { Text(StreamQuality.label(quality), color = Accent, fontSize = 13.sp, textAlign = TextAlign.End, modifier = Modifier.width(110.dp)) }
                Divider()
                SettingRow(
                    "Mobile data only", "Never use Wi-Fi, even when connected. Uses your Remote address.",
                    note = if (mobileOnly) NetPolicy.status.takeIf { it.isNotBlank() } else null,
                ) { androidx.compose.material3.Switch(checked = mobileOnly, onCheckedChange = onMobileOnly) }
            }
        }
    }
}
