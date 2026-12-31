package dev.codexui.ui.conversation

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.codexui.domain.StreamItem
import dev.codexui.ui.settings.touchTarget

@Composable
internal fun CopyAction(label: String, text: String) {
    val clipboard = LocalClipboardManager.current
    val target = touchTarget()
    IconButton(
        onClick = { clipboard.setText(AnnotatedString(text)) },
        modifier = Modifier.sizeIn(minWidth = target, minHeight = target),
    ) { Icon(Icons.Outlined.ContentCopy, contentDescription = label) }
}

@Composable
internal fun MarkdownReply(item: StreamItem, renderer: ReplyRenderer) {
    // Recheck each delta. Leaving this branch starts parsing the full source;
    // returning to it on correction disposes the old collector and link dialog.
    if (isShortPlainReply(item.text)) {
        SelectionContainer { Text(item.text, style = MaterialTheme.typography.bodyLarge) }
        return
    }
    val latest by rememberUpdatedState(item.text)
    var blocks by remember(renderer, item.key) { mutableStateOf(renderer.cached(item.key, item.text)) }
    LaunchedEffect(renderer, item.key, item.completed) {
        renderer.render(item.key, snapshotFlow { latest }, item.completed, { latest }) { blocks = it }
    }
    var link by remember(item.key) { mutableStateOf<String?>(null) }
    val onLink = remember(item.key) { { url: String -> link = url } }
    val content = blocks
    if (content == null) {
        SelectionContainer { Text(item.text) }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            content.forEach { block ->
                RenderBlock(block, onLink)
            }
        }
    }
    link?.let { url -> ConfirmLink(url) { link = null } }
}

@Composable
private fun RenderBlock(block: ReplyBlock, onLink: (String) -> Unit) {
    Row(Modifier.padding(start = (block.indent.coerceAtMost(4) * 6).dp)) {
        if (block.quote) Text("▏", color = LocalContentColor.current.copy(alpha = 0.75f))
        if (block.marker.isNotEmpty()) Text(block.marker, Modifier.padding(end = 6.dp))
        when {
            block.language != null -> CodeBlock(block.language, block.body.text)
            block.table.isNotEmpty() -> ReplyTable(block.table, onLink)
            else -> Prose(block, onLink)
        }
    }
}

@Composable
private fun Prose(block: ReplyBlock, onLink: (String) -> Unit) {
    val type = MaterialTheme.typography
    val style = when (block.heading) {
        0 -> type.bodyLarge
        1 -> type.headlineSmall
        2 -> type.titleLarge
        else -> type.titleMedium
    }
    SelectionContainer {
        Text(styledText(block.body, onLink), style = style, fontWeight = if (block.heading > 0) FontWeight.Bold else null)
    }
}

@Composable
private fun styledText(body: AnnotatedString, onLink: (String) -> Unit): AnnotatedString {
    val open by rememberUpdatedState(onLink)
    val tint = LocalContentColor.current.copy(alpha = 0.12f)
    return remember(body, tint) {
        val links = body.getStringAnnotations(WEB_LINK, 0, body.length)
        val code = body.spanStyles.filter { it.item.fontFamily == FontFamily.Monospace }
        if (links.isEmpty() && code.isEmpty()) body else buildAnnotatedString {
            append(body)
            for (span in code) addStyle(SpanStyle(background = tint), span.start, span.end)
            for (target in links) {
                val styles = TextLinkStyles(style = SpanStyle(textDecoration = TextDecoration.Underline))
                addLink(LinkAnnotation.Clickable(target.item, styles) { open(target.item) }, target.start, target.end)
            }
        }
    }
}

@Composable
private fun ReplyTable(rows: List<List<ReplyCell>>, onLink: (String) -> Unit) {
    val style = MaterialTheme.typography.bodyMedium
    val em = with(LocalDensity.current) { style.fontSize.toDp() }
    // All rows share one viewport. Cap long columns and let their text wrap.
    val widths = remember(rows, em) {
        rows.first().indices.map { col ->
            val units = rows.maxOf { row -> row[col].text.text.sumOf { if (it.code < 128) 0.65 else 1.0 } }
            em * units.toFloat().coerceIn(4f, 14f) + 16.dp
        }
    }
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.testTag("replyTable").horizontalScroll(rememberScrollState())) {
            rows.forEachIndexed { index, cells ->
                val alpha = when {
                    index == 0 -> 0.13f
                    index % 2 == 0 -> 0.05f
                    else -> 0f
                }
                Row(Modifier.background(LocalContentColor.current.copy(alpha = alpha))) {
                    cells.forEachIndexed { col, cell ->
                        SelectionContainer {
                            Text(
                                styledText(cell.text, onLink),
                                modifier = Modifier.width(widths[col]).padding(horizontal = 8.dp, vertical = 6.dp),
                                style = style, textAlign = cell.alignment,
                                fontWeight = if (index == 0) FontWeight.Bold else null,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeBlock(language: String, code: String) {
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.padding(horizontal = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(language.ifBlank { "代码" }, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                CopyAction("复制代码", code)
            }
            SelectionContainer {
                Text(
                    code, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.fillMaxWidth().testTag("replyCode").horizontalScroll(rememberScrollState()),
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun ConfirmLink(url: String, close: () -> Unit) {
    val handler = LocalUriHandler.current
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = close,
        title = {
            dev.codexui.ui.DisableDialogWindowAnimation()
            Text("打开外部链接？")
        },
        text = {
            SelectionContainer { Text(url, Modifier.verticalScroll(rememberScrollState())) }
        },
        confirmButton = {
            TextButton(onClick = {
                close()
                try {
                    handler.openUri(url)
                } catch (_: IllegalArgumentException) {
                    Toast.makeText(context, "无法打开此链接", Toast.LENGTH_SHORT).show()
                } catch (_: SecurityException) {
                    Toast.makeText(context, "系统不允许打开此链接", Toast.LENGTH_SHORT).show()
                }
            }) { Text("打开") }
        },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}
