package com.mvscrapper.downloader.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.mvscrapper.downloader.Downloads

/** A video or audio address caught while a page played it. */
data class Found(val url: String, val kind: String, val audio: Boolean)

private val FILE_EXT = Regex("""\.(mp4|webm|m4v|mov|mkv|mp3|m4a|aac|flac|ogg|opus|wav)$""", RegexOption.IGNORE_CASE)
private val AUDIO_EXT = setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav")

/**
 * What kind of media an address is, or null when it isn't one. Players mostly load a stream
 * playlist (.m3u8 / .mpd); the small pieces they then fetch (.ts, .m4s, byte ranges) are skipped.
 */
private fun mediaKind(url: String): Found? {
    if (!url.startsWith("http")) return null
    val path = url.substringBefore('#').substringBefore('?').lowercase()
    if (path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".js") || path.endsWith(".css")) return null
    return when {
        path.endsWith(".m3u8") -> Found(url, "Stream (HLS)", false)
        path.endsWith(".mpd") -> Found(url, "Stream (DASH)", false)
        else -> FILE_EXT.find(path)?.groupValues?.get(1)?.let { ext ->
            Found(url, ext.uppercase() + " file", ext in AUDIO_EXT)
        }
    }
}

/**
 * The browser and what it has found. Held for the whole session (see MainActivity), so the page
 * isn't reloaded every time you switch tabs.
 */
class BrowserState {
    private var web: WebView? = null
    private val main = Handler(Looper.getMainLooper())

    val found = mutableStateListOf<Found>()
    var pageUrl by mutableStateOf("")
    var pageTitle by mutableStateOf("")
    var progress by mutableIntStateOf(100)
    var canGoBack by mutableStateOf(false)
    var canGoForward by mutableStateOf(false)
    /** A video the page put in fullscreen. */
    var fullscreen by mutableStateOf<View?>(null)
    private var fullscreenDone: WebChromeClient.CustomViewCallback? = null

    val userAgent: String get() = web?.settings?.userAgentString.orEmpty()

    private fun addFound(hit: Found) {
        // The same stream is often requested many times with different tokens: compare without the query.
        val key = hit.url.substringBefore('?')
        if (found.none { it.url.substringBefore('?') == key } && found.size < 30) found.add(0, hit)
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun view(context: Context): WebView = web ?: WebView(context).also { w ->
        web = w
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                // Called off the main thread for every request: only look, never block or change it.
                val hit = request?.url?.toString()?.let(::mediaKind)
                if (hit != null) main.post { addFound(hit) }
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return false
                if (url.scheme == "http" || url.scheme == "https") return false
                // intent:, market:, mailto: and app links open outside instead of showing an error page.
                try {
                    val intent = if (url.scheme == "intent") Intent.parseUri(url.toString(), Intent.URI_INTENT_SCHEME)
                    else Intent(Intent.ACTION_VIEW, url)
                    w.context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: ActivityNotFoundException) {
                } catch (_: Exception) {
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (url != null && url.substringBefore('#') != pageUrl.substringBefore('#')) found.clear()
                pageUrl = url.orEmpty()
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                // Pages that change address without reloading (most video sites) still update the bar.
                pageUrl = url.orEmpty()
                canGoBack = view?.canGoBack() == true
                canGoForward = view?.canGoForward() == true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                canGoBack = view?.canGoBack() == true
                canGoForward = view?.canGoForward() == true
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) { progress = newProgress }
            override fun onReceivedTitle(view: WebView?, title: String?) { pageTitle = title.orEmpty() }
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                fullscreen = view
                fullscreenDone = callback
            }
            override fun onHideCustomView() = exitFullscreen()
        }
    }

    fun exitFullscreen() {
        fullscreenDone?.onCustomViewHidden()
        fullscreenDone = null
        fullscreen = null
    }

    fun load(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            t.contains('.') && !t.contains(' ') -> "https://$t"
            else -> "https://duckduckgo.com/?q=" + Uri.encode(t)
        }
        web?.loadUrl(url)
    }

    fun back() = web?.goBack()
    fun forward() = web?.goForward()
    fun reload() = web?.reload()

    fun destroy() {
        web?.let { (it.parent as? ViewGroup)?.removeView(it); it.stopLoading(); it.destroy() }
        web = null
    }
}

/**
 * Opens a page in a built-in browser. When the page plays a video, the app sees the real video
 * or stream address in the page's network requests and offers to download it, with the page's
 * cookies and address so the site allows it. DRM-protected video can't be caught this way.
 */
@Composable
fun BrowserScreen(state: BrowserState, sharedUrl: MutableState<String?>) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    var typing by remember { mutableStateOf(false) }
    var address by remember { mutableStateOf("") }
    var showFound by remember { mutableStateOf(false) }

    BackHandler(enabled = state.fullscreen != null || state.canGoBack) {
        if (state.fullscreen != null) state.exitFullscreen() else state.back()
    }

    state.fullscreen?.let { video ->
        AndroidView(
            factory = { (video.parent as? ViewGroup)?.removeView(video); video },
            modifier = Modifier.fillMaxSize().background(Color.Black),
        )
        return
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { state.back() }, enabled = state.canGoBack) { Icon(AppIcons.Back, "Back", tint = if (state.canGoBack) Ink else Line) }
            IconButton(onClick = { state.forward() }, enabled = state.canGoForward) { Icon(AppIcons.Forward, "Forward", tint = if (state.canGoForward) Ink else Line) }
            OutlinedTextField(
                // Shows the page's address, except while you're typing a new one.
                value = if (typing) address else state.pageUrl,
                onValueChange = { address = it },
                modifier = Modifier.weight(1f).onFocusChanged {
                    if (it.isFocused && !typing) address = state.pageUrl
                    typing = it.isFocused
                },
                placeholder = { Text("Address or search", fontSize = 14.sp) },
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp, color = Ink),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { state.load(address); focus.clearFocus() }),
            )
            IconButton(onClick = { state.reload() }) { Icon(AppIcons.Reload, "Reload", tint = Ink) }
        }
        if (state.progress < 100) {
            LinearProgressIndicator(progress = { state.progress / 100f }, modifier = Modifier.fillMaxWidth(), color = Amber, trackColor = Line)
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                // The same WebView comes back after a tab switch; detach it from its old parent first.
                factory = { ctx -> state.view(ctx).also { (it.parent as? ViewGroup)?.removeView(it) } },
                modifier = Modifier.fillMaxSize(),
            )
            if (state.pageUrl.isEmpty()) {
                Column(Modifier.align(Alignment.Center).padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Open a page, then play its video.", color = Ink, fontSize = 16.sp)
                    Text(
                        "The app catches the video's real address while it plays and offers to download it. " +
                            "For YouTube and other supported sites, Read page gives you the quality picker instead.",
                        color = Mute, fontSize = 13.sp, lineHeight = 18.sp,
                    )
                }
            }
        }

        if (state.pageUrl.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().background(Raised).padding(horizontal = 12.dp, vertical = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (state.found.isEmpty()) "Play the video to find it"
                        else "${state.found.size} found",
                        Modifier.weight(1f), color = if (state.found.isEmpty()) Mute else Amber, fontSize = 13.sp,
                    )
                    TextButton(onClick = { sharedUrl.value = state.pageUrl }) { Text("Read page") }
                    if (state.found.isNotEmpty()) {
                        Button(onClick = { showFound = !showFound }) { Text(if (showFound) "Hide" else "Download") }
                    }
                }
                if (showFound && state.found.isNotEmpty()) {
                    LazyColumn(Modifier.heightIn(max = 240.dp)) {
                        items(state.found, key = { it.url }) { f ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(f.kind, color = Ink, fontSize = 14.sp)
                                    Text(f.url.substringBefore('?'), color = Mute, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                TextButton(onClick = {
                                    val jar = CookieManager.getInstance()
                                    Downloads.enqueueFound(
                                        mediaUrl = f.url,
                                        title = state.pageTitle.ifBlank { state.pageUrl },
                                        audio = f.audio,
                                        pageUrl = state.pageUrl,
                                        cookies = jar.getCookie(f.url) ?: jar.getCookie(state.pageUrl).orEmpty(),
                                        userAgent = state.userAgent,
                                    )
                                    Toast.makeText(context, "Added to queue", Toast.LENGTH_SHORT).show()
                                }) { Text("Get") }
                            }
                            HorizontalDivider(color = Line)
                        }
                    }
                }
            }
        }
    }
}
