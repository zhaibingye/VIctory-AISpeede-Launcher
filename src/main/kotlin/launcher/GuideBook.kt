// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.net.URI

/** A reader choice only. Switching the article must never change a launch or installation. */
internal enum class Guide(val label: String, val path: String) {
    START("新手指南", "getting-started.md"),
    DARNER("Darner 键鼠", "controls/darner.md"),
    LARP("LarpCity 键鼠", "controls/larpcity.md"),
    XBOX("Xbox 手柄", "controls/gamepad.md"),
    PS("PS 手柄", "controls/gamepad.md"),
    COMPARE("按键对照", "controls/README.md"),
    FLIGHT("飞行", "controls/flight.md");

    val chapters by lazy {
        val stream = checkNotNull(javaClass.getResourceAsStream("/docs/$path")) { "缺少教程文件 $path" }
        stream.bufferedReader(Charsets.UTF_8).use { parseChapters(this, it.readLines()) }
    }

    val first get() = GuidePageId(this, if (this == COMPARE) chapters.indexOfFirst { it.title.contains("手柄图标") }.coerceAtLeast(0) else 0)

    fun resolve(link: String): GuidePageId {
        val uri = URI("/$path").resolve(link)
        val book = if (uri.path == "/$path") this else entries.first { uri.path == "/${it.path}" }
        val anchor = uri.fragment ?: return book.first
        return GuidePageId(book, book.chapters.indexOfFirst { it.title == anchor }.also {
            require(it >= 0) { "找不到教程章节 $link" }
        })
    }

    companion object {
        fun keyboard(adapter: TranslatorAdapter) = if (adapter == DarnerAdapter) DARNER else LARP
    }
}

internal data class GuidePageId(val book: Guide, val number: Int) {
    val chapter get() = book.chapters[number]
    val tab get() = if (book == Guide.START) LaunchTab.GUIDE else LaunchTab.KEYS
    val anchor get() = "${book.name}-$number"
    fun offset(delta: Int) = (number + delta).takeIf { it in book.chapters.indices }?.let { GuidePageId(book, it) }
}

internal class GuideReader(adapter: TranslatorAdapter) {
    private var start by mutableStateOf(Guide.START.first)
    private var keys by mutableStateOf(Guide.keyboard(adapter).first)
    fun current(tab: LaunchTab) = if (tab == LaunchTab.GUIDE) start else keys
    fun follow(adapter: TranslatorAdapter) { keys = Guide.keyboard(adapter).first }
    fun select(id: GuidePageId) {
        if (id.book == Guide.START) start = id else keys = id
    }
}

internal data class GuideSpan(val text: String, val bold: Boolean, val key: Boolean = false, val link: String? = null)
internal typealias GuideText = List<GuideSpan>
internal fun GuideText.plain() = joinToString("") { it.text }
internal data class Chapter(val title: String, val blocks: List<GuideBlock>)
internal enum class BlockKind { TEXT, STEP, BULLET, HEADER, ROW, TREE }

internal data class GuideBlock(
    val kind: BlockKind,
    val cells: List<GuideText>,
    val step: String = "",
    val headers: List<String> = emptyList()
) {
    val plain = cells.joinToString("  ") { it.plain() }
    val source = cells.flatten().any { it.link?.startsWith("https://") == true }
}

internal data class GuideMatch(val page: GuidePageId, val block: Int, val excerpt: String)

internal fun findGuides(query: String, current: Guide): List<GuideMatch> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    return buildList {
        for (book in listOf(current) + (Guide.entries - current)) {
            book.chapters.forEachIndexed { i, chapter ->
                val match = chapter.blocks.indexOfFirst { it.plain.contains(needle, ignoreCase = true) }
                val title = chapter.title.contains(needle, ignoreCase = true)
                if (title || match >= 0 || book.label.contains(needle, ignoreCase = true)) {
                    val block = if (title) 0 else match.coerceAtLeast(0)
                    val line = chapter.blocks[block].plain
                    val start = (line.indexOf(needle, ignoreCase = true) - 26).coerceAtLeast(0)
                    add(GuideMatch(GuidePageId(book, i), block, (if (start > 0) "…" else "") + line.drop(start)))
                }
            }
        }
    }
}

// Only the Markdown subset authored in docs/controls and getting-started.md.
// The same parsed text feeds Compose, full-text search and the offline browser copy.
private val token = Regex("""\*\*|`([^`]+)`|\[([^]]+)]\(([^)]+)\)""")
private val ordered = Regex("""^(\d+)\. (.*)""")

private fun inlineText(line: String): GuideText = buildList {
    var strong = false
    var start = 0
    for (m in token.findAll(line)) {
        if (m.range.first > start) add(GuideSpan(line.substring(start, m.range.first), strong))
        when {
            m.value == "**" -> strong = !strong
            m.groups[1] != null -> add(GuideSpan(m.groupValues[1], strong, key = true))
            else -> add(GuideSpan(m.groupValues[2], strong, link = m.groupValues[3]))
        }
        start = m.range.last + 1
    }
    if (start < line.length) add(GuideSpan(line.substring(start), strong))
}

private fun parseChapters(book: Guide, lines: List<String>): List<Chapter> = buildList {
    val index = book == Guide.START || book == Guide.COMPARE
    var heading = if (index) "从这里开始" else ""
    val blocks = mutableListOf<GuideBlock>()
    fun finish() {
        if (heading.isNotEmpty() && blocks.isNotEmpty()) {
            add(Chapter(heading, blocks.toList()))
            blocks.clear()
        }
    }
    var headers = emptyList<String>()
    var tree = false
    var skip = false
    val pad = book == Guide.XBOX || book == Guide.PS
    for (line in lines) {
        if (line.startsWith("##")) {
            finish()
            heading = line.substringAfter(' ')
            skip = book == Guide.XBOX && heading.startsWith("PlayStation 触摸板")
            continue
        }
        if (skip || line.isBlank() || line.startsWith("# ")) continue
        // Cross-document links at the top are replaced by the reader's own navigation.
        if (heading.isEmpty() && line.startsWith("[")) continue
        if (line.startsWith("```")) { tree = !tree; continue }
        if (tree) {
            blocks += GuideBlock(BlockKind.TREE, listOf(listOf(GuideSpan(line, false))))
            continue
        }
        if (line.startsWith('|')) {
            val parts = line.removeSurrounding("|").split('|').map(String::trim)
            if (parts.all { it == "---" }) continue
            val head = headers.isEmpty()
            if (head) headers = parts
            val hidden = if (pad && headers.containsAll(listOf("Xbox", "PlayStation")))
                headers.indexOf(if (book == Guide.XBOX) "PlayStation" else "Xbox") else -1
            blocks += GuideBlock(if (head) BlockKind.HEADER else BlockKind.ROW,
                parts.filterIndexed { i, _ -> i != hidden }.map(::inlineText),
                headers = headers.filterIndexed { i, _ -> i != hidden })
            continue
        }
        headers = emptyList()
        if ((book == Guide.XBOX && line.startsWith("- **PlayStation 手柄")) ||
            (book == Guide.PS && line.startsWith("- **Xbox 手柄"))) continue
        val item = ordered.matchEntire(line)
        blocks += when {
            item != null -> GuideBlock(BlockKind.STEP, listOf(inlineText(item.groupValues[2])), item.groupValues[1])
            line.startsWith("- ") -> GuideBlock(BlockKind.BULLET, listOf(inlineText(line.drop(2))))
            else -> GuideBlock(BlockKind.TEXT, listOf(inlineText(line)))
        }
    }
    finish()
}
