package fr.spotifeur.host

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.IOException
import java.io.StringReader
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** One headline as a feed gives it, before cleaning. [publishedAt] is 0 when the feed does not say. */
data class RawHeadline(val title: String, val publishedAt: Long)

/** A feed's name and its headlines. */
data class ParsedFeed(val name: String, val headlines: List<RawHeadline>)

/** One clean headline the host may use: plain words, no links, at most [NewsSanitizer.MAX_CHARS] characters. */
data class NewsItem(val source: String, val line: String)

/**
 * RSS 2.0, RSS 1.0 and Atom, read with a parser that refuses DTDs and external entities.
 * Only titles, dates and the feed's name are read; descriptions and links never are.
 */
object FeedParser {
    fun parse(xml: String): ParsedFeed? = try {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val document = factory.newDocumentBuilder().parse(InputSource(StringReader(xml.trimStart('\uFEFF', ' ', '\n', '\r', '\t'))))
        val root = document.documentElement
        val entries = elements(root, "item").ifEmpty { elements(root, "entry") }
        val channel = elements(root, "channel").firstOrNull() ?: root
        val name = childText(channel, "title").orEmpty()
        ParsedFeed(name, entries.mapNotNull { entry ->
            val title = childText(entry, "title")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val date = childText(entry, "pubDate") ?: childText(entry, "published") ?: childText(entry, "updated") ?: childText(entry, "date")
            RawHeadline(title, date?.let(::parseDate) ?: 0L)
        })
    } catch (_: Exception) { null }

    private fun elements(root: Element, localName: String): List<Element> {
        val nodes = root.getElementsByTagNameNS("*", localName)
        return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
    }

    /** The text of the first direct child named [localName] (any namespace). */
    private fun childText(parent: Element, localName: String): String? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if ((child.localName ?: child.tagName.substringAfter(':')) == localName) return child.textContent
        }
        return null
    }

    fun parseDate(text: String): Long? {
        val value = text.trim()
        for (format in listOf(DateTimeFormatter.RFC_1123_DATE_TIME, DateTimeFormatter.ISO_OFFSET_DATE_TIME, DateTimeFormatter.ISO_ZONED_DATE_TIME)) {
            runCatching { return ZonedDateTime.parse(value, format).toInstant().toEpochMilli() }
        }
        return null
    }
}

/**
 * Makes a headline safe to hand to the host: no markup, entities, links, domains, e-mail
 * addresses, hashtags, handles or "Read more" tails, one line, cut at a word boundary.
 * Pure, so it is unit-tested.
 */
object NewsSanitizer {
    const val MAX_CHARS = 120
    private const val MIN_CHARS = 12

    private val entities = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
        "laquo" to "«", "raquo" to "»", "ndash" to "–", "mdash" to "—", "hellip" to "…", "rsquo" to "'", "lsquo" to "'",
        "rdquo" to "\"", "ldquo" to "\"")
    private val tld = "(?:com|org|net|info|io|co|gr|fr|de|uk|eu|tv|fm|news|me|us|it|es|be|ch|nl|ru|app|ly|gl|gle)"

    fun decodeEntities(text: String): String = text.replace(Regex("&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);")) { match ->
        val code = match.groupValues[1]
        when {
            code.startsWith("#x") -> code.drop(2).toIntOrNull(16)?.takeIf(Character::isValidCodePoint)?.let { String(Character.toChars(it)) }
            code.startsWith("#") -> code.drop(1).toIntOrNull()?.takeIf(Character::isValidCodePoint)?.let { String(Character.toChars(it)) }
            else -> entities[code.lowercase()]
        } ?: " "
    }

    fun clean(raw: String): String? {
        var text = raw.replace(Regex("<!\\[CDATA\\[|]]>"), " ")
        // Twice: feeds often escape their HTML ("&lt;b&gt;"), which decodes into tags.
        repeat(2) { text = decodeEntities(text).replace(Regex("<[^>]*>"), " ") }
        text = text
            .replace(Regex("(?i)\\b(?:https?|ftp)://\\S+"), " ")
            .replace(Regex("(?i)\\bwww\\.\\S+"), " ")
            .replace(Regex("\\b[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+\\b"), " ")
            .replace(Regex("(?i)\\b[\\w-]{2,}(?:\\.[\\w-]+)*\\.$tld\\b(?:/\\S*)?"), " ")
            .replace(Regex("(?<![\\w&])[#@][\\p{L}\\p{N}_]+"), " ")
            .replace(Regex("(?iu)\\s*(?:read more|continue reading|διαβάστε (?:περισσότερα|ακόμα)|lire la suite|en savoir plus)(?![\\p{L}]).*$"), " ")
            .replace(Regex("[\\[\\]{}|<>^~`\\\\]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim().trim('-', '–', '—', ':', '|', ' ')
        if (text.length > MAX_CHARS) {
            val cut = text.take(MAX_CHARS + 1)
            text = cut.substring(0, cut.lastIndexOf(' ').takeIf { it > MAX_CHARS / 2 } ?: MAX_CHARS).trimEnd(',', ';', ':', '-', ' ') + "…"
        }
        return text.takeIf { it.count(Char::isLetter) >= MIN_CHARS }
    }

    /** A feed name the host may say: a domain becomes a plain word ("kathimerini.gr" → "Kathimerini"). */
    fun sourceName(raw: String, url: String): String {
        val fromTitle = decodeEntities(raw).replace(Regex("<[^>]*>"), " ")
            .split(Regex("\\s[-|–—:]\\s")).first().let { title ->
                Regex("(?i)^(?:https?://)?(?:www\\.)?([\\w-]+)\\.[\\w.]+$").find(title.trim())?.groupValues?.get(1) ?: title
            }
        val cleaned = clean(fromTitle)?.removeSuffix("…") ?: fromTitle.replace(Regex("[^\\p{L}\\p{N} '-]"), " ").replace(Regex("\\s+"), " ").trim()
        val name = cleaned.ifBlank {
            url.toHttpUrlOrNull()?.host?.removePrefix("www.")?.substringBefore('.').orEmpty()
        }.take(40)
        return name.replaceFirstChar { it.uppercase() }.ifBlank { "a news feed" }
    }

    /** The fact line for the prompt. The host is told to say only what it says. */
    fun fact(item: NewsItem): String = "${HostPrompt.NEWS_PREFIX}${item.source} (report only what it says, add nothing): ${item.line}"
}

/** Which modes may hear news, and how often. Gym, Running and Study stay on the music. */
object NewsRules {
    private val noNews = setOf("gym", "running", "study")
    fun allowed(modeId: String): Boolean = modeId !in noNews

    const val EVERY_MS = 30 * 60_000L
    const val MAX_AGE_MS = 36 * 60 * 60_000L
    const val MAX_FEEDS = 5

    fun due(lastOfferedAt: Long, now: Long): Boolean = lastOfferedAt == 0L || now - lastOfferedAt >= EVERY_MS

    /** Only https addresses are kept: the app does not allow plain HTTP. */
    fun normalizeUrl(input: String): String? {
        val text = input.trim().let { if ("://" in it) it else "https://$it" }
        val url = text.toHttpUrlOrNull() ?: return null
        return url.takeIf { it.isHttps && it.host.contains('.') }?.toString()
    }

    /**
     * The next headline to offer: the newest fresh one not offered yet, taking feeds in turn.
     * [offered] holds keys of headlines already given to the host.
     */
    fun pick(feeds: List<Pair<String, ParsedFeed>>, offered: Set<String>, now: Long, turn: Int): NewsItem? {
        if (feeds.isEmpty()) return null
        for (i in feeds.indices) {
            val (url, feed) = feeds[(turn + i).mod(feeds.size)]
            val source = NewsSanitizer.sourceName(feed.name, url)
            val item = feed.headlines
                .filter { it.publishedAt == 0L || now - it.publishedAt in -3_600_000L..MAX_AGE_MS }
                .sortedByDescending { it.publishedAt }
                .firstNotNullOfOrNull { raw -> NewsSanitizer.clean(raw.title)?.takeIf { key(it) !in offered && !heavy(it) } }
            if (item != null) return NewsItem(source, item)
        }
        return null
    }

    fun key(line: String): String = line.lowercase().filter(Char::isLetterOrDigit).take(60)

    /**
     * Headlines about death, war, crime or disasters are never offered: the host is told to leave
     * heavy news out anyway, so offering them only wastes the slot. English, French and Greek.
     * A word ending in `*` matches as a prefix; the others match whole words only.
     */
    private val heavyWords = listOf(
        "dead", "death*", "dies", "died", "dying", "kill*", "murder*", "shot", "shooting*", "stabb*", "war", "wars",
        "attack*", "bomb*", "explosion*", "blast", "missile*", "terror*", "hostage*", "massacre*", "genocide", "rape*",
        "abuse*", "assault*", "crash*", "earthquake*", "flood*", "wildfire*", "hurricane*", "disaster*", "victim*",
        "injur*", "wounded", "suicide*", "funeral*", "tragedy", "tragic", "famine", "refugee*", "displaced", "casualt*",
        "fatal*", "death toll", "arrest*", "jail*", "prison*", "sentenced", "convicted", "accused", "invasion", "troops",
        "airstrike*", "shelling", "slain", "gunman", "gunmen", "manhunt", "mourn*", "grief", "grieving", "condolence*",
        "mort", "morts", "morte", "meurt", "tué", "tués", "tuée", "guerre*", "attentat*", "attaque*", "meurtr*",
        "victime*", "blessé*", "séisme*", "inondation*", "incendie*", "otage*", "drame", "décès", "procès", "condamn*",
        "νεκρ*", "θάνατ*", "πέθαν*", "σκοτώ*", "σκοτω*", "πόλεμ*", "επίθεσ*", "έκρηξ*", "δολοφον*", "θύμα", "θύματα",
        "τραυματ*", "σεισμ*", "πλημμύρ*", "πυρκαγι*", "τραγωδ*", "σύλληψ*", "καταδικ*",
    )
    private val heavyPattern = Regex(
        "(?iu)(?<![\\p{L}])(?:" + heavyWords.joinToString("|") {
            if (it.endsWith("*")) Regex.escape(it.dropLast(1)) else Regex.escape(it) + "(?![\\p{L}])"
        } + ")"
    )

    fun heavy(line: String): Boolean = heavyPattern.containsMatchIn(line)
}

/** Fetches the user's feeds (cached an hour) and hands out one clean headline at a time. */
internal class HostNewsSource(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("radio_host_news", Context.MODE_PRIVATE)
    private var cache: Pair<List<String>, List<Pair<String, ParsedFeed>>>? = null
    private var cachedAt = 0L
    private var turn = 0

    suspend fun nextFact(urls: List<String>, now: Long = System.currentTimeMillis()): String? = withContext(Dispatchers.IO) {
        if (urls.isEmpty()) return@withContext null
        val feeds = cache?.takeIf { it.first == urls && now - cachedAt < CACHE_MS }?.second
            ?: withTimeoutOrNull(TIMEOUT_MS) { load(urls) }?.also { cache = urls to it; cachedAt = now } ?: return@withContext null
        val offered = preferences.getStringSet(OFFERED, emptySet()).orEmpty()
        val item = NewsRules.pick(feeds, offered, now, turn++) ?: return@withContext null
        preferences.edit { putStringSet(OFFERED, (offered.toList().takeLast(MAX_REMEMBERED - 1) + NewsRules.key(item.line)).toSet()) }
        NewsSanitizer.fact(item)
    }

    private suspend fun load(urls: List<String>): List<Pair<String, ParsedFeed>> = coroutineScope {
        urls.map { url -> async { fetch(url)?.let(FeedParser::parse)?.let { url to it } } }.awaitAll().filterNotNull()
    }

    companion object {
        private const val OFFERED = "offered"
        private const val MAX_REMEMBERED = 200
        private const val CACHE_MS = 60 * 60_000L
        private const val TIMEOUT_MS = 8_000L
        private const val MAX_BYTES = 2L * 1024 * 1024
        private val client by lazy {
            OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS).build()
        }

        /** The body of a feed, or null on any failure or when it is larger than 2 MB. */
        fun fetch(url: String): String? = try {
            client.newCall(Request.Builder().url(url).header("Accept", "application/rss+xml, application/atom+xml, application/xml, text/xml").build())
                .execute().use { response ->
                    val body = response.body
                    if (!response.isSuccessful || body == null || body.contentLength() > MAX_BYTES) null
                    else body.source().let { source -> source.request(MAX_BYTES + 1); if (source.buffer.size > MAX_BYTES) null else body.string() }
                }
        } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }

        /** Checks an address the listener typed: the feed's spoken name, or null when it is not a readable feed. */
        suspend fun probe(url: String): String? = withContext(Dispatchers.IO) {
            withTimeoutOrNull(TIMEOUT_MS) { fetch(url) }?.let(FeedParser::parse)
                ?.takeIf { it.headlines.isNotEmpty() }?.let { NewsSanitizer.sourceName(it.name, url) }
        }
    }
}
