package fr.spotifeur.host

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostNewsTest {
    private val rss = """<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:dc="http://purl.org/dc/elements/1.1/"><channel>
          <title>example-news.gr</title><link>https://example-news.gr</link>
          <item><title><![CDATA[City council approves new <b>tram line</b> &amp; bike lanes https://t.co/abc123]]></title>
            <link>https://example-news.gr/a</link><pubDate>Sun, 13 Dec 2026 18:00:00 +0200</pubDate>
            <description>Ignored text with www.example-news.gr</description></item>
          <item><title>Older story about the harbour reopening after works</title><pubDate>Sat, 12 Dec 2026 08:00:00 +0200</pubDate></item>
        </channel></rss>"""

    private val atom = """<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom"><title>Science Desk – Example</title>
          <entry><title type="html">Telescope spots a comet visible next week &lt;em&gt;#space&lt;/em&gt;</title><updated>2026-12-13T10:00:00Z</updated></entry>
        </feed>"""

    private val now = FeedParser.parseDate("Sun, 13 Dec 2026 20:00:00 +0200")!!

    @Test fun readsRssAndAtomTitlesOnly() {
        val feed = FeedParser.parse(rss)!!
        assertEquals("example-news.gr", feed.name)
        assertEquals(2, feed.headlines.size)
        assertTrue(feed.headlines[0].title.contains("tram line"))
        assertEquals(FeedParser.parseDate("2026-12-13T16:00:00Z"), feed.headlines[0].publishedAt)
        val science = FeedParser.parse(atom)!!
        assertEquals("Science Desk – Example", science.name)
        assertEquals(1, science.headlines.size)
        assertNull(FeedParser.parse("<html><body>410 Gone</body></html>")?.headlines?.takeIf { it.isNotEmpty() })
        assertNull(FeedParser.parse("not xml at all"))
    }

    @Test fun refusesExternalEntities() {
        val evil = """<?xml version="1.0"?><!DOCTYPE rss [<!ENTITY x SYSTEM "file:///etc/passwd">]>
            <rss><channel><title>t</title><item><title>&x; leaked headline text here</title></item></channel></rss>"""
        val parsed = FeedParser.parse(evil)
        assertTrue(parsed == null || parsed.headlines.none { "root" in it.title })
    }

    @Test fun cleansLinksMarkupAndTags() {
        assertEquals("City council approves new tram line & bike lanes",
            NewsSanitizer.clean("<![CDATA[City council approves new <b>tram line</b> &amp; bike lanes https://t.co/abc123]]>"))
        assertEquals("Telescope spots a comet visible next week", NewsSanitizer.clean("Telescope spots a comet visible next week &lt;em&gt;#space&lt;/em&gt;"))
        val messy = NewsSanitizer.clean("Markets rise as rates hold, see www.bank.example.com or bank.gr/rates, mail press@bank.gr @bank Read more »")!!
        for (bad in listOf("http", "www", ".gr", ".com", "@", "#", "Read more", "/")) assertFalse("$bad in $messy", bad in messy)
        assertTrue(messy, messy.startsWith("Markets rise as rates hold"))
        assertEquals("Η Βουλή ψηφίζει τον προϋπολογισμό", NewsSanitizer.clean("Η Βουλή ψηφίζει τον προϋπολογισμό - Διαβάστε περισσότερα στο site"))
        // Initials are not domains.
        assertTrue(NewsSanitizer.clean("Talks between the U.K. and the E.U. resume")!!.contains("U.K."))
        assertNull(NewsSanitizer.clean("https://example.com/only-a-link"))
    }

    @Test fun longHeadlinesAreCutAtAWord() {
        val long = "Word ".repeat(60).trim()
        val cleaned = NewsSanitizer.clean(long)!!
        assertTrue(cleaned.length <= NewsSanitizer.MAX_CHARS + 1)
        assertTrue(cleaned.endsWith("Word…"))
    }

    @Test fun sourceNamesAreWords() {
        assertEquals("Example-news", NewsSanitizer.sourceName("example-news.gr", "https://example-news.gr/feed"))
        assertEquals("Science Desk", NewsSanitizer.sourceName("Science Desk – Example", "https://x.example/atom"))
        assertEquals("Bbc", NewsSanitizer.sourceName("", "https://www.bbc.co.uk/feed"))
    }

    @Test fun picksTheNewestUnofferedFreshHeadlineAndRotatesFeeds() {
        val feeds = listOf("https://a.gr/rss" to FeedParser.parse(rss)!!, "https://b.example/atom" to FeedParser.parse(atom)!!)
        val first = NewsRules.pick(feeds, emptySet(), now, turn = 0)!!
        assertEquals("City council approves new tram line & bike lanes", first.line)
        val second = NewsRules.pick(feeds, setOf(NewsRules.key(first.line)), now, turn = 0)!!
        assertEquals("Older story about the harbour reopening after works", second.line)
        assertEquals("Science Desk", NewsRules.pick(feeds, emptySet(), now, turn = 1)!!.source)
        // Two days later nothing is fresh.
        assertNull(NewsRules.pick(feeds.take(1), emptySet(), now + 3 * 24 * 3_600_000L, 0))
        val fact = NewsSanitizer.fact(first)
        assertTrue(fact, fact.startsWith(HostPrompt.NEWS_PREFIX) && "http" !in fact)
    }

    @Test fun newsStaysOccasionalAndOutOfFocusedModes() {
        assertFalse(NewsRules.allowed("gym")); assertFalse(NewsRules.allowed("running")); assertFalse(NewsRules.allowed("study"))
        assertTrue(NewsRules.allowed("cooking")); assertTrue(NewsRules.allowed("driving")); assertTrue(NewsRules.allowed("work"))
        assertTrue(NewsRules.due(0, 5))
        assertFalse(NewsRules.due(1_000, 1_000 + 10 * 60_000L))
        assertTrue(NewsRules.due(1_000, 1_000 + NewsRules.EVERY_MS))
    }

    @Test fun onlyHttpsFeedsAreKept() {
        assertEquals("https://example.gr/feed", NewsRules.normalizeUrl(" example.gr/feed "))
        assertNull(NewsRules.normalizeUrl("http://example.gr/feed"))
        assertNull(NewsRules.normalizeUrl("not a url"))
        val json = HostSettings(newsEnabled = true, newsFeeds = listOf("https://a.gr/rss")).toJson()
            .put("newsFeeds", JSONArray(listOf("https://a.gr/rss", "http://b.gr/rss", "https://a.gr/rss")))
        val back = HostSettings.fromJson(json)
        assertTrue(back.newsEnabled)
        assertEquals(listOf("https://a.gr/rss"), back.newsFeeds)
        assertFalse(HostSettings.fromJson(JSONObject()).newsEnabled)
    }

    @Test fun thePromptKeepsHeadlinesFactual() {
        val base = BreakContext(HostTrack("A", "B"), HostTrack("C", "D"), "18:00", "evening", overIntro = false)
        val fact = NewsSanitizer.fact(NewsItem("Example", "City council approves new tram line"))
        val turn = HostPrompt.userTurn(base.copy(facts = listOf(fact)))
        assertTrue(turn, fact in turn && "add no details" in turn)
        assertFalse("add no details" in HostPrompt.userTurn(base.copy(facts = listOf("Weather now: 9 degrees"))))
        assertNotNull(turn)
    }

    @Test fun heavyHeadlinesAreNeverOffered() {
        listOf(
            "Serbia explosion death toll rises to 14 as thousands still displaced",
            "Journey drummer Deen Castronovo dies aged 62",
            "Trois morts dans un incendie à Lyon",
            "Σεισμός 5,2 Ρίχτερ στην Κρήτη",
            "Police arrest two men after shooting",
            "Family of slain chef calls for unity as rallies honour him",
        ).forEach { assertTrue(it, NewsRules.heavy(it)) }
        listOf(
            "Warm weekend ahead as spring arrives early",
            "Striker signs a new deal with Olympiacos",
            "Mortgage rates fall for the third month",
            "Tuesday's tech fair shows foldable phones",
            "Νέα γραμμή τραμ ανοίγει στη Θεσσαλονίκη",
            "Le festival de Cannes dévoile son affiche",
        ).forEach { assertFalse(it, NewsRules.heavy(it)) }
        val feed = ParsedFeed("Daily", listOf(RawHeadline("Two killed in a crash on the highway", 2_000L), RawHeadline("Library opens late on Fridays", 1_000L)))
        assertEquals("Library opens late on Fridays", NewsRules.pick(listOf("https://d.example/rss" to feed), emptySet(), 3_000L, 0)?.line)
    }
}
