package com.krossreg.frostbooksplayer.storygraph

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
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
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.db.AudiobookDao
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.StoryGraphSyncDao
import com.krossreg.frostbooksplayer.core.db.StoryGraphSyncState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.jsoup.Jsoup
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.util.concurrent.TimeUnit

enum class StoryGraphStatus(val wireValue: String) { READING("currently-reading"), READ("read") }

data class StoryGraphSearchResult(val id: String, val title: String, val author: String, val href: String)

internal object StoryGraphMatcher {
    fun best(candidates: List<StoryGraphSearchResult>, title: String, author: String): StoryGraphSearchResult? =
        candidates.maxByOrNull { score(it, title, author) }

    fun score(candidate: StoryGraphSearchResult, title: String, author: String): Int {
        val target = normalize("$title $author")
        val value = normalize("${candidate.title} ${candidate.author}")
        return when {
            value == target -> 1000
            value.contains(normalize(title)) -> 500 + normalize(author).split(" ").count { it.isNotBlank() && value.contains(it) }
            else -> normalize(title).split(" ").count { it.isNotBlank() && value.contains(it) }
        }
    }

    private fun normalize(value: String) = value.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
}

sealed interface StoryGraphResult {
    data class Success(val bookId: String) : StoryGraphResult
    data class AuthenticationRequired(val message: String) : StoryGraphResult
    data class Retryable(val message: String) : StoryGraphResult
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
        CookieManager.getInstance().apply { removeAllCookies(null); flush() }
    }
    fun cookieHeader(): String? = CookieManager.getInstance().getCookie(BASE_URL)
}

class StoryGraphClient(private val session: StoryGraphSession) {
    suspend fun sync(state: StoryGraphSyncState): StoryGraphResult {
        val cookie = session.cookieHeader() ?: return StoryGraphResult.AuthenticationRequired("Sign in to StoryGraph again")
        return try {
            val bookId = state.storyGraphBookId ?: findBestBook(state.title, state.author, cookie)
                ?: return StoryGraphResult.PermanentFailure("No StoryGraph match found")
            val page = request("/books/$bookId", cookie)
            if (isSignInPage(page.first, page.second)) return StoryGraphResult.AuthenticationRequired("StoryGraph session expired")
            val status = StoryGraphStatus.valueOf(state.desiredStatus)
            submitStatus(page.second, bookId, status, cookie)
            if (status == StoryGraphStatus.READ) submitFinishDate(bookId, state.finishedOnEpochDay ?: LocalDate.now().toEpochDay(), cookie)
            StoryGraphResult.Success(bookId)
        } catch (e: AuthenticationException) {
            StoryGraphResult.AuthenticationRequired("StoryGraph session expired")
        } catch (e: java.io.IOException) {
            StoryGraphResult.Retryable(e.message ?: "Network error")
        } catch (e: Exception) {
            StoryGraphResult.Retryable(e.message ?: "StoryGraph page changed")
        }
    }

    private fun findBestBook(title: String, author: String, cookie: String): String? {
        val query = URLEncoder.encode("$title $author", StandardCharsets.UTF_8.name())
        val (_, html) = request("/search?search_term=$query", cookie)
        val candidates = Jsoup.parse(html).select("#search-results-ul a[href*=/books/], a[href^=/books/]")
            .mapNotNull { link ->
                val href = link.attr("href")
                val id = Regex("/books/([0-9a-fA-F-]{36})").find(href)?.groupValues?.get(1) ?: return@mapNotNull null
                val text = link.text().trim()
                StoryGraphSearchResult(id, text, text, href)
            }.distinctBy { it.id }
        return StoryGraphMatcher.best(candidates, title, author)?.id
    }

    private fun submitStatus(html: String, bookId: String, status: StoryGraphStatus, cookie: String) {
        val doc = Jsoup.parse(html)
        val form = doc.select("form").firstOrNull { it.attr("action").contains("book_id=$bookId") && it.attr("action").contains("status=${status.wireValue}") }
            ?: throw IllegalStateException("StoryGraph status form not found")
        submitForm(form, cookie)
    }

    private fun submitFinishDate(bookId: String, epochDay: Long, cookie: String) {
        val (_, page) = request("/books/$bookId", cookie)
        val link = Jsoup.parse(page).select("a").firstOrNull { it.text().contains("Click to add a read date") || it.text().contains("Click to edit read date") }
            ?: return // Already read; a finish date is optional when StoryGraph does not expose the edit action.
        val (_, editPage) = request(link.attr("href"), cookie)
        val form = Jsoup.parse(editPage).select("form").firstOrNull { it.attr("action").startsWith("/read_instances/") }
            ?: throw IllegalStateException("StoryGraph finish-date form not found")
        val date = LocalDate.ofEpochDay(epochDay)
        form.select("[name=read_instance\\[day\\]]").`val`(date.dayOfMonth.toString())
        form.select("[name=read_instance\\[month\\]]").`val`(date.monthValue.toString())
        form.select("[name=read_instance\\[year\\]]").`val`(date.year.toString())
        submitForm(form, cookie)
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
}

class StoryGraphSyncCoordinator(
    private val context: Context,
    private val audiobookDao: AudiobookDao,
    private val ebookDao: EbookDao,
    private val syncDao: StoryGraphSyncDao
) {
    private val session = StoryGraphSession(context)
    fun isConnected() = session.enabled
    suspend fun latestError(): String? = syncDao.latestError()
    fun disconnect() { session.disconnect(); WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME) }
    suspend fun connected() { session.connect(); syncDao.clearAuthenticationRequirement(); enqueueCurrentBooks(); schedule() }
    fun retry() { if (session.enabled) schedule() }

    fun recordStarted(book: AudioBook) = record("audio:${book.audioBookId}", "audio", book.audioBookId, book.name, book.author, StoryGraphStatus.READING)
    fun recordFinished(book: AudioBook, finishedOn: LocalDate = LocalDate.now()) = record("audio:${book.audioBookId}", "audio", book.audioBookId, book.name, book.author, StoryGraphStatus.READ, finishedOn)
    fun recordStarted(book: EbookEntity) = record("ebook:${book.id}", "ebook", book.id.toLong(), book.name, book.author, StoryGraphStatus.READING)
    fun recordFinished(book: EbookEntity, finishedOn: LocalDate = LocalDate.now()) = record("ebook:${book.id}", "ebook", book.id.toLong(), book.name, book.author, StoryGraphStatus.READ, finishedOn)

    private fun record(key: String, type: String, id: Long, title: String, author: String, status: StoryGraphStatus, finishedOn: LocalDate? = null) {
        if (!session.enabled) return
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            val old = syncDao.get(key)
            // A reread transitions through READING. Clear a previous READ acknowledgement so
            // the subsequent completion creates another StoryGraph read instance.
            val syncedStatus = if (status == StoryGraphStatus.READ && old?.desiredStatus == StoryGraphStatus.READING.name) null else old?.syncedStatus
            syncDao.upsert(StoryGraphSyncState(key, type, id, title, author, old?.storyGraphBookId, status.name, syncedStatus, finishedOn?.toEpochDay(), System.currentTimeMillis(), old?.attemptCount ?: 0, null, false))
            schedule()
        }
    }

    private suspend fun enqueueCurrentBooks() {
        audiobookDao.getAllAudioBooksSync().filter { !it.book.isFinished && it.book.lastActivity > it.book.addedOn }.forEach { recordStarted(it.book.toAudioBook(it.bookFiles)) }
        ebookDao.getAllEbooks().first().filter { !it.isFinished && it.lastActivity > it.addedOn }.forEach { recordStarted(it) }
    }

    private fun schedule() {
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
        for (state in dao.pending()) {
            when (val result = client.sync(state)) {
                is StoryGraphResult.Success -> dao.upsert(state.copy(storyGraphBookId = result.bookId, syncedStatus = state.desiredStatus, attemptCount = 0, lastError = null, authenticationRequired = false))
                is StoryGraphResult.AuthenticationRequired -> { dao.requireAuthentication(result.message); return Result.success() }
                is StoryGraphResult.Retryable -> { dao.upsert(state.copy(attemptCount = state.attemptCount + 1, lastError = result.message)); return Result.retry() }
                is StoryGraphResult.PermanentFailure -> dao.upsert(state.copy(attemptCount = state.attemptCount + 1, lastError = result.message))
            }
        }
        return Result.success()
    }
}

private fun com.krossreg.frostbooksplayer.core.db.AudioBookEntity.toAudioBook(files: List<com.krossreg.frostbooksplayer.core.db.AudioBookFileEntity>): AudioBook =
    AudioBook(name = name, author = author, audioBookId = audioBookId).also { it.isFinished = isFinished }
