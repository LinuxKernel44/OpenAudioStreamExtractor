package io.github.linuxkernel44.openaudiostreamextractor.extract

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Fetches the page over plain HTTP and scans HTML, same-site scripts and iframes for stream URLs. */
class StaticHtmlExtractor(baseClient: OkHttpClient = StreamValidator.defaultClient()) : Extractor {
    override val id = EngineId.STATIC_PARSER

    private val client = baseClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()

    private fun fetch(url: String, maxBytes: Long = 2L * 1024 * 1024): String? = try {
        client.newCall(
            Request.Builder().url(url).header("User-Agent", StreamValidator.USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,*/*").build()
        ).execute().use { r ->
            if (!r.isSuccessful) null else {
                val s = r.body.source()
                s.request(maxBytes)
                s.buffer.readUtf8(minOf(s.buffer.size, maxBytes))
            }
        }
    } catch (_: Exception) {
        null
    }

    override suspend fun extract(pageUrl: String, timeoutMs: Long): List<RawCandidate> = withContext(Dispatchers.IO) {
        val html = fetch(pageUrl) ?: return@withContext emptyList()
        val urls = LinkedHashSet<String>()
        urls += scan(html, pageUrl)

        val iframes = attrValues(html, "iframe", "src").mapNotNull { PlaylistParser.resolve(pageUrl, it) }.distinct().take(3)
        for (f in iframes) fetch(f, 1024 * 1024)?.let { urls += scan(it, f) }

        val scripts = attrValues(html, "script", "src").mapNotNull { PlaylistParser.resolve(pageUrl, it) }
            .filter { !PlaylistParser.isAdHost(it) && Regex("(player|radio|stream|main|app|bundle|index|live)", RegexOption.IGNORE_CASE).containsMatchIn(it) }
            .distinct().take(4)
        for (s in scripts) fetch(s, 1024 * 1024)?.let { urls += PlaylistParser.findKeyedStreamUrls(it) + PlaylistParser.findStreamUrls(it) }

        val apiNames = HashMap<String, String?>()
        for ((u, n) in broadcastApiStreams(html, pageUrl)) { urls.add(u); apiNames[u] = n }

        urls.take(300).map { it to (apiNames[it] ?: nameNear(html, it)) }
            .sortedByDescending { (_, name) -> StreamValidator.nameMatchesSite(name, pageUrl) }
            .take(40)
            .map { (u, name) -> RawCandidate(u, id, name, referer = pageUrl) }
    }

    /**
     * RadioMe / radio.net-style pages: the play button carries `data-broadcast="<id>"` and the
     * player resolves the live URL through the same-origin `/api/stream/<id>` endpoint.
     */
    private fun broadcastApiStreams(html: String, pageUrl: String): List<Pair<String, String?>> {
        val buttons = Regex("""<div\b[^>]*\bdata-broadcast\s*=\s*["'](\d+)["'][^>]*>""", RegexOption.IGNORE_CASE)
            .findAll(html).toList()
        if (buttons.isEmpty()) return emptyList()
        val main = buttons.filter { it.value.contains("playbutton-broadcast-page") }.ifEmpty { buttons.take(1) }
        val origin = PlaylistParser.resolve(pageUrl, "/") ?: return emptyList()
        return main.take(3).mapNotNull { m ->
            val body = fetch("${origin}api/stream/${m.groupValues[1]}", 4096)?.trim() ?: return@mapNotNull null
            val url = PlaylistParser.unescape(body.trim('"')).takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val name = Regex("""data-name\s*=\s*["']([^"']+)["']""").find(m.value)?.groupValues?.get(1)?.let { PlaylistParser.unescape(it) }
            url to name
        }
    }

    /** Finds the closest "label"/"name"/"title" JSON property next to [url] in [text]. */
    internal fun nameNear(text: String, url: String): String? {
        val t = PlaylistParser.unescape(text)
        val at = t.indexOf(url).takeIf { it >= 0 } ?: return null
        val re = Regex(""""(?:label|name|title)"\s*:\s*"([^"]{2,60})"""")
        val after = re.find(t, at)?.takeIf { it.range.first - at < 800 }
        val before = re.findAll(t.substring(maxOf(0, at - 800), at)).lastOrNull()
        return (after ?: before)?.groupValues?.get(1)
    }

    internal fun scan(html: String, base: String): List<String> {
        val out = LinkedHashSet<String>()
        // Explicit media elements and metadata first: highest confidence.
        for (tag in listOf("audio", "source")) attrValues(html, tag, "src").forEach { PlaylistParser.resolve(base, it)?.let(out::add) }
        Regex("""<meta[^>]+(?:property|name)=["']og:audio(?::secure_url)?["'][^>]*content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { PlaylistParser.resolve(base, PlaylistParser.unescape(it.groupValues[1]))?.let(out::add) }
        Regex(""""(?:contentUrl|embedUrl|audio)"\s*:\s*"([^"]+)"""").findAll(html)
            .forEach { PlaylistParser.resolve(base, PlaylistParser.unescape(it.groupValues[1]))?.let(out::add) }
        Regex("""<link[^>]+type=["']audio/[^"']+["'][^>]*href=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { PlaylistParser.resolve(base, it.groupValues[1])?.let(out::add) }
        out += PlaylistParser.findKeyedStreamUrls(html)
        out += PlaylistParser.findStreamUrls(html)
        return out.filter { !PlaylistParser.isAdHost(it) }
    }

    private fun attrValues(html: String, tag: String, attr: String): List<String> =
        Regex("""<$tag\b[^>]*?\b$attr\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).map { PlaylistParser.unescape(it.groupValues[1]) }.toList()
}
