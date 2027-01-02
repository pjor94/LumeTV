package it.lumetv.app.playlists

import android.annotation.SuppressLint
import android.app.Activity
import android.net.Uri
import android.view.ViewGroup
import android.webkit.*
import it.lumetv.app.playback.TvPlayer
import it.lumetv.core.ResolvedStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Emulator-only interoperability check. The page and the one permitted clear DASH file
 * are served by the developer's loopback server. This is a Lume test protocol, not a
 * provider API. No WebView, external endpoint or test override is installed in the app.
 */
internal class FixturePlayerPage(
    activity: Activity,
    private val root: String,
    private val player: TvPlayer,
    private val play: (ResolvedStream, String, Long) -> Unit
) {
    private val page = "$root/rakuten-player.html"
    private val parent = activity.findViewById<ViewGroup>(android.R.id.content)
    private val view = WebView(activity)
    private var port: WebMessagePort? = null
    private var pending: (() -> Unit)? = null
    private var started = false
    private var pausedAt: Long? = null
    private var closed = false
    private var failure: Exception? = null
    val events = JSONArray()
    var firstPositionMs: Long? = null
        private set
    var complete = false
        private set

    @SuppressLint("SetJavaScriptEnabled")
    fun open() {
        require(root.matches(Regex("""http://10\.0\.2\.2:[0-9]{1,5}""")) && Uri.parse(root).port in 1024..65535)
        view.settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            javaScriptEnabled = true
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (request.isForMainFrame && request.url.toString() == page && request.method == "GET") return null
                return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), null)
            }
            override fun onPageFinished(view: WebView, url: String) {
                if (closed || port != null || url != page || view.url != page) return
                val pair = view.createWebMessageChannel()
                port = pair[0]
                pair[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(sender: WebMessagePort, message: WebMessage) {
                        if (closed || sender !== port || view.url != page || failure != null || complete) return
                        try {
                            val data = requireNotNull(message.data)
                            require(data.length <= 1024)
                            receive(JSONObject(data))
                        } catch (e: Exception) { failure = e }
                    }
                })
                view.postWebMessage(WebMessage("lume-fixture", arrayOf(pair[1])), Uri.parse(root))
            }
        }
        parent.addView(view, ViewGroup.LayoutParams(320, 100))
        view.loadUrl(page)
    }

    private fun receive(data: JSONObject) {
        val command = data.getString("command")
        when (command) {
            "load" -> {
                check(!started && pending == null)
                val url = data.getString("source")
                if (url != "$root/test.mpd") {
                    events.put("source rejected")
                    port?.postMessage(WebMessage("rejected"))
                    return
                }
                val start = data.getLong("startMs")
                val title = data.getString("title")
                require(start in 0..10_000 && title.isNotBlank() && title.length <= 80)
                val stream = ResolvedStream(url, "application/dash+xml")
                pending = { play(stream, title, start) }
                port?.postMessage(WebMessage("loaded"))
            }
            "play" -> if (!started) {
                requireNotNull(pending).invoke()
                pending = null
                started = true
            } else {
                check(pausedAt != null && !player.isPlaying)
                player.resumePlayback()
            }
            "pause" -> {
                check(started && player.isPlaying)
                pausedAt = player.snapshot.position
                player.pauseForCatalog()
            }
            "done" -> {
                check(player.isPlaying && player.snapshot.position > requireNotNull(pausedAt) + 300)
                complete = true
            }
            else -> error("Unexpected fixture message")
        }
        events.put(command)
    }

    fun update() {
        failure?.let { throw it }
        if (!started || complete) return
        val state = player.snapshot
        check(state.error == null)
        if (state.ready && state.playing && firstPositionMs == null) {
            check(state.position in 4_000L..7_000L) { "Unexpected initial position" }
            firstPositionMs = state.position
        }
        port?.postMessage(WebMessage(JSONObject().put("playing", state.playing)
            .put("ready", state.ready).put("positionMs", state.position).toString()))
    }

    fun close() {
        closed = true
        port?.close()
        view.stopLoading()
        parent.removeView(view)
        view.destroy()
    }
}
