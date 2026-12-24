package com.chencohensolutions.knesset.ui

import com.chencohensolutions.knesset.FakeClock
import com.chencohensolutions.knesset.MemoryCacheStore
import com.chencohensolutions.knesset.data.video.CommitteeVideoMatch
import com.chencohensolutions.knesset.data.video.CompositeVideoLinkSource
import com.chencohensolutions.knesset.data.video.DaySession
import com.chencohensolutions.knesset.data.video.KnessetTvCommitteeParser
import com.chencohensolutions.knesset.data.video.KnessetTvCommitteeSource
import com.chencohensolutions.knesset.data.video.KnessetTvParser
import com.chencohensolutions.knesset.data.video.KnessetVodSource
import com.chencohensolutions.knesset.data.video.PagesByDate
import com.chencohensolutions.knesset.data.video.PoliteFetcher
import com.chencohensolutions.knesset.data.video.TvCommitteeVideo
import com.chencohensolutions.knesset.decodedUrl
import com.chencohensolutions.knesset.fixture
import com.chencohensolutions.knesset.json
import com.chencohensolutions.knesset.testApi
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.minus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class CommitteeVideosTest {
    private val html = headersOf(HttpHeaders.ContentType, "text/html; charset=utf-8")
    private val clock = FakeClock(Instant.parse("2026-12-24T12:00:00Z"))
    private val page0 = KnessetTvCommitteeParser.videos(fixture("knessettv_finance_page0.html"))
    private val page1 = KnessetTvCommitteeParser.videos(fixture("knessettv_finance_page1.html"))

    private fun session(id: Int, start: String, finish: String? = null) = DaySession(id, LocalDateTime.parse(start), finish?.let(LocalDateTime::parse))
    private fun ids(sessionId: Int, sessions: List<DaySession>, videos: List<TvCommitteeVideo>) =
        CommitteeVideoMatch.forSession(sessionId, sessions, videos.filter { it.at.date == sessions.first().start.date }).map { it.id }

    @Test
    fun parsesTheCommitteeIndexAndMatchesKnessetNames() {
        val index = KnessetTvCommitteeParser.index(fixture("knessettv_committees_index.html"))
        fun path(name: String) = index[KnessetTvCommitteeParser.key(name)]
        assertEquals("/committees/financecommittee/vod/", path("ועדת הכספים"))
        // The two sites differ in commas, in the article and in bill numbers.
        assertEquals("/committees/education-culture-sports-committee/vod/", path("ועדת החינוך התרבות והספורט"))
        assertEquals("/committees/mesaderet/vod/", path("הוועדה המסדרת"))
        assertEquals("/committees/95917/vod/", path("הוועדה המיוחדת לדיון בהצעת חוק-יסוד: השפיטה (פ/59/26) והצעת חוק בתי המשפט (פ/102/26)"))
        assertEquals("/committees/95924/vod/", path("הוועדה המיוחדת לדיון בהצעת חוק התקשורת (שידורים) (תיקון -ביטול החוק), התשפ\"ז-2026 (פ/10/26)"))
        // No page of its own: never another committee's.
        assertEquals(null, path("ועדת האתיקה"))
        assertEquals(null, path("הוועדה המשותפת לוועדה הזמנית לענייני כספים ולוועדה הזמנית לענייני חוץ וביטחון, לתקציב הביטחון"))
    }

    @Test
    fun parsesACommitteePageAndItsVideo() {
        assertEquals(12, page0.size)
        assertEquals(TvCommitteeVideo(97017, "/committees/financecommittee/video/97017/", "ועדת הכספים - 23.12.26 - חלק ב", LocalDateTime(2026, 12, 23, 16, 20)), page0.first())
        assertEquals(
            "https://api.bynetcdn.com/Redirector/knesset/manifest/V_Ksafim-231226-1618-part2_17980479684876907/HLS/playlist.m3u8",
            KnessetTvParser.streamOf(fixture("knessettv_committee_video_97017.html")),
        )
        assertTrue(KnessetTvCommitteeParser.videos("<html>new design</html>").isEmpty())
        assertEquals(listOf(1, 2, 10, null), listOf("חלק א", "x - חלק ב - בחירת יו\"ר", "חלק י", "חלקים").map(CommitteeVideoMatch::partOf))
    }

    /** Sessions and videos as both sites listed them on 2026-12-24. */
    @Test
    fun videosGoToTheSessionThatStartsWithThem() {
        val dec23 = listOf(session(2248340, "2026-12-23T09:05", "2026-12-23T10:34"), session(2248567, "2026-12-23T16:20"))
        assertEquals(listOf(97017), ids(2248567, dec23, page0))
        assertEquals(emptyList(), ids(2248340, dec23, page0), "the morning session has no video, and the afternoon one is not offered instead")

        val dec21 = listOf(session(2248338, "2026-12-21T10:00", "2026-12-21T11:15"))
        assertEquals(listOf(97030, 96899), ids(2248338, dec21, page0), "both parts, in order")
        assertEquals(listOf(96780, 96777), ids(2248238, listOf(session(2248238, "2026-12-15T12:30", "2026-12-15T13:55")), page0), "started 15 minutes late")

        val nov23 = listOf(session(2247311, "2026-11-23T10:00", "2026-11-23T10:47"), session(2247314, "2026-11-23T11:00", "2026-11-23T13:35"))
        assertEquals(listOf(96058), ids(2247311, nov23, page1))
        assertEquals(listOf(96060, 96063), ids(2247314, nov23, page1), "part numbers run on across sessions; start times decide")

        val special = KnessetTvCommitteeParser.videos(fixture("knessettv_special_95917.html"))
        val dec1 = listOf(session(2247830, "2026-12-01T09:30"), session(2247948, "2026-12-01T20:00"))
        assertEquals(listOf(96363), ids(2247948, dec1, special))
        assertEquals(emptyList(), ids(2247830, dec1, special), "part 3 alone, hours later, proves nothing")
    }

    @Test
    fun unclearVideosAreLeftOut() {
        fun video(id: Int, time: String, title: String) = TvCommitteeVideo(id, "/committees/x/video/$id/", title, LocalDateTime.parse("2026-12-23T$time"))
        val afterTheEnd = listOf(video(1, "17:45", "חלק א"), video(2, "19:20", "חלק ב"), video(3, "20:35", "חלק ג"))
        val health = listOf(session(10, "2026-12-23T17:40", "2026-12-23T18:30"), session(11, "2026-12-23T20:35", "2026-12-23T21:00"))
        assertEquals(listOf(1), ids(10, health, afterTheEnd), "part 2 starts 50 minutes after this session ended")
        assertEquals(listOf(3), ids(11, health, afterTheEnd))
        val twins = listOf(session(20, "2026-12-23T10:00"), session(21, "2026-12-23T10:00"))
        assertEquals(emptyList(), ids(20, twins, listOf(video(1, "10:00", "ועדה"))), "two sessions at the same minute")
        val close = listOf(session(30, "2026-12-23T10:00"), session(31, "2026-12-23T11:15"))
        val part2 = listOf(video(1, "10:00", "חלק א"), video(2, "11:00", "חלק ב"))
        assertEquals(listOf(1), ids(30, close, part2))
        assertEquals(emptyList(), ids(31, close, part2), "part 2 of the first session or a start 15 minutes early: unknown")
    }

    @Test
    fun findsADayFarBackInAFewPages() = runTest {
        val newest = LocalDate(2026, 12, 24)
        val rows = (0 until 9_000).map { newest.minus(DatePeriod(days = it / 5)) }
        val asked = mutableListOf<Int>()
        val pages = PagesByDate<LocalDate>(dateOf = { it }) { n -> asked += n; rows.drop(n * 12).take(12) }
        for (day in listOf(0, 1, 5, 7, 40, 1_200, 1_799)) {
            asked.clear()
            // Distinct by value here, so a found day is a single entry.
            assertEquals(listOf(newest.minus(DatePeriod(days = day))), pages.find(newest.minus(DatePeriod(days = day))), "day $day")
            assertTrue(asked.size <= 24, "day $day took ${asked.size} pages")
            assertEquals(asked.distinct(), asked, "no page twice")
        }
        assertTrue(pages.find(LocalDate(2010, 1, 1)).isEmpty())
        assertTrue(PagesByDate<LocalDate>(dateOf = { it }) { emptyList() }.find(newest).isEmpty())
    }

    @Test
    fun recentSessionsPlayFromTheKnessetChannelAndOldOnesFromTheKnessetServer() = runTest {
        val urls = mutableListOf<String>()
        val engine = MockEngine { req ->
            val url = req.url.toString(); urls += url
            when {
                url == KnessetTvCommitteeSource.INDEX -> respond(fixture("knessettv_committees_index.html"), HttpStatusCode.OK, html)
                url.endsWith("/financecommittee/vod/") -> respond(fixture("knessettv_finance_page0.html"), HttpStatusCode.OK, html)
                url.endsWith("/financecommittee/vod/?page=1") -> respond(fixture("knessettv_finance_page1.html"), HttpStatusCode.OK, html)
                url.contains("/financecommittee/video/") -> respond(fixture("knessettv_committee_video_97017.html").replace("V_Ksafim", "V" + url.filter { it.isDigit() }), HttpStatusCode.OK, html)
                url == KnessetVodSource.streamUrl(2220560) -> respond("#EXTM3U\n", HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val api = testApi(clock = clock) { req ->
            val url = req.decodedUrl()
            when {
                url.contains("KNS_BroadcastCommitteSession") -> json("""{"value":[{"Id":2248340,"BroadcastUrl":"https://main.knesset.gov.il/page"}]}""")
                url.contains("Id eq 2248338") -> json("""{"value":[{"Id":2248338,"CommitteeID":4290,"StartDate":"2026-12-21T10:00:00+02:00","KNS_Committee":{"Id":4290,"Name":"ועדת הכספים"}}]}""")
                url.contains("Id eq 2248340") -> json("""{"value":[{"Id":2248340,"CommitteeID":4290,"StartDate":"2026-12-23T09:05:00+02:00","KNS_Committee":{"Id":4290,"Name":"ועדת הכספים"}}]}""")
                url.contains("CommitteeID eq 4290 and StartDate ge 2026-12-21T00:00:00+02:00 and StartDate lt 2026-12-22T00:00:00+02:00") ->
                    json("""{"value":[{"Id":2248338,"StartDate":"2026-12-21T10:00:00+02:00","FinishDate":"2026-12-21T11:15:00+02:00"}]}""")
                url.contains("CommitteeID eq 4290 and StartDate ge 2026-12-23") ->
                    json("""{"value":[{"Id":2248340,"StartDate":"2026-12-23T09:05:00+02:00","FinishDate":"2026-12-23T10:34:00+02:00"},{"Id":2248567,"StartDate":"2026-12-23T16:20:00+02:00"}]}""")
                else -> json("""{"value":[]}""")
            }
        }
        val web = PoliteFetcher(HttpClient(engine), MemoryCacheStore(), clock, minIntervalMs = 0)
        val source = CompositeVideoLinkSource(listOf(KnessetVodSource(web, api), KnessetTvCommitteeSource(web, api, clock)))

        val recent = source.forCommitteeSession(2248338, "ועדת הכספים", Instant.parse("2026-12-21T08:00:00Z"))
        assertEquals(listOf("הוועדה הזמנית לענייני כספים - 21.12.26 - חלק א", "הוועדה הזמנית לענייני כספים - 21.12.26 - חלק ב"), recent.map { it.title })
        assertTrue(recent.all { it.isStream && it.url.startsWith("https://api.bynetcdn.com/") })
        assertTrue(urls.none { it.contains("video.knesset.gov.il") }, "the Knesset server has nothing this recent")
        assertTrue(urls.none { it.contains("videoUrl=") || it.contains("KnessetPlayer") }, "only robots-allowed pages")

        val noMatch = source.forCommitteeSession(2248340, "ועדת הכספים", Instant.parse("2026-12-23T07:05:00Z")).single()
        assertFalse(noMatch.isStream, "the broadcast page is the last resort")
        assertEquals("https://main.knesset.gov.il/page", noMatch.url)

        urls.clear()
        val old = source.forCommitteeSession(2220560, "ועדה", Instant.parse("2024-06-01T08:00:00Z")).single()
        assertEquals(KnessetVodSource.streamUrl(2220560), old.url)
        assertEquals(1, urls.size, "the Knesset Channel is not asked when the Knesset server has the session")
    }

    @Test
    fun rowsAskingForTheSamePageFetchItOnce() = runTest {
        var calls = 0
        val web = PoliteFetcher(HttpClient(MockEngine { calls++; respond("page", HttpStatusCode.OK, html) }), MemoryCacheStore(), clock, minIntervalMs = 0)
        val hour = kotlin.time.Duration.parse("1h")
        assertEquals(List(8) { "page" }, List(8) { async { web.get("https://www.knesset.tv/committees/", hour) } }.awaitAll())
        assertEquals(1, calls)
    }

    @Test
    fun aRowSaysWhetherItsVideoExistsAndAFailureIsNotANo() = runTest {
        fun source(answer: () -> Boolean) = object : com.chencohensolutions.knesset.data.video.VideoLinkSource {
            override suspend fun forCommitteeSession(sessionId: Int, title: String, at: Instant?) = emptyList<com.chencohensolutions.knesset.data.video.VideoRef>()
            override suspend fun forPlenumDay(date: LocalDate) = emptyList<com.chencohensolutions.knesset.data.video.VideoRef>()
            override suspend fun hasCommitteeVideo(sessionId: Int, title: String, at: Instant?): Boolean? = answer()
        }
        val no = source { false }; val yes = source { true }
        val down = source { throw com.chencohensolutions.knesset.core.odata.KnessetError.Server(503) }
        suspend fun ask(vararg s: com.chencohensolutions.knesset.data.video.VideoLinkSource) = CompositeVideoLinkSource(s.toList()).hasCommitteeVideo(1, "ועדה", null)
        assertEquals(true, ask(no, yes))
        assertEquals(true, ask(down, yes))
        assertEquals(false, ask(no, no))
        assertEquals(null, ask(no, down))
    }

    @Test
    fun checkingAListReadsTheListingButNoVideoPages() = runTest {
        val urls = mutableListOf<String>()
        val engine = MockEngine { req ->
            val url = req.url.toString(); urls += url
            respond(fixture(if (url == KnessetTvCommitteeSource.INDEX) "knessettv_committees_index.html" else "knessettv_finance_page0.html"), HttpStatusCode.OK, html)
        }
        val api = testApi(clock = clock) { json("""{"value":[{"Id":2248338,"CommitteeID":4290,"StartDate":"2026-12-21T10:00:00+02:00","KNS_Committee":{"Id":4290,"Name":"ועדת הכספים"}}]}""") }
        val tv = KnessetTvCommitteeSource(PoliteFetcher(HttpClient(engine), MemoryCacheStore(), clock, minIntervalMs = 0), api, clock)
        assertEquals(true, tv.hasCommitteeVideo(2248338, "ועדת הכספים", null))
        assertEquals(listOf(KnessetTvCommitteeSource.INDEX, "https://www.knesset.tv/committees/financecommittee/vod/"), urls)
    }
}
