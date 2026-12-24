package com.chencohensolutions.knesset.data.video

import com.chencohensolutions.knesset.core.cache.HttpCacheStore
import com.chencohensolutions.knesset.core.cache.Ttl
import com.chencohensolutions.knesset.core.odata.F
import com.chencohensolutions.knesset.core.odata.IsraelTime
import com.chencohensolutions.knesset.core.odata.KnessetError
import com.chencohensolutions.knesset.core.odata.ODataQuery
import com.chencohensolutions.knesset.data.dto.BroadcastCommitteSessionDto
import com.chencohensolutions.knesset.data.repo.Api
import com.chencohensolutions.knesset.data.repo.FetchMode
import com.chencohensolutions.knesset.data.repo.Loader
import com.chencohensolutions.knesset.domain.Documents
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDate
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/** A playable stream, or a web page that hosts the video when no stream is known. */
data class VideoRef(
    val url: String,
    val title: String,
    val at: Instant? = null,
    val isStream: Boolean = true,
    val source: String,
)

/** What a lookup has found so far; [done] when nothing more will come. */
data class VideoLookup(val refs: List<VideoRef> = emptyList(), val done: Boolean = false)

/**
 * Where videos come from. Screens only see this interface, so another source (for example a future
 * per-speaker index) can be added without changing them (plan section 8).
 */
interface VideoLinkSource {
    /** Videos of one committee session; empty when there is none. */
    suspend fun forCommitteeSession(sessionId: Int, title: String, at: Instant?): List<VideoRef>

    /** Videos of a plenum sitting day, in parts; empty when none is found. */
    suspend fun forPlenumDay(date: LocalDate): List<VideoRef>

    /** As [forCommitteeSession], giving each video as soon as it is found. Ends with a `done` value. */
    fun committeeVideos(sessionId: Int, title: String, at: Instant?): Flow<VideoLookup> =
        flow { emit(VideoLookup(forCommitteeSession(sessionId, title, at), done = true)) }

    /** As [forPlenumDay], giving each part as soon as it is found. Ends with a `done` value. */
    fun plenumVideos(date: LocalDate): Flow<VideoLookup> = flow { emit(VideoLookup(forPlenumDay(date), done = true)) }

    /** Whether the app can play a video of this session; null when that cannot be told now (no network, for example). */
    suspend fun hasCommitteeVideo(sessionId: Int, title: String, at: Instant?): Boolean? =
        forCommitteeSession(sessionId, title, at).any { it.isStream }
}

/**
 * All sources in order; each failing source simply contributes nothing. A committee session is answered by the
 * first source that has a stream; a web page is offered only when none has.
 */
class CompositeVideoLinkSource(private val sources: List<VideoLinkSource>) : VideoLinkSource {
    override suspend fun forCommitteeSession(sessionId: Int, title: String, at: Instant?): List<VideoRef> =
        committeeVideos(sessionId, title, at).last().refs

    override fun committeeVideos(sessionId: Int, title: String, at: Instant?): Flow<VideoLookup> = flow {
        val pages = mutableListOf<VideoRef>()
        for (source in sources) {
            var found = emptyList<VideoRef>()
            source.committeeVideos(sessionId, title, at).catch { }.collect { lookup ->
                found = lookup.refs
                val streams = found.filter { it.isStream }
                if (streams.isNotEmpty() && !lookup.done) emit(VideoLookup(streams))
            }
            val streams = found.filter { it.isStream }
            if (streams.isNotEmpty()) { emit(VideoLookup(streams, done = true)); return@flow }
            pages += found
        }
        emit(VideoLookup(pages, done = true))
    }

    override suspend fun hasCommitteeVideo(sessionId: Int, title: String, at: Instant?): Boolean? {
        var unknown = false
        for (source in sources) {
            val has = try { source.hasCommitteeVideo(sessionId, title, at) } catch (e: KnessetError) { null }
            if (has == true) return true
            if (has == null) unknown = true
        }
        return if (unknown) null else false
    }

    override suspend fun forPlenumDay(date: LocalDate): List<VideoRef> = plenumVideos(date).last().refs

    override fun plenumVideos(date: LocalDate): Flow<VideoLookup> = flow {
        val earlier = mutableListOf<VideoRef>()
        for (source in sources) {
            var found = emptyList<VideoRef>()
            source.plenumVideos(date).catch { }.collect { lookup ->
                found = lookup.refs
                if (found.isNotEmpty()) emit(VideoLookup(earlier + found))
            }
            earlier += found
        }
        emit(VideoLookup(earlier.toList(), done = true))
    }
}

/** How long "no video" is believed: an hour while a recording may still be added, else a month. */
object NoVideoTtl {
    private val RECENT = 60.days

    fun isRecent(at: Instant?, now: Instant): Boolean = at != null && at > now - RECENT
    fun forSession(at: Instant?, now: Instant): Duration = if (isRecent(at, now)) 1.hours else 30.days
}

/** Plain GETs of non-OData pages and manifests: one at a time, at least [minIntervalMs] apart, cached. */
class PoliteFetcher(
    private val http: HttpClient,
    private val store: HttpCacheStore,
    private val clock: Clock = Clock.System,
    private val minIntervalMs: Long = 1_000,
) {
    private val mutex = Mutex()
    private var last = 0L

    /**
     * The body, or null on 404. Cached for [ttl]. A "no" is cached too, but only for [missingTtl]: a 404, or a page
     * that is not [usable] yet (a program page before its video is up).
     */
    suspend fun get(url: String, ttl: Duration, missingTtl: Duration = ttl, usable: (String) -> Boolean = { true }): String? {
        val key = "web:$url"
        suspend fun cached(): String? = store.get(key)?.let { (body, at) ->
            val limit = if (body == MISSING || !usable(body)) missingTtl else ttl
            body.takeIf { clock.now().toEpochMilliseconds() - at <= limit.inWholeMilliseconds }
        }
        cached()?.let { body -> return body.takeIf { it != MISSING } }
        return mutex.withLock {
            // Another caller may have fetched the same page while this one waited.
            cached()?.let { body -> return@withLock body }
            val wait = last + minIntervalMs - clock.now().toEpochMilliseconds()
            if (wait > 0) delay(wait)
            val body = try {
                val response = http.get(url) { header(HttpHeaders.Accept, "*/*") }
                last = clock.now().toEpochMilliseconds()
                when (response.status.value) {
                    in 200..299 -> response.bodyAsText()
                    404, 410 -> MISSING
                    else -> throw KnessetError.Server(response.status.value)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: KnessetError) {
                throw e
            } catch (e: Exception) {
                throw KnessetError.Offline(e)
            }
            store.put(key, body, clock.now().toEpochMilliseconds())
            body
        }.takeIf { it != MISSING }
    }

    private companion object { const val MISSING = "\u0000missing" }
}

/**
 * Committee sessions on the Knesset's own video server, named by `KNS_CommitteeSession.Id` (verified
 * 2026-11-19: HLS 640x360). It has sessions from 2019 to mid-June 2025; every later one answered 404 on
 * 2026-12-24, so those are not asked for. When there is no stream, the session's page from
 * `KNS_BroadcastCommitteSession` is offered instead.
 */
class KnessetVodSource(private val web: PoliteFetcher, private val api: Api) : VideoLinkSource {
    override suspend fun forCommitteeSession(sessionId: Int, title: String, at: Instant?): List<VideoRef> {
        if (at != null && at > Clock.System.now()) return emptyList()
        if (hasCommitteeVideo(sessionId, title, at)) return listOf(VideoRef(streamUrl(sessionId), title, at, isStream = true, source = SOURCE))
        val page = broadcastPages(listOf(sessionId), if (NoVideoTtl.isRecent(at, Clock.System.now())) Ttl.DETAIL else Ttl.PAST_KNESSET)[sessionId]
        return listOfNotNull(page?.let { VideoRef(it, title, at, isStream = false, source = SOURCE) })
    }

    override suspend fun hasCommitteeVideo(sessionId: Int, title: String, at: Instant?): Boolean =
        (at == null || at in RECORDED) && web.get(streamUrl(sessionId), 30.days, NoVideoTtl.forSession(at, Clock.System.now()))?.startsWith("#EXTM3U") == true

    override suspend fun forPlenumDay(date: LocalDate): List<VideoRef> = emptyList()

    /** Broadcast page URLs for sessions, 20 ids per request. Old ones do not change; recent ones may be added. */
    suspend fun broadcastPages(sessionIds: List<Int>, ttl: Ttl = Ttl.PAST_KNESSET): Map<Int, String> {
        val loader = Loader(api, FetchMode.NORMAL)
        return sessionIds.distinct().chunked(20).flatMap { chunk ->
            loader.list(ODataQuery("KNS_BroadcastCommitteSession").apply { filter(F.anyOf("Id", chunk)); top = chunk.size }, BroadcastCommitteSessionDto.serializer(), ttl)
        }.mapNotNull { b -> Documents.normalizeUrl(b.broadcastUrl)?.let { b.id to it } }.toMap()
    }

    /** Which of these sessions have a row in the broadcast table (a broadcast was scheduled). */
    suspend fun withBroadcastRow(sessionIds: List<Int>): Set<Int> = coroutineScope {
        val loader = Loader(api, FetchMode.NORMAL)
        // Chunks run concurrently; the client still keeps at most two requests in flight.
        sessionIds.distinct().chunked(20).map { chunk ->
            async {
                loader.list(ODataQuery("KNS_BroadcastCommitteSession").apply { filter(F.anyOf("Id", chunk)); top = chunk.size; select = listOf("Id") }, BroadcastCommitteSessionDto.serializer(), Ttl.PAST_KNESSET)
            }
        }.awaitAll().flatten().map { it.id }.toSet()
    }

    companion object {
        const val SOURCE = "video.knesset.gov.il"

        /** The dates the server has recordings for, with some margin (the newest one seen is from June 2025). */
        val RECORDED = Instant.parse("2019-01-01T00:00:00Z")..Instant.parse("2025-07-01T00:00:00Z")
        fun streamUrl(sessionId: Int) = "https://video.knesset.gov.il/KnsVod/_definst_/mp4:archive/CMT/CmtSession_$sessionId.mp4/playlist.m3u8"
    }
}

/** One program on the Knesset Channel's plenum listing. */
data class TvProgram(val id: Int, val title: String, val date: LocalDate?, val part: String?)

/** Pure parsing of knesset.tv pages, kept apart so markup changes are easy to fix and test. */
object KnessetTvParser {
    private val card = Regex("""href="/parliament/programs/(\d+)/?"[\s\S]*?<h2>([^<]+)</h2>""")
    private val dateInTitle = Regex("""(\d{1,2})\.(\d{1,2})\.(\d{2,4})""")
    private val hls = Regex("""https://api\.bynetcdn\.com/Redirector/knesset/manifest/[A-Za-z0-9_\-]+/HLS/playlist\.m3u8""")

    fun programs(html: String): List<TvProgram> = card.findAll(html).map { m ->
        val title = decode(m.groupValues[2].trim())
        TvProgram(m.groupValues[1].toInt(), title, dateOf(title), title.substringAfterLast(" - ", "").takeIf { it.startsWith("חלק") })
    }.distinctBy { it.id }.toList()

    /** The sitting date from a title such as "דיון במליאת הכנסת - 17.11.26 - חלק ה". */
    fun dateOf(title: String): LocalDate? = dateInTitle.find(title)?.let { m ->
        val y = m.groupValues[3].toInt().let { if (it < 100) 2000 + it else it }
        runCatching { LocalDate(y, m.groupValues[2].toInt(), m.groupValues[1].toInt()) }.getOrNull()
    }

    fun streamOf(programHtml: String): String? = hls.find(programHtml)?.value

    internal fun decode(s: String) = s.replace("&quot;", "\"").replace("&#34;", "\"").replace("&#39;", "'").replace("&nbsp;", " ").replace("&amp;", "&")
}

/**
 * Plenum videos from the Knesset Channel, matched to a sitting by date (there is no shared id). Only the
 * pages robots.txt allows are fetched (`/parliament/` and `/parliament/programs/{id}/`), one at a time,
 * cached, and only when the user opens a sitting. Any failure means "no video found".
 */
class KnessetTvSource(private val web: PoliteFetcher, private val clock: Clock = Clock.System) : VideoLinkSource {
    override suspend fun forCommitteeSession(sessionId: Int, title: String, at: Instant?): List<VideoRef> = emptyList()

    override suspend fun forPlenumDay(date: LocalDate): List<VideoRef> = plenumVideos(date).last().refs

    override fun plenumVideos(date: LocalDate): Flow<VideoLookup> = flow {
        // The site counts pages from 0, so "?page=1" is the second one.
        val programs = PagesByDate<TvProgram>(dateOf = { it.date }) { n ->
            web.get(if (n == 0) LISTING else "$LISTING?page=$n", if (n == 0) 1.hours else 12.hours)?.let(KnessetTvParser::programs).orEmpty()
        }.find(date).distinctBy { it.id }.sortedWith(compareBy({ CommitteeVideoMatch.partOf(it.title) ?: 0 }, { it.id }))
        val at = IsraelTime.startOfDay(date)
        val refs = mutableListOf<VideoRef>()
        for (p in programs) {
            // One part that cannot be read does not hide the others.
            val stream = try {
                web.get("$PROGRAM${p.id}/", 30.days, NoVideoTtl.forSession(at, clock.now())) { KnessetTvParser.streamOf(it) != null }?.let(KnessetTvParser::streamOf)
            } catch (e: KnessetError) { null } ?: continue
            refs += VideoRef(stream, p.title, at, isStream = true, source = SOURCE)
            emit(VideoLookup(refs.toList()))
        }
        emit(VideoLookup(refs.toList(), done = true))
    }

    companion object {
        const val SOURCE = "knesset.tv"
        const val LISTING = "https://www.knesset.tv/parliament/"
        const val PROGRAM = "https://www.knesset.tv/parliament/programs/"
    }
}
