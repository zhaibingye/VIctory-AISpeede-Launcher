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
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import org.jetbrains.skia.Image as SkiaImage
import java.awt.GraphicsEnvironment

private data class Destination(val label:String,val icon:Mark,val code:String)
private val destinations=mapOf(Section.HOME to Destination("启动",Mark.PLAY,"LAUNCH"),Section.DOWNLOADS to Destination("下载",Mark.DOWN,"LIBRARY"),
    Section.DATA to Destination("数据管理",Mark.FOLDER,"STORAGE"),Section.ABOUT to Destination("关于",Mark.INFO,"PROJECT"))
@Composable internal fun LauncherView(app:LauncherState) {
    val subpage = when (app.page) {
        Section.HOME -> app.launchTab
        Section.DOWNLOADS -> app.downloadTab
        else -> null
    }
    val pos = key(app.page, subpage) { rememberScrollState() }
    var donation by remember { mutableStateOf<String?>(null) }
    BoxWithConstraints(Modifier.fillMaxSize().background(CanvasBg)) {
        val compact=maxWidth < 860.dp
        Row(Modifier.fillMaxSize()) {
            SideRail(app,compact); VerticalDivider(color=Line)
            Column(Modifier.weight(1f).fillMaxHeight()) {
                when (app.page) {
                    Section.HOME -> PageTabs(LaunchTab.entries.map { it.title }, app.launchTab.ordinal) { app.launchTab = LaunchTab.entries[it] }
                    Section.DOWNLOADS -> PageTabs(DownloadTab.entries.map { it.title }, app.downloadTab.ordinal) { app.downloadTab = DownloadTab.entries[it] }
                    else -> Unit
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    key(app.page, subpage) {
                        Column(Modifier.fillMaxSize().verticalScroll(pos).padding(horizontal=if(compact) 16.dp else 24.dp,vertical=20.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
                            when(app.page) {
                                Section.HOME -> LaunchPage(app)
                                Section.DOWNLOADS -> DownloadPage(app)
                                Section.DATA -> DataPage(app)
                                Section.ABOUT -> AboutPage(app) { donation=it }
                            }
                        }
                    }
                    VerticalScrollbar(rememberScrollbarAdapter(pos),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
                HorizontalDivider(color=Line)
                Row(Modifier.fillMaxWidth().background(Paper).padding(horizontal=16.dp,vertical=2.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    val preparing = app.preparingMessage
                    if(app.busy!=null || preparing != null) CircularProgressIndicator(Modifier.size(15.dp),strokeWidth=2.dp)
                    else Box(Modifier.size(8.dp).background(if(app.status.startsWith("未完成")) Color(0xFFB44B32) else Accent,CircleShape))
                    Text(preparing ?: app.status,Modifier.weight(1f),color=Muted,fontSize=13.sp,lineHeight=18.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                    if (app.canCancelPrecompile && subpage != LaunchTab.START)
                        TextButton(onClick=app::cancelPrecompile) { Text("取消预编译") }
                    else if (preparing != null) TextButton(onClick=app::cancelAutomaticLaunch) { Text("取消自动启动") }
                    TaskCenterLink(app, app::showDownloadCenter)
                    TextButton(onClick={ app.showLogs=true }) { Symbol(Mark.LOG,Modifier.size(16.dp)); Spacer(Modifier.width(5.dp));Text("任务记录") }
                }
            }
        }
    }
    if(app.showLogs) LogDialog(app)
    donation?.let { PaymentDialog(it) { donation=null } }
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
@Composable private fun SideRail(app:LauncherState,compact:Boolean) {
    Column(Modifier.width(if(compact) 82.dp else 185.dp).fillMaxHeight().background(Color(0xFFFAFCFA)).padding(horizontal=if(compact) 6.dp else 12.dp,vertical=20.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom=26.dp),horizontalArrangement=if(compact) Arrangement.Center else Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
            BrandMark(); if(!compact) Column { Text("VIctory",fontSize=23.sp,fontWeight=FontWeight.Bold,color=Ink,lineHeight=28.sp); Eyebrow("AISPEEDE",Muted) }
        }
        if(!compact) Box(Modifier.padding(start=12.dp,bottom=10.dp)) { Eyebrow("工作区",Muted) }
        Column(Modifier.fillMaxWidth().selectableGroup(),verticalArrangement=Arrangement.spacedBy(5.dp)) {
            for((section,dest) in destinations) {
                val chosen=app.page==section; val tint=if(chosen) Accent else Muted
                val m=Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).background(if(chosen) Mint else Color.Transparent)
                    .selectable(chosen,role=Role.Tab,onClick={ app.page=section })
                if(compact) Column(m.padding(vertical=8.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(3.dp)) {
                    Symbol(dest.icon,tint=tint);Text(dest.label,color=tint,fontSize=12.sp,fontWeight=if(chosen) FontWeight.Bold else FontWeight.Normal)
                } else Row(m.padding(horizontal=13.dp,vertical=12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(11.dp)) {
                    Symbol(dest.icon,tint=tint);Text(dest.label,Modifier.weight(1f),color=tint,fontWeight=if(chosen) FontWeight.SemiBold else FontWeight.Normal)
                }
            }
        }
        Spacer(Modifier.weight(1f)); HorizontalDivider(color=Line); Spacer(Modifier.height(12.dp))
        if(compact) Text("x64",Modifier.align(Alignment.CenterHorizontally),fontSize=12.sp,color=Muted)
        else Column(Modifier.padding(horizontal=8.dp)) { Eyebrow("DESKTOP EDITION"); Body("Windows x64  ·  v${LauncherUpdates.current}") }
    }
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
@Composable private fun PaymentDialog(file:String,close:()->Unit) {
    val method=if(file=="zfb.jpg") "支付宝" else "微信"
    val image=remember(file) { val bytes=checkNotNull(HostDialogs::class.java.getResourceAsStream("/donate/$file")).use { it.readBytes() }; SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap() }
    val screen=remember { GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds }
    DialogWindow(onCloseRequest=close,icon=launcherIcon(),title="支持原作者 · $method",state=rememberDialogState(width=minOf(420,screen.width).dp,height=minOf(640,screen.height).dp)) {
        StudioTheme { Column(Modifier.fillMaxSize().background(Paper).padding(16.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Eyebrow("支持开发   /   $method"); Image(image,"$ORIGINAL_AUTHOR 的${method}收款码",Modifier.weight(1f).fillMaxWidth(),contentScale=ContentScale.Fit)
            TextButton(onClick=close) { Text("关闭") }
        } }
    }
}
