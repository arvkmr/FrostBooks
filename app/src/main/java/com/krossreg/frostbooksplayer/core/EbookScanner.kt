package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.ag2s.epublib.domain.EpubBook
import me.ag2s.epublib.domain.MediaTypes
import me.ag2s.epublib.domain.Resource
import me.ag2s.epublib.epub.EpubReader
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.ScanState
import com.krossreg.frostbooksplayer.utils.SquareCoverArt
import kotlinx.coroutines.flow.firstOrNull
import java.io.File

class EbookScanner(
    private val uri: Uri,
    private val context: Context,
    private val ebookDao: EbookDao
) {
    private val TAG = "EBOOK_SCAN"
    private var itemsScanned = 0

    /**
     * Fire-and-forget scan on [Dispatchers.IO]. Retained for call-site compatibility
     * where the caller does not need to await the result.
     */
    fun scanAsync() {
        CoroutineScope(Dispatchers.IO).launch { scan() }
    }

    /**
     * Run the ebook scan on the calling thread and return the number of newly-added ebooks.
     * Call from a background coroutine/dispatcher (e.g. Dispatchers.IO).
     */
    suspend fun scan(): Int {
        ScanState.start()
        var added = 0
        try {
            itemsScanned = 0
            Log.d(TAG, "Starting ebook scan for URI: $uri")
            val treeId = DocumentsContract.getTreeDocumentId(uri)
            added = scanDirectory(uri, treeId)

            val sharedPrefs = context.getSharedPreferences(
                context.getString(R.string.preferences_open_books), Context.MODE_PRIVATE
            )
            if (sharedPrefs.getBoolean("remove_missing", true)) {
                removeMissingEbooks()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error scanning ebooks", e)
        } finally {
            ScanState.reportResult(added)
            ScanState.stop()
        }
        return added
    }

    private suspend fun removeMissingEbooks() {
        Log.d(TAG, "Checking for missing ebooks...")
        val rootReachable = try {
            val treeId = DocumentsContract.getTreeDocumentId(uri)
            val rootDocument = DocumentsContract.buildDocumentUriUsingTree(uri, treeId)
            documentExists(rootDocument) == true
        } catch (_: Exception) {
            false
        }
        if (!rootReachable) {
            Log.w(TAG, "Ebook tree is unreachable; skipping missing-item removal")
            return
        }
        if (itemsScanned == 0) {
            Log.w(TAG, "Ebook tree returned no items; skipping missing-item removal")
            return
        }

        val rootUri = uri.toString()
        val allEbooks = ebookDao.getAllEbooks().firstOrNull() ?: return
        for (ebook in allEbooks) {
            if (!ebook.path.startsWith(rootUri)) continue
            val ebookUri = Uri.parse(ebook.path)
            if (documentExists(ebookUri) == false) {
                Log.d(TAG, "  - Removing missing ebook: ${ebook.name} (Path: ${ebook.path})")
                ebookDao.deleteEbook(ebook)
                if (ebook.coverPath.isNotEmpty()) {
                    val coverFile = File(ebook.coverPath)
                    if (coverFile.exists()) coverFile.delete()
                }
            }
        }
    }

    /** null means the provider failed, so callers must preserve the database row. */
    private fun documentExists(uri: Uri): Boolean? {
        return try {
            val c = context.contentResolver.query(
                uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null
            )
            c?.use { it.count > 0 }
        } catch (e: Exception) {
            Log.w(TAG, "Could not query document existence for $uri", e)
            null
        }
    }

    private suspend fun scanDirectory(baseUri: Uri, docId: String): Int {
        var added = 0
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(baseUri, docId)
        val cursor = context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
            ),
            null, null, null
        )

        cursor?.use { c ->
            while (c.moveToNext()) {
                itemsScanned++
                val childDocId = c.getString(0)
                val name = c.getString(1) ?: ""
                val mime = c.getString(2) ?: ""

                if (DocumentsContract.Document.MIME_TYPE_DIR == mime) {
                    added += scanDirectory(baseUri, childDocId)
                } else if (isEbookFile(name)) {
                    if (processEbookFile(baseUri, childDocId, name)) added++
                }
            }
        }
        return added
    }

    private fun isEbookFile(name: String): Boolean {
        val low = name.lowercase()
        return low.endsWith(".epub") || low.endsWith(".txt")
    }

    private suspend fun processEbookFile(baseUri: Uri, docId: String, name: String): Boolean {
        val ebookUri = DocumentsContract.buildDocumentUriUsingTree(baseUri, docId)
        val path = ebookUri.toString()
        val isEpub = name.endsWith(".epub", ignoreCase = true)

        val existing = ebookDao.getEbookByPath(path)
        if (existing != null) {
            if (existing.isExcluded) {
                Log.d(TAG, "Ebook already exists but is excluded: $name")
                return false
            }

            val titleNeedsRepair = EbookMetadataResolver.isLowQualityTitle(existing.name)
            val authorNeedsRepair = EbookMetadataResolver.isPlaceholderAuthor(existing.author)
            val coverNeedsRepair = existing.coverPath.isBlank() || !File(existing.coverPath).isFile
            if (isEpub && (titleNeedsRepair || authorNeedsRepair || coverNeedsRepair)) {
                val parsed = parseEpubMetadata(ebookUri, name)
                val repaired = existing.copy(
                    name = if (titleNeedsRepair) parsed.title else existing.name,
                    author = if (authorNeedsRepair) parsed.author else existing.author,
                    coverPath = if (coverNeedsRepair) {
                        parsed.cover?.let { saveCover(it, path) }.orEmpty()
                    } else {
                        existing.coverPath
                    }
                )
                if (repaired != existing) {
                    ebookDao.updateEbook(repaired)
                    Log.d(TAG, "Repaired ebook metadata: ${repaired.name} by ${repaired.author}")
                }
            }
            return false
        }

        val parsed = if (isEpub) parseEpubMetadata(ebookUri, name) else ParsedEpubMetadata(
            title = name.substringBeforeLast('.', name).ifBlank { "Unknown title" },
            author = "Unknown",
            cover = null
        )
        val coverPath = parsed.cover?.let { saveCover(it, path) }.orEmpty()

        val ebook = EbookEntity(
            name = parsed.title,
            author = parsed.author,
            path = path,
            coverPath = coverPath
        )

        ebookDao.insertEbook(ebook)
        Log.d(TAG, "Added ebook: ${parsed.title}")
        return true
    }

    private data class ParsedEpubMetadata(
        val title: String,
        val author: String,
        val cover: Resource?
    )

    private fun parseEpubMetadata(ebookUri: Uri, fileName: String): ParsedEpubMetadata {
        val fileFallback = fileName.substringBeforeLast('.', fileName).trim()
            .ifBlank { "Unknown title" }

        return try {
            val book = context.contentResolver.openInputStream(ebookUri)?.use { input ->
                EpubReader().readEpub(input)
            } ?: throw IllegalStateException("Could not open EPUB file")

            // The package metadata is authoritative when it is useful. XHTML hints
            // provide a recovery path for malformed conversions whose OPF contains an
            // ISBN/UUID as the title, an Unknown author, or no declared cover.
            val documentHints = book.spine.spineReferences.asSequence()
                .map { it.resource }
                .distinctBy { it.href }
                .take(MAX_METADATA_DOCUMENTS)
                .mapNotNull { resource ->
                    try {
                        EbookMetadataResolver.extractDocumentHints(
                            resource.href,
                            resource.readPrefix(MAX_METADATA_CHARS)
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not inspect EPUB document ${resource.href}", e)
                        null
                    }
                }
                .toList()

            val packageAuthors = book.metadata.authors.map { author ->
                listOf(author.firstname, author.lastname)
                    .filterNot { it.isNullOrBlank() }
                    .joinToString(" ")
                    .trim()
            }
            val resolved = EbookMetadataResolver.resolve(
                fileName = fileName,
                packageTitle = book.title,
                packageAuthors = packageAuthors,
                documentHints = documentHints
            )

            ParsedEpubMetadata(
                title = resolved.title,
                author = resolved.author,
                cover = findCoverResource(book, documentHints)
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing EPUB metadata for $fileName", e)
            ParsedEpubMetadata(fileFallback, "Unknown", null)
        }
    }

    private fun findCoverResource(book: EpubBook, hints: List<EpubDocumentHints>): Resource? {
        val resources = book.resources.all
        fun Resource.isBitmap() = MediaTypes.isBitmapImage(mediaType)

        book.coverImage?.takeIf { it.isBitmap() }?.let { return it }

        // EPUB 3 cover designation. Check tokens because properties can contain
        // multiple values and Resources.getByProperties() only supports exact matches.
        resources.firstOrNull { resource ->
            resource.isBitmap() && resource.properties.orEmpty()
                .split(Regex("\\s+"))
                .any { it.equals("cover-image", ignoreCase = true) }
        }?.let { return it }

        // EPUBs converted from PDFs often omit every formal cover declaration but
        // place the cover as the first image on the title page.
        hints.forEach { hint ->
            val referencedHref = hint.coverHref ?: return@forEach
            val resolvedHref = EbookMetadataResolver.resolveResourceHref(
                hint.documentHref,
                referencedHref
            )
            val resource = book.resources.getByHref(referencedHref)
                ?: book.resources.getByHref(resolvedHref)
            if (resource != null && resource.isBitmap()) return resource
        }

        resources.firstOrNull { resource ->
            resource.isBitmap() && listOf(resource.id, resource.href, resource.title)
                .filterNotNull()
                .any { it.contains("cover", ignoreCase = true) }
        }?.let { return it }

        // A single bitmap in an EPUB is overwhelmingly likely to be its cover and is
        // a safer last resort than showing no artwork.
        return resources.filter { it.isBitmap() }.singleOrNull()
    }

    private fun saveCover(resource: Resource, sourcePath: String): String {
        return try {
            val coverDir = File(context.filesDir, "covers")
            if (!coverDir.exists() && !coverDir.mkdirs()) return ""

            val extension = resource.mediaType?.defaultExtension
                ?.takeIf { it in setOf(".jpg", ".jpeg", ".png", ".gif", ".webp") }
                ?: ".jpg"
            val stableKey = Integer.toUnsignedString(sourcePath.hashCode(), 16)
            val coverFile = File(coverDir, "ebook_$stableKey$extension")
            val squareFile = File(
                coverDir,
                "ebook_${stableKey}_${SquareCoverArt.FILE_VERSION}.jpg",
            )
            val sourceArchive = File(
                File(context.filesDir, "cover_sources"),
                "ebook_$stableKey.original",
            )
            SquareCoverArt.generateIfNeeded(resource.data, squareFile, sourceArchive)?.let {
                return it.file.absolutePath
            }
            coverFile.outputStream().use { it.write(resource.data) }
            coverFile.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "Could not save extracted EPUB cover", e)
            ""
        }
    }

    private fun Resource.readPrefix(maxChars: Int): String {
        return reader.use { source ->
            val result = StringBuilder(minOf(maxChars, 8_192))
            val buffer = CharArray(4_096)
            while (result.length < maxChars) {
                val count = source.read(buffer, 0, minOf(buffer.size, maxChars - result.length))
                if (count < 0) break
                result.append(buffer, 0, count)
            }
            result.toString()
        }
    }

    private companion object {
        const val MAX_METADATA_DOCUMENTS = 5
        const val MAX_METADATA_CHARS = 64 * 1024
    }
}
