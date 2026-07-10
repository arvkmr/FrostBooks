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
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.db.AudiobookDao
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.GoodreadsSyncDao
import com.krossreg.frostbooksplayer.core.db.GoodreadsSyncState
import com.krossreg.frostbooksplayer.premium.PremiumEntitlementManager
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
import kotlinx.coroutines.flow.collect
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

sealed interface GoodreadsResult {
    data class Success(val bookId: String) : GoodreadsResult
    data class AuthenticationRequired(val message: String) : GoodreadsResult
    data class Retryable(val message: String) : GoodreadsResult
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
    suspend fun sync(state: GoodreadsSyncState): GoodreadsResult {
        Log.i(TAG, "sync start key=${state.localKey} desired=${state.desiredStatus} cachedBook=${state.goodreadsBookId}")
        session.debug("Client sync start: key=${state.localKey}, desired=${state.desiredStatus}, finishedOn=${state.finishedOnEpochDay}, cachedBook=${state.goodreadsBookId}")
        val cookie = session.cookieHeader() ?: return GoodreadsResult.AuthenticationRequired("Sign in to Goodreads again")
        return try {
            val bookId = state.goodreadsBookId ?: findBestBook(state.title, state.author, cookie)
                ?: return GoodreadsResult.PermanentFailure("No Goodreads match found")
            val status = GoodreadsStatus.valueOf(state.desiredStatus)
            submitShelf(bookId, status)
            if (status == GoodreadsStatus.READ) {
                try { submitReadDate(bookId, state.finishedOnEpochDay ?: LocalDate.now().toEpochDay(), cookie) }
                catch (e: AuthenticationException) { throw e }
                catch (e: Exception) {
                    val diagnostic = exceptionDiagnostic(e)
                    session.debug("Read-date update failed: book=$bookId, $diagnostic")
                    return GoodreadsResult.Retryable("Goodreads read date was not updated: $diagnostic")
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

    private suspend fun submitReadDate(bookId: String, epochDay: Long, cookie: String): Boolean {
        session.debug("Read-date editor start: book=$bookId, date=${LocalDate.ofEpochDay(epochDay)}")
        val (_, page) = request("/book/show/$bookId", cookie)
        val editLink = Jsoup.parse(page).select("a[href*=/review/edit/]").firstOrNull() ?: run {
            Log.d(TAG, "read-date editor not found book=$bookId")
            throw java.io.IOException("Goodreads did not expose the read-date editor")
        }
        val (_, editPage) = request(editLink.attr("href"), cookie)
        val form = Jsoup.parse(editPage).select("form").firstOrNull { it.attr("action").contains("review") } ?: run {
            Log.d(TAG, "read-date form not found book=$bookId")
            throw java.io.IOException("Goodreads read-date form was not found")
        }
        val date = LocalDate.ofEpochDay(epochDay)
        val dateField = form.selectFirst("[name*=read_at], [name*=date_read]") ?: run {
            Log.d(TAG, "read-date input not found book=$bookId")
            throw java.io.IOException("Goodreads read-date input was not found")
        }
        when {
            dateField.tagName() == "input" && dateField.attr("type") == "date" -> dateField.`val`(date.toString())
            else -> {
                setFirstValue(form, setOf("review[read_at(1i)]", "review[date_read(1i)]"), date.year.toString())
                setFirstValue(form, setOf("review[read_at(2i)]", "review[date_read(2i)]"), date.monthValue.toString())
                setFirstValue(form, setOf("review[read_at(3i)]", "review[date_read(3i)]"), date.dayOfMonth.toString())
            }
        }
        submitForm(form, cookie)
        Log.d(TAG, "read-date submitted book=$bookId date=$date")
        session.debug("Read-date submitted through legacy editor: book=$bookId, date=$date")
        return true
    }

    private fun setFirstValue(form: Element, names: Set<String>, value: String) {
        form.select("input[name], select[name], textarea[name]").firstOrNull { it.attr("name") in names }?.`val`(value)
    }

    private suspend fun submitForm(form: Element, cookie: String) {
        val body = form.select("input[name], select[name], textarea[name]").associate { it.attr("name") to it.`val`() }.toMutableMap()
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
    private companion object { const val TAG = "GoodreadsClient" }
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
                          const option = document.querySelector('button[aria-label="${targetLabel.jsQuoted()}"]');
                          if (!option) return 'missing';
                          option.click();
                          return 'clicked';
                        })()
                    """.trimIndent()) { result ->
                        when (result) {
                            "clicked" -> {
                                session.debug("Shelf UI option clicked: $targetLabel")
                                retry(VERIFY_DELAY_MS) { verifyShelf(0) }
                            }
                            else -> if (attempt >= DIALOG_ATTEMPTS) {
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

    suspend fun request(url: String, method: String, body: Map<String, String>): Pair<String, String> =
        withTimeout(REQUEST_TIMEOUT_MS) { withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                val webView = createWebView()
                var completed = false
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
                    if (completed) return
                    webView.evaluateJavascript("document.documentElement.outerHTML") { rawHtml ->
                        val html = runCatching { JSONTokener(rawHtml).nextValue() as String }.getOrDefault("")
                        if (isWafChallenge(html) && challengeAttempts++ < MAX_WAF_RETRIES) {
                            Log.d(TRANSPORT_TAG, "WAF challenge attempt=$challengeAttempts url=${webView.url?.substringBefore('?')}")
                            session.debug("WebView WAF challenge: attempt=$challengeAttempts, url=${webView.url?.substringBefore('?')}")
                            handler.postDelayed({ if (!completed) webView.reload() }, WAF_RETRY_DELAY_MS)
                        } else if (isWafChallenge(html)) {
                            complete(Result.failure(java.io.IOException("Goodreads security challenge did not complete")))
                        } else {
                            Log.d(TRANSPORT_TAG, "web page captured url=${webView.url?.substringBefore('?')} htmlChars=${html.length}")
                            session.debug("WebView page captured: url=${webView.url?.substringBefore('?')}, htmlChars=${html.length}")
                            complete(Result.success((webView.url ?: url) to html))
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
    private val syncDao: GoodreadsSyncDao
) {
    private val session = GoodreadsSession(context)
    private val premium = PremiumEntitlementManager.get(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        scope.launch {
            premium.state.collect { state ->
                if (state == PremiumEntitlementManager.State.PREMIUM && session.enabled) {
                    enqueueCurrentBooks()
                    schedule()
                } else if (state != PremiumEntitlementManager.State.PREMIUM) {
                    WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
                }
            }
        }
    }

    fun isConnected() = premium.isPremium && session.enabled
    suspend fun latestError(): String? = syncDao.latestError()
    fun disconnect() { session.debug("Disconnected; cancelling worker"); session.disconnect(); WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME) }
    suspend fun connected() { if (!premium.isPremium) return; session.debug("Connected; enqueueing active books"); session.connect(); syncDao.clearAuthenticationRequirement(); enqueueCurrentBooks(); schedule() }
    fun retry() {
        if (premium.isPremium && session.enabled) {
            session.debug("Manual retry requested; replacing existing worker")
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
            schedule(ExistingWorkPolicy.REPLACE)
        } else session.debug("Manual retry ignored: Goodreads disconnected")
    }

    fun recordStarted(book: AudioBook) = record("audio:${book.audioBookId}", "audio", book.audioBookId, book.name, book.author, GoodreadsStatus.READING)
    fun recordFinished(book: AudioBook, finishedOn: LocalDate = LocalDate.now()) = record("audio:${book.audioBookId}", "audio", book.audioBookId, book.name, book.author, GoodreadsStatus.READ, finishedOn)
    fun recordStarted(book: EbookEntity) = record("ebook:${book.id}", "ebook", book.id.toLong(), book.name, book.author, GoodreadsStatus.READING)
    fun recordFinished(book: EbookEntity, finishedOn: LocalDate = LocalDate.now()) = record("ebook:${book.id}", "ebook", book.id.toLong(), book.name, book.author, GoodreadsStatus.READ, finishedOn)

    private fun record(key: String, type: String, id: Long, title: String, author: String, status: GoodreadsStatus, finishedOn: LocalDate? = null) {
        if (!premium.isPremium || !session.enabled) return
        CoroutineScope(Dispatchers.IO).launch { recordNow(key, type, id, title, author, status, finishedOn); schedule() }
    }
    private suspend fun enqueueCurrentBooks() {
        audiobookDao.getAllAudioBooksSync().filter { !it.book.isFinished && it.book.lastActivity > it.book.addedOn }.forEach { b -> recordNow("audio:${b.book.audioBookId}", "audio", b.book.audioBookId, b.book.name, b.book.author, GoodreadsStatus.READING) }
        ebookDao.getAllEbooks().first().filter { !it.isFinished && it.lastActivity > it.addedOn }.forEach { b -> recordNow("ebook:${b.id}", "ebook", b.id.toLong(), b.name, b.author, GoodreadsStatus.READING) }
    }
    private suspend fun recordNow(key: String, type: String, id: Long, title: String, author: String, status: GoodreadsStatus, finishedOn: LocalDate? = null) {
        val old = syncDao.get(key)
        val synced = if (status == GoodreadsStatus.READ && old?.desiredStatus == GoodreadsStatus.READING.name) null else old?.syncedStatus
        syncDao.upsert(GoodreadsSyncState(key, type, id, title, author, old?.goodreadsBookId, status.name, synced, finishedOn?.toEpochDay(), System.currentTimeMillis(), old?.attemptCount ?: 0, null, false))
    }
    private fun schedule(policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        if (!premium.isPremium) return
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
        if (!PremiumEntitlementManager.get(applicationContext).isPremium || !session.enabled) { session.debug("Worker skipped: Premium required or Goodreads disconnected"); Log.d(WORKER_TAG, "worker skipped: Premium required or Goodreads disconnected"); return Result.success() }
        val processed = dao.pending().associateBy { it.localKey }
        Log.i(WORKER_TAG, "worker start pending=${processed.size}")
        session.debug("Worker start: pending=${processed.size}")
        for (state in processed.values) when (val result = GoodreadsClient(session).sync(state)) {
            is GoodreadsResult.Success -> { session.debug("Worker success: key=${state.localKey}, book=${result.bookId}"); Log.i(WORKER_TAG, "success key=${state.localKey} book=${result.bookId}"); dao.upsert(state.copy(goodreadsBookId = result.bookId, syncedStatus = state.desiredStatus, attemptCount = 0, lastError = null, authenticationRequired = false)) }
            is GoodreadsResult.AuthenticationRequired -> { session.debug("Worker auth required: key=${state.localKey}, ${result.message}"); Log.w(WORKER_TAG, "auth required key=${state.localKey}: ${result.message}"); dao.requireAuthentication(result.message); return Result.success() }
            is GoodreadsResult.Retryable -> { session.debug("Worker retry: key=${state.localKey}, attempt=${state.attemptCount + 1}, ${result.message}"); Log.e(WORKER_TAG, "retry key=${state.localKey} attempt=${state.attemptCount + 1}: ${result.message}"); dao.upsert(state.copy(attemptCount = state.attemptCount + 1, lastError = result.message)); return Result.retry() }
            is GoodreadsResult.PermanentFailure -> { session.debug("Worker permanent failure: key=${state.localKey}, ${result.message}"); Log.w(WORKER_TAG, "permanent failure key=${state.localKey}: ${result.message}"); dao.upsert(state.copy(attemptCount = state.attemptCount + 1, lastError = result.message)) }
        }
        // Playback can enqueue a newer event after the initial query. Ask WorkManager
        // for another pass so it cannot be stranded behind this successful worker run.
        val hasNewPending = dao.pending().any { latest ->
            val before = processed[latest.localKey]
            before == null || before.desiredStatus != latest.desiredStatus || before.occurredAt != latest.occurredAt
        }
        if (hasNewPending) { Log.d(WORKER_TAG, "new events arrived during sync; scheduling follow-up"); return Result.retry() }
        Log.d(WORKER_TAG, "worker completed")
        return Result.success()
    }

    private companion object { const val WORKER_TAG = "GoodreadsWorker" }
}
