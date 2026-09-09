package com.krossreg.frostbooksplayer.storygraph

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import android.webkit.CookieManager
import androidx.core.content.edit
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.ReadingSyncLog
import com.krossreg.frostbooksplayer.core.BookIdentifiers
import com.krossreg.frostbooksplayer.core.readingSyncIdentifiers
import com.krossreg.frostbooksplayer.core.progressPercentForSync
import com.krossreg.frostbooksplayer.core.qualifiesForStartedSync
import com.krossreg.frostbooksplayer.core.db.AudiobookDao
import com.krossreg.frostbooksplayer.core.db.ActivityEventDao
import com.krossreg.frostbooksplayer.core.db.ActivityTypes
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.StoryGraphSyncDao
import com.krossreg.frostbooksplayer.core.db.StoryGraphSyncState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import org.jsoup.Jsoup
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.util.concurrent.TimeUnit

private const val MAX_SYNC_ATTEMPTS = 5

enum class StoryGraphStatus(val wireValue: String) { READING("currently-reading"), READ("read") }

data class StoryGraphSearchResult(
    val id: String,
    val title: String,
    val author: String,
    val href: String,
    val coverUrl: String? = null
)

/**
 * Edition pages list their identifiers in the Book details section ("ISBN/ASIN").
 * A matching candidate page confirms an identifier search was exact rather than a
 * fuzzy interpretation of the code.
 */
internal fun bookPageListsIdentifier(pageHtml: String, identifier: String): Boolean =
    pageHtml.uppercase().contains(identifier.uppercase())

internal object StoryGraphMatcher {
    fun best(candidates: List<StoryGraphSearchResult>, title: String, author: String): StoryGraphSearchResult? =
        candidates.maxWithOrNull(
            compareBy<StoryGraphSearchResult> { score(it, title, author) }
                .thenBy { !it.coverUrl.isNullOrBlank() }
        )

    fun score(candidate: StoryGraphSearchResult, title: String, author: String): Int {
        val titleScore = titleForms(title).maxOf { local ->
            titleForms(candidate.title).maxOf { remote -> titleSimilarity(local, remote) }
        }
        val volumeScore = volumeScore(title, candidate.title)
        if (volumeScore < 0) return volumeScore
        return titleScore + authorScore(author, candidate.author) + volumeScore
    }

    /** The full title and a subtitle-free variant; hyphens inside words are retained. */
    private fun titleForms(value: String): Set<String> = buildSet {
        add(compact(value))
        value.split(Regex("\\s*[:—–-]\\s+")).firstOrNull()?.let { add(compact(it)) }
    }.filter { it.isNotBlank() }.toSet()

    private fun titleSimilarity(local: String, remote: String): Int = when {
        local == remote -> 1_000
        local.contains(remote) || remote.contains(local) -> 760 + (240 * minOf(local.length, remote.length) / maxOf(local.length, remote.length))
        else -> editSimilarity(local, remote)
    }

    private fun authorScore(local: String, remote: String): Int {
        if (remote.isBlank()) return 0
        val left = compact(local)
        val right = compact(remote)
        return when {
            left.isBlank() -> 0
            left == right -> 180
            left.contains(right) || right.contains(left) -> 110
            else -> wordOverlap(local, remote)
        }
    }

    private fun volumeScore(local: String, remote: String): Int {
        val localNumbers = Regex("\\b\\d{1,3}\\b").findAll(local).map { it.value }.toSet()
        if (localNumbers.isEmpty()) return 0
        val remoteNumbers = Regex("\\b\\d{1,3}\\b").findAll(remote).map { it.value }.toSet()
        return when {
            remoteNumbers.isEmpty() -> 0
            localNumbers.intersect(remoteNumbers).isNotEmpty() -> 120
            else -> -1_000
        }
    }

    /** Handles small typos once formatting and subtitle differences have been removed. */
    private fun editSimilarity(left: String, right: String): Int {
        if (left.isBlank() || right.isBlank()) return 0
        var previous = IntArray(right.length + 1) { it }
        for (i in left.indices) {
            val current = IntArray(right.length + 1)
            current[0] = i + 1
            for (j in right.indices) {
                current[j + 1] = minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + if (left[i] == right[j]) 0 else 1
                )
            }
            previous = current
        }
        return (1_000 * (maxOf(left.length, right.length) - previous.last()) / maxOf(left.length, right.length)).coerceAtLeast(0)
    }

    private fun wordOverlap(left: String, right: String): Int {
        val leftWords = left.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").split(" ").filter { it.isNotBlank() }.toSet()
        val rightWords = right.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").split(" ").filter { it.isNotBlank() }.toSet()
        if (leftWords.isEmpty() || rightWords.isEmpty()) return 0
        return leftWords.intersect(rightWords).size * 100 / maxOf(leftWords.size, rightWords.size)
    }

    private fun compact(value: String) = value.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "")
}

internal object StoryGraphSearchResultParser {
    fun parse(html: String): List<StoryGraphSearchResult> = Jsoup.parse(html)
        .select("#search-results-ul a[href*=/books/], a[href^=/books/]")
        .mapNotNull { link ->
            val href = link.attr("href")
            val id = Regex("/books/([0-9a-fA-F-]{36})").find(href)?.groupValues?.get(1) ?: return@mapNotNull null
            val container = resultContainer(link)
            val title = link.selectFirst("h1, h2, h3, .book-title")?.text()?.trim().orEmpty().ifBlank { link.text().trim() }
            val author = container.select(".book-title-author-and-series p, .book-author, .author, h2, p")
                .map { it.text().trim().removePrefix("by ").removePrefix("By ") }
                .firstOrNull { it.isNotBlank() && it != title }.orEmpty()
            val coverImage = container.selectFirst("img[src], img[data-src]")
            val cover = coverImage?.let { image ->
                image.attr("src").ifBlank { image.attr("data-src") }
                    .takeUnless { it.isBlank() || it.contains("placeholder-cover") || image.parents().any { parent -> parent.hasClass("placeholder-cover") } }
            }
            StoryGraphSearchResult(id, title, author, href, cover)
        }
        .distinctBy { it.id }

    private fun resultContainer(link: org.jsoup.nodes.Element): org.jsoup.nodes.Element {
        var current = link
        repeat(5) {
            current = current.parent() ?: return current
            val hasOneBook = current.select("a[href*=/books/]").size == 1
            if (hasOneBook && current.select("p, .author, .book-author, img").isNotEmpty()) return current
        }
        return link
    }
}

/** Candidate discovery must not depend on an audiobook's often-incomplete author metadata. */
internal object StoryGraphSearchQueryPlanner {
    fun queries(title: String, author: String): List<String> {
        val fullTitle = title.trim()
        val subtitleFree = fullTitle.split(Regex("\\s*[:—–-]\\s+")).firstOrNull()?.trim().orEmpty()
        return linkedSetOf(
            subtitleFree,
            fullTitle,
            listOf(subtitleFree, author.trim()).filter { it.isNotBlank() }.joinToString(" ")
        ).filter { it.isNotBlank() }.toList()
    }
}

/** Current StoryGraph progress form, kept separate so captured HTML can guard against layout drift. */
internal object StoryGraphProgressForm {
    fun findAndApply(document: org.jsoup.nodes.Document, bookId: String, percent: Int): org.jsoup.nodes.Element? {
        val form = document.select("form[action=/update-progress]").firstOrNull { candidate ->
            candidate.getElementsByAttributeValue("name", "book_id").`val`() == bookId &&
                candidate.getElementsByAttributeValue("name", "read_status[progress_number]").isNotEmpty()
        } ?: return null
        form.getElementsByAttributeValue("name", "read_status[progress_number]").`val`(percent.toString())
        form.getElementsByAttributeValue("name", "read_status[progress_type]").`val`("percentage")
        return form
    }
}

sealed interface StoryGraphResult {
    data class Success(val bookId: String) : StoryGraphResult
    data class AuthenticationRequired(val message: String) : StoryGraphResult
    data class Retryable(val message: String, val bookId: String? = null, val statusApplied: Boolean = false) : StoryGraphResult
    data class PermanentFailure(val message: String) : StoryGraphResult
}

/** WebView owns login; background requests reuse its app-private StoryGraph cookies. */
class StoryGraphSession(private val context: Context) {
    companion object { const val BASE_URL = "https://app.thestorygraph.com" }
    private val prefs: SharedPreferences = context.getSharedPreferences(context.getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
    val enabled: Boolean get() = prefs.getBoolean("storygraph_enabled", false)
    fun connect() { prefs.edit { putBoolean("storygraph_enabled", true) } }
    fun disconnect() {
        prefs.edit { putBoolean("storygraph_enabled", false) }
        CookieManager.getInstance().apply {
            getCookie(BASE_URL)?.split(";")?.mapNotNull { it.substringBefore("=").trim().takeIf(String::isNotBlank) }?.forEach { name ->
                setCookie(BASE_URL, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/")
            }
            flush()
        }
    }
    fun cookieHeader(): String? = CookieManager.getInstance().getCookie(BASE_URL)
}

class StoryGraphClient(private val session: StoryGraphSession) {
    suspend fun sync(state: StoryGraphSyncState, identifiers: BookIdentifiers? = null): StoryGraphResult {
        val cookie = session.cookieHeader() ?: return StoryGraphResult.AuthenticationRequired("Sign in to StoryGraph again")
        return try {
            val bookId = state.storyGraphBookId
                ?: findByIdentifier(identifiers, cookie)
                ?: findBestBook(state.title, state.author, cookie)
                ?: return StoryGraphResult.PermanentFailure("No StoryGraph match found")
            val page = request("/books/$bookId", cookie)
            if (isSignInPage(page.first, page.second)) return StoryGraphResult.AuthenticationRequired("StoryGraph session expired")
            val status = StoryGraphStatus.valueOf(state.desiredStatus)
            val statusPending = state.desiredStatus != state.syncedStatus
            if (statusPending) submitStatus(page.second, bookId, status, cookie)
            if (status == StoryGraphStatus.READ && statusPending) {
                try {
                    val dateSaved = submitFinishDate(bookId, state.finishedOnEpochDay ?: LocalDate.now().toEpochDay(), cookie)
                    if (!dateSaved) Log.w(TAG, "Read status saved for $bookId, but StoryGraph did not expose a finish-date form")
                } catch (e: AuthenticationException) {
                    throw e
                } catch (e: Exception) {
                    // A changed date editor must not retry the already-successful read update.
                    Log.w(TAG, "Read status saved for $bookId, but finish date could not be updated", e)
                }
            }
            val progress = state.desiredProgressPercent
            if (status != StoryGraphStatus.READ && progress != null && progress != state.syncedProgressPercent) {
                try {
                    submitProgress(bookId, progress, cookie)
                } catch (e: AuthenticationException) {
                    throw e
                } catch (e: Exception) {
                    return StoryGraphResult.Retryable(
                        "StoryGraph progress was not updated: ${e.message ?: "page changed"}",
                        bookId,
                        statusApplied = statusPending
                    )
                }
            }
            StoryGraphResult.Success(bookId)
        } catch (e: AuthenticationException) {
            StoryGraphResult.AuthenticationRequired("StoryGraph session expired")
        } catch (e: java.io.IOException) {
            StoryGraphResult.Retryable(e.message ?: "Network error")
        } catch (e: Exception) {
            StoryGraphResult.Retryable(e.message ?: "StoryGraph page changed")
        }
    }

    /**
     * Identifier search for Audiobookshelf-linked books. StoryGraph accepts an ISBN in
     * the search box but falls back to fuzzy title matches for codes it does not know,
     * so a candidate counts only when its own book page lists the identifier in the
     * details section. ISBN goes first because StoryGraph does not index Amazon data
     * and often cannot resolve an ASIN at all.
     */
    private suspend fun findByIdentifier(identifiers: BookIdentifiers?, cookie: String): String? {
        if (identifiers == null) return null
        for (value in identifiers.searchValues(asinFirst = false)) {
            val encoded = URLEncoder.encode(value, StandardCharsets.UTF_8.name())
            val candidates = StoryGraphSearchResultParser.parse(request("/search?search_term=$encoded", cookie).second)
                .groupBy { it.id }.values.map { sameBook -> sameBook.maxBy { !it.coverUrl.isNullOrBlank() } }
            val match = candidates.take(IDENTIFIER_VERIFY_CANDIDATES).firstOrNull { candidate ->
                bookPageListsIdentifier(request("/books/${candidate.id}", cookie).second, value)
            }
            if (match != null) {
                Log.d(TAG, "StoryGraph identifier match '$value' -> ${match.id}")
                return match.id
            }
            delay(200) // Keep the unofficial integration gentle on StoryGraph.
        }
        return null
    }

    private suspend fun findBestBook(title: String, author: String, cookie: String): String? {
        val queries = StoryGraphSearchQueryPlanner.queries(title, author)
        val candidates = mutableListOf<StoryGraphSearchResult>()
        queries.forEachIndexed { index, query ->
            if (index > 0) delay(200) // Keep the unofficial integration gentle on StoryGraph.
            val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.name())
            val (_, html) = request("/search?search_term=$encoded", cookie)
            candidates += StoryGraphSearchResultParser.parse(html)
        }
        val uniqueCandidates = candidates.groupBy { it.id }.values.map { sameBook ->
            // The same edition may appear in several searches; keep the entry with real artwork.
            sameBook.maxBy { !it.coverUrl.isNullOrBlank() }
        }
        val best = StoryGraphMatcher.best(uniqueCandidates, title, author)
        Log.d(TAG, "StoryGraph matched '$title' from ${uniqueCandidates.size} candidates to '${best?.title}' (score=${best?.let { StoryGraphMatcher.score(it, title, author) }})")
        return best?.id
    }

    private fun submitStatus(html: String, bookId: String, status: StoryGraphStatus, cookie: String) {
        val doc = Jsoup.parse(html)
        val form = doc.select("form").firstOrNull { it.attr("action").contains("book_id=$bookId") && it.attr("action").contains("status=${status.wireValue}") }
            ?: throw IllegalStateException("StoryGraph status form not found")
        submitForm(form, cookie)
    }

    private fun submitFinishDate(bookId: String, epochDay: Long, cookie: String): Boolean {
        val (_, page) = request("/books/$bookId", cookie)
        val link = Jsoup.parse(page).select("a").firstOrNull { it.text().contains("Click to add a read date") || it.text().contains("Click to edit read date") }
            ?: return false // Already read; a finish date is optional when StoryGraph does not expose the edit action.
        val (_, editPage) = request(link.attr("href"), cookie)
        val form = Jsoup.parse(editPage).select("form").firstOrNull { it.attr("action").contains("/read_instances/") }
            ?: return false
        val date = LocalDate.ofEpochDay(epochDay)
        form.select("[name=read_instance\\[day\\]]").`val`(date.dayOfMonth.toString())
        form.select("[name=read_instance\\[month\\]]").`val`(date.monthValue.toString())
        form.select("[name=read_instance\\[year\\]]").`val`(date.year.toString())
        submitForm(form, cookie)
        return true
    }

    private fun submitProgress(bookId: String, percent: Int, cookie: String) {
        val (_, page) = request("/books/$bookId", cookie)
        val form = StoryGraphProgressForm.findAndApply(Jsoup.parse(page), bookId, percent)
            ?: throw IllegalStateException("StoryGraph progress form not found")
        submitForm(form, cookie)
        Log.d(TAG, "Progress saved for $bookId at $percent%")
    }

    private fun submitForm(form: org.jsoup.nodes.Element, cookie: String) {
        val params = form.select("input[name], select[name], textarea[name]").associate { it.attr("name") to it.`val`() }
        request(form.attr("action"), cookie, "POST", params)
    }

    private fun request(path: String, cookie: String, method: String = "GET", body: Map<String, String> = emptyMap()): Pair<String, String> {
        val url = if (path.startsWith("http")) path else StoryGraphSession.BASE_URL + path
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = true
            setRequestProperty("Cookie", cookie)
            setRequestProperty("User-Agent", "Mozilla/5.0 (Android) FrostBooks StoryGraph sync")
            setRequestProperty("Accept", "text/html,application/xhtml+xml")
            connectTimeout = 15_000
            readTimeout = 20_000
            if (method == "POST") {
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                outputStream.use { it.write(body.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }.toByteArray()) }
            }
        }
        val code = connection.responseCode
        val text = (if (code in 200..399) connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code == 401 || code == 403 || connection.url.path.endsWith("/users/sign_in")) throw AuthenticationException()
        if (code !in 200..399) throw java.io.IOException("StoryGraph HTTP $code")
        return connection.url.toString() to text
    }

    private fun encode(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8.name())
    private fun isSignInPage(url: String, html: String) = url.endsWith("/users/sign_in") || html.contains("/users/sign_in") && html.contains("user[password]")
    private class AuthenticationException : Exception()

    private companion object {
        const val TAG = "StoryGraphClient"
        const val IDENTIFIER_VERIFY_CANDIDATES = 3
    }
}

class StoryGraphSyncCoordinator(
    private val context: Context,
    private val audiobookDao: AudiobookDao,
    private val ebookDao: EbookDao,
    private val syncDao: StoryGraphSyncDao,
    private val activityEventDao: ActivityEventDao
) {
    private val session = StoryGraphSession(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        if (session.enabled) {
            scope.launch {
                enqueueCurrentBooks()
                schedule()
            }
        }
    }

    fun isConnected() = session.enabled
    suspend fun latestError(): String? = syncDao.latestError()
    suspend fun isAuthenticationRequired(): Boolean = syncDao.isAuthenticationRequired()
    fun disconnect() {
        ReadingSyncLog.append(context, ReadingSyncLog.Provider.STORYGRAPH, "DISCONNECTED")
        session.disconnect()
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }
    suspend fun connected() {
        session.connect()
        ReadingSyncLog.append(context, ReadingSyncLog.Provider.STORYGRAPH, "CONNECTED")
        syncDao.clearAuthenticationRequirement()
        enqueueCurrentBooks()
        schedule()
    }
    fun retry() {
        if (session.enabled) {
            ReadingSyncLog.append(context, ReadingSyncLog.Provider.STORYGRAPH, "RETRY REQUESTED")
            scope.launch {
                syncDao.retryExhausted(MAX_SYNC_ATTEMPTS)
                schedule()
            }
        }
    }

    fun recordStarted(book: AudioBook) = record("audio:${book.audioBookId}", "audio", book.audioBookId, book.name, book.author, StoryGraphStatus.READING)
    fun recordProgress(book: AudioBook, progress: Float) = recordProgress("audio:${book.audioBookId}", "audio", book.audioBookId, book.name, book.author, progress)
    fun recordFinished(book: AudioBook, finishedOn: LocalDate = LocalDate.now()) = record("audio:${book.audioBookId}", "audio", book.audioBookId, book.name, book.author, StoryGraphStatus.READ, finishedOn)
    fun recordStarted(book: EbookEntity) = record("ebook:${book.id}", "ebook", book.id.toLong(), book.name, book.author, StoryGraphStatus.READING)
    fun recordProgress(book: EbookEntity, progress: Float) = recordProgress("ebook:${book.id}", "ebook", book.id.toLong(), book.name, book.author, progress)
    fun recordFinished(book: EbookEntity, finishedOn: LocalDate = LocalDate.now()) = record("ebook:${book.id}", "ebook", book.id.toLong(), book.name, book.author, StoryGraphStatus.READ, finishedOn)

    private fun record(key: String, type: String, id: Long, title: String, author: String, status: StoryGraphStatus, finishedOn: LocalDate? = null) {
        if (!session.enabled) return
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            recordNow(key, type, id, title, author, status, finishedOn)
            schedule()
        }
    }

    private fun recordProgress(key: String, type: String, id: Long, title: String, author: String, progress: Float) {
        if (!session.enabled) return
        val percent = progressPercentForSync(progress) ?: return
        scope.launch {
            val old = syncDao.get(key)
            if (old?.desiredStatus == StoryGraphStatus.READ.name || old?.desiredProgressPercent == percent) return@launch
            val newState = old?.copy(
                localType = type,
                localId = id,
                title = title,
                author = author,
                desiredProgressPercent = percent,
                occurredAt = System.currentTimeMillis(),
                attemptCount = 0,
                lastError = null,
                authenticationRequired = false
            ) ?: StoryGraphSyncState(
                key, type, id, title, author, desiredStatus = StoryGraphStatus.READING.name,
                occurredAt = System.currentTimeMillis(), desiredProgressPercent = percent
            )
            syncDao.upsert(newState)
            ReadingSyncLog.append(context, ReadingSyncLog.Provider.STORYGRAPH, "QUEUED", title, author, "PROGRESS", "$percent%")
            schedule()
        }
    }

    private suspend fun enqueueCurrentBooks() {
        audiobookDao.getLibraryBooksSync()
            .filter { !it.book.isFinished && it.book.lastActivity > it.book.addedOn }
            .filter { qualifiesForStartedSync(activityEventDao.getActiveDurationMs(listOf(ActivityTypes.AUDIOBOOK), it.book.audioBookId)) }
            .forEach { book -> recordNow("audio:${book.book.audioBookId}", "audio", book.book.audioBookId, book.book.name, book.book.author, StoryGraphStatus.READING) }
        ebookDao.getAllEbooks().first()
            .filter { !it.isFinished && it.lastActivity > it.addedOn }
            .filter { qualifiesForStartedSync(activityEventDao.getActiveDurationMs(listOf(ActivityTypes.EBOOK_READING, ActivityTypes.EBOOK_TTS), it.id.toLong())) }
            .forEach { book -> recordNow("ebook:${book.id}", "ebook", book.id.toLong(), book.name, book.author, StoryGraphStatus.READING) }
    }

    private suspend fun recordNow(
        key: String,
        type: String,
        id: Long,
        title: String,
        author: String,
        status: StoryGraphStatus,
        finishedOn: LocalDate? = null
    ) {
        val old = syncDao.get(key)
        val sameAction = old?.desiredStatus == status.name
        // A reread transitions through READING. Clear a previous READ acknowledgement so
        // the subsequent completion creates another StoryGraph read instance.
        val syncedStatus = if (status == StoryGraphStatus.READ && old?.desiredStatus == StoryGraphStatus.READING.name) null else old?.syncedStatus
        val newState = StoryGraphSyncState(
            localKey = key, localType = type, localId = id, title = title, author = author,
            storyGraphBookId = old?.storyGraphBookId, desiredStatus = status.name,
            syncedStatus = syncedStatus, finishedOnEpochDay = finishedOn?.toEpochDay(),
            occurredAt = System.currentTimeMillis(),
            attemptCount = if (sameAction) old?.attemptCount ?: 0 else 0,
            lastError = if (sameAction) old?.lastError else null,
            authenticationRequired = if (sameAction) old?.authenticationRequired ?: false else false,
            desiredProgressPercent = if (sameAction) old?.desiredProgressPercent else null,
            syncedProgressPercent = old?.syncedProgressPercent
        )
        syncDao.upsert(newState)
        if (newState.desiredStatus != newState.syncedStatus && newState.attemptCount < MAX_SYNC_ATTEMPTS) {
            ReadingSyncLog.append(
                context, ReadingSyncLog.Provider.STORYGRAPH, "QUEUED", title, author, status.name,
                finishedOn?.let { "Finish date: $it" }
            )
        }
    }

    private fun schedule() {
        if (!session.enabled) return
        val request = OneTimeWorkRequestBuilder<StoryGraphSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    companion object { const val WORK_NAME = "storygraph-sync" }
}

class StoryGraphSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val db = com.krossreg.frostbooksplayer.core.db.AudioDatabase.getDatabase(applicationContext)
        val dao = db.getStoryGraphSyncDao()
        val session = StoryGraphSession(applicationContext)
        if (!session.enabled) return Result.success()
        val client = StoryGraphClient(session)
        dao.newlyExhausted(MAX_SYNC_ATTEMPTS).forEach { state ->
            val error = stoppedError(state.lastError)
            dao.upsert(state.copy(lastError = error))
            ReadingSyncLog.append(applicationContext, ReadingSyncLog.Provider.STORYGRAPH, "CANCELLED", state.title, state.author, state.desiredStatus, error)
        }
        val processed = dao.pending(MAX_SYNC_ATTEMPTS).associateBy { it.localKey }
        val absDao = db.getAudiobookshelfDao()
        for (state in processed.values) {
            val action = state.progressAction()
            ReadingSyncLog.append(applicationContext, ReadingSyncLog.Provider.STORYGRAPH, "SYNCING", state.title, state.author, action)
            val identifiers = absDao.readingSyncIdentifiers(state.localType, state.localId)
            when (val result = client.sync(state, identifiers)) {
                is StoryGraphResult.Success -> {
                    val latest = dao.get(state.localKey)
                    val newerAction = latest != null && latest.hasNewerActionThan(state)
                    val base = latest ?: state
                    dao.upsert(base.copy(
                        storyGraphBookId = result.bookId,
                        syncedStatus = state.desiredStatus,
                        syncedProgressPercent = state.desiredProgressPercent,
                        attemptCount = if (newerAction) base.attemptCount else 0,
                        lastError = if (newerAction) base.lastError else null,
                        authenticationRequired = false
                    ))
                    ReadingSyncLog.append(applicationContext, ReadingSyncLog.Provider.STORYGRAPH, "MARKED", state.title, state.author, action, "StoryGraph book: ${result.bookId}")
                }
                is StoryGraphResult.AuthenticationRequired -> {
                    dao.requireAuthentication(result.message)
                    ReadingSyncLog.append(applicationContext, ReadingSyncLog.Provider.STORYGRAPH, "FAILED", state.title, state.author, state.desiredStatus, "Reconnect required: ${result.message}")
                    return Result.success()
                }
                is StoryGraphResult.Retryable -> {
                    val latest = dao.get(state.localKey)
                    if (latest != null && latest.hasNewerActionThan(state)) {
                        dao.upsert(latest.copy(
                            storyGraphBookId = result.bookId ?: latest.storyGraphBookId,
                            syncedStatus = if (result.statusApplied) state.desiredStatus else latest.syncedStatus
                        ))
                        continue
                    }
                    val attempts = state.attemptCount + 1
                    val partiallyApplied = state.copy(
                        storyGraphBookId = result.bookId ?: state.storyGraphBookId,
                        syncedStatus = if (result.statusApplied) state.desiredStatus else state.syncedStatus
                    )
                    if (attempts >= MAX_SYNC_ATTEMPTS) {
                        val error = stoppedError(result.message)
                        dao.upsert(partiallyApplied.copy(attemptCount = attempts, lastError = error))
                        ReadingSyncLog.append(applicationContext, ReadingSyncLog.Provider.STORYGRAPH, "CANCELLED", state.title, state.author, action, error)
                    } else {
                        dao.upsert(partiallyApplied.copy(attemptCount = attempts, lastError = result.message))
                        ReadingSyncLog.append(applicationContext, ReadingSyncLog.Provider.STORYGRAPH, "FAILED", state.title, state.author, action, "Attempt $attempts of $MAX_SYNC_ATTEMPTS: ${result.message}")
                        return Result.retry()
                    }
                }
                is StoryGraphResult.PermanentFailure -> {
                    val latest = dao.get(state.localKey)
                    if (latest != null && latest.hasNewerActionThan(state)) continue
                    val error = stoppedError("Permanent failure: ${result.message}")
                    dao.upsert(state.copy(attemptCount = MAX_SYNC_ATTEMPTS, lastError = error))
                    ReadingSyncLog.append(applicationContext, ReadingSyncLog.Provider.STORYGRAPH, "CANCELLED", state.title, state.author, state.desiredStatus, error)
                }
            }
        }
        // A player event can arrive after the initial query while this worker is running.
        // Ask WorkManager for another pass instead of leaving that event stranded.
        val newPendingWork = dao.pending(MAX_SYNC_ATTEMPTS).any { latest ->
            val before = processed[latest.localKey]
            before == null || before.desiredStatus != latest.desiredStatus || before.desiredProgressPercent != latest.desiredProgressPercent || before.occurredAt != latest.occurredAt
        }
        if (newPendingWork) return Result.retry()
        return Result.success()
    }

    private fun stoppedError(reason: String?): String =
        "Stopped after $MAX_SYNC_ATTEMPTS attempts: ${reason?.removePrefix("Stopped after $MAX_SYNC_ATTEMPTS attempts: ") ?: "Unknown sync error"}"
}

private fun StoryGraphSyncState.progressAction(): String {
    val statusPending = desiredStatus != syncedStatus
    val progressPending = desiredStatus != StoryGraphStatus.READ.name && desiredProgressPercent != null && desiredProgressPercent != syncedProgressPercent
    return when {
        statusPending && progressPending -> "$desiredStatus + PROGRESS ${desiredProgressPercent}%"
        progressPending -> "PROGRESS ${desiredProgressPercent}%"
        else -> desiredStatus
    }
}

private fun StoryGraphSyncState.hasNewerActionThan(other: StoryGraphSyncState): Boolean =
    occurredAt != other.occurredAt || desiredStatus != other.desiredStatus || desiredProgressPercent != other.desiredProgressPercent

private fun com.krossreg.frostbooksplayer.core.db.AudioBookEntity.toAudioBook(files: List<com.krossreg.frostbooksplayer.core.db.AudioBookFileEntity>): AudioBook =
    AudioBook(name = name, author = author, audioBookId = audioBookId).also { it.isFinished = isFinished }
