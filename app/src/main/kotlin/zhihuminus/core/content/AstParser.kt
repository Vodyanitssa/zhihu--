package com.zhihuminus.core.content

import com.zhihuminus.core.util.unwrapZhihuRedirectUrl
import com.zhihuminus.navigation.Video
import com.zhihuminus.navigation.resolveContent
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

object AstParser {
    fun parseContent(text: String): List<ContentNode> {
        val document = Jsoup.parseBodyFragment(text)
        val result = mutableListOf<ContentNode>()
        val inlineBuffer = mutableListOf<InlineNode>()

        // 散落的文本与行内元素（如评论里的 @ 提及）要合并成同一段落，不能各自成块
        fun flushInline() {
            if (inlineBuffer.any { it !is InlineNode.LineBreak }) {
                result.add(ContentNode.Paragraph(content = inlineBuffer.toList()))
            }
            inlineBuffer.clear()
        }

        for (node in document.body().childNodes()) {
            when {
                node is TextNode && node.isBlank -> Unit

                isInlineNode(node) -> inlineBuffer.addAll(parseInline(node))

                node is Element -> {
                    flushInline()
                    result.addAll(parseBlock(node))
                }
            }
        }
        flushInline()
        return result
    }

    private val MULTI_NEWLINE_REGEX = Regex("(<br\\s*/?>|\\r?\\n)+", RegexOption.IGNORE_CASE)

    fun parseInline(text: String): List<InlineNode> {
        if (text.isBlank()) return emptyList()
        val normalized = text.replace(MULTI_NEWLINE_REGEX, "<br/>")
        val document = Jsoup.parseBodyFragment(normalized)
        val bodyNodes = document.body().childNodes()
        val result = mutableListOf<InlineNode>()
        for (node in bodyNodes) {
            val inlineNodes = parseInline(node)
            if (inlineNodes.isNotEmpty()) {
                if (result.isNotEmpty() && node is Element && (node.tagName() == "p" || node.tagName() == "div")) {
                    result.add(InlineNode.LineBreak)
                }
                result.addAll(inlineNodes)
            }
        }
        return result
    }

    fun parseInline(node: Node): List<InlineNode> = when (node) {
        is TextNode -> parseText(node.text())

        is Element -> when (node.tagName()) {
            "strong", "b" -> listOf(
                InlineNode.Bold(
                    children = node.childNodes().flatMap(::parseInline),
                ),
            )

            "i" -> listOf(
                InlineNode.Italic(
                    children = node.childNodes().flatMap(::parseInline),
                ),
            )

            "span", "p", "div" -> node.childNodes().flatMap(::parseInline)

            "br" -> listOf(InlineNode.LineBreak)

            "code" -> listOf(
                InlineNode.Code(
                    text = node.text(),
                ),
            )

            // 知乎用 eeimg="1" 的 img 渲染行内 LaTeX 公式，其余行内 img 忽略（无文本内容）
            "img" -> {
                val isFormula = node.attr("eeimg") == "1" || node.attr("eeimg") == "2"
                if (isFormula) {
                    listOf(
                        InlineNode.Formula(
                            url = node.attr("src"),
                        ),
                    )
                } else {
                    emptyList()
                }
            }

            "a" -> {
                if (node.className() == "hash_tag") {
                    return emptyList()
                }
                val url = node.attr("href").ifBlank { null }?.let(::unwrapZhihuRedirectUrl)
                if (url != null) {
                    listOf(
                        InlineNode.Link(
                            name = node.text(),
                            url = url,
                        ),
                    )
                } else {
                    parseText(node.text())
                }
            }

            "sup" -> {
                val dataText = node.attr("data-text").trim()
                val dataUrl = node.attr("data-url").trim()
                val isReference = node.attr("data-draft-type") == "reference" ||
                    dataText.isNotEmpty() ||
                    dataUrl.isNotEmpty()
                if (isReference) {
                    val numero = node.attr("data-numero").trim()
                    val label = node.text().trim().ifBlank {
                        if (numero.isNotEmpty()) "[$numero]" else "[*]"
                    }
                    listOf(
                        InlineNode.Footnote(
                            label = label,
                            text = dataText,
                            url = dataUrl,
                        ),
                    )
                } else {
                    parseText(node.text())
                }
            }

            else -> parseText(node.text())
        }

        else -> emptyList()
    }

    private fun parseText(text: String): List<InlineNode> {
        val result = mutableListOf<InlineNode>()
        val textBuffer = StringBuilder()
        var i = 0
        while (i < text.length) {
            if (text[i] == '\n') {
                if (textBuffer.isNotEmpty()) {
                    result.add(InlineNode.Text(textBuffer.toString()))
                    textBuffer.clear()
                }
                result.add(InlineNode.LineBreak)
                i++
                continue
            }
            if (text[i] == '[') {
                val closeIdx = text.indexOf(']', i + 1)
                if (closeIdx != -1) {
                    val key = text.substring(i, closeIdx + 1)
                    if (EmojiManager.mapping.containsKey(key)) {
                        if (textBuffer.isNotEmpty()) {
                            result.add(InlineNode.Text(textBuffer.toString()))
                            textBuffer.clear()
                        }
                        result.add(
                            InlineNode.Emoji(
                                name = key,
                            ),
                        )
                        i = closeIdx + 1
                        continue
                    }
                }
            }
            textBuffer.append(text[i])
            i++
        }
        if (textBuffer.isNotEmpty()) {
            result.add(InlineNode.Text(textBuffer.toString()))
        }
        return result
    }

    // 顶层节点中应并入段落的内容；视频、评论图片与链接卡片的 a 仍按块级解析
    private fun isInlineNode(node: Node): Boolean = when (node) {
        is TextNode -> true

        is Element -> when (node.tagName()) {
            "a" ->
                !node.hasClass("video-box") &&
                    !node.hasClass("comment_img") &&
                    !node.hasClass("comment_sticker") &&
                    node.attr("data-draft-type") != "link-card"

            "img" -> node.attr("eeimg") == "1" || node.attr("eeimg") == "2"

            "strong", "b", "i", "span", "code", "sup", "br" -> true

            else -> false
        }

        else -> false
    }

    private fun parseBlock(element: Element): List<ContentNode> = when (element.tagName()) {
        "h1", "h2", "h3", "h4", "h5", "h6" -> {
            listOf(
                ContentNode.Heading(
                    level = element.tagName().substring(1).toInt(),
                    content = element.text(),
                ),
            )
        }

        "p" -> {
            val childNodes = element.childNodes()
            val isFormula = childNodes.size == 2 &&
                childNodes[0] is Element &&
                (childNodes[0] as Element).tagName() == "img" &&
                (childNodes[0] as Element).attr("eeimg") != ""
            if (isFormula) {
                listOfNotNull(ContentNode.Formula(url = childNodes[0].attr("src")))
            } else {
                listOf(
                    ContentNode.Paragraph(
                        content = element.childNodes().flatMap { node ->
                            if (element.className() == "ztext-empty-paragraph") {
                                emptyList()
                            } else {
                                parseInline(node)
                            }
                        },
                    ),
                )
            }
        }

        "blockquote" -> {
            listOf(ContentNode.Quote(content = element.childNodes().flatMap { node -> parseInline(node) }))
        }

        "pre" -> {
            listOfNotNull(parseCode(element))
        }

        "div" -> {
            val blocks = buildList {
                element.children().forEach {
                    if (it.tagName() == "p" || it.tagName() == "pre") {
                        addAll(parseBlock(it))
                    }
                }
            }
            if (blocks.isEmpty() && element.text().isNotBlank()) {
                listOf(ContentNode.Paragraph(content = parseInline(element)))
            } else {
                blocks
            }
        }

        "ol", "ul" -> {
            val items = element.children().map { node -> parseList(node) }
            listOf(
                ContentNode.Listing(
                    items = items,
                    isSorted = element.tagName() == "ol",
                ),
            )
        }

        "figure" -> {
            val image = element.selectFirst("img") ?: return emptyList()
            listOfNotNull(parseImage(image))
        }

        "img" -> {
            val isFormula = element.attr("eeimg") == "1" || element.attr("eeimg") == "2"
            if (isFormula) {
                listOfNotNull(
                    ContentNode.Formula(
                        url = element.attr("src").takeIf { it.isNotBlank() } ?: "",
                    ),
                )
            } else {
                listOfNotNull(parseImage(element))
            }
        }

        "a" -> {
            listOfNotNull(
                if (element.hasClass("video-box")) {
                    parseVideo(element)
                } else if (element.hasClass("comment_img") || element.hasClass("comment_sticker")) {
                    parseImage(element)
                } else {
                    parseLink(element)
                },
            )
        }

        "table" -> listOfNotNull(parseTable(element))

        "hr" -> listOf(ContentNode.Splitter)

        else -> emptyList()
    }

    private fun parseList(node: Node): ContentNode {
        if (node is Element && (node.tagName() == "ul" || node.tagName() == "ol")) {
            return ContentNode.Listing(
                items = node.childNodes().map { node -> parseList(node) },
                isSorted = node.tagName() == "ol",
            )
        }
        return ContentNode.Paragraph(
            content = node.childNodes().flatMap { node -> parseInline(node) },
        )
    }

    private fun parseImage(element: Element): ContentNode.Image? {
        // 知乎使用 a 渲染评论图片，因此最终可能需要用 href
        // 知乎动图的 data-original 是静态 JPEG（_r.jpg），动图地址只出现在 src/href 上，故优先 .gif 候选
        val candidates = listOfNotNull(
            element.attr("data-original").takeIf { it.isNotBlank() },
            element.attr("src").takeIf { it.isNotBlank() },
            element.attr("href").takeIf { it.isNotBlank() },
        )
        val rawWidth = parsePositiveDimension(element, "data-rawwidth", "data-width", "width")
        val rawHeight = parsePositiveDimension(element, "data-rawheight", "data-height", "height")
        val (width, height) = if (rawWidth != null && rawHeight != null) {
            rawWidth to rawHeight
        } else {
            null to null
        }
        return ContentNode.Image(
            url = (candidates.firstOrNull { it.isGifUrl() } ?: candidates.firstOrNull()) ?: return null,
            caption = element
                .children()
                .firstOrNull { it.tagName() == "figcaption" }
                ?.text()
                ?.ifBlank { null },
            width = width,
            height = height,
        )
    }

    private fun parsePositiveDimension(element: Element, vararg attrs: String): Int? = attrs
        .firstNotNullOfOrNull { attr ->
            element
                .attr(attr)
                .trim()
                .toIntOrNull()
                ?.takeIf { it > 0 }
        }

    private fun parseVideo(element: Element): ContentNode.Video? {
        val href = element.attr("href")
        val videoId = href.takeIf { it.isNotBlank() }?.let { destination ->
            val resolved = resolveContent(destination)
            if (resolved is Video) resolved.id else null
        } ?: element.attr("data-lens-id").toLongOrNull() ?: return null
        val coverUrl = element.selectFirst("img")?.let { image ->
            extractImageUrl(image::attr)
        } ?: element.attr("data-poster").ifBlank { null }
        return ContentNode.Video(
            videoId = videoId,
            caption = element.attr("data-name").ifBlank { null },
            coverUrl = coverUrl,
        )
    }

    private fun parseLink(element: Element): ContentNode.Link? {
        val content = element.text().ifBlank { return null }
        val url = element.attr("href").ifBlank { return null }
        return ContentNode.Link(
            content = content,
            url = unwrapZhihuRedirectUrl(url),
            isCard = element.attr("data-draft-type") == "link-card",
        )
    }

    private fun parseCode(element: Element): ContentNode.Code {
        val code = element.selectFirst("code") ?: element
        val language = code
            .classNames()
            .firstOrNull { it.startsWith("language-") }
            ?.removePrefix("language-")
            ?.ifBlank { null }
            ?: "text"
        return ContentNode.Code(
            // wholeText() 比 text() 更适合代码，因为需要保留换行和缩进
            content = code.wholeText().trimEnd(),
            language = language,
        )
    }

    private fun parseTable(element: Element): ContentNode.Table? {
        val rowElements = element.select("tr")
        if (rowElements.isEmpty()) {
            return null
        }
        val rows = rowElements
            .mapNotNull { row ->
                val cells = row
                    .children()
                    .filter {
                        it.tagName() == "th" || it.tagName() == "td"
                    }.map { cell ->
                        ContentNode.TableCell(
                            content = cell.text().trim(),
                            isHeader = cell.tagName() == "th",
                        )
                    }
                if (cells.isNotEmpty()) ContentNode.TableRow(cells) else null
            }
        if (rows.isEmpty()) {
            return null
        }
        val hasThead = element.selectFirst("thead > tr") != null
        val header = when {
            hasThead -> rows.firstOrNull()
            rows.first().content.all(ContentNode.TableCell::isHeader) -> rows.first()
            else -> null
        }
        return ContentNode.Table(
            rows = rows,
            header = header,
        )
    }
}

private fun String.isGifUrl(): Boolean =
    substringBefore('?').substringBefore('#').endsWith(".gif", ignoreCase = true)

fun extractImageUrl(attribute: (String) -> String): String? =
    attribute("data-original-token")
        .takeIf { it.startsWith("v2-") }
        ?.let { "https://pic1.zhimg.com/$it" }
        ?: attribute("data-original").takeIf { it.isNotBlank() }
        ?: attribute("data-default-watermark-src").takeIf { it.isNotBlank() }
        ?: attribute("data-actualsrc").takeIf { it.isNotBlank() }
        ?: attribute("data-thumbnail").takeIf { it.isNotBlank() }
        ?: attribute("src").takeIf { it.isNotBlank() }
