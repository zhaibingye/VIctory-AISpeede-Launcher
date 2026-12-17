// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import java.awt.GraphicsEnvironment

private data class Destination(val label: String, val icon: Mark)
private val destinations = mapOf(
    Section.HOME to Destination("启动", Mark.PLAY),
    Section.DOWNLOADS to Destination("下载", Mark.DOWN),
    Section.DATA to Destination("数据管理", Mark.FOLDER),
    Section.TOOLS to Destination("工具", Mark.TOOLS),
    Section.ABOUT to Destination("关于", Mark.INFO),
    Section.DONATE to Destination("打赏", Mark.HEART)
)

@Composable internal fun LauncherView(app:LauncherState) {
    val subpage = when (app.page) {
        Section.HOME -> app.launchTab
        Section.DOWNLOADS -> app.downloadTab
        Section.DATA -> app.dataTab
        else -> null
    }
    val pos = key(app.page, subpage) { rememberScrollState() }
    BoxWithConstraints(Modifier.fillMaxSize().background(CanvasBg)) {
        val compact=maxWidth < 860.dp
        val short = maxHeight < 520.dp
        Row(Modifier.fillMaxSize()) {
            SideRail(app, compact, short); VerticalDivider(color=Line)
            Column(Modifier.weight(1f).fillMaxHeight()) {
                when (app.page) {
                    Section.HOME -> PageTabs(LaunchTab.entries.map { it.title }, app.launchTab.ordinal) { app.launchTab = LaunchTab.entries[it] }
                    Section.DOWNLOADS -> PageTabs(DownloadTab.entries.map { it.title }, app.downloadTab.ordinal) { app.downloadTab = DownloadTab.entries[it] }
                    Section.DATA -> PageTabs(DataTab.entries.map { it.title }, app.dataTab.ordinal) { app.dataTab = DataTab.entries[it] }
                    else -> Unit
                }
                if (app.page == Section.HOME && app.launchTab != LaunchTab.START) {
                    GuidePage(app, Modifier.weight(1f).fillMaxWidth())
                } else Box(Modifier.weight(1f).fillMaxWidth()) {
                    key(app.page, subpage) {
                        Column(Modifier.fillMaxSize().verticalScroll(pos).padding(horizontal=if(compact) 16.dp else 24.dp,vertical=20.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
                            when(app.page) {
                                Section.HOME -> StartPage(app)
                                Section.DOWNLOADS -> DownloadPage(app)
                                Section.DATA -> DataPage(app)
                                Section.TOOLS -> ToolsPage(app)
                                Section.ABOUT -> AboutPage(app)
                                Section.DONATE -> DonatePage()
                            }
                        }
                    }
                    VerticalScrollbar(rememberScrollbarAdapter(pos),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
                HorizontalDivider(color=Line)
                val copying = app.cacheProgress
                if (copying != null) CacheCopyStatus(copying, app::skipCacheInheritance)
                else Row(Modifier.fillMaxWidth().background(Paper).padding(horizontal=16.dp,vertical=2.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    val preparing = app.preparingMessage
                    if(app.busy!=null || preparing != null) CircularProgressIndicator(Modifier.size(15.dp),strokeWidth=2.dp)
                    else Box(Modifier.size(8.dp).background(if(app.status.startsWith("未完成")) Color(0xFFB44B32) else Accent,CircleShape))
                    Text(preparing ?: app.status,Modifier.weight(1f),color=Muted,fontSize=13.sp,lineHeight=18.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                    if (preparing != null) TextButton(onClick=app::cancelAutomaticLaunch) { Text("取消自动启动") }
                    TaskCenterLink(app, app::showDownloadCenter)
                    if (app.page != Section.TOOLS && (app.unpack.busy || app.unpack.resumable))
                        TextButton(onClick={ app.page=Section.TOOLS }) { Text(if (app.unpack.busy) "解压进度" else "继续解压") }
                    TextButton(onClick={ app.showLogs=true }) { Symbol(Mark.LOG,Modifier.size(16.dp)); Spacer(Modifier.width(5.dp));Text("任务记录") }
                }
            }
        }
    }
    if(app.showLogs) LogDialog(app)
}

@Composable private fun CacheCopyStatus(meter: CacheProgress, skip: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(Paper).padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(meter.title, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            if (meter.total > 0) {
                val ratio = (meter.done.toDouble() / meter.total).coerceIn(0.0, 1.0)
                LinearProgressIndicator(progress = { ratio.toFloat() }, modifier = Modifier.fillMaxWidth())
                Text("${meter.phase}  ·  ${formatBytes(meter.done)} / ${formatBytes(meter.total)}  ·  ${(ratio * 100).toInt()}%",
                    color = Muted, fontSize = 13.sp)
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(meter.phase, color = Muted, fontSize = 13.sp)
            }
        }
        TextButton(onClick = skip) { Text("跳过继承") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun PageTabs(titles: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    SecondaryTabRow(selectedTabIndex = selected, containerColor = Paper, contentColor = Accent) {
        titles.forEachIndexed { index, title ->
            Tab(selected = index == selected, onClick = { onSelect(index) },
                selectedContentColor = Accent, unselectedContentColor = Muted,
                text = { Text(title, fontSize = 15.sp, fontWeight = if (index == selected) FontWeight.Bold else FontWeight.Normal) })
        }
    }
}

@Composable private fun TaskCenterLink(app:LauncherState,open:()->Unit) {
    val count by remember(app) { derivedStateOf { app.downloads.rows.size } }
    if(count>0) TextButton(onClick=open) {
        Symbol(Mark.DOWN,Modifier.size(16.dp)); Spacer(Modifier.width(5.dp))
        Text("下载进度 · $count")
    }
}
@Composable private fun SideRail(app: LauncherState, compact: Boolean, short: Boolean) {
    var groupVisible by remember { mutableStateOf(false) }
    val spacing = if (short) 10.dp else 20.dp
    Column(
        Modifier.width(if (compact) 86.dp else 192.dp).fillMaxHeight()
            .background(Color(0xFFFAFCFA)).padding(horizontal = if (compact) 6.dp else 12.dp, vertical = spacing)
    ) {
        Row(Modifier.fillMaxWidth().padding(bottom = spacing),
            horizontalArrangement = if (compact) Arrangement.Center else Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            BrandMark()
            if (!compact) Column {
                Text("VIctory", fontSize = 23.sp, fontWeight = FontWeight.Bold, color = Ink, lineHeight = 28.sp)
                Eyebrow("AISPEEDE", Muted)
            }
        }
        if (!compact && !short) Box(Modifier.padding(start = 12.dp, bottom = 10.dp)) { Eyebrow("工作区", Muted) }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(if (short) 2.dp else 5.dp)) {
            for ((section, dest) in destinations) {
                val chosen = app.page == section
                val tint = if (chosen) Accent else Muted
                val m = Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp))
                    .background(if (chosen) Mint else Color.Transparent)
                    .selectable(chosen, role = Role.Tab, onClick = { app.page = section })
                if (compact) Column(m.padding(vertical = if (short) 5.dp else 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Symbol(dest.icon, tint = tint)
                    Text(dest.label, color = tint, fontSize = 13.sp, lineHeight = 18.sp,
                        fontWeight = if (chosen) FontWeight.Bold else FontWeight.Normal)
                } else Row(m.padding(horizontal = 13.dp, vertical = if (short) 10.dp else 12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                    Symbol(dest.icon, tint = tint)
                    Text(dest.label, Modifier.weight(1f), color = tint, fontWeight = if (chosen) FontWeight.Bold else FontWeight.Normal)
                }
            }
        }
        HorizontalDivider(color = Line)
        if (!compact && !short) Column(Modifier.padding(start = 8.dp, top = 12.dp)) {
            Eyebrow("DESKTOP EDITION")
            Text("Windows x64  ·  v${LauncherUpdates.current}", fontSize = 13.sp, color = Muted)
        }
        Spacer(Modifier.height(if (short) 6.dp else 12.dp))
        OutlinedButton(onClick = { groupVisible = true }, modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, Color(0xFFB6D7CD)),
            contentPadding = PaddingValues(horizontal = 3.dp, vertical = 9.dp)) {
            if (!compact) {
                Symbol(Mark.CHAT, Modifier.size(19.dp))
                Spacer(Modifier.width(9.dp))
            }
            Text("加 QQ 群", fontSize = if (compact) 13.sp else 15.sp, maxLines = 1)
        }
    }
    if (groupVisible) QQGroupDialog { groupVisible = false }
}

@Composable private fun LogDialog(app:LauncherState) {
    val screen=remember { GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds }
    DialogWindow(onCloseRequest={ app.showLogs=false },icon=launcherIcon(),title="任务记录",state=rememberDialogState(width=minOf(660,screen.width).dp,height=minOf(430,screen.height).dp)) {
        StudioTheme { Column(Modifier.fillMaxSize().background(CanvasBg).padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Eyebrow("ACTIVITY   /   会话记录"); Text("任务记录",color=Ink,style=MaterialTheme.typography.headlineSmall)
            val scroll=rememberScrollState(); LaunchedEffect(app.logs) { scroll.scrollTo(scroll.maxValue) }
            Surface(Modifier.fillMaxWidth().weight(1f),shape=RoundedCornerShape(14.dp),color=Paper,border=BorderStroke(1.dp,Line)) {
                Box(Modifier.padding(12.dp)) {
                    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(end=10.dp)) { SelectionContainer { Body(app.logs.ifBlank { "暂无记录。" }) } }
                    VerticalScrollbar(rememberScrollbarAdapter(scroll),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
            }
            Action("关闭",{app.showLogs=false},primary=true)
        } }
    }
}
