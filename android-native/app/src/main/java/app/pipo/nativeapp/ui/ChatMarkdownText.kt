package app.pipo.nativeapp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.net.URI
import org.commonmark.ext.autolink.AutolinkExtension
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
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
import org.commonmark.node.Text as MarkdownText
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser

// One immutable parser configuration, reused for streaming message revisions.
private val chatMarkdownParser: Parser by lazy {
    Parser.builder().extensions(
        listOf(TablesExtension.create(), StrikethroughExtension.create(), AutolinkExtension.create()),
    ).build()
}

private const val maxStyledMarkdownLength = 160_000
private const val maxStyledMarkdownNodes = 12_000
private const val maxStyledMarkdownDepth = 24

@Composable
internal fun ChatMarkdownText(
    text: String,
    color: Color,
    fontSize: TextUnit = 15.sp,
    lineHeight: TextUnit = 23.sp,
    linkColor: Color = Color(0xFF8ECFFF),
) {
    val document = remember(text) {
        if (text.length > maxStyledMarkdownLength) null else {
            try {
                chatMarkdownParser.parse(text).takeIf(::hasSafeMarkdownShape)
            } catch (_: StackOverflowError) {
                // Preserve the complete source if adversarial nesting reaches the parser's stack.
                null
            }
        }
    }
    val uriHandler = LocalUriHandler.current
    val openLink: (String) -> Unit = remember(uriHandler) {
        { destination ->
            if (safeMarkdownUrl(destination) != null) {
                try {
                    uriHandler.openUri(destination)
                } catch (_: IllegalArgumentException) {
                    // No installed activity can handle this HTTP(S) link.
                }
            }
        }
    }
    val style = MarkdownStyle(color, fontSize, lineHeight, linkColor, openLink)
    SelectionContainer {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            if (document == null) {
                // Size/depth protection changes presentation only; no source text is discarded.
                MarkdownPlainSource(text, style)
            } else {
                MarkdownBlocks(document, style)
            }
        }
    }
}

private data class MarkdownStyle(
    val color: Color,
    val fontSize: TextUnit,
    val lineHeight: TextUnit,
    val linkColor: Color,
    val openLink: (String) -> Unit,
)

// Iterative traversal prevents the validation itself from recursing through untrusted input.
private fun hasSafeMarkdownShape(root: Node): Boolean {
    var node: Node? = root
    var depth = 0
    var count = 0
    while (node != null) {
        if (++count > maxStyledMarkdownNodes || depth > maxStyledMarkdownDepth) return false
        if (node is TableRow && markdownChildren(node).size > 32) return false
        val child = node.firstChild
        if (child != null) {
            node = child
            depth++
        } else {
            while (node != null && node !== root && node.next == null) {
                node = node.parent
                depth--
            }
            if (node === root || node == null) break
            node = node.next
        }
    }
    return true
}

private fun markdownChildren(parent: Node): List<Node> = buildList {
    var child = parent.firstChild
    while (child != null) {
        add(child)
        child = child.next
    }
}

@Composable
private fun MarkdownBlocks(parent: Node, style: MarkdownStyle) {
    for (node in markdownChildren(parent)) {
        when (node) {
            is Paragraph -> MarkdownInlineText(node, style)
            is Heading -> MarkdownInlineText(
                node,
                style.copy(
                    fontSize = style.fontSize * when (node.level) {
                        1 -> 1.3f
                        2 -> 1.2f
                        3 -> 1.1f
                        else -> 1.0f
                    },
                    lineHeight = style.lineHeight * 1.12f,
                ),
                modifier = Modifier.semantics { heading() },
                bold = true,
            )
            is BlockQuote -> Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                Box(Modifier.width(3.dp).fillMaxHeight().background(style.linkColor.copy(alpha = 0.65f)))
                Column(
                    Modifier.weight(1f).padding(start = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) { MarkdownBlocks(node, style) }
            }
            is BulletList, is OrderedList -> MarkdownList(node, style)
            is FencedCodeBlock -> MarkdownCodeBlock(node.literal, node.info, style)
            is IndentedCodeBlock -> MarkdownCodeBlock(node.literal, "", style)
            is TableBlock -> MarkdownTable(node, style)
            is ThematicBreak -> Box(
                Modifier.fillMaxWidth().padding(vertical = 4.dp).height(1.dp)
                    .background(style.color.copy(alpha = 0.24f)),
            )
            is HtmlBlock -> Text(node.literal, color = style.color, fontSize = style.fontSize, lineHeight = style.lineHeight)
            is LinkReferenceDefinition -> Unit // Resolved by CommonMark into Link nodes at each use.
            else -> MarkdownBlocks(node, style)
        }
    }
}

@Composable
private fun MarkdownList(node: Node, style: MarkdownStyle) {
    val orderedStart = (node as? OrderedList)?.markerStartNumber ?: 1
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        markdownChildren(node).forEachIndexed { index, item ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(
                    if (node is OrderedList) "${orderedStart.toLong() + index}." else "•",
                    color = style.color,
                    fontSize = style.fontSize,
                    lineHeight = style.lineHeight,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    MarkdownBlocks(item, style)
                }
            }
        }
    }
}

@Composable
private fun MarkdownInlineText(
    node: Node,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
    bold: Boolean = false,
    textAlign: TextAlign = TextAlign.Start,
) {
    val content = remember(node, style.color, style.linkColor, style.openLink) {
        buildAnnotatedString { appendMarkdownChildren(node, style) }
    }
    Text(
        content,
        modifier = modifier,
        color = style.color,
        fontSize = style.fontSize,
        lineHeight = style.lineHeight,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
        textAlign = textAlign,
    )
}

private fun AnnotatedString.Builder.appendMarkdownChildren(parent: Node, style: MarkdownStyle) {
    for (node in markdownChildren(parent)) {
        when (node) {
            is MarkdownText -> append(node.literal)
            is SoftLineBreak, is HardLineBreak -> append('\n')
            is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { appendMarkdownChildren(node, style) }
            is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { appendMarkdownChildren(node, style) }
            is Strikethrough -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { appendMarkdownChildren(node, style) }
            is Code -> withStyle(
                SpanStyle(fontFamily = FontFamily.Monospace, background = style.color.copy(alpha = 0.1f)),
            ) { append(node.literal) }
            is Link -> appendMarkdownLink(node.destination, style) {
                val rawLabel = (node.firstChild as? MarkdownText)?.takeIf { it.next == null }?.literal
                val compactLabel = rawLabel?.let { compactMarkdownLinkLabel(it, node.destination) }
                if (compactLabel != null) append(compactLabel) else appendMarkdownChildren(node, style)
            }
            is Image -> appendMarkdownLink(node.destination, style) {
                append("图片：")
                if (node.firstChild == null) append("查看图片") else appendMarkdownChildren(node, style)
            }
            is HtmlInline -> append(node.literal)
            else -> appendMarkdownChildren(node, style)
        }
    }
}

/** Keep the actual URL in the link annotation, including for legacy double-wrapped citations. */
private fun compactMarkdownLinkLabel(label: String, destination: String): String? {
    if (safeMarkdownUrl(destination) == null) return null
    val text = label.trim()
    if (text == destination || "https://$text" == destination || "http://$text" == destination) {
        return "打开链接"
    }
    // Older citation conversion flattened [title](url) into a visible "title (url)" label.
    val urlStart = text.indexOf(destination)
    if (urlStart < 0 || text.substring(urlStart + destination.length).any { !it.isWhitespace() && it != ')' }) {
        return null
    }
    val prefix = text.substring(0, urlStart).trim()
    if (!prefix.endsWith('(')) return null
    val title = prefix.dropLast(1).trim().trim('(', ')').trim()
    val host = runCatching { URI(destination).host }.getOrNull()
    return if (title.isBlank() || title.equals(host, ignoreCase = true) ||
        title.removePrefix("www.").equals(host?.removePrefix("www."), ignoreCase = true)) "查看来源" else title
}

private fun AnnotatedString.Builder.appendMarkdownLink(
    destination: String,
    style: MarkdownStyle,
    label: AnnotatedString.Builder.() -> Unit,
) {
    val url = safeMarkdownUrl(destination)
    if (url == null) {
        label()
    } else {
        withLink(
            LinkAnnotation.Url(
                url,
                TextLinkStyles(SpanStyle(color = style.linkColor, textDecoration = TextDecoration.Underline)),
            ) { style.openLink(url) },
        ) { label() }
    }
}

private fun safeMarkdownUrl(destination: String): String? {
    val uri = try {
        URI(destination)
    } catch (_: java.net.URISyntaxException) {
        return null
    }
    return destination.takeIf {
        (uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true)) &&
            !uri.rawAuthority.isNullOrBlank() && !uri.isOpaque
    }
}

@Composable
private fun MarkdownCodeBlock(code: String, info: String, style: MarkdownStyle) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(code) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().background(style.color.copy(alpha = 0.07f), RoundedCornerShape(7.dp))
            .border(0.5.dp, style.color.copy(alpha = 0.15f), RoundedCornerShape(7.dp)),
    ) {
        DisableSelection {
            Row(
                Modifier.fillMaxWidth().padding(start = 10.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    info.substringBefore(' ').ifBlank { "代码" },
                    modifier = Modifier.weight(1f),
                    color = style.color,
                    fontSize = 11.sp,
                    maxLines = 1,
                )
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(code))
                    copied = true
                }) {
                    Text(if (copied) "已复制" else "复制", color = style.linkColor, fontSize = 12.sp)
                }
            }
        }
        Text(
            code,
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
            color = style.color,
            fontSize = style.fontSize,
            lineHeight = style.lineHeight,
            fontFamily = FontFamily.Monospace,
            softWrap = false,
        )
    }
}

@Composable
private fun MarkdownTable(table: TableBlock, style: MarkdownStyle) {
    val rows = remember(table) {
        markdownChildren(table).flatMap(::markdownChildren).filterIsInstance<TableRow>()
            .map { markdownChildren(it).filterIsInstance<TableCell>() }
    }
    val columnCount = rows.maxOfOrNull { it.size } ?: return
    if (columnCount == 0) return
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // One/two columns share the actual available width and wrap naturally. Larger
        // tables retain readable cells and scroll as a whole, with identical column widths.
        val columnWidth = if (columnCount <= 2) maxWidth / columnCount else (maxWidth / columnCount).coerceAtLeast(120.dp)
        Column(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                .semantics { collectionInfo = CollectionInfo(rows.size, columnCount) },
        ) {
            rows.forEachIndexed { rowIndex, cells ->
                Row(Modifier.height(IntrinsicSize.Min)) {
                    repeat(columnCount) { columnIndex ->
                        val cell = cells.getOrNull(columnIndex)
                        Box(
                            Modifier.width(columnWidth).fillMaxHeight()
                                .background(if (cell?.isHeader == true) style.color.copy(alpha = 0.09f) else Color.Transparent)
                                .border(0.5.dp, style.color.copy(alpha = 0.23f))
                                .semantics {
                                    collectionItemInfo = CollectionItemInfo(rowIndex, 1, columnIndex, 1)
                                    if (cell?.isHeader == true) heading()
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        ) {
                            if (cell != null) MarkdownInlineText(
                                cell,
                                style,
                                modifier = Modifier.fillMaxWidth(),
                                bold = cell.isHeader,
                                textAlign = when (cell.alignment) {
                                    TableCell.Alignment.CENTER -> TextAlign.Center
                                    TableCell.Alignment.RIGHT -> TextAlign.End
                                    else -> TextAlign.Start
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MarkdownPlainSource(source: String, style: MarkdownStyle) {
    val chunks = remember(source) {
        buildList {
            var start = 0
            while (start < source.length) {
                var end = (start + 16_000).coerceAtMost(source.length)
                if (end < source.length) {
                    val newline = source.lastIndexOf('\n', end - 1)
                    if (newline >= start) end = newline + 1
                    else if (source[end - 1].isHighSurrogate()) end--
                }
                add(source.substring(start, end))
                start = end
            }
        }
    }
    Column {
        for (chunk in chunks) Text(chunk, color = style.color, fontSize = style.fontSize, lineHeight = style.lineHeight)
    }
}
