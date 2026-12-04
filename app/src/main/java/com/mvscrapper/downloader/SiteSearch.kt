package com.mvscrapper.downloader

import android.content.Context
import android.webkit.CookieManager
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

    /** Fetches a page with the browser's identity and any cookies from signing in on the Browser tab. */
    private fun get(url: String): Document {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36")
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.let { conn.setRequestProperty("Cookie", it) }
        val code = conn.responseCode
        if (code >= 400) throw IllegalStateException("ERROR: The site answered $code for $url")
        val html = conn.inputStream.use { it.readBytes().decodeToString() }
        return Jsoup.parse(html, conn.url.toString())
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
        val size = cells.firstOrNull { SIZE.matches(it) } ?: cells.firstNotNullOfOrNull { SIZE.find(it)?.value }.orEmpty()
        // LimeTorrents marks seeders and leechers with these classes; otherwise take the numeric cells.
        val seeds = tr.selectFirst("td.tdseed")?.text()?.trim()
            ?: cells.filter { c -> c.replace(",", "").all { it.isDigit() } && c.isNotEmpty() }.getOrNull(0).orEmpty()
        val leeches = tr.selectFirst("td.tdleech")?.text()?.trim()
            ?: cells.filter { c -> c.replace(",", "").all { it.isDigit() } && c.isNotEmpty() }.getOrNull(1).orEmpty()
        // A row is a result only if it has a name and looks like a torrent (link, file or size).
        if (title.length < 3 || (magnet == null && torrent == null && size.isEmpty())) return null
        return SiteResult(title, size, seeds, leeches, nameLink?.absUrl("href")?.ifBlank { null }, magnet, torrent)
    }

    /** Turns a result into the torrent's file list: magnet first, then the detail page, then a .torrent file. Blocking. */
    fun open(context: Context, r: SiteResult): TorrentMeta {
        r.magnet?.let { return Torrents.fetch(context, it) }
        var torrentUrl = r.torrentUrl
        if (r.detailUrl != null) {
            val page = get(r.detailUrl)
            page.selectFirst("a[href^=magnet:]")?.attr("href")?.let { return Torrents.fetch(context, it) }
            torrentUrl = torrentUrl ?: page.select("a[href]").firstOrNull { isTorrentFile(it.attr("href")) }?.absUrl("href")
        }
        val t = torrentUrl ?: throw IllegalStateException("ERROR: No magnet link or .torrent file found for this result.")
        val conn = URL(t).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        runCatching { CookieManager.getInstance().getCookie(t) }.getOrNull()?.let { conn.setRequestProperty("Cookie", it) }
        val bytes = conn.inputStream.use { it.readBytes() }
        return Torrents.fromTorrentFile(bytes)
    }
}
