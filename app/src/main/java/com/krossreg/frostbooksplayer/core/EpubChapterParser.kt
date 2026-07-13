package com.krossreg.frostbooksplayer.core

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

data class EpubNavigationPoint(
    val title: String,
    val resourceHref: String,
    val fragmentId: String?
)

/** Builds logical EPUB chapters and extracts anchor-bounded content from XHTML. */
object EpubChapterParser {
    private val whitespace = Regex("\\s+")
    private val excessBlankLines = Regex("\\n{3,}")
    private val blockTags = setOf(
        "p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li",
        "section", "article", "blockquote", "pre", "tr", "table"
    )

    /**
     * One XHTML resource can contain many NCX/navigation entries distinguished by
     * fragments. Each point becomes a logical reader chapter, ending at the next
     * point only when that point is in the same resource.
     */
    fun buildChapters(points: List<EpubNavigationPoint>): List<Chapter> {
        val uniquePoints = points
            .filter { it.resourceHref.isNotBlank() }
            .distinctBy { point -> "${point.resourceHref}#${point.fragmentId.orEmpty()}" }

        return uniquePoints.mapIndexed { index, point ->
            val next = uniquePoints.getOrNull(index + 1)
            Chapter(
                title = point.title.trim().ifBlank { "Section ${index + 1}" },
                content = "",
                index = index,
                sourceHref = point.resourceHref,
                startFragment = point.fragmentId?.takeIf(String::isNotBlank),
                endFragment = next?.fragmentId?.takeIf {
                    next.resourceHref == point.resourceHref && it.isNotBlank()
                }
            )
        }
    }

    fun extractChapterText(html: String, chapter: Chapter): String {
        val result = extractRange(
            html = html,
            documentHref = chapter.sourceHref.orEmpty(),
            startFragment = chapter.startFragment,
            endFragment = chapter.endFragment
        )

        // Broken TOCs sometimes point to an anchor that was removed during EPUB
        // conversion. Showing the resource is preferable to a blank reader page.
        return if (chapter.startFragment != null && !result.foundStart) {
            extractRange(html, chapter.sourceHref.orEmpty(), null, null).text
        } else {
            result.text
        }
    }

    private data class ExtractionResult(val text: String, val foundStart: Boolean)

    private fun extractRange(
        html: String,
        documentHref: String,
        startFragment: String?,
        endFragment: String?
    ): ExtractionResult {
        val document = Jsoup.parse(html)
        document.select("script, style, noscript").remove()

        val output = StringBuilder()
        var active = startFragment == null
        var foundStart = active
        var ended = false

        fun marker(node: Element): String? {
            return node.id().takeIf(String::isNotBlank)
                ?: node.attr("name").takeIf(String::isNotBlank)
        }

        fun appendText(value: String) {
            val normalized = value.replace(whitespace, " ").trim()
            if (normalized.isBlank()) return
            if (output.isNotEmpty() && !output.last().isWhitespace() &&
                normalized.firstOrNull() !in listOf('.', ',', ';', ':', '!', '?', ')', ']', '}')) {
                output.append(' ')
            }
            output.append(normalized)
        }

        fun appendBreak() {
            if (output.isNotEmpty() && output.last() != '\n') output.append('\n')
        }

        NodeTraversor.traverse(object : NodeVisitor {
            override fun head(node: Node, depth: Int) {
                if (ended) return

                if (node is Element) {
                    val currentMarker = marker(node)
                    if (active && endFragment != null && currentMarker == endFragment) {
                        active = false
                        ended = true
                        return
                    }
                    if (!active && startFragment != null && currentMarker == startFragment) {
                        active = true
                        foundStart = true
                    }
                }

                if (!active) return
                when (node) {
                    is TextNode -> appendText(node.text())
                    is Element -> when (node.normalName()) {
                        "br" -> appendBreak()
                        "img" -> {
                            val src = node.attr("src").trim()
                            if (src.isNotBlank()) {
                                appendBreak()
                                output.append("[IMAGE:")
                                    .append(EbookMetadataResolver.resolveResourceHref(documentHref, src))
                                    .append("]")
                                appendBreak()
                            }
                        }
                    }
                }
            }

            override fun tail(node: Node, depth: Int) {
                if (active && node is Element && node.normalName() in blockTags) appendBreak()
            }
        }, document.body())

        val cleaned = output.toString()
            .replace(Regex("[ \\t]+\\n"), "\n")
            .replace(excessBlankLines, "\n\n")
            .trim()
        return ExtractionResult(cleaned, foundStart)
    }
}
