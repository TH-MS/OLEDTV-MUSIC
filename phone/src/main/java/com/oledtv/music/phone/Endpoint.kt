package com.oledtv.music.phone

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.oledtv.music.data.ServerConfig
import com.oledtv.music.data.SubsonicAuth
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Home / Remote connection switching.
 *
 * Everything in the app (API calls, covers, the audio stream, queued songs) is addressed to one fixed "logical"
 * server address. A single interceptor, installed on every HTTP client, swaps in the address that currently works:
 *  - Proactive: a default-network listener knows within milliseconds when Wi-Fi is lost or replaced by mobile data
 *    and flips to Remote straight away; when Wi-Fi is present it probes Home (1.5 s) before using it.
 *  - Reactive: if a request to Home fails to connect (2 s limit) while you drive out of range, it is repeated on
 *    Remote at once, so ExoPlayer's own retry carries on playing without a visible glitch.
 * Queued items never need rebuilding because only the host part changes on the way out.
 */
object Endpoint {
    @Volatile private var logical = ""
    @Volatile private var homeBase: String? = null
    @Volatile private var remoteBase: String? = null
    @Volatile private var active = ""
    @Volatile private var onWifi = false
    @Volatile private var mobileOnly = false
    private var user = ""
    private var pass = ""
    private var started = false
    private var cb: ConnectivityManager.NetworkCallback? = null
    private var appCtx: Context? = null
    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS).readTimeout(2000, TimeUnit.MILLISECONDS).callTimeout(3000, TimeUnit.MILLISECONDS).build()

    /** "Home", "Remote" or "" (only one address saved, or not decided yet) - for the Settings screen. */
    var label by mutableStateOf("")
        private set

    private fun base(u: String?) = u?.takeIf { it.isNotBlank() }?.let { ServerConfig(it, "", "").baseUrl }

    fun configure(ctx: Context) {
        val c = ctx.applicationContext
        appCtx = c
        homeBase = base(Prefs.home(c))
        remoteBase = base(Prefs.remote(c))
        mobileOnly = Prefs.mobileOnly(c)
        Prefs.load(c)?.let { user = it.username; pass = it.password }
        logical = base(Prefs.load(c)?.url) ?: ""
        active = when {
            homeBase != null && remoteBase != null -> if (onWifi && !mobileOnly) homeBase!! else remoteBase!!
            else -> homeBase ?: remoteBase ?: logical
        }
        publish()
        if (!started) startWatching(c)
        evaluate()
    }

    private fun both() = homeBase != null && remoteBase != null

    private fun publish() {
        label = if (!both()) "" else if (active == homeBase) "Home" else "Remote"
    }

    private fun startWatching(c: Context) {
        started = true
        val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        fun wifiNow(caps: NetworkCapabilities?) = caps != null &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        onWifi = wifiNow(cm.getNetworkCapabilities(cm.activeNetwork))
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val now = wifiNow(caps)
                if (now != onWifi) { onWifi = now; evaluate() }
            }
            override fun onLost(network: Network) { onWifi = false; evaluate() }
        }
        try { cm.registerDefaultNetworkCallback(callback); cb = callback } catch (_: Exception) { }
        // While on Wi-Fi but using Remote (e.g. Home was briefly unreachable), look again every 30 s.
        Thread {
            while (true) {
                try { Thread.sleep(30_000) } catch (_: InterruptedException) { return@Thread }
                if (both() && onWifi && !mobileOnly && active != homeBase) evaluate()
            }
        }.apply { isDaemon = true }.start()
    }

    /** Decide which address to use right now. Cheap and safe to call often. */
    fun evaluate() {
        val h = homeBase; val r = remoteBase
        if (h == null || r == null) { active = h ?: r ?: logical; publish(); return }
        if (mobileOnly || !onWifi) { active = r; publish(); return }
        // On Wi-Fi: Home only if it really answers as our Navidrome.
        Thread {
            val ok = try { probeHome(h) } catch (_: Exception) { false }
            active = if (ok) h else r
            publish()
        }.start()
    }

    private fun probeHome(h: String): Boolean {
        val b = h.toHttpUrl().newBuilder().addPathSegments("rest/ping.view")
        SubsonicAuth.params(user, pass).forEach { (k, v) -> b.addQueryParameter(k, v) }
        b.addQueryParameter("f", "json")
        probeClient.newCall(Request.Builder().url(b.build()).build()).execute().use { r ->
            return r.isSuccessful && (r.body?.string().orEmpty()).contains("subsonic-response")
        }
    }

    val interceptor = Interceptor { chain ->
        val req = chain.request()
        val s = req.url.toString()
        val lg = logical
        if (lg.isEmpty() || !s.startsWith(lg)) return@Interceptor chain.proceed(req)
        val tail = s.substring(lg.length)
        val h = homeBase; val r = remoteBase
        fun go(target: String, isHome: Boolean): okhttp3.Response {
            val c = if (isHome) chain.withConnectTimeout(2, TimeUnit.SECONDS) else chain
            return if (target == lg) c.proceed(req) else c.proceed(req.newBuilder().url((target + tail).toHttpUrl()).build())
        }
        if (h == null || r == null) return@Interceptor go(h ?: r ?: lg, false)
        val first = active
        val second = if (first == h) r else h
        try {
            go(first, first == h)
        } catch (e: IOException) {
            if (chain.call().isCanceled()) throw e
            val resp = go(second, second == h)
            active = second
            publish()
            resp
        }
    }
}
