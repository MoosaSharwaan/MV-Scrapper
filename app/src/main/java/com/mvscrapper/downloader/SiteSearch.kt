package com.mvscrapper.downloader

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** One of your sites. [searchUrl] contains {query} where the search words go. */
data class Site(val name: String, val searchUrl: String)

/** One search result. At least one of [magnet], [torrentUrl] or [detailUrl] is set. */
data class SiteResult(
    val title: String,
    val size: String,
    val seeds: String,
    val leeches: String,
    val detailUrl: String?,
    val magnet: String?,
    val torrentUrl: String?,
)

/**
 * Searches your own torrent sites (built like LimeTorrents: a results table, a detail page with
 * a magnet link). The parsing is generic: it reads table rows and magnet / .torrent links rather
 * than one site's exact class names, so similar layouts work too.
 */
object SiteSearch {
    private lateinit var app: Context
    private val _sites = MutableStateFlow<List<Site>>(emptyList())
    val sites: StateFlow<List<Site>> = _sites

    private fun file() = File(app.filesDir, "sites.json")

    fun init(context: Context) {
        app = context.applicationContext
        _sites.value = runCatching {
            val arr = JSONArray(file().readText())
            (0 until arr.length()).map { arr.getJSONObject(it).let { o -> Site(o.getString("name"), o.getString("searchUrl")) } }
        }.getOrDefault(emptyList())
    }

    /** Returns an error message, or null when the site was added. */
    fun add(name: String, searchUrl: String): String? {
        val url = searchUrl.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) return "The address must start with http:// or https://"
        if (!url.contains("{query}")) return "Put {query} where the search words go, e.g. https://yoursite.com/search/all/{query}/"
        save(_sites.value + Site(name.trim().ifBlank { URL(url).host }, url))
        return null
    }

    fun remove(site: Site) = save(_sites.value - site)

    private fun save(list: List<Site>) {
        _sites.value = list
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("name", it.name).put("searchUrl", it.searchUrl)) }
        runCatching { file().writeText(arr.toString()) }
    }

    /**
     * The Browser tab's identity. Bot checks (Cloudflare and similar) tie their pass cookie to it,
     * so a check passed once in the Browser tab then also lets the search through.
     */
    private val userAgent: String by lazy {
        runCatching { WebSettings.getDefaultUserAgent(app) }.getOrNull()
            ?: "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    }

    private fun connect(url: String, timeoutMs: Int): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 15_000
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("User-Agent", userAgent)
        conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
        conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.let { conn.setRequestProperty("Cookie", it) }
        return conn
    }

    private const val BOT_CHECK =
        "ERROR: The site is showing a \"checking your browser\" page to the app. Open the site once in the Browser tab, " +
            "wait until its real page appears, then search again."

    /** Fetches a page with the browser's identity and any cookies from the Browser tab. */
    private fun get(url: String, timeoutMs: Int = 20_000): Document {
        val conn = connect(url, timeoutMs)
        val code = try {
            conn.responseCode
        } catch (e: java.io.IOException) {
            throw IllegalStateException("ERROR: Couldn't reach ${URL(url).host}: ${e.message}")
        }
        val body = (if (code >= 400) conn.errorStream else conn.inputStream)?.use { it.readBytes().decodeToString() }.orEmpty()
        val doc = Jsoup.parse(body, conn.url.toString())
        // Normal Cloudflare pages also load a "challenge-platform" script, so only the check page's
        // own title, or a refusal carrying the check, counts as a bot check.
        val title = doc.title()
        val botCheck = title.contains("Just a moment", true) || title.contains("Attention Required", true) ||
            title.contains("Checking your browser", true) || (code in setOf(403, 429, 503) && body.contains("cf-chl", true))
        if (botCheck) throw IllegalStateException(BOT_CHECK)
        if (code >= 400) throw IllegalStateException("ERROR: The site answered $code for $url")
        return doc
    }

    /** A torrent's info hash inside a link, e.g. itorrents.net/torrent/5B1E…39F.torrent: 40 hex or 32 base32 characters. */
    private val HASH = Regex("""(?<![0-9A-Za-z])([0-9A-Fa-f]{40}|[A-Z2-7]{32})(?![0-9A-Za-z])""")

    private fun magnetFromHash(href: String, title: String): String? =
        HASH.find(href.substringAfterLast('/').substringBefore('?').substringBefore(".torrent"))?.value?.let {
            "magnet:?xt=urn:btih:$it&dn=" + URLEncoder.encode(title, "UTF-8")
        }

    private val SIZE = Regex("""\d+(?:[.,]\d+)?\s*(?:[KMGT]i?B|bytes)""", RegexOption.IGNORE_CASE)
    private fun isTorrentFile(href: String) = href.substringBefore('?').endsWith(".torrent", ignoreCase = true)

    /** Searches one site. Blocking. */
    fun search(site: Site, query: String): List<SiteResult> {
        val url = site.searchUrl.replace("{query}", URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20"))
        val doc = get(url)
        val rows = doc.select("tr").mapNotNull { parseRow(it) }
        if (rows.isNotEmpty()) return rows
        // No results table: fall back to any magnet links on the page.
        return doc.select("a[href^=magnet:]").map { a ->
            val dn = Regex("""[?&]dn=([^&]+)""").find(a.attr("href"))?.groupValues?.get(1)
                ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            SiteResult(dn ?: a.text().ifBlank { "Torrent" }, "", "", "", null, a.attr("href"), null)
        }
    }

    private fun parseRow(tr: Element): SiteResult? {
        val links = tr.select("a[href]")
        if (links.isEmpty()) return null
        val magnet = links.firstOrNull { it.attr("href").startsWith("magnet:") }?.attr("href")
        val torrent = links.firstOrNull { isTorrentFile(it.attr("href")) }?.absUrl("href")
        // The name link: the longest text link that isn't a magnet or a .torrent file.
        val nameLink = links
            .filter { !it.attr("href").startsWith("magnet:") && !isTorrentFile(it.attr("href")) && it.text().isNotBlank() }
            .maxByOrNull { it.text().length }
        val title = nameLink?.text()?.trim().orEmpty()
        val cells = tr.select("td").map { it.text().trim() }
        // A whole cell like "6.04 GB". Partial matches are ignored: ad rows show speeds like "5891 KB/Sec".
        val size = cells.firstOrNull { SIZE.matches(it) }.orEmpty()
        // LimeTorrents marks seeders and leechers with these classes; otherwise take the numeric cells.
        val seeds = tr.selectFirst("td.tdseed")?.text()?.trim()
            ?: cells.filter { c -> c.replace(",", "").all { it.isDigit() } && c.isNotEmpty() }.getOrNull(0).orEmpty()
        val leeches = tr.selectFirst("td.tdleech")?.text()?.trim()
            ?: cells.filter { c -> c.replace(",", "").all { it.isDigit() } && c.isNotEmpty() }.getOrNull(1).orEmpty()
        // A row is a result only if it has a name and a magnet / .torrent link, or a real size and a
        // link on the same site. That leaves out ad rows that point to other sites.
        val detail = nameLink?.absUrl("href")?.ifBlank { null }
        val sameSite = detail != null && runCatching { URL(detail).host == URL(tr.ownerDocument()?.location() ?: "").host }.getOrDefault(false)
        if (title.length < 3) return null
        if (magnet == null && torrent == null && !(size.isNotEmpty() && sameSite)) return null
        return SiteResult(title, size, seeds, leeches, detail, magnet ?: torrent?.let { magnetFromHash(it, title) }, torrent)
    }

    /** Turns a result into the torrent's file list: magnet first, then the detail page, then a .torrent file. Blocking. */
    fun open(context: Context, r: SiteResult): TorrentMeta {
        // A magnet from the detail page lists the site's trackers, so it finds peers fastest; the
        // one built from the hash in the list relies on DHT. Use the page's when it loads.
        var torrentUrl = r.torrentUrl
        if (r.detailUrl != null) {
            val page = runCatching { get(r.detailUrl, if (r.magnet != null) 10_000 else 20_000) }.getOrElse { e -> if (r.magnet == null) throw e else null }
            page?.selectFirst("a[href^=magnet:]")?.attr("href")?.let { return Torrents.fetch(context, it) }
            torrentUrl = torrentUrl ?: page?.select("a[href]")?.firstOrNull { isTorrentFile(it.attr("href")) }?.absUrl("href")
        }
        r.magnet?.let { return Torrents.fetch(context, it) }
        val t = torrentUrl ?: throw IllegalStateException("ERROR: No magnet link or .torrent file found for this result.")
        val bytes = try {
            connect(t, 30_000).inputStream.use { it.readBytes() }
        } catch (e: java.io.IOException) {
            throw IllegalStateException("ERROR: Couldn't get the .torrent file from ${URL(t).host}: ${e.message}")
        }
        return Torrents.fromTorrentFile(bytes)
    }
}
