package com.krossreg.frostbooksplayer.goodreads

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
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
import com.krossreg.frostbooksplayer.core.db.GoodreadsSyncDao
import com.krossreg.frostbooksplayer.core.db.GoodreadsSyncState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.SupervisorJob
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val MAX_SYNC_ATTEMPTS = 5

enum class GoodreadsStatus(val shelf: String) { READING("currently-reading"), READ("read") }

data class GoodreadsSearchResult(
    val id: String,
    val title: String,
    val author: String,
    val href: String,
    val coverUrl: String? = null
)

/** Durable, user-visible diagnostics for an unofficial integration. No credentials or cookie values are recorded. */
object GoodreadsDebugLog {
    private const val PREFS = "goodreads_debug"
    private const val KEY = "entries"
    private const val MAX_CHARS = 14_000

    fun append(context: Context, message: String) = synchronized(this) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val entry = "$timestamp  $message"
        val joined = listOfNotNull(prefs.getString(KEY, null), entry).joinToString("\n")
        prefs.edit().putString(KEY, joined.takeLast(MAX_CHARS)).apply()
    }

    fun read(context: Context): String = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "No Goodreads activity recorded yet.").orEmpty()

    fun clear(context: Context) { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply() }
}

/** Book pages are the destination of an exact identifier match: /book/show/<id>[-slug]. */
internal fun bookIdFromBookShowUrl(url: String): String? =
    Regex("/book/show/(\\d+)").find(url)?.groupValues?.get(1)

/** Matching deliberately favours the work, not an arbitrary popular edition. */
internal object GoodreadsMatcher {
    fun best(candidates: List<GoodreadsSearchResult>, title: String, author: String): GoodreadsSearchResult? {
        var best: GoodreadsSearchResult? = null
        var bestScore = Int.MIN_VALUE
        candidates.forEach { candidate ->
            val candidateScore = score(candidate, title, author)
            if (candidateScore > bestScore || candidateScore == bestScore && !candidate.coverUrl.isNullOrBlank() && best?.coverUrl.isNullOrBlank()) {
                best = candidate
                bestScore = candidateScore
            }
        }
        return best
    }

    fun score(candidate: GoodreadsSearchResult, title: String, author: String): Int {
        val localForms = titleForms(title)
        val remoteForms = titleForms(candidate.title)
        // Search cards can include a separate cover-image link with no title. Never let
        // that incomplete card prevent valid later results from being ranked.
        if (localForms.isEmpty() || remoteForms.isEmpty()) return Int.MIN_VALUE
        var titleScore = Int.MIN_VALUE
        for (local in localForms) for (remote in remoteForms) {
            titleScore = maxOf(titleScore, similarity(local, remote))
        }
        val volume = volumeScore(title, candidate.title)
        if (volume < 0) return volume
        return titleScore + authorScore(author, candidate.author) + volume
    }

    private fun titleForms(value: String): Set<String> = buildSet {
        val noSeries = value.replace(Regex("\\s*\\([^)]*(?:#\\d+|series|saga|trilogy|book|volume)[^)]*\\)\\s*$", RegexOption.IGNORE_CASE), "")
        add(compact(noSeries))
        noSeries.split(Regex("\\s*[:—–-]\\s+")).firstOrNull()?.let { add(compact(it)) }
    }.filter { it.isNotBlank() }.toSet()

    private fun similarity(left: String, right: String): Int = when {
        left == right -> 1_000
        left.startsWith(right) || right.startsWith(left) -> 800 + 200 * minOf(left.length, right.length) / maxOf(left.length, right.length)
        else -> editSimilarity(left, right)
    }

    private fun authorScore(local: String, remote: String): Int {
        val left = authorForms(local)
        val right = authorForms(remote)
        if (left.isEmpty() || right.isEmpty()) return 0
        return when {
            left.intersect(right).isNotEmpty() -> 180
            left.any { a -> right.any { b -> a.contains(b) || b.contains(a) } } -> 110
            else -> 0
        }
    }

    private fun authorForms(value: String): Set<String> = buildSet {
        add(compact(value))
        val parts = value.split(",").map { it.trim() }.filter { it.isNotBlank() }
        if (parts.size == 2 && parts[0].none { it.isWhitespace() }) add(compact("${parts[1]} ${parts[0]}"))
    }.filter { it.isNotBlank() }.toSet()

    private fun volumeScore(local: String, remote: String): Int {
        val localNumbers = Regex("\\b\\d{1,3}\\b").findAll(local).map { it.value }.toSet()
        if (localNumbers.isEmpty()) return 0
        val remoteNumbers = Regex("\\b\\d{1,3}\\b").findAll(remote).map { it.value }.toSet()
        return when { remoteNumbers.isEmpty() -> 0; localNumbers.intersect(remoteNumbers).isNotEmpty() -> 120; else -> -1_000 }
    }

    private fun editSimilarity(left: String, right: String): Int {
        if (left.isBlank() || right.isBlank()) return 0
        var old = IntArray(right.length + 1) { it }
        for (i in left.indices) {
            val current = IntArray(right.length + 1); current[0] = i + 1
            for (j in right.indices) current[j + 1] = minOf(current[j] + 1, old[j + 1] + 1, old[j] + if (left[i] == right[j]) 0 else 1)
            old = current
        }
        return (1_000 * (maxOf(left.length, right.length) - old.last()) / maxOf(left.length, right.length)).coerceAtLeast(0)
    }

    private fun compact(value: String) = value.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "")
}

internal object GoodreadsSearchResultParser {
    fun parse(html: String): List<GoodreadsSearchResult> = Jsoup.parse(html)
        .select("a[href*=\"book/show/\"]")
        .mapNotNull { link ->
            val href = link.attr("href")
            val id = Regex("(?:/en)?/book/show/(\\d+)").find(href)?.groupValues?.get(1) ?: return@mapNotNull null
            val container = container(link)
            val title = link.selectFirst("span, h1, h2, h3, [itemprop=name]")?.text()?.trim().orEmpty()
                .ifBlank { link.text().trim() }
                .ifBlank { container.selectFirst(".bookTitle, [data-testid*=book-title], [itemprop=name], h1, h2, h3")?.text()?.trim().orEmpty() }
            if (title.isBlank()) return@mapNotNull null
            val author = container.selectFirst("a.authorName, .authorName, [itemprop=author]")?.text()?.trim().orEmpty()
            val image = container.selectFirst("img[src], img[data-src]")
            val cover = image?.attr("src")?.ifBlank { image.attr("data-src") }?.takeUnless { it.isBlank() || it.contains("nophoto") || it.contains("nocover") }
            GoodreadsSearchResult(id, title, author, href, cover)
        }.distinctBy { it.id }

    private fun container(link: Element): Element {
        var current = link
        repeat(6) {
            current = current.parent() ?: return current
            if (current.select("a[href*=/book/show/]").size == 1 && current.select("a.authorName, img").isNotEmpty()) return current
        }
        return link
    }
}

/** Finds and updates Goodreads' review completion-date controls across old and new form layouts. */
internal object GoodreadsReadDateForm {
    fun find(document: org.jsoup.nodes.Document): Element? {
        val forms = document.select("form")
        return forms.firstOrNull { completionFields(it).isNotEmpty() }
            ?: forms.firstOrNull {
                val identity = "${it.id()} ${it.className()} ${it.attr("action")}".lowercase()
                identity.contains("reviewform") || identity.contains("editreview") ||
                    identity.contains("/review/update")
            }
    }

    fun apply(form: Element, date: LocalDate): Boolean {
        val fields = completionFields(form)
        if (fields.isEmpty()) {
            // Goodreads removed the visible read-date controls from the current
            // /review/edit page, but the authenticated Rails update action remains.
            // Supply the same multi-parameter date values used by the former form.
            if (!form.attr("action").contains("/review/update/")) return false
            appendHidden(form, "review[read_at(1i)]", date.year.toString())
            appendHidden(form, "review[read_at(2i)]", date.monthValue.toString())
            appendHidden(form, "review[read_at(3i)]", date.dayOfMonth.toString())
            return true
        }

        var directDateWasSet = false
        var yearWasSet = false
        var monthWasSet = false
        var dayWasSet = false
        fields.forEach { field ->
            val component = dateComponent(field)
            when (component) {
                DateComponent.YEAR -> { setOptionOrValue(field, date.year.toString()); yearWasSet = true }
                DateComponent.MONTH -> { setOptionOrValue(field, date.monthValue.toString()); monthWasSet = true }
                DateComponent.DAY -> { setOptionOrValue(field, date.dayOfMonth.toString()); dayWasSet = true }
                null -> if (field.tagName() == "input" && field.attr("type").lowercase() !in setOf("hidden", "submit", "button")) {
                    val value = if (field.attr("type").equals("date", ignoreCase = true)) date.toString()
                    else "%02d/%02d/%04d".format(Locale.US, date.monthValue, date.dayOfMonth, date.year)
                    field.`val`(value)
                    directDateWasSet = true
                }
            }
        }
        return directDateWasSet || yearWasSet && monthWasSet && dayWasSet
    }

    fun diagnostic(document: org.jsoup.nodes.Document): String = document.select("form").mapIndexed { index, form ->
        val action = form.attr("action").substringBefore('?').ifBlank { "none" }.take(80)
        val fields = form.select("input[name], select[name], textarea[name]")
            .map { it.attr("name") }
            .filterNot { it.contains("token", ignoreCase = true) }
            .take(18)
            .joinToString(",")
        "form$index(action=$action fields=$fields)"
    }.joinToString("; ").take(900)

    private fun completionFields(form: Element): List<Element> = form
        .select("input[name], select[name], textarea[name], input[id], select[id], textarea[id]")
        .filter(::isCompletionField)

    private fun isCompletionField(field: Element): Boolean {
        val semantic = semantic(field)
        if (START_MARKERS.any(semantic::contains)) return false
        return COMPLETION_MARKERS.any(semantic::contains) ||
            Regex("(?:date.*(?:read|finish|complete)|(?:read|finish|complete).*date|end.*date)").containsMatchIn(semantic)
    }

    private fun dateComponent(field: Element): DateComponent? {
        val name = field.attr("name").lowercase()
        Regex("\\(([123])i\\)").find(name)?.groupValues?.get(1)?.let {
            return when (it) { "1" -> DateComponent.YEAR; "2" -> DateComponent.MONTH; else -> DateComponent.DAY }
        }
        val semantic = semantic(field)
        return when {
            Regex("(?:^|[^a-z])year(?:[^a-z]|$)").containsMatchIn(semantic) -> DateComponent.YEAR
            Regex("(?:^|[^a-z])month(?:[^a-z]|$)").containsMatchIn(semantic) -> DateComponent.MONTH
            Regex("(?:^|[^a-z])day(?:[^a-z]|$)").containsMatchIn(semantic) -> DateComponent.DAY
            else -> null
        }
    }

    private fun semantic(field: Element): String {
        val id = field.id()
        val label = if (id.isBlank()) "" else field.ownerDocument()?.selectFirst("label[for=\"${id.cssQuoted()}\"]")?.text().orEmpty()
        return listOf(field.attr("name"), id, field.attr("aria-label"), field.attr("placeholder"), label)
            .joinToString(" ").lowercase().replace(Regex("[_\\-\\[\\]]+"), " ")
    }

    private fun setOptionOrValue(field: Element, value: String) {
        if (field.tagName() != "select") {
            field.`val`(value)
            return
        }
        val numeric = value.toIntOrNull()
        val option = field.select("option").firstOrNull {
            it.attr("value") == value || it.text().trim() == value ||
                numeric != null && (it.attr("value").toIntOrNull() == numeric || it.text().trim().toIntOrNull() == numeric)
        }
        field.`val`(option?.attr("value") ?: value)
    }

    private fun appendHidden(form: Element, name: String, value: String) {
        form.appendElement("input").attr("type", "hidden").attr("name", name).attr("value", value)
    }

    private fun String.cssQuoted(): String = replace("\\", "\\\\").replace("\"", "\\\"")

    private enum class DateComponent { YEAR, MONTH, DAY }
    private val COMPLETION_MARKERS = listOf("read at", "date read", "read date", "date finished", "finished at", "finish date", "completed at", "completion date", "end date")
    private val START_MARKERS = listOf("started at", "date started", "start date")
}

sealed interface GoodreadsResult {
    data class Success(val bookId: String) : GoodreadsResult
    data class AuthenticationRequired(val message: String) : GoodreadsResult
    data class Retryable(val message: String, val bookId: String? = null, val statusApplied: Boolean = false) : GoodreadsResult
    data class PermanentFailure(val message: String) : GoodreadsResult
}

/** The sign-in WebView owns its private browser session; FrostBooks never receives credentials. */
class GoodreadsSession(private val context: Context) {
    companion object { const val BASE_URL = "https://www.goodreads.com" }
    private val prefs: SharedPreferences = context.getSharedPreferences(context.getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
    val enabled: Boolean get() = prefs.getBoolean("goodreads_enabled", false)
    fun connect() { prefs.edit { putBoolean("goodreads_enabled", true) } }
    fun disconnect() { prefs.edit { putBoolean("goodreads_enabled", false) }; clearHostCookies() }
    fun cookieHeader(): String? = CookieManager.getInstance().getCookie(BASE_URL)
    internal fun webContext(): Context = context.applicationContext
    internal fun debug(message: String) { GoodreadsDebugLog.append(context, message) }

    private fun clearHostCookies() {
        val manager = CookieManager.getInstance()
        manager.getCookie(BASE_URL)?.split(";")?.mapNotNull { it.substringBefore("=").trim().takeIf(String::isNotBlank) }?.forEach { name ->
            manager.setCookie(BASE_URL, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/")
        }
        manager.flush()
    }
}

class GoodreadsClient(private val session: GoodreadsSession) {
    suspend fun sync(state: GoodreadsSyncState, identifiers: BookIdentifiers? = null): GoodreadsResult {
        Log.i(TAG, "sync start key=${state.localKey} desired=${state.desiredStatus} cachedBook=${state.goodreadsBookId}")
        session.debug("Client sync start: key=${state.localKey}, desired=${state.desiredStatus}, finishedOn=${state.finishedOnEpochDay}, cachedBook=${state.goodreadsBookId}")
        val cookie = session.cookieHeader() ?: return GoodreadsResult.AuthenticationRequired("Sign in to Goodreads again")
        return try {
            val bookId = state.goodreadsBookId
                ?: identifiers?.let { findByIdentifier(it, cookie) }
                ?: findBestBook(state.title, state.author, cookie)
                ?: return GoodreadsResult.PermanentFailure("No Goodreads match found")
            val status = GoodreadsStatus.valueOf(state.desiredStatus)
            val statusPending = state.desiredStatus != state.syncedStatus
            val resumeDateOnly = status == GoodreadsStatus.READ && state.lastError?.contains(READ_DATE_ERROR_PREFIX) == true
            if (resumeDateOnly) {
                Log.i(TAG, "resume read-date only key=${state.localKey} book=$bookId")
                session.debug("Client resume date-only: key=${state.localKey}, book=$bookId")
            } else if (statusPending) {
                submitShelf(bookId, status)
            }
            if (status == GoodreadsStatus.READ && (statusPending || resumeDateOnly)) {
                try { submitReadDate(bookId, state.finishedOnEpochDay ?: LocalDate.now().toEpochDay(), cookie) }
                catch (e: AuthenticationException) { throw e }
                catch (e: Exception) {
                    val diagnostic = exceptionDiagnostic(e)
                    session.debug("Read-date update failed: book=$bookId, $diagnostic")
                    return GoodreadsResult.Retryable("$READ_DATE_ERROR_PREFIX: $diagnostic", bookId, statusApplied = statusPending)
                }
            }
            val progress = state.desiredProgressPercent
            if (status != GoodreadsStatus.READ && progress != null && progress != state.syncedProgressPercent) {
                try {
                    submitProgress(bookId, progress)
                } catch (e: AuthenticationException) {
                    throw e
                } catch (e: Exception) {
                    val diagnostic = exceptionDiagnostic(e)
                    return GoodreadsResult.Retryable(
                        "Goodreads progress was not updated: $diagnostic",
                        bookId,
                        statusApplied = statusPending
                    )
                }
            }
            Log.i(TAG, "sync success key=${state.localKey} book=$bookId status=${status.shelf}")
            session.debug("Client sync success: key=${state.localKey}, book=$bookId, shelf=${status.shelf}")
            GoodreadsResult.Success(bookId)
        } catch (e: AuthenticationException) { session.debug("Client auth required: key=${state.localKey}"); GoodreadsResult.AuthenticationRequired("Goodreads session expired") }
        catch (e: TimeoutCancellationException) { session.debug("Client timeout: key=${state.localKey}"); GoodreadsResult.Retryable("Goodreads browser request timed out") }
        catch (e: CancellationException) { session.debug("Client cancelled: key=${state.localKey}"); Log.d(TAG, "sync cancelled key=${state.localKey}"); throw e }
        catch (e: java.io.IOException) { session.debug("Client network error: key=${state.localKey}, ${e.message}"); GoodreadsResult.Retryable(e.message ?: "Network error") }
        catch (e: Exception) {
            val diagnostic = exceptionDiagnostic(e)
            Log.e(TAG, "sync failed key=${state.localKey}: $diagnostic", e)
            session.debug("Client exception: key=${state.localKey}, $diagnostic")
            GoodreadsResult.Retryable(diagnostic)
        }
    }

    /**
     * Identifier search for Audiobookshelf-linked books: Goodreads redirects a known
     * ISBN/ASIN straight to the edition's book page, which is an exact match. When a
     * results list comes back instead, Goodreads fuzzy-interpreted the code, so the
     * hit is not trusted and the caller falls back to ranked title matching. ASIN goes
     * first because Audible codes resolve to the audio edition this app is playing.
     */
    private suspend fun findByIdentifier(identifiers: BookIdentifiers, cookie: String): String? {
        identifiers.searchValues(asinFirst = true).forEach { value ->
            Log.i(TAG, "identifier search value=$value")
            session.debug("Identifier search: $value")
            val (finalUrl, _) = request("/search?q=${encode(value)}&search_type=books", cookie)
            bookIdFromBookShowUrl(finalUrl)?.let { bookId ->
                Log.i(TAG, "identifier match value=$value book=$bookId")
                session.debug("Identifier match: $value -> book $bookId")
                return bookId
            }
            session.debug("Identifier search stayed on a results page: $value")
        }
        return null
    }

    private suspend fun findBestBook(title: String, author: String, cookie: String): String? {
        val baseTitle = title.split(Regex("\\s*[:—–-]\\s+")).firstOrNull()?.trim().orEmpty()
        val queries = linkedSetOf(baseTitle, title.trim(), "$baseTitle ${author.trim()}").filter { it.isNotBlank() }
        val candidates = mutableListOf<GoodreadsSearchResult>()
        queries.forEachIndexed { index, query ->
            if (index > 0) delay(250)
            Log.i(TAG, "search query=${query.take(160)}")
            session.debug("Search request: ${query.take(180)}")
            val (_, html) = request("/search?q=${encode(query)}&search_type=books", cookie)
            val parsed = GoodreadsSearchResultParser.parse(html)
            Log.i(TAG, "search parsed=${parsed.size} htmlChars=${html.length}")
            session.debug("Search response: parsed=${parsed.size}, htmlChars=${html.length}")
            candidates += parsed
        }
        val uniqueCandidates = candidates.groupBy { it.id }.values.map { matches -> matches.maxBy { !it.coverUrl.isNullOrBlank() } }
        uniqueCandidates.forEach { candidate ->
            val candidateScore = GoodreadsMatcher.score(candidate, title, author)
            Log.i(TAG, "candidate id=${candidate.id} title=${candidate.title.take(160)} author=${candidate.author.take(100)} cover=${!candidate.coverUrl.isNullOrBlank()} score=$candidateScore")
            session.debug("Candidate: id=${candidate.id}, title=${candidate.title.take(180)}, author=${candidate.author.take(120)}, cover=${!candidate.coverUrl.isNullOrBlank()}, score=$candidateScore")
        }
        val best = GoodreadsMatcher.best(uniqueCandidates, title, author)
        Log.i(TAG, "Goodreads found ${uniqueCandidates.size} candidates and matched '$title' to '${best?.title}' id=${best?.id}")
        session.debug("Match result: candidates=${uniqueCandidates.size}, selected=${best?.id ?: "none"}, title=${best?.title ?: "none"}")
        return best?.id
    }

    private suspend fun submitShelf(bookId: String, status: GoodreadsStatus) {
        val label = when (status) {
            GoodreadsStatus.READING -> "Currently Reading"
            GoodreadsStatus.READ -> "Read"
        }
        Log.i(TAG, "submit shelf using Goodreads browser UI status=${status.shelf} book=$bookId")
        session.debug("Shelf UI start: book=$bookId, target=$label")
        GoodreadsWebTransport(session).setShelf(bookId, label)
        session.debug("Shelf UI verified: book=$bookId, target=$label")
    }

    private suspend fun submitProgress(bookId: String, percent: Int) {
        Log.i(TAG, "submit progress using Goodreads browser UI book=$bookId percent=$percent")
        session.debug("Progress UI start: book=$bookId, percent=$percent")
        GoodreadsWebTransport(session).setProgress(bookId, percent)
        session.debug("Progress UI verified: book=$bookId, percent=$percent")
    }

    private suspend fun submitReadDate(bookId: String, epochDay: Long, cookie: String): Boolean {
        session.debug("Read-date editor start: book=$bookId, date=${LocalDate.ofEpochDay(epochDay)}")
        val (_, page) = request("/book/show/$bookId", cookie)
        val editLink = Jsoup.parse(page).select("a[href*=/review/edit/]").firstOrNull() ?: run {
            Log.d(TAG, "read-date editor not found book=$bookId")
            throw java.io.IOException("Goodreads did not expose the read-date editor")
        }
        val (_, editPage) = request(editLink.attr("href"), cookie)
        val document = Jsoup.parse(editPage)
        val form = GoodreadsReadDateForm.find(document) ?: run {
            Log.d(TAG, "read-date form not found book=$bookId")
            Log.w(TAG, "read-date forms book=$bookId ${GoodreadsReadDateForm.diagnostic(document)}")
            throw java.io.IOException("Goodreads read-date form was not found")
        }
        val date = LocalDate.ofEpochDay(epochDay)
        if (!GoodreadsReadDateForm.apply(form, date)) {
            Log.d(TAG, "read-date input not found book=$bookId")
            Log.w(TAG, "read-date inputs book=$bookId ${GoodreadsReadDateForm.diagnostic(document)}")
            throw java.io.IOException("Goodreads read-date input was not found")
        }
        submitForm(form, cookie)
        Log.d(TAG, "read-date submitted book=$bookId date=$date")
        session.debug("Read-date submitted through legacy editor: book=$bookId, date=$date")
        return true
    }

    private suspend fun submitForm(form: Element, cookie: String) {
        val body = form.select("input[name], select[name], textarea[name]")
            .filter { field ->
                val type = field.attr("type").lowercase()
                type !in setOf("submit", "button", "image", "file") &&
                    (type !in setOf("checkbox", "radio") || field.hasAttr("checked"))
            }
            .associate { it.attr("name") to it.`val`() }
            .toMutableMap()
        Log.d(TAG, "submit form action=${form.attr("action").substringBefore('?')} fields=${body.keys.filterNot { it.contains("token", true) }}")
        request(form.attr("action"), cookie, "POST", body)
    }

    private suspend fun request(path: String, @Suppress("UNUSED_PARAMETER") cookie: String, method: String = "GET", body: Map<String, String> = emptyMap()): Pair<String, String> {
        val url = if (path.startsWith("http")) path else GoodreadsSession.BASE_URL + path
        val (finalUrl, html) = GoodreadsWebTransport(session).request(url, method, body)
        Log.i(TAG, "request complete method=$method url=${url.substringBefore('?')} final=${finalUrl.substringBefore('?')} htmlChars=${html.length}")
        session.debug("Request complete: $method ${url.substringBefore('?')} -> ${finalUrl.substringBefore('?')}, htmlChars=${html.length}")
        if (finalUrl.contains("sign_in") || html.contains("user_session[email]") || html.contains("user[password]")) throw AuthenticationException()
        return finalUrl to html
    }

    private fun encode(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8.name())
    private fun exceptionDiagnostic(error: Exception): String {
        val detail = error.message?.trim()?.replace(Regex("\\s+"), " ")?.take(220)
        return "${error.javaClass.simpleName}${detail?.let { ": $it" } ?: " (no detail)"}"
    }
    private class AuthenticationException : Exception()
    private companion object {
        const val TAG = "GoodreadsClient"
        const val READ_DATE_ERROR_PREFIX = "Goodreads read date was not updated"
    }
}

/**
 * Goodreads serves an AWS WAF JavaScript challenge to raw HTTP clients. Requests
 * therefore run in a short-lived, off-screen WebView that shares the login session
 * and can complete that challenge before FrostBooks parses the resulting HTML.
 */
private class GoodreadsWebTransport(private val session: GoodreadsSession) {
    /**
     * Goodreads' modern shelf mutation lives behind its React dialog. The legacy
     * /shelf/add_to_shelf endpoint can return HTML without changing anything, so use
     * the same browser control and aria-label verification as the live website.
     */
    suspend fun setShelf(bookId: String, targetLabel: String) =
        withTimeout(REQUEST_TIMEOUT_MS) { withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val webView = createWebView()
                val handler = Handler(Looper.getMainLooper())
                var completed = false

                fun complete(error: Throwable? = null) {
                    if (completed) return
                    completed = true
                    handler.removeCallbacksAndMessages(null)
                    webView.stopLoading()
                    webView.destroy()
                    if (!continuation.isActive) return
                    if (error == null) continuation.resume(Unit) else continuation.resumeWithException(error)
                }

                fun evaluate(script: String, callback: (String) -> Unit) {
                    if (!completed) webView.evaluateJavascript(script) { raw ->
                        callback(runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull().orEmpty())
                    }
                }

                fun retry(delayMs: Long, action: () -> Unit) = handler.postDelayed({ if (!completed) action() }, delayMs)

                lateinit var openShelfDialog: (Int) -> Unit
                lateinit var chooseShelf: (Int) -> Unit
                lateinit var verifyShelf: (Int) -> Unit

                verifyShelf = { attempt ->
                    evaluate("""
                        (() => document.querySelector('button[aria-label*="Tap to edit shelf"]')?.getAttribute('aria-label') || '')()
                    """.trimIndent()) { ariaLabel ->
                        if (ariaLabel.contains("Shelved as '$targetLabel'")) {
                            session.debug("Shelf UI confirmation: $ariaLabel")
                            complete()
                        } else if (attempt >= VERIFY_ATTEMPTS) {
                            complete(java.io.IOException("Goodreads shelf was not verified; last button label: ${ariaLabel.ifBlank { "missing" }}"))
                        } else retry(VERIFY_DELAY_MS) { verifyShelf(attempt + 1) }
                    }
                }

                chooseShelf = { attempt ->
                    evaluate("""
                        (() => {
                          const target = '${targetLabel.jsQuoted()}'.trim().toLowerCase();
                          const dialog = document.querySelector('[role="dialog"], dialog, .ReactModal__Content');
                          const root = dialog || document;
                          const controls = [...root.querySelectorAll('button, [role="button"], [role="menuitem"], [role="option"], label')];
                          const labelFor = (control) => [
                            control.getAttribute('aria-label'),
                            control.getAttribute('title'),
                            control.innerText,
                            control.textContent
                          ].filter(Boolean).join(' ').replace(/\\s+/g, ' ').trim();
                          const hasExactLabel = (control) => [
                            control.getAttribute('aria-label'),
                            control.getAttribute('title'),
                            control.innerText,
                            control.textContent
                          ].some(value => (value || '').replace(/\\s+/g, ' ').trim().toLowerCase() === target);
                          // Goodreads has used both aria-label="Read" and a button whose
                          // visible child text is simply "Read". Prefer an exact accessible
                          // label, then an exact visible label within the open shelf dialog.
                          const option = controls.find(control =>
                            (control.getAttribute('aria-label') || '').trim().toLowerCase() === target
                          ) || controls.find(hasExactLabel);
                          if (!option) {
                            const available = controls.map(labelFor).filter(Boolean).slice(0, 16).join(' | ');
                            return available ? 'missing:' + available : 'missing';
                          }
                          option.click();
                          return 'clicked:' + labelFor(option);
                        })()
                    """.trimIndent()) { result ->
                        when {
                            result.startsWith("clicked:") -> {
                                val selected = result.removePrefix("clicked:")
                                Log.i(TRANSPORT_TAG, "shelf dialog selected target=$targetLabel control=$selected")
                                session.debug("Shelf UI option clicked: target=$targetLabel, control=$selected")
                                retry(VERIFY_DELAY_MS) { verifyShelf(0) }
                            }
                            else -> if (attempt >= DIALOG_ATTEMPTS) {
                                val available = result.removePrefix("missing:").ifBlank { "none" }
                                Log.w(TRANSPORT_TAG, "shelf dialog missing target=$targetLabel available=$available")
                                session.debug("Shelf UI option missing: target=$targetLabel, available=$available")
                                complete(java.io.IOException("Goodreads shelf option '$targetLabel' was not found in the dialog"))
                            } else retry(DIALOG_DELAY_MS) { chooseShelf(attempt + 1) }
                        }
                    }
                }

                openShelfDialog = { attempt ->
                    evaluate("""
                        (() => {
                          const button = document.querySelector('button[aria-label*="Tap to edit shelf"], button.Button--wtr');
                          if (!button) return 'missing';
                          const label = button.getAttribute('aria-label') || '';
                          button.click();
                          return label.includes('Tap to edit shelf') ? 'opened' : 'added-want-to-read';
                        })()
                    """.trimIndent()) { result ->
                        when (result) {
                            "opened" -> retry(DIALOG_DELAY_MS) { chooseShelf(0) }
                            "added-want-to-read" -> {
                                session.debug("Shelf UI added Want to Read before selecting $targetLabel")
                                retry(DIALOG_DELAY_MS) { openShelfDialog(attempt + 1) }
                            }
                            else -> if (attempt >= BUTTON_ATTEMPTS) {
                                complete(java.io.IOException("Goodreads shelf button was not found on book $bookId"))
                            } else retry(DIALOG_DELAY_MS) { openShelfDialog(attempt + 1) }
                        }
                    }
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        super.onPageFinished(view, url)
                        retry(PAGE_SETTLE_DELAY_MS) { openShelfDialog(0) }
                    }
                }
                continuation.invokeOnCancellation {
                    handler.post { if (!completed) { completed = true; handler.removeCallbacksAndMessages(null); webView.stopLoading(); webView.destroy() } }
                }
                session.debug("Shelf UI load: book=$bookId")
                webView.loadUrl("${GoodreadsSession.BASE_URL}/book/show/$bookId")
            }
        } }

    suspend fun setProgress(bookId: String, percent: Int) =
        withTimeout(REQUEST_TIMEOUT_MS) { withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val webView = createWebView()
                val handler = Handler(Looper.getMainLooper())
                var completed = false
                var mutationSubmitted = false

                fun complete(error: Throwable? = null) {
                    if (completed) return
                    completed = true
                    handler.removeCallbacksAndMessages(null)
                    webView.stopLoading()
                    webView.destroy()
                    if (!continuation.isActive) return
                    if (error == null) continuation.resume(Unit) else continuation.resumeWithException(error)
                }

                fun evaluate(script: String, callback: (String) -> Unit) {
                    if (!completed) webView.evaluateJavascript(script) { raw ->
                        callback(runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull().orEmpty())
                    }
                }

                fun retry(delayMs: Long, action: () -> Unit) = handler.postDelayed({ if (!completed) action() }, delayMs)
                lateinit var updateProgress: (Int) -> Unit
                lateinit var verifyProgress: (Int) -> Unit

                verifyProgress = { attempt ->
                    evaluate("""
                        (() => {
                          const expected = '$percent%';
                          const text = (document.body?.innerText || '').replace(/\s+/g, ' ');
                          const dialog = document.querySelector('[role="dialog"], dialog[open], .ReactModal__Content');
                          if (text.includes(expected)) return 'verified:' + expected;
                          if (!dialog) return 'closed';
                          return 'waiting';
                        })()
                    """.trimIndent()) { result ->
                        if (result == "closed" || result.startsWith("verified:")) {
                            Log.i(TRANSPORT_TAG, "progress verified book=$bookId percent=$percent result=$result")
                            complete()
                        } else if (attempt >= VERIFY_ATTEMPTS) {
                            complete(java.io.IOException("Goodreads progress was not verified"))
                        } else retry(VERIFY_DELAY_MS) { verifyProgress(attempt + 1) }
                    }
                }

                updateProgress = { attempt ->
                    evaluate("""
                        (async () => {
                          const visible = element => !!(element && (element.offsetWidth || element.offsetHeight || element.getClientRects().length));
                          const label = element => [element?.getAttribute?.('aria-label'), element?.getAttribute?.('title'), element?.innerText, element?.textContent]
                            .filter(Boolean).join(' ').replace(/\s+/g, ' ').trim();
                          const controls = [...document.querySelectorAll('button, a, [role="button"]')];
                          const opener = controls.find(element => /^(update|track) progress$/i.test(label(element))) ||
                            controls.find(element => /update progress/i.test(label(element)));
                          const progressInputs = () => [...document.querySelectorAll('input')].filter(input => {
                            const semantic = [input.name, input.id, input.getAttribute('aria-label'), input.placeholder].filter(Boolean).join(' ').toLowerCase();
                            return visible(input) && (semantic.includes('percent') || semantic.includes('progress_number') || semantic.includes('progress number'));
                          });
                          if (progressInputs().length === 0 && opener && ${attempt} < 4) {
                            opener.click();
                            return 'opened:' + label(opener);
                          }
                          const input = progressInputs()[0];
                          if (input) {
                            const nativeSetter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')?.set;
                            if (nativeSetter) nativeSetter.call(input, '$percent'); else input.value = '$percent';
                            input.dispatchEvent(new Event('input', { bubbles: true }));
                            input.dispatchEvent(new Event('change', { bubbles: true }));
                            const typeControl = document.querySelector('select[name*="progress_type"], input[name*="progress_type"]');
                            if (typeControl) {
                              typeControl.value = 'percentage';
                              typeControl.dispatchEvent(new Event('change', { bubbles: true }));
                            }
                            const root = input.closest('[role="dialog"], dialog, form, .ReactModal__Content') || document;
                            const submit = [...root.querySelectorAll('button, input[type="submit"]')].find(element => /^(save|update|post|update progress)$/i.test(label(element)));
                            if (!submit) return 'missing-submit';
                            submit.click();
                            return 'submitted:' + label(submit);
                          }
                          if (${attempt} >= 4) {
                            const token = document.querySelector('meta[name="csrf-token"]')?.content;
                            if (!token) return 'missing';
                            const body = new URLSearchParams();
                            body.set('user_status[book_id]', '$bookId');
                            body.set('user_status[percent]', '$percent');
                            body.set('user_status[page]', '');
                            body.set('user_status[body]', '');
                            const response = await fetch('/user_status', {
                              method: 'POST', credentials: 'same-origin',
                              headers: {'Content-Type':'application/x-www-form-urlencoded;charset=UTF-8','X-CSRF-Token':token,'X-Requested-With':'XMLHttpRequest'},
                              body: body.toString()
                            });
                            return response.ok ? 'submitted:legacy-user-status' : 'http:' + response.status;
                          }
                          return opener ? 'waiting-input' : 'missing';
                        })()
                    """.trimIndent()) { result ->
                        when {
                            result.startsWith("submitted:") -> {
                                mutationSubmitted = true
                                retry(VERIFY_DELAY_MS) { verifyProgress(0) }
                            }
                            attempt >= DIALOG_ATTEMPTS -> complete(java.io.IOException("Goodreads update-progress control was not found ($result)"))
                            else -> retry(DIALOG_DELAY_MS) { updateProgress(attempt + 1) }
                        }
                    }
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        super.onPageFinished(view, url)
                        if (!mutationSubmitted) retry(PAGE_SETTLE_DELAY_MS) { updateProgress(0) }
                    }
                }
                continuation.invokeOnCancellation {
                    handler.post { if (!completed) { completed = true; handler.removeCallbacksAndMessages(null); webView.stopLoading(); webView.destroy() } }
                }
                webView.loadUrl("${GoodreadsSession.BASE_URL}/book/show/$bookId")
            }
        } }

    suspend fun request(url: String, method: String, body: Map<String, String>): Pair<String, String> =
        withTimeout(REQUEST_TIMEOUT_MS) { withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                val webView = createWebView()
                var completed = false
                var captureInFlight = false
                var challengeAttempts = 0
                val handler = Handler(Looper.getMainLooper())

                fun complete(result: Result<Pair<String, String>>) {
                    if (completed) return
                    completed = true
                    handler.removeCallbacksAndMessages(null)
                    webView.stopLoading()
                    webView.destroy()
                    result.onFailure {
                        Log.w(TRANSPORT_TAG, "web request failed url=${url.substringBefore('?')}", it)
                        session.debug("Web request failed: ${url.substringBefore('?')}, ${it.javaClass.simpleName}: ${it.message}")
                    }
                    if (continuation.isActive) result.fold(continuation::resume, continuation::resumeWithException)
                }

                fun capturePage() {
                    if (completed || captureInFlight) return
                    captureInFlight = true
                    webView.evaluateJavascript("document.documentElement.outerHTML") { rawHtml ->
                        if (completed) return@evaluateJavascript
                        captureInFlight = false
                        val html = runCatching { JSONTokener(rawHtml).nextValue() as String }.getOrDefault("")
                        if (isWafChallenge(html) && challengeAttempts++ < MAX_WAF_RETRIES) {
                            Log.d(TRANSPORT_TAG, "WAF challenge attempt=$challengeAttempts url=${webView.url?.substringBefore('?')}")
                            session.debug("WebView WAF challenge: attempt=$challengeAttempts, url=${webView.url?.substringBefore('?')}")
                            handler.postDelayed({ if (!completed) webView.reload() }, WAF_RETRY_DELAY_MS)
                        } else if (isWafChallenge(html)) {
                            complete(Result.failure(java.io.IOException("Goodreads security challenge did not complete")))
                        } else {
                            val finalUrl = webView.url ?: url
                            Log.d(TRANSPORT_TAG, "web page captured url=${finalUrl.substringBefore('?')} htmlChars=${html.length}")
                            session.debug("WebView page captured: url=${finalUrl.substringBefore('?')}, htmlChars=${html.length}")
                            complete(Result.success(finalUrl to html))
                        }
                    }
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, finishedUrl: String) {
                        super.onPageFinished(view, finishedUrl)
                        // Give Goodreads' challenge and SPA navigation a moment to settle.
                        handler.postDelayed(::capturePage, PAGE_SETTLE_DELAY_MS)
                    }
                }
                // WorkManager can cancel this continuation from any thread, including the
                // FinalizerDaemon. Post cleanup back to the WebView's owning main thread.
                continuation.invokeOnCancellation {
                    handler.post {
                        if (!completed) {
                            completed = true
                            handler.removeCallbacksAndMessages(null)
                            webView.stopLoading()
                            webView.destroy()
                        }
                    }
                }
                if (method == "POST") {
                    val encoded = body.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }
                    Log.i(TRANSPORT_TAG, "web POST url=${url.substringBefore('?')} fields=${body.keys.filterNot { it.contains("token", true) }}")
                    session.debug("WebView POST: ${url.substringBefore('?')}, fields=${body.keys.filterNot { it.contains("token", true) }}")
                    webView.postUrl(url, encoded.toByteArray(Charsets.UTF_8))
                } else {
                    Log.i(TRANSPORT_TAG, "web GET url=${url.substringBefore('?')}")
                    session.debug("WebView GET: ${url.substringBefore('?')}")
                    webView.loadUrl(url)
                }
            }
        } }

    private fun isWafChallenge(html: String): Boolean = html.isBlank() || html.contains("awswaf", ignoreCase = true) ||
        html.contains("x-amzn-waf", ignoreCase = true)

    private fun createWebView() = WebView(session.webContext()).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
    }

    private fun String.jsQuoted(): String = replace("\\", "\\\\").replace("\"", "\\\"")

    private fun encode(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private companion object {
        const val TRANSPORT_TAG = "GoodreadsWeb"
        const val PAGE_SETTLE_DELAY_MS = 650L
        const val DIALOG_DELAY_MS = 750L
        const val VERIFY_DELAY_MS = 1_000L
        const val WAF_RETRY_DELAY_MS = 1_000L
        const val MAX_WAF_RETRIES = 5
        const val BUTTON_ATTEMPTS = 12
        const val DIALOG_ATTEMPTS = 12
        const val VERIFY_ATTEMPTS = 8
        const val REQUEST_TIMEOUT_MS = 45_000L
    }
}

class GoodreadsSyncCoordinator(
    private val context: Context,
    private val audiobookDao: AudiobookDao,
    private val ebookDao: EbookDao,
    private val syncDao: GoodreadsSyncDao,
    private val activityEventDao: ActivityEventDao
) {
    private val session = GoodreadsSession(context)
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
        session.debug("Disconnected; cancelling worker")
        ReadingSyncLog.append(context, ReadingSyncLog.Provider.GOODREADS, "DISCONNECTED")
        session.disconnect()
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }
    suspend fun connected() {
        session.debug("Connected; enqueueing active books")
        session.connect()
        ReadingSyncLog.append(context, ReadingSyncLog.Provider.GOODREADS, "CONNECTED")
        syncDao.clearAuthenticationRequirement()
        enqueueCurrentBooks()
        schedule()
    }
    fun retry() {
        if (session.enabled) {
            session.debug("Manual retry requested; replacing existing worker")
            ReadingSyncLog.append(context, ReadingSyncLog.Provider.GOODREADS, "RETRY REQUESTED")
            scope.launch {
                syncDao.retryExhausted(MAX_SYNC_ATTEMPTS)
                WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
                schedule(ExistingWorkPolicy.REPLACE)
            }
        } else session.debug("Manual retry ignored: Goodreads disconnected")
    }

    fun recordStarted(book: AudioBook) = record("audio:${book.audioBookId}", "audio", book.audioBookId, book.name, book.author, GoodreadsStatus.READING)
    fun recordProgress(book: AudioBook, progress: Float) = recordProgress("audio:${book.audioBookId}", "audio", book.audioBookId, book.name, book.author, progress)
    fun recordFinished(book: AudioBook, finishedOn: LocalDate = LocalDate.now()) = record("audio:${book.audioBookId}", "audio", book.audioBookId, book.name, book.author, GoodreadsStatus.READ, finishedOn)
    fun recordStarted(book: EbookEntity) = record("ebook:${book.id}", "ebook", book.id.toLong(), book.name, book.author, GoodreadsStatus.READING)
    fun recordProgress(book: EbookEntity, progress: Float) = recordProgress("ebook:${book.id}", "ebook", book.id.toLong(), book.name, book.author, progress)
    fun recordFinished(book: EbookEntity, finishedOn: LocalDate = LocalDate.now()) = record("ebook:${book.id}", "ebook", book.id.toLong(), book.name, book.author, GoodreadsStatus.READ, finishedOn)

    private fun record(key: String, type: String, id: Long, title: String, author: String, status: GoodreadsStatus, finishedOn: LocalDate? = null) {
        if (!session.enabled) return
        CoroutineScope(Dispatchers.IO).launch { recordNow(key, type, id, title, author, status, finishedOn); schedule() }
    }
    private fun recordProgress(key: String, type: String, id: Long, title: String, author: String, progress: Float) {
        if (!session.enabled) return
        val percent = progressPercentForSync(progress) ?: return
        scope.launch {
            val old = syncDao.get(key)
            if (old?.desiredStatus == GoodreadsStatus.READ.name || old?.desiredProgressPercent == percent) return@launch
            val newState = old?.copy(
                localType = type, localId = id, title = title, author = author,
                desiredProgressPercent = percent, occurredAt = System.currentTimeMillis(),
                attemptCount = 0, lastError = null, authenticationRequired = false
            ) ?: GoodreadsSyncState(
                key, type, id, title, author, desiredStatus = GoodreadsStatus.READING.name,
                occurredAt = System.currentTimeMillis(), desiredProgressPercent = percent
            )
            syncDao.upsert(newState)
            ReadingSyncLog.append(context, ReadingSyncLog.Provider.GOODREADS, "QUEUED", title, author, "PROGRESS", "$percent%")
            schedule()
        }
    }
    private suspend fun enqueueCurrentBooks() {
        audiobookDao.getLibraryBooksSync()
            .filter { !it.book.isFinished && it.book.lastActivity > it.book.addedOn }
            .filter { qualifiesForStartedSync(activityEventDao.getActiveDurationMs(listOf(ActivityTypes.AUDIOBOOK), it.book.audioBookId)) }
            .forEach { b -> recordNow("audio:${b.book.audioBookId}", "audio", b.book.audioBookId, b.book.name, b.book.author, GoodreadsStatus.READING) }
        ebookDao.getAllEbooks().first()
            .filter { !it.isFinished && it.lastActivity > it.addedOn }
            .filter { qualifiesForStartedSync(activityEventDao.getActiveDurationMs(listOf(ActivityTypes.EBOOK_READING, ActivityTypes.EBOOK_TTS), it.id.toLong())) }
            .forEach { b -> recordNow("ebook:${b.id}", "ebook", b.id.toLong(), b.name, b.author, GoodreadsStatus.READING) }
    }
    private suspend fun recordNow(key: String, type: String, id: Long, title: String, author: String, status: GoodreadsStatus, finishedOn: LocalDate? = null) {
        val old = syncDao.get(key)
        val sameAction = old?.desiredStatus == status.name
        val synced = if (status == GoodreadsStatus.READ && old?.desiredStatus == GoodreadsStatus.READING.name) null else old?.syncedStatus
        val newState = GoodreadsSyncState(
            localKey = key, localType = type, localId = id, title = title, author = author,
            goodreadsBookId = old?.goodreadsBookId, desiredStatus = status.name,
            syncedStatus = synced, finishedOnEpochDay = finishedOn?.toEpochDay(),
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
                context, ReadingSyncLog.Provider.GOODREADS, "QUEUED", title, author, status.name,
                finishedOn?.let { "Finish date: $it" }
            )
        }
    }
    private fun schedule(policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        if (!session.enabled) return
        val request = OneTimeWorkRequestBuilder<GoodreadsSyncWorker>().setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS).build()
        session.debug("Enqueue worker: policy=$policy")
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, policy, request)
    }
    companion object { const val WORK_NAME = "goodreads-sync" }
}

class GoodreadsSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val db = com.krossreg.frostbooksplayer.core.db.AudioDatabase.getDatabase(applicationContext)
        val dao = db.getGoodreadsSyncDao(); val session = GoodreadsSession(applicationContext)
        if (!session.enabled) { session.debug("Worker skipped: Goodreads disconnected"); Log.d(WORKER_TAG, "worker skipped: Goodreads disconnected"); return Result.success() }
        dao.newlyExhausted(MAX_SYNC_ATTEMPTS).forEach { state ->
            val error = stoppedError(state.lastError)
            dao.upsert(state.copy(lastError = error))
            ReadingSyncLog.append(applicationContext, ReadingSyncLog.Provider.GOODREADS, "CANCELLED", state.title, state.author, state.desiredStatus, error)
        }
        val processed = dao.pending(MAX_SYNC_ATTEMPTS).associateBy { it.localKey }
        Log.i(WORKER_TAG, "worker start pending=${processed.size}")
        session.debug("Worker start: pending=${processed.size}")
        val absDao = db.getAudiobookshelfDao()
        for (state in processed.values) {
            val action = state.progressAction()
            ReadingSyncLog.append(applicationContext, ReadingSyncLog.Provider.GOODREADS, "SYNCING", state.title, state.author, action)
            val identifiers = absDao.readingSyncIdentifiers(state.localType, state.localId)
            if (identifiers != null) session.debug("Identifiers available for key=${state.localKey}")
            when (val result = GoodreadsClient(session).sync(state, identifiers)) {
                is GoodreadsResult.Success -> {
                    session.debug("Worker success: key=${state.localKey}, book=${result.bookId}")
                    Log.i(WORKER_TAG, "success key=${state.localKey} book=${result.bookId}")
                    val latest = dao.get(state.localKey)
                    val newerAction = latest != null && latest.hasNewerActionThan(state)
                    val base = latest ?: state
                    dao.upsert(base.copy(
                        goodreadsBookId = result.bookId,
                        syncedStatus = state.desiredStatus,
                        syncedProgressPercent = state.desiredProgressPercent,
                        attemptCount = if (newerAction) base.attemptCount else 0,
                        lastError = if (newerAction) base.lastError else null,
                        authenticationRequired = false
                    ))
                    ReadingSyncLog.append(applicationContext, ReadingSyncLog.Provider.GOODREADS, "MARKED", state.title, state.author, action, "Goodreads book: ${result.bookId}")
                }
                is GoodreadsResult.AuthenticationRequired -> {
                    session.debug("Worker auth required: key=${state.localKey}, ${result.message}")
                    Log.w(WORKER_TAG, "auth required key=${state.localKey}: ${result.message}")
                    dao.requireAuthentication(result.message)
                    ReadingSyncLog.append(applicationContext, ReadingSyncLog.Provider.GOODREADS, "FAILED", state.title, state.author, state.desiredStatus, "Reconnect required: ${result.message}")
                    return Result.success()
                }
                is GoodreadsResult.Retryable -> {
                    val latest = dao.get(state.localKey)
                    if (latest != null && latest.hasNewerActionThan(state)) {
                        dao.upsert(latest.copy(
                            goodreadsBookId = result.bookId ?: latest.goodreadsBookId,
                            syncedStatus = if (result.statusApplied) state.desiredStatus else latest.syncedStatus
                        ))
                        continue
                    }
                    val attempts = state.attemptCount + 1
                    val partiallyApplied = state.copy(
                        goodreadsBookId = result.bookId ?: state.goodreadsBookId,
                        syncedStatus = if (result.statusApplied) state.desiredStatus else state.syncedStatus
                    )
                    session.debug("Worker retry: key=${state.localKey}, attempt=$attempts, ${result.message}")
                    Log.e(WORKER_TAG, "retry key=${state.localKey} attempt=$attempts: ${result.message}")
                    if (attempts >= MAX_SYNC_ATTEMPTS) {
                        val error = stoppedError(result.message)
                        dao.upsert(partiallyApplied.copy(attemptCount = attempts, lastError = error))
                        ReadingSyncLog.append(applicationContext, ReadingSyncLog.Provider.GOODREADS, "CANCELLED", state.title, state.author, action, error)
                    } else {
                        dao.upsert(partiallyApplied.copy(attemptCount = attempts, lastError = result.message))
                        ReadingSyncLog.append(applicationContext, ReadingSyncLog.Provider.GOODREADS, "FAILED", state.title, state.author, action, "Attempt $attempts of $MAX_SYNC_ATTEMPTS: ${result.message}")
                        return Result.retry()
                    }
                }
                is GoodreadsResult.PermanentFailure -> {
                    val latest = dao.get(state.localKey)
                    if (latest != null && latest.hasNewerActionThan(state)) continue
                    session.debug("Worker permanent failure: key=${state.localKey}, ${result.message}")
                    Log.w(WORKER_TAG, "permanent failure key=${state.localKey}: ${result.message}")
                    val error = stoppedError("Permanent failure: ${result.message}")
                    dao.upsert(state.copy(attemptCount = MAX_SYNC_ATTEMPTS, lastError = error))
                    ReadingSyncLog.append(applicationContext, ReadingSyncLog.Provider.GOODREADS, "CANCELLED", state.title, state.author, state.desiredStatus, error)
                }
            }
        }
        // Playback can enqueue a newer event after the initial query. Ask WorkManager
        // for another pass so it cannot be stranded behind this successful worker run.
        val hasNewPending = dao.pending(MAX_SYNC_ATTEMPTS).any { latest ->
            val before = processed[latest.localKey]
            before == null || before.desiredStatus != latest.desiredStatus || before.desiredProgressPercent != latest.desiredProgressPercent || before.occurredAt != latest.occurredAt
        }
        if (hasNewPending) { Log.d(WORKER_TAG, "new events arrived during sync; scheduling follow-up"); return Result.retry() }
        Log.d(WORKER_TAG, "worker completed")
        return Result.success()
    }

    private fun stoppedError(reason: String?): String =
        "Stopped after $MAX_SYNC_ATTEMPTS attempts: ${reason?.removePrefix("Stopped after $MAX_SYNC_ATTEMPTS attempts: ") ?: "Unknown sync error"}"

    private companion object { const val WORKER_TAG = "GoodreadsWorker" }
}

private fun GoodreadsSyncState.progressAction(): String {
    val statusPending = desiredStatus != syncedStatus
    val progressPending = desiredStatus != GoodreadsStatus.READ.name && desiredProgressPercent != null && desiredProgressPercent != syncedProgressPercent
    return when {
        statusPending && progressPending -> "$desiredStatus + PROGRESS ${desiredProgressPercent}%"
        progressPending -> "PROGRESS ${desiredProgressPercent}%"
        else -> desiredStatus
    }
}

private fun GoodreadsSyncState.hasNewerActionThan(other: GoodreadsSyncState): Boolean =
    occurredAt != other.occurredAt || desiredStatus != other.desiredStatus || desiredProgressPercent != other.desiredProgressPercent
