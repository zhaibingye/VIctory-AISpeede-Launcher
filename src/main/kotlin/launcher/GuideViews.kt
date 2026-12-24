// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.net.URI

private val rounded = RoundedCornerShape(12.dp)
private val frame = RoundedCornerShape(16.dp)
private val highlight = Color(0xFFFFE7A6)

@Composable internal fun GuidePage(app: LauncherState, modifier: Modifier) {
    val reader = app.guides
    val current = reader.current(app.launchTab)
    val book = current.book
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val search = remember(app.launchTab, app.adapter) { TextFieldState() }
    val query = search.text.toString()
    var found by remember { mutableStateOf<GuideMatch?>(null) }
    var term by remember { mutableStateOf("") }
    var opening by remember { mutableStateOf(false) }

    fun open(id: GuidePageId, match: GuideMatch? = null) {
        term = if (match != null) query.trim() else ""
        found = match
        search.clearText()
        reader.select(id)
        app.launchTab = id.tab
    }
    fun browse(url: String?) {
        if (opening) return
        opening = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (url == null) openGuideCopy(current) else Desktop.getDesktop().browse(URI(url))
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                app.dialogs.message(e.message ?: "请检查默认浏览器。", "无法打开浏览器")
            } finally { opening = false }
        }
    }
    BoxWithConstraints(modifier.onPreviewKeyEvent {
        if (it.type != KeyEventType.KeyDown) false
        else when {
            it.key == Key.F && it.isCtrlPressed -> { focus.requestFocus(); true }
            it.key == Key.Escape && query.isNotEmpty() -> { search.clearText(); true }
            else -> false
        }
    }) {
        val compact = maxWidth < 780.dp
        val margin = if (compact) 12.dp else 20.dp
        val groupMenu = maxWidth < 950.dp
        Column(Modifier.fillMaxSize().padding(margin), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (compact) 7.dp else 12.dp)) {
                if (book == Guide.START) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        if (!compact) Symbol(Mark.BOOK, Modifier.size(24.dp))
                        Text(if (compact) "新手指南" else "启动器使用指南", color = Ink,
                            fontWeight = FontWeight.Bold, fontSize = if (compact) 16.sp else 21.sp)
                        if (!compact) Pill("v${LauncherUpdates.current}", true)
                    }
                } else {
                    val choices = Guide.entries.drop(1)
                    if (groupMenu) {
                        Picker(book.label, choices.map { it.label }, choices.indexOf(book),
                            Modifier.width(if (compact) 143.dp else 180.dp)) { open(choices[it].first) }
                    } else {
                        Row(Modifier.selectableGroup().clip(rounded).background(Paper).border(1.dp, Line, rounded).padding(4.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            choices.forEach { choice ->
                                val selected = choice == book
                                Box(Modifier.clip(RoundedCornerShape(9.dp)).background(if (selected) Accent else Paper)
                                    .selectable(selected, role = Role.Tab) { open(choice.first) }
                                    .padding(horizontal = 11.dp, vertical = 8.dp)) {
                                    Text(choice.label, color = if (selected) Color.White else Muted,
                                        fontSize = 14.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                                }
                            }
                        }
                    }
                }
                val size = if (book == Guide.START) Modifier.width(if (compact) 174.dp else 255.dp) else Modifier.weight(1f)
                SearchField(search, focus, size)
                if (compact) {
                    IconButton({ browse(null) }, enabled = !opening, modifier = Modifier.semantics { contentDescription = "浏览器阅读" }) {
                        Symbol(Mark.LINK)
                    }
                } else Action("浏览器阅读", { browse(null) }, enabled = !opening, symbol = Mark.LINK)
            }
            if (query.isNotBlank()) {
                SearchResults(query.trim(), book, search::clearText) { open(it.page, it) }
            } else Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                if (!compact) ChapterIndex(current) { open(it) }
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    if (compact) Picker("${current.number + 1}. ${current.chapter.title}",
                        book.chapters.mapIndexed { i, ch -> "${i + 1}. ${ch.title}" }, current.number, Modifier.fillMaxWidth()
                    ) { open(GuidePageId(book, it)) }
                    key(current, found) {
                        val hit = found?.takeIf { it.page == current }
                        Article(app, current, compact, hit?.block ?: 0, if (hit != null) term else "",
                            { open(it) }, { link ->
                                if (link.startsWith("https://")) browse(link) else open(book.resolve(link))
                            })
                    }
                }
            }
        }
    }
}

@Composable private fun Picker(label: String, choices: List<String>, index: Int, modifier: Modifier, choose: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        Row(Modifier.fillMaxWidth().clip(rounded).background(Paper).border(1.dp, Line, rounded)
            .clickable(role = Role.DropdownList) { expanded = true }.heightIn(min = 40.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), color = Ink, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Symbol(Mark.CHEVRON, Modifier.size(16.dp))
        }
        DropdownMenu(expanded, { expanded = false }, containerColor = Paper) {
            choices.forEachIndexed { i, name ->
                DropdownMenuItem(text = { Text(name, color = if (index == i) Accent else Ink, fontSize = 14.sp) },
                    trailingIcon = { if (index == i) Symbol(Mark.CHECK, Modifier.size(16.dp)) },
                    onClick = { expanded = false; choose(i) })
            }
        }
    }
}

@Composable private fun SearchField(search: TextFieldState, focus: FocusRequester, modifier: Modifier) {
    var active by remember { mutableStateOf(false) }
    BasicTextField(search, modifier.heightIn(min = 40.dp).focusRequester(focus)
        .onFocusChanged { active = it.isFocused }.semantics { contentDescription = "搜索全部教程" },
        lineLimits = TextFieldLineLimits.SingleLine, textStyle = MaterialTheme.typography.bodyMedium.copy(color = Ink), cursorBrush = SolidColor(Accent),
        decorator = { input ->
            Row(Modifier.fillMaxWidth().background(Paper, rounded).border(1.dp, if (active) Accent else Line, rounded)
                .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Symbol(Mark.SEARCH, Modifier.size(17.dp), Muted)
                Box(Modifier.weight(1f)) {
                    if (search.text.isEmpty()) Text("搜索全部教程", fontSize = 14.sp, color = Muted, maxLines = 1)
                    input()
                }
                if (search.text.isNotEmpty()) Box(Modifier.size(26.dp).clip(CircleShape).clickable(onClickLabel = "清空搜索", onClick = search::clearText),
                    contentAlignment = Alignment.Center) { Symbol(Mark.CLOSE, Modifier.size(16.dp)) }
            }
        })
}

@Composable private fun SearchResults(query: String, book: Guide, clear: () -> Unit, choose: (GuideMatch) -> Unit) {
    val matches = remember(query, book) { findGuides(query, book) }
    Surface(Modifier.fillMaxSize(), color = Paper, border = BorderStroke(1.dp, Line), shape = frame) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 17.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("找到 ${matches.size} 个章节", Modifier.weight(1f), color = Ink, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = clear) { Text("返回阅读") }
            }
            if (matches.isEmpty()) Body("试试更短的词，例如「存档」「鼠标」「手刹」或「F9」。", Modifier.padding(18.dp))
            key(query, book) {
                val state = rememberLazyListState()
                Box(Modifier.fillMaxSize()) {
                    LazyColumn(state = state) {
                        items(matches) { match ->
                            HorizontalDivider(color = Line)
                            Column(Modifier.fillMaxWidth().clickable { choose(match) }.padding(horizontal = 18.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text("${match.page.book.label}   /   ${match.page.chapter.title}", color = Accent, fontWeight = FontWeight.SemiBold)
                                Text(emphasize(match.excerpt, query), fontSize = 14.sp, color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    VerticalScrollbar(rememberScrollbarAdapter(state), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
            }
        }
    }
}

@Composable private fun ChapterIndex(current: GuidePageId, go: (GuidePageId) -> Unit) {
    val book = current.book
    val scroll = key(book) { rememberLazyListState(initialFirstVisibleItemIndex = current.number) }
    LaunchedEffect(current) {
        val visible = scroll.layoutInfo.visibleItemsInfo
        if (visible.isNotEmpty() && visible.none { it.index == current.number && it.offset >= 0 &&
                it.offset + it.size <= scroll.layoutInfo.viewportEndOffset }) scroll.scrollToItem(current.number)
    }
    Surface(Modifier.width(205.dp).fillMaxHeight(), shape = frame, color = Paper, border = BorderStroke(1.dp, Line)) {
        Column(Modifier.padding(10.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("章节目录", Modifier.weight(1f), fontSize = 15.sp, color = Ink, fontWeight = FontWeight.SemiBold)
                Text("${current.number + 1} / ${book.chapters.size}", color = Muted, fontSize = 13.sp)
            }
            HorizontalDivider(color = Line, modifier = Modifier.padding(bottom = 7.dp))
            Box(Modifier.weight(1f)) {
                LazyColumn(Modifier.fillMaxWidth().selectableGroup(), state = scroll, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    itemsIndexed(book.chapters) { i, chapter ->
                        val selected = current.number == i
                        Row(Modifier.fillMaxWidth().clip(rounded).background(if (selected) Mint else Paper)
                            .selectable(selected, role = Role.Tab) { go(GuidePageId(book, i)) }
                            .padding(start = 9.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.Top) {
                            Text((i + 1).toString().padStart(2, '0'), color = if (selected) Accent else Muted,
                                fontSize = 12.sp, lineHeight = 21.sp)
                            Text(chapter.title, color = if (selected) Accent else Ink, fontSize = 14.sp, lineHeight = 21.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                        }
                    }
                }
                VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
        }
    }
}

// Navigation only. No transfer, selection change or installation is started from a guide.
@Composable private fun GuideShortcut(app: LauncherState, title: String) {
    when (title) {
        "解压和选择目录", "下载时需要知道的事" -> TextButton(onClick = {
            app.downloadTab = DownloadTab.SETTINGS; app.page = Section.DOWNLOADS
        }) { Text("前往下载设置") }
        "只补主程序", "第一次准备文件", "选择转译器", "更新与清理" -> TextButton(onClick = {
            app.downloadTab = DownloadTab.LIST; app.page = Section.DOWNLOADS
        }) { Text("前往下载列表") }
        "带入旧存档", "备份与迁移" -> TextButton(onClick = { app.page = Section.DATA }) { Text("前往数据管理") }
        "使用已有游戏", "第一次启动" -> TextButton(onClick = { app.launchTab = LaunchTab.START }) { Text("前往启动页") }
    }
}

@Composable private fun Article(app: LauncherState, id: GuidePageId, compact: Boolean, start: Int, term: String,
                                go: (GuidePageId) -> Unit, link: (String) -> Unit) {
    val chapter = id.chapter
    val afterTable = remember(chapter) {
        chapter.blocks.indices.filter { i ->
            chapter.blocks.getOrNull(i - 1)?.kind == BlockKind.ROW && chapter.blocks[i].kind != BlockKind.ROW
        }
    }
    val state = rememberLazyListState(initialFirstVisibleItemIndex = start + afterTable.count { it <= start })
    val padding = if (compact) 13.dp else 21.dp
    Surface(Modifier.fillMaxSize(), shape = frame, color = Paper, border = BorderStroke(1.dp, Line)) {
        Column {
            if (!compact) {
                Row(Modifier.fillMaxWidth().padding(start = padding, end = 10.dp, top = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(emphasize(chapter.title, term), Modifier.weight(1f), fontSize = 20.sp, lineHeight = 28.sp,
                        fontWeight = FontWeight.Bold, color = Ink)
                    if (id.book == Guide.START) GuideShortcut(app, chapter.title)
                    StepButtons(id, go)
                }
                HorizontalDivider(color = Line)
            }
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val narrow = maxWidth < 560.dp
                LazyColumn(Modifier.fillMaxSize(), state = state,
                    contentPadding = PaddingValues(horizontal = padding, vertical = 14.dp)) {
                    for ((i, block) in chapter.blocks.withIndex()) {
                        when {
                            block.kind == BlockKind.HEADER -> stickyHeader { TableLine(block, narrow, i, term, link) }
                            block.kind == BlockKind.ROW -> item { TableLine(block, narrow, i, term, link) }
                            // Stop pinning the table header once the last row leaves the screen.
                            i in afterTable -> {
                                stickyHeader { Spacer(Modifier.height(0.dp)) }
                                item { Paragraph(block, term, link) }
                            }
                            else -> item { Paragraph(block, term, link) }
                        }
                    }
                    if (compact && id.book == Guide.START) item { GuideShortcut(app, chapter.title) }
                    item {
                        Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = { id.offset(-1)?.let(go) }, enabled = id.number > 0) { Text("上一节") }
                            val next = id.offset(1)
                            val destination = next ?: if (id.book == Guide.START) Guide.COMPARE.first else GuidePageId(id.book, 0)
                            Action(when {
                                next == null && id.book == Guide.START -> "查看按键对照"
                                next == null -> "回到开头"
                                narrow -> "下一节"
                                else -> "下一节 · ${next.chapter.title}"
                            }, { go(destination) })
                        }
                    }
                }
                VerticalScrollbar(rememberScrollbarAdapter(state), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
        }
    }
}

@Composable private fun Paragraph(block: GuideBlock, term: String, link: (String) -> Unit) {
    if (block.kind == BlockKind.TREE) {
        Text(block.plain, Modifier.fillMaxWidth().background(Mist).padding(horizontal = 12.dp),
            color = Ink, fontSize = 14.sp, lineHeight = 21.sp)
        return
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (block.kind == BlockKind.STEP) {
            Box(Modifier.size(25.dp).background(Mint, CircleShape), contentAlignment = Alignment.Center) {
                Text(block.step, color = Accent, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
        } else if (block.kind == BlockKind.BULLET) {
            Box(Modifier.padding(top = 10.dp).size(6.dp).background(Accent, CircleShape))
        }
        RichText(block.cells.single(), term, link, size = if (block.source) 13 else 15)
    }
}

@Composable private fun StepButtons(id: GuidePageId, go: (GuidePageId) -> Unit) {
    for (delta in listOf(-1, 1)) {
        val destination = id.offset(delta)
        val label = if (delta < 0) "上一节" else "下一节"
        IconButton(onClick = { destination?.let(go) }, enabled = destination != null,
            modifier = Modifier.size(36.dp).semantics { contentDescription = label }) {
            Symbol(Mark.CHEVRON, Modifier.size(18.dp).rotate(if (delta < 0) 90f else -90f),
                if (destination == null) Line else Accent)
        }
    }
}

@Composable private fun TableLine(block: GuideBlock, narrow: Boolean, index: Int, term: String, link: (String) -> Unit) {
    val header = block.kind == BlockKind.HEADER
    val bg = if (header) Mist else if (index % 2 == 0) Color(0xFFF8FAF9) else Paper
    if (narrow && block.cells.size >= 3) {
        if (header) return
        Column(Modifier.fillMaxWidth().background(bg).padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            block.cells.forEachIndexed { i, cell ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(block.headers[i], Modifier.width(108.dp), fontSize = 13.sp, color = Muted)
                    RichCell(cell, term, link, i == 0)
                }
            }
        }
    } else {
        Row(Modifier.fillMaxWidth().background(bg).padding(vertical = if (header) 8.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            block.cells.forEachIndexed { i, cell ->
                val weight = when (block.cells.size) {
                    2 -> if (i == 0) 0.65f else 1.35f
                    3 -> if (i == 1) 1.4f else 0.85f
                    else -> 1f
                }
                Box(Modifier.weight(weight).padding(horizontal = 10.dp)) {
                    if (header) Text(cell.plain(), color = Accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    else RichCell(cell, term, link, i == 0)
                }
            }
        }
    }
    HorizontalDivider(color = Line)
}

@Composable private fun RichCell(cell: GuideText, term: String, link: (String) -> Unit, first: Boolean) {
    if (cell.any { it.key } && cell.all { if (it.key) it.text.length <= 14 else it.text.length <= 4 && it.link == null }) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically) {
            for (part in cell) {
                if (part.key) {
                    val shape = RoundedCornerShape(6.dp)
                    Text(emphasize(part.text, term), Modifier.background(Paper, shape).border(1.dp, Color(0xFFB7CDC4), shape)
                        .padding(horizontal = 7.dp, vertical = 2.dp), color = Accent, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                } else if (part.text.isNotBlank()) Text(part.text.trim(), color = Muted, fontSize = 14.sp)
            }
        }
    } else RichText(cell, term, link, size = 14, first = first)
}

private fun AnnotatedString.Builder.markHits(text: String, term: String, offset: Int = 0) {
    if (term.isEmpty()) return
    var at = text.indexOf(term, ignoreCase = true)
    while (at >= 0) {
        addStyle(SpanStyle(background = highlight, color = Ink), at + offset, at + offset + term.length)
        at = text.indexOf(term, at + term.length, ignoreCase = true)
    }
}

private fun emphasize(text: String, term: String) = buildAnnotatedString { append(text); markHits(text, term) }

@Composable private fun RichText(value: GuideText, term: String, link: (String) -> Unit, size: Int, first: Boolean = false) {
    val text = buildAnnotatedString {
        for (span in value) {
            val url = span.link
            val from = length
            when {
                url != null -> withLink(LinkAnnotation.Clickable(url, TextLinkStyles(
                    style = SpanStyle(color = Accent, textDecoration = TextDecoration.Underline))) { link(url) }) {
                    append(span.text)
                }
                span.key -> withStyle(SpanStyle(background = Mist, color = Accent, fontWeight = FontWeight.SemiBold)) {
                    append(span.text)
                }
                span.bold -> withStyle(SpanStyle(color = Ink, fontWeight = FontWeight.Bold)) { append(span.text) }
                else -> append(span.text)
            }
            markHits(span.text, term, from)
        }
    }
    Text(text, color = if (first) Ink else Muted, fontSize = size.sp, lineHeight = (size + 9).sp,
        fontWeight = if (first) FontWeight.Medium else FontWeight.Normal)
}
