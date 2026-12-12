// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import java.awt.Desktop
import java.awt.EventQueue
import java.net.URI
import java.nio.file.Path

@Composable internal fun <T> Tiles(items:List<T>,threshold:Dp=560.dp,cell:@Composable (T)->Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val n=if(items.size>1 && maxWidth>=threshold) 2 else 1
        Column(verticalArrangement=Arrangement.spacedBy(10.dp)) { items.chunked(n).forEach { group ->
            Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                group.forEach { item -> Box(Modifier.weight(1f)) { cell(item) } }; repeat(n-group.size) { Spacer(Modifier.weight(1f)) }
            }
        } }
    }
}
@Composable private fun FileTile(name:String,exe:String,path:Path?,change:(()->Unit)?=null) {
    val ready=executable(path,exe)
    val pending=exe == GAME && !ready && path?.parent?.let { java.nio.file.Files.isDirectory(it) } == true
    Column(Modifier.fillMaxWidth().background(CanvasBg,RoundedCornerShape(12.dp)).padding(13.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(name,Modifier.weight(1f),color=Ink,fontSize=15.sp,fontWeight=FontWeight.SemiBold); Pill(if(ready) "已就绪" else if (pending) "缺主程序" else "待配置",ready)
        }
        SelectionContainer { Body(if (pending) path?.parent.toString() else path?.toString() ?: exe) }
        if(change!=null) Action(if(ready) "重新选择" else "选择文件或目录",change,symbol=Mark.FOLDER)
    }
}
// Meter ticks shouldn't invalidate unrelated page content (including filesystem readiness checks).
@Composable private fun DownloadCenter.slotInUse(kind:DownloadKind):Boolean {
    val inUse by remember(this,kind) { derivedStateOf { occupied(kind) } }
    return inUse
}
@Composable internal fun LaunchPage(app: LauncherState) {
    when (app.launchTab) {
        LaunchTab.START -> StartPage(app)
        LaunchTab.GRAPHICS -> Panel("画面设置", Mark.SLIDERS) {
            val gpu = app.gpu?.gpu
            if (gpu != null) Body("${gpu.name}   ·   Shader Model ${gpu.smText}", color = Ink)
            Body("「跟随转译器」不覆盖 F1 中保存的偏好。")
            Tiles(listOf(console, bvh, sr, quality, fg, language), 480.dp) { opt ->
                OptionMenu(opt, app.selected(opt), app.availableChoices(opt)) { app.setOption(opt, it) }
            }
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), color = Mist) {
                Body(app.graphicsHint, Modifier.padding(11.dp))
            }
        }
        LaunchTab.KEYS -> Panel("按键教程", Mark.INFO) {
            OptionMenu(mouseCapture, app.selected(mouseCapture), mouseCapture.choices) { app.setOption(mouseCapture, it) }
            GameControls(app.selected(mouseCapture).value == "1")
        }
    }
}

@Composable private fun StartPage(app: LauncherState) {
    Panel("启动方式", Mark.PLAY, if (app.lib.ready) "文件已就绪" else "待准备") {
        Actions {
            Action("启动游戏", app::launch, app.canLaunch, primary = true, symbol = Mark.PLAY)
            Action("预编译后启动", app::launchWithPrecompile, app.canLaunch, symbol = Mark.CHIP)
            if (app.canCancelPrecompile) Action("取消预编译", app::cancelPrecompile)
        }
        Body(app.preparingMessage ?: app.busy ?: "普通启动跳过预编译。缺少文件时，确认后自动补齐。")
    }
    Panel("文件位置", Mark.FOLDER) {
        val entries = app.localVersions
        val counts = entries.groupingBy { it.label }.eachCount()
        val choices = entries.map { entry ->
            val label = if (counts.getValue(entry.label) > 1) "${entry.label} · ${entry.exe.parent}" else entry.label
            Choice(entry.exe.toString(), label)
        }
        val selected = choices.firstOrNull { it.value == app.engine?.toString() }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.weight(1f)) {
                ChoiceMenu("本地转译器版本", selected ?: Choice("", if (app.scanning) "扫描中…" else "请选择本地版本"),
                    choices + Choice("", "手动选择其他位置…")) { item ->
                    if (item.value.isEmpty()) app.choose(true)
                    else entries.firstOrNull { it.exe.toString() == item.value }?.let(app::selectEngine)
                }
            }
            Action("刷新", app::refreshEngines, enabled = !app.scanning)
        }
        Tiles(listOf(false, true)) { engine ->
            val choose: (() -> Unit)? = if (app.busy == null) ({ app.choose(engine) }) else null
            if (engine) FileTile("转译器位置", ENGINE, app.engine, choose)
            else FileTile("游戏文件位置", GAME, app.game, choose)
        }
    }
}

// v0.1.31/.32 emulate the Xbox pad with the same keys even when the mouse is captured.
private val gameKeys = listOf(
    "W / A / S / D" to "左摇杆 · 前 / 左 / 后 / 右移动",
    "I / J / K / L" to "右摇杆 · 上 / 左 / 下 / 右转视角",
    "Enter / Backspace" to "A / B · 通常用于确认 / 返回",
    "X / Y" to "手柄 X / Y",
    "↑ / ↓ / ← / →" to "十字方向键",
    "Q / E" to "左 / 右肩键（LB / RB）",
    "Z / C" to "左 / 右扳机（LT / RT）",
    "F / H" to "按下左 / 右摇杆（LS / RS）",
    "Esc / Tab" to "菜单键（Menu）/ 视图键（View）"
)

@Composable private fun GameControls(captureSelected: Boolean) {
    var captured by remember(captureSelected) { mutableStateOf(captureSelected) }
    var bindings = gameKeys
    if (captured) bindings = listOf(
        "鼠标移动 / 按键" to "由游戏处理（需游戏支持），不模拟手柄右摇杆",
        "Alt + Tab" to "切换窗口并释放鼠标"
    ) + bindings
    Body("让游戏窗口保持在前台。账户提示要求按手柄 A 时，键盘按 Enter。")
    Actions {
        Action("键盘", { captured = false }, primary = !captured)
        Action("鼠标捕获开启后", { captured = true }, primary = captured)
    }
    Tiles(bindings, 540.dp) { (keys, action) ->
        Column(Modifier.fillMaxWidth().background(Mist, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(keys, color = Accent, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            Body(action, color = Ink)
        }
    }
    Body("在游戏中：F1 打开转译器设置，F3 切换性能面板。")
    if (captured) Body("游戏窗口在前台时光标隐藏并锁定。游戏不响应鼠标时，仍用 I / J / K / L 转动视角，其他键位不变。")
    Body("F1 菜单：↑ / ↓ 选择，← / → 修改，Enter 执行，F1 或 Esc 关闭。")
}

@Composable private fun OptionMenu(opt:Option,selected:Choice,choices:List<Choice>,select:(Choice)->Unit) =
    ChoiceMenu(opt.label, selected, choices, select)

@Composable private fun ChoiceMenu(label:String,selected:Choice,choices:List<Choice>,select:(Choice)->Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement=Arrangement.spacedBy(5.dp)) {
        Text(label,color=Muted,fontSize=13.sp,fontWeight=FontWeight.Medium)
        Box {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Paper)
                .border(1.dp,Line,RoundedCornerShape(10.dp)).clickable(role=Role.DropdownList,onClickLabel="选择$label") { expanded=true }
                .padding(horizontal=12.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
                Text(selected.label,Modifier.weight(1f),fontSize=14.sp,color=Ink);Symbol(Mark.CHEVRON,Modifier.size(15.dp))
            }
            DropdownMenu(expanded,{ expanded=false },containerColor=Paper) {
                choices.forEach { value -> DropdownMenuItem(text={ Text(value.label,color=if(value==selected) Accent else Ink) },
                    trailingIcon={ if(value==selected) Symbol(Mark.CHECK,Modifier.size(16.dp)) },onClick={ expanded=false;select(value) }) }
            }
        }
    }
}
@Composable internal fun DownloadPage(app: LauncherState) {
    when (app.downloadTab) {
        DownloadTab.LIST -> DownloadList(app)
        DownloadTab.PROGRESS -> DownloadTasks(app)
        DownloadTab.SETTINGS -> DownloadSettings(app)
    }
}

@Composable private fun DownloadList(app: LauncherState) {
    val engineBusy = app.downloads.slotInUse(DownloadKind.ENGINE)
    val gameTask by remember(app) { derivedStateOf {
        app.downloads.rows.firstOrNull { it.kind == DownloadKind.GAME && !it.canDismiss }?.parts
    } }
    val seeding = app.seeds.working || app.seeds.activePlan
    Tiles(SeedPart.entries, 650.dp) { part ->
        val program = part == SeedPart.ARCHIVE
        Panel(if (program) "游戏主程序" else "游戏文件", Mark.BOX) {
            Body(if (program) "保留原始 ZIP，自动解压到已选的游戏程序目录。"
                else "下载游戏本体数据，可与主程序分开下载。", Modifier.heightIn(min = 42.dp))
            val actions = gameTask?.get(part)?.actions.orEmpty()
            val label = when {
                seeding -> "请先结束做种"
                gameTask == null || PartAction.ADD in actions -> "下载"
                PartAction.RESUME in actions -> "继续下载"
                else -> "查看进度"
            }
            Action(label, { app.installGame(part) }, enabled = !seeding, primary = true, symbol = Mark.DOWN)
        }
    }
    Tiles(listOf(true, false), 650.dp) { engine ->
        if (engine) Panel("转译器", Mark.CHIP) {
            val localVersion = app.localVersions.firstOrNull { it.exe == app.engine }
            Body(listOfNotNull(localVersion?.let { "当前选用：${it.label}" }, app.releaseMessage).joinToString("\n"))
            val releases = app.versions
            val selected = app.release
            if (selected != null) {
                val items = releases.map { v ->
                    val installed = app.localVersions.any { it.matches(v.tag) }
                    Choice(v.tag, v.tag + (if (v.prerelease) " · 预发布" else " · 正式版") + (if (installed) " · 已安装" else ""))
                }
                ChoiceMenu("下载版本", items.first { it.value == selected.tag }, items) { choice ->
                    releases.firstOrNull { it.tag == choice.value }?.let(app::selectRelease)
                }
            }
            Actions {
                Action("检查更新", app::discover, !app.lookup)
                val local = app.localVersions.firstOrNull { selected != null && it.matches(selected.tag) }
                when {
                    engineBusy -> Action("查看进度", app::showDownloadCenter)
                    local != null -> Action(if (app.engine == local.exe) "已选用" else "选用此版本",
                        { app.selectEngine(local) }, app.engine != local.exe, primary = true)
                    else -> Action("下载", app::installEngine, selected != null && !app.lookup, primary = true, symbol = Mark.DOWN)
                }
            }
            if (app.releaseLookupFailed || app.downloads.rows.any { it.kind == DownloadKind.ENGINE && it.sourcesExhausted })
                ManualDownloadFallback(app, launcher = false)
        } else Panel("启动器", Mark.DOWN, "当前 v${LauncherUpdates.current}") {
            val update = app.launcherUpdate
            Body(update.message)
            Actions {
                when {
                    update is LauncherUpdateStatus.Ready -> Action("更新并重启", app::applyLauncherUpdate, primary = true)
                    app.downloads.slotInUse(DownloadKind.LAUNCHER) -> Action("查看进度", app::showDownloadCenter)
                    else -> {
                        Action("检查更新", app::checkLauncherUpdate, app.canCheckLauncherUpdate)
                        if (app.canInstallLauncherUpdate) Action("下载更新", app::installLauncherUpdate, primary = true, symbol = Mark.DOWN)
                    }
                }
            }
            if (update is LauncherUpdateStatus.Failed || app.downloads.rows.any { it.kind == DownloadKind.LAUNCHER && it.sourcesExhausted })
                ManualDownloadFallback(app, launcher = true)
        }
    }
}

@Composable private fun DownloadSettings(app: LauncherState) {
    val gameBusy = app.downloads.slotInUse(DownloadKind.GAME)
    Panel("下载位置", Mark.FOLDER) {
        SelectionContainer { Body(app.destination.toString(), color = Ink) }
        Actions {
            Action("更改目录", app::changeDirectory, symbol = Mark.FOLDER)
            Action("恢复默认", app::resetDirectory)
        }
        Body("仅影响新任务。启动器更新始终安装到当前运行目录。")
        ArchiveLocation(app, gameBusy)
    }
    Panel("启动器与转译器下载来源", Mark.DOWN) {
        val priority = app.downloadPriority
        OptionMenu(downloadPriorityOption, Choice(priority.key, priority.label), downloadPriorityOption.choices, app::setDownloadPriority)
        Body("当前顺序：${priority.describe()}。仅对之后的检查和新任务生效。")
    }
    Panel("P2P 下载限速", Mark.SLIDERS) {
        var text by remember(app.downloadMiB) { mutableStateOf(app.downloadMiB.toString()) }
        val rate = text.toIntOrNull()?.takeIf { it in 0..2047 }
        Actions {
            OutlinedTextField(text, { text = it }, Modifier.width(235.dp), singleLine = true,
                label = { Text("共享下载上限（MiB/s）") }, isError = rate == null)
            Action("保存限速", { rate?.let(app::setDownloadLimit) }, rate != null && rate != app.downloadMiB)
        }
        Body("0 表示不限速，最大 2047 MiB/s。游戏文件和主程序共用，对新任务生效。")
    }
    SeedingCard(app, gameBusy)
}
@Composable private fun ArchiveLocation(app: LauncherState, gameSlotInUse: Boolean) {
    val game = app.game ?: return
    // Refresh even when a completed installation republishes the same selected path. This is a
    // bounded offline receipt lookup, never a guessed ZIP path or a scan of an imported folder.
    val zip = remember(game, gameSlotInUse) { app.archiveFor(game) }
    Eyebrow("当前游戏  /  原始运行程序 ZIP")
    if (zip == null) {
        Body("未能确认当前游戏的原始 ZIP 位置。")
    } else {
        SelectionContainer { Body(zip.toString(), color = Ink) }
        Action("打开所在文件夹", {
            EventQueue.invokeLater {
                try {
                    check(app.game == game && app.archiveFor(game) == zip) { "游戏选择或原始 ZIP 位置已更改，请重新确认。" }
                    Desktop.getDesktop().open(zip.parent.toFile())
                } catch (e: Exception) { app.dialogs.message(e.localizedMessage ?: e.toString(), "无法打开 ZIP 所在文件夹") }
            }
        }, symbol = Mark.FOLDER)
    }
}
private data class Place(val name:String,val description:String,val icon:Mark,val open:()->Unit)
@Composable internal fun DataPage(app:LauncherState) {
    Hero("03   /   STORAGE", "数据管理", "直接在文件资源管理器中打开目录，不移动、不清理存档。")
    val places=listOf(Place("游戏存档","当前游戏的 storage 文件夹；首次运行前打开数据根目录。",Mark.BOX,app::openSaves),
        Place("DLSS 组件","Streamline 与 NGX 的 x64 DLL 下载位置。",Mark.CHIP,app::openDlss),
        Place("运行日志","查看最近一次 play 的运行记录，排查启动问题。",Mark.LOG,app::openLogs),
        Place("游戏本体","已导入或安装的游戏入口所在目录。",Mark.FOLDER,app::openGame))
    Tiles(places) { p -> Panel(p.name,p.icon) { Body(p.description,Modifier.heightIn(min=44.dp));Action("打开目录",p.open,symbol=Mark.FOLDER) } }
}
@Composable internal fun AboutPage(app:LauncherState,donate:(String)->Unit) {
    fun external(action:()->Unit) { try { action() } catch(e:Exception) { app.dialogs.message(e.message ?: e.toString()) } }
    fun link(url:String)=external { Desktop.getDesktop().browse(URI(url)) }
    Hero("04   /   PROJECT", "关于 VIctory", "为 VIctory-AISpeede 打造的 Windows 桌面启动器。")
    Body("启动器版本  ·  v${LauncherUpdates.current}")
    Panel("项目与作者",Mark.INFO) {
        Text("原作者  ·  $ORIGINAL_AUTHOR",color=Ink,fontSize=18.sp,fontWeight=FontWeight.SemiBold)
        SelectionContainer { Body(REPOSITORY+"\nhttps://space.bilibili.com/76477241") }
        Actions { Action("GitHub 项目",{link(REPOSITORY)},symbol=Mark.LINK); Action("哔哩哔哩主页",{link("https://space.bilibili.com/76477241")},symbol=Mark.LINK) }
    }
    Panel("支持开发",Mark.HEART) {
        Body("可通过下方收款码支持原作者。捐赠完全自愿，不影响任何功能。")
        Actions { Action("支付宝收款码",{donate("zfb.jpg")});Action("微信收款码",{donate("wx.png")}) }
    }
    Panel("开源许可",Mark.SHIELD,"GPL-3.0-only") {
        Body("Copyright © $ORIGINAL_AUTHOR。分发和二次开发须保留原作者署名及版权声明，修改版须注明修改。第三方组件按各自许可证分发；收款码不在代码的 GPL 授权范围内。")
        Actions { Action("GPLv3 全文",{external { Desktop.getDesktop().open(installDir.resolve("LICENSE").toFile()) }});Action("第三方声明",{external { app.dialogs.openFolder(installDir.resolve("third-party-notices")) }}) }
    }
}
