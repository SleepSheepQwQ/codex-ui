package dev.codexui.ui.conversation

import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser
import java.net.URI
import java.net.URISyntaxException

@Immutable
internal data class ReplyBlock(
    val body: AnnotatedString,
    val heading: Int = 0,
    // null = prose, "" = code without a language.
    val language: String? = null,
    val quote: Boolean = false,
    val indent: Int = 0,
    val marker: String = "",
    val openFence: Boolean = false,
    val table: List<List<ReplyCell>> = emptyList(),
)

@Immutable
internal data class ReplyCell(val text: AnnotatedString, val alignment: TextAlign)

internal const val WEB_LINK = "confirmed-web-link"

/** Only ever offer the exact canonical address the confirmation dialog will show. */
internal fun webLink(destination: String): String? {
    val uri = try {
        URI(destination)
    } catch (_: URISyntaxException) {
        return null
    }
    if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrEmpty() ||
        uri.rawUserInfo != null || uri.rawAuthority.endsWith(':')
    ) return null
    return destination.toHttpUrlOrNull()?.toString()
}

private const val MAX_DEPTH = 16
private val parser by lazy {
    // Leave one level beyond the renderer's limit so we can detect overflow
    // and show the original, instead of displaying a partially formatted tree.
    Parser.builder().maxOpenBlockParsers(MAX_DEPTH + 2).maxInlineNesting(MAX_DEPTH + 2)
        .extensions(listOf(TablesExtension.builder().maxCells(256).build())).build()
}

// A letter excludes block markers (including numbered lists). Restrict the
// rest to literal characters: no inline delimiters, escapes, entities or newlines.
// Bound the scan since this runs on the UI thread for each changed source.
internal fun isShortPlainReply(source: String): Boolean =
    source.length in 1..512 && source.first().isLetter() &&
        source.all { it.isLetterOrDigit() || it in " .,;:!?-/，。；：！？、（）" }

internal fun parseReply(source: String): List<ReplyBlock> {
    fun original() = listOf(ReplyBlock(AnnotatedString(source)))
    if (source.length > 65_536) return original()
    return try {
        ReplyTree(source).blocks(parser.parse(source)).ifEmpty { original() }
    } catch (_: RuntimeException) {
        original()
    }
}

private data class Rendered(val source: String, val blocks: List<ReplyBlock>, val incremental: Boolean)

// Deliberately narrow fast paths. Reference definitions, container indentation,
// fence delimiters split across deltas and edits all need the document parser.
private fun Rendered.appendTail(next: String): List<ReplyBlock>? {
    if (next.length !in (source.length + 1)..65_536 || !next.startsWith(source)) return null
    val last = blocks.lastOrNull() ?: return null
    if (last.quote || last.indent != 0 || last.heading != 0 || last.marker.isNotEmpty()) return null
    val suffix = next.substring(source.length)
    val body = last.body.text
    if (last.openFence) {
        if (!source.endsWith(body) || suffix.any { it in "`~\r\u0000" }) return null
        val start = source.length - body.length
        if (start < 4 || source[start - 1] != '\n') return null
        val opener = source.substring(source.lastIndexOf('\n', start - 2) + 1, start - 1)
        if (!opener.startsWith("```") && !opener.startsWith("~~~")) return null
        if (body.substringAfterLast('\n').trimStart().firstOrNull() in listOf('`', '~')) return null
    } else {
        if (last.language != null || body.isEmpty() || !body.first().isLetter() ||
            !body.last().isLetterOrDigit() || source.substringAfterLast("\n\n") != body ||
            !body.all { it.isLetterOrDigit() || it == ' ' } || !suffix.all { it.isLetterOrDigit() }
        ) return null
    }
    return blocks.dropLast(1) + last.copy(body = AnnotatedString(body + suffix))
}

/** Owned by one Conversation (including previews); accessed only on its UI dispatcher. */
internal class ReplyRenderer(private val parse: (String) -> List<ReplyBlock> = ::parseReply) {
    private val recent = linkedMapOf<String, Rendered>()

    fun cached(key: String, text: String) = recent[key]?.takeIf { it.source == text }?.blocks

    // A terminal snapshot replaces the streaming collector: no throttle, and
    // cancellation prevents unfinished worker results from reaching the UI.
    suspend fun render(
        key: String,
        sources: Flow<String>,
        completed: Boolean,
        current: () -> String,
        display: (List<ReplyBlock>) -> Unit,
    ) {
        sources.conflate().collect { source ->
            val previous = recent[key]
            val result = previous?.takeIf { it.source == source && (!completed || !it.incremental) }
                ?: withContext(Dispatchers.Default) {
                    val tail = if (completed) null else previous?.appendTail(source)
                    val blocks = tail ?: parse(source).mapIndexed { index, block ->
                        previous?.blocks?.getOrNull(index)?.takeIf { it == block } ?: block
                    }
                    Rendered(source, blocks, tail != null)
                }
            if (source == current()) {
                recent.remove(key)
                recent[key] = result
                if (recent.size > 24) recent.remove(recent.keys.first())
                display(result.blocks)
            }
            if (!completed) delay(80)
        }
    }
}

private class ReplyTree(private val source: String) {
    private val result = mutableListOf<ReplyBlock>()
    private var remaining = 4096

    fun blocks(root: Node): List<ReplyBlock> {
        children(root, 0, quote = false, indent = 0)
        return result
    }

    private fun children(parent: Node, depth: Int, quote: Boolean, indent: Int) {
        check(depth <= MAX_DEPTH)
        var number = (parent as? OrderedList)?.markerStartNumber ?: 1
        var child = parent.firstChild
        while (child != null) {
            check(--remaining >= 0 && result.size < 256)
            val node = child
            child = node.next
            if (parent is OrderedList || parent is BulletList) {
                val marker = if (parent is OrderedList) "${number++}." else "•"
                val first = result.size
                children(node, depth + 1, quote, indent + 1)
                if (first == result.size) result += ReplyBlock(AnnotatedString(""), quote = quote, indent = indent + 1)
                result[first] = result[first].copy(marker = marker + result[first].marker)
                continue
            }
            val block = when (node) {
                is BlockQuote, is OrderedList, is BulletList -> {
                    children(node, depth + 1, quote || node is BlockQuote, indent)
                    continue
                }
                is Paragraph, is Heading -> {
                    val body = buildAnnotatedString { inline(node, depth + 1) }
                    // Don't trim a plain one-line reply when Markdown takes over.
                    if (depth == 0 && node is Paragraph && node.firstChild is Text &&
                        node.firstChild.next == null && source.trim() == body.text
                    ) ReplyBlock(AnnotatedString(source))
                    else ReplyBlock(body, heading = (node as? Heading)?.level ?: 0)
                }
                is FencedCodeBlock -> {
                    // CommonMark synthesizes a final LF even for an unfinished streamed line.
                    val code = if (node.closingFenceLength == null && !source.endsWith('\n') &&
                        !source.endsWith('\r')
                    ) node.literal.removeSuffix("\n") else node.literal
                    ReplyBlock(AnnotatedString(code), language = node.info.takeWhile { !it.isWhitespace() },
                        openFence = node.closingFenceLength == null && depth == 0)
                }
                is TableBlock -> ReplyBlock(AnnotatedString(""), table = table(node, depth))
                is IndentedCodeBlock -> ReplyBlock(AnnotatedString(node.literal), language = "")
                is HtmlBlock -> ReplyBlock(AnnotatedString(node.literal))
                is ThematicBreak -> ReplyBlock(AnnotatedString("────"))
                is LinkReferenceDefinition -> continue
                else -> error("Unsupported block")
            }
            result += block.copy(quote = quote, indent = indent)
        }
    }

    private fun table(block: TableBlock, depth: Int): List<List<ReplyCell>> {
        fun Node.nodes() = generateSequence(firstChild) { it.next }
        return block.nodes().flatMap { it.nodes() }.map { row ->
            row.nodes().map { cell ->
                check(--remaining >= 0 && cell is TableCell)
                val align = when (cell.alignment) {
                    TableCell.Alignment.RIGHT -> TextAlign.Right
                    TableCell.Alignment.CENTER -> TextAlign.Center
                    TableCell.Alignment.LEFT -> TextAlign.Left
                    else -> TextAlign.Start
                }
                ReplyCell(buildAnnotatedString { inline(cell, depth + 1) }, align)
            }.toList()
        }.toList()
    }

    private fun AnnotatedString.Builder.inline(parent: Node, depth: Int, alt: Boolean = false) {
        check(depth <= MAX_DEPTH)
        var child = parent.firstChild
        while (child != null) {
            check(--remaining >= 0)
            val node = child
            child = node.next
            when (node) {
                is Text -> append(node.literal)
                is HtmlInline -> append(node.literal)
                is HardLineBreak, is SoftLineBreak -> append('\n')
                is Code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(node.literal) }
                is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    inline(node, depth + 1, alt)
                }
                is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    inline(node, depth + 1, alt)
                }
                is Image -> inline(node, depth + 1, alt = true)
                is Link -> {
                    val start = length
                    inline(node, depth + 1, alt)
                    if (alt) continue
                    val url = webLink(node.destination)
                    if (length == start) append(node.destination)
                    if (url != null) {
                        addStringAnnotation(WEB_LINK, url, start, length)
                    } else if ((node.firstChild as? Text)?.literal != node.destination && node.firstChild != null) {
                        append(" (${node.destination})")
                    }
                }
                else -> error("Unsupported inline")
            }
        }
    }
}
