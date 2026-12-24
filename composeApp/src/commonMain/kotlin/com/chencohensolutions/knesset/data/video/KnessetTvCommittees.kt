package com.chencohensolutions.knesset.data.video

import com.chencohensolutions.knesset.core.cache.Ttl
import com.chencohensolutions.knesset.core.odata.F
import com.chencohensolutions.knesset.core.odata.IsraelTime
import com.chencohensolutions.knesset.core.odata.KnessetError
import com.chencohensolutions.knesset.core.odata.ODataQuery
import com.chencohensolutions.knesset.data.dto.CommitteeSessionDto
import com.chencohensolutions.knesset.data.repo.Api
import com.chencohensolutions.knesset.data.repo.FetchMode
import com.chencohensolutions.knesset.data.repo.Loader
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.last
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.plus
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/** One video on a committee's Knesset Channel page; [at] is the start time the page shows (Israel time). */
data class TvCommitteeVideo(val id: Int, val path: String, val title: String, val at: LocalDateTime)

/** Pure parsing of the committee pages of knesset.tv, checked against pages saved on 2026-12-24. */
object KnessetTvCommitteeParser {
    private val indexCard = Regex("""<a href="(/committees/[^"/]+/vod/)">\s*<img[^>]*?\balt="([^"]*)"""")
    private val videoCard = Regex("""<a href="(/committees/[^"/]+/video/(\d+)/?)">[\s\S]*?<h2>([^<]+)</h2>\s*<span>\s*(\d{1,2})\.(\d{1,2})\.(\d{2,4})\s+(\d{1,2}):(\d{2})""")
    private val brackets = Regex("""\([^()]*\)""")
    private val hebrewYear = Regex("""ה?תש\S*\s*-\s*\d{4}""")
    private val notWord = Regex("""[^\p{L}\p{N}]+""")
    private val committeeWord = setOf("הוועדה", "הועדה", "וועדה", "ועדה", "ועדת", "וועדת")
    private val articled = setOf("המיוחדת", "המסדרת", "המשותפת", "הזמנית")

    /** Committee page paths by [key] of the committee name. A name listed for two pages is left out. */
    fun index(html: String): Map<String, String> = indexCard.findAll(html)
        .map { key(KnessetTvParser.decode(it.groupValues[2])) to it.groupValues[1] }
        .filter { it.first.isNotEmpty() }.distinct().groupBy({ it.first }, { it.second })
        .filterValues { it.size == 1 }.mapValues { it.value.single() }

    /** The name without the word "committee", punctuation, bill numbers and the Hebrew year, so both sites agree. */
    fun key(name: String): String {
        var s = name
        while (true) { val next = s.replace(brackets, " "); if (next == s) break; s = next }
        val words = s.replace(hebrewYear, " ").split(notWord).filter { it.isNotEmpty() }.toMutableList()
        if (words.firstOrNull() in committeeWord) words.removeAt(0)
        words.firstOrNull()?.let { if (it in articled) words[0] = it.drop(1) }
        return words.joinToString(" ")
    }

    fun videos(html: String): List<TvCommitteeVideo> = videoCard.findAll(html).mapNotNull { m ->
        val (path, id, title, d, mo, y, h, min) = m.destructured
        val year = y.toInt().let { if (it < 100) 2000 + it else it }
        runCatching { TvCommitteeVideo(id.toInt(), path, KnessetTvParser.decode(title.trim()), LocalDateTime(LocalDate(year, mo.toInt(), d.toInt()), LocalTime(h.toInt(), min.toInt()))) }.getOrNull()
    }.distinctBy { it.id }.toList()
}

/** A session of the committee on the day in question. */
data class DaySession(val id: Int, val start: LocalDateTime, val finish: LocalDateTime? = null)

/**
 * Which videos of a committee's day belong to which session. There is no shared id, so only two things count:
 * a video that starts when the session starts (the two sites agree to within minutes), and the consecutive
 * parts ("חלק ב") that follow it before the session ends and before another one starts. Anything else is left out.
 */
object CommitteeVideoMatch {
    private const val START_TOLERANCE_MIN = 20
    private const val EXACT_MIN = 5
    private const val FINISH_SLACK_MIN = 10
    private val part = Regex("""חלק\s+([א-ת]{1,2})(?![א-ת])""")

    /** 1 for "חלק א", 2 for "חלק ב" and so on; null when the title names no part. */
    fun partOf(title: String): Int? = part.find(title)?.groupValues?.get(1)?.sumOf { c ->
        when (c) { in 'א'..'י' -> c - 'א' + 1; 'כ' -> 20; 'ל' -> 30; else -> 1_000 }
    }?.takeIf { it < 1_000 }

    fun forSession(sessionId: Int, sessions: List<DaySession>, videos: List<TvCommitteeVideo>): List<TvCommitteeVideo> {
        val out = mutableListOf<TvCommitteeVideo>()
        var owner: DaySession? = null
        var lastPart = 0
        for (v in videos.sortedWith(compareBy({ it.at }, { it.id }))) {
            val near = sessions.filter { it.start.date == v.at.date }.groupBy { abs(minutes(it.start) - minutes(v.at)) }.minByOrNull { it.key }
                ?.takeIf { it.key <= START_TOLERANCE_MIN }
            val p = partOf(v.title)
            val current = owner
            val nextPart = current != null && p != null && p == lastPart + 1
            val next = when {
                // Two sessions listed for the same minute cannot be told apart.
                near != null && near.value.size > 1 -> null
                near != null -> near.value.single().takeUnless { it != current && nextPart && near.key > EXACT_MIN }
                current != null && nextPart && continues(current, v, sessions) -> current
                else -> null
            }
            owner = next
            if (next != null) {
                lastPart = p ?: 1
                if (next.id == sessionId) out += v
            }
        }
        return out
    }

    private fun continues(s: DaySession, v: TvCommitteeVideo, sessions: List<DaySession>): Boolean {
        if (sessions.any { it.id != s.id && it.start >= s.start && it.start <= v.at }) return false
        val finish = s.finish?.takeIf { it > s.start } ?: return true
        return finish.date > v.at.date || minutes(v.at) <= minutes(finish) + FINISH_SLACK_MIN
    }

    private fun minutes(t: LocalDateTime) = t.hour * 60 + t.minute
}

/**
 * Finds the entries of one day in a listing that is newest first and split into numbered pages (from 0).
 * Steps back 1, 2, 4, 8... pages and then halves the gap, so a sitting from years ago takes about 15 pages.
 */
class PagesByDate<T>(private val maxPage: Int = 1_023, private val dateOf: (T) -> LocalDate?, private val page: suspend (Int) -> List<T>) {
    suspend fun find(date: LocalDate): List<T> {
        val seen = mutableMapOf<Int, List<T>>()
        suspend fun load(n: Int) = seen.getOrPut(n) { page(n) }
        /** The page is empty (past the end) or already reaches days before [date]. */
        suspend fun reaches(n: Int): Boolean = load(n).mapNotNull(dateOf).minOrNull()?.let { it < date } ?: true

        var before = -1
        var step = 0
        while (!reaches(step)) {
            if (step >= maxPage) break
            before = step
            step = if (step == 0) 1 else minOf(step * 2, maxPage)
        }
        while (step - before > 1) {
            val mid = (before + step) / 2
            if (reaches(mid)) step = mid else before = mid
        }
        val found = mutableListOf<T>()
        // One page more than needed on the newer side: entries move between pages when a new one is published.
        var n = step
        while (n >= 0) {
            val rows = load(n)
            found += rows.filter { dateOf(it) == date }
            if (n < step && rows.mapNotNull(dateOf).minOrNull()?.let { it > date } == true) break
            n--
        }
        return found.distinct()
    }
}

/**
 * Committee videos from the Knesset Channel, which has the sessions the Knesset's own video server lacks since
 * mid-June 2025. Matched by committee and start time, see [CommitteeVideoMatch]. Only pages robots.txt allows
 * are read (`/committees/`, `/committees/{slug}/vod/` and `/committees/{slug}/video/{id}/`), through
 * [PoliteFetcher], and only for a session on screen.
 */
class KnessetTvCommitteeSource(private val web: PoliteFetcher, private val api: Api, private val clock: Clock = Clock.System) : VideoLinkSource {
    override suspend fun forPlenumDay(date: LocalDate): List<VideoRef> = emptyList()

    override suspend fun forCommitteeSession(sessionId: Int, title: String, at: kotlin.time.Instant?): List<VideoRef> =
        committeeVideos(sessionId, title, at).last().refs

    /** From the listing alone, so a list of sessions does not open a page per video. */
    override suspend fun hasCommitteeVideo(sessionId: Int, title: String, at: kotlin.time.Instant?): Boolean = match(sessionId, at).isNotEmpty()

    override fun committeeVideos(sessionId: Int, title: String, at: kotlin.time.Instant?): Flow<VideoLookup> = flow {
        val refs = mutableListOf<VideoRef>()
        for (v in match(sessionId, at)) {
            val stream = try {
                web.get(SITE + v.path, 30.days, NoVideoTtl.forSession(at, clock.now())) { KnessetTvParser.streamOf(it) != null }?.let(KnessetTvParser::streamOf)
            } catch (e: KnessetError) { null } ?: continue
            refs += VideoRef(stream, v.title, at, isStream = true, source = KnessetTvSource.SOURCE)
            emit(VideoLookup(refs.toList()))
        }
        emit(VideoLookup(refs.toList(), done = true))
    }

    /** The videos of this session on its committee's page, in order; empty when nothing matches for certain. */
    suspend fun match(sessionId: Int, at: kotlin.time.Instant?): List<TvCommitteeVideo> {
        if (at != null && at > clock.now()) return emptyList()
        val loader = Loader(api, FetchMode.NORMAL)
        val session = loader.one("KNS_CommitteeSession", sessionId, CommitteeSessionDto.serializer(), listOf("KNS_Committee"))
        val start = session.startDate?.takeIf { it <= clock.now() } ?: return emptyList()
        val committee = session.committeeID ?: return emptyList()
        val name = session.committee?.name ?: return emptyList()
        val path = web.get(INDEX, 1.days)?.let(KnessetTvCommitteeParser::index)?.get(KnessetTvCommitteeParser.key(name)) ?: return emptyList()

        val date = IsraelTime.local(start).date
        val videos = PagesByDate<TvCommitteeVideo>(dateOf = { it.at.date }) { n ->
            val url = SITE + path + if (n == 0) "" else "?page=$n"
            web.get(url, if (n == 0) 1.hours else 12.hours)?.let(KnessetTvCommitteeParser::videos).orEmpty().filter { it.path.startsWith(path.removeSuffix("vod/")) }
        }.find(date)
        if (videos.isEmpty()) return emptyList()

        val day = loader.all(ODataQuery("KNS_CommitteeSession").apply {
            filter(F.and(F.eq("CommitteeID", committee), F.ge("StartDate", IsraelTime.startOfDay(date)), "StartDate lt ${F.dateLiteral(IsraelTime.startOfDay(date.plus(DatePeriod(days = 1))))}"))
            select = listOf("Id", "StartDate", "FinishDate"); orderBy = "StartDate,Id"
        }, CommitteeSessionDto.serializer(), Ttl.DETAIL)
        val sessions = day.mapNotNull { s -> s.startDate?.let { DaySession(s.id, IsraelTime.local(it), s.finishDate?.let(IsraelTime::local)) } }
        return CommitteeVideoMatch.forSession(sessionId, sessions, videos)
    }

    companion object {
        const val SITE = "https://www.knesset.tv"
        const val INDEX = "$SITE/committees/"
    }
}
