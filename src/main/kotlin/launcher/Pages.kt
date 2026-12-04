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
    Column(Modifier.fillMaxWidth().background(CanvasBg,RoundedCornerShape(12.dp)).padding(13.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(name,Modifier.weight(1f),color=Ink,fontSize=15.sp,fontWeight=FontWeight.SemiBold); Pill(if(ready) "已就绪" else "待配置",ready)
        }
        SelectionContainer { Body(path?.toString() ?: exe) }
        if(change!=null) Action(if(ready) "重新选择" else "选择文件或目录",change,symbol=Mark.FOLDER)
    }
}
// Meter ticks shouldn't invalidate unrelated page content (including filesystem readiness checks).
@Composable private fun DownloadCenter.slotInUse(kind:DownloadKind):Boolean {
    val inUse by remember(this,kind) { derivedStateOf { occupied(kind) } }
    return inUse
}
@Composable internal fun LaunchPage(app: LauncherState) {
    val ready = executable(app.engine, ENGINE) && executable(app.game, GAME)
    val guide = app.guideStep
    Hero("01   /   LAUNCH", "启动台", "选择启动方式、准备游戏文件，按需调整图形与操作。")
    Panel("启动方式", Mark.PLAY) {
        Actions {
            Action("启动游戏", app::launch, app.canLaunch, primary = true, symbol = Mark.PLAY)
            Action("预编译后启动", app::launchWithPrecompile, app.canLaunch, symbol = Mark.CHIP)
            if (app.canCancelPrecompile) Action("取消预编译", app::cancelPrecompile)
            else if (guide == null) Action("新手教程", app::showGuide, symbol = Mark.INFO)
        }
        Body("普通启动不预编译。「预编译后启动」会先扫描游戏目录并填充转译器的着色器缓存，可能耗时较久。")
        (app.preparingMessage ?: app.busy)?.let { message ->
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), color = Mist) {
                Body(message, Modifier.padding(11.dp))
            }
        }
    }
    Panel("游戏文件与系统检查", Mark.FOLDER, if (ready) "文件已就绪" else "需准备文件") {
        Tiles(listOf(true, false)) { engine ->
            val choose: (() -> Unit)? = if (app.busy == null) ({ app.choose(engine) }) else null
            if (engine) FileTile("转译器", ENGINE, app.engine, choose)
            else FileTile("游戏入口", GAME, app.game, choose)
        }
        if (guide != GuideStep.SYSTEM) SystemD3D12Result(app.systemD3D12)
        Actions {
            Action("打开下载中心", app::showDownloadCenter, symbol = Mark.DOWN)
            if (guide != GuideStep.SYSTEM) Action("检查系统运行库", app::checkSystemD3D12, app.canProbe)
        }
    }
    if (guide != null) Tutorial(app, guide)
    Panel("画面与性能", Mark.SLIDERS) {
        Body("主机模式、BVH、超分与插帧可分别调整。「跟随转译器」不覆盖 F1 设置。")
        Tiles(listOf(console, bvh, sr, quality, fg), 480.dp) { opt ->
            OptionMenu(opt, app.selected(opt), app.availableChoices(opt)) { app.setOption(opt, it) }
        }
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), color = Mist) {
            Body(app.graphicsHint, Modifier.padding(11.dp))
        }
    }
    DeviceComponents(app)
    Panel("操控与界面", Mark.SLIDERS) {
        Tiles(listOf(mouseCapture, language), 480.dp) { opt ->
            OptionMenu(opt, app.selected(opt), app.availableChoices(opt)) { app.setOption(opt, it) }
        }
        if (guide != GuideStep.CONTROLS) {
            HorizontalDivider(color = Line)
            Eyebrow("游戏按键")
            GameControls(app.selected(mouseCapture).value == "1")
        }
    }
}

@Composable private fun DeviceComponents(app: LauncherState) {
    val dlssBusy = app.downloads.slotInUse(DownloadKind.DLSS)
    val report = app.gpu
    Panel("显卡与可选组件", Mark.CHIP) {
        var details by remember { mutableStateOf(false) }
        val device = report?.gpu
        Body(when {
            report == null -> "正在检测显卡和可选图形功能……"
            device == null -> report.summary
            else -> device.name
        })
        if (details && device != null) SelectionContainer { Body(report.summary) }
        Actions {
            if (device != null) Action(if (details) "收起详情" else "检测详情", { details = !details })
            Action("重新检测显卡", app::probe, app.canProbe)
            Action("安装 DLSS 组件", app::getDlss, !dlssBusy && app.canProbe)
        }
    }
}

@Composable private fun SystemD3D12Result(report: SystemD3D12) {
    val issue = report.issue
    if (issue != null) SelectionContainer { Body(issue, color = MaterialTheme.colorScheme.error) }
    else Pill("系统运行库 D3D12Core.dll 已找到", true)
}

@Composable private fun Tutorial(app: LauncherState, step: GuideStep) {
    val title = when (step) {
        GuideStep.SYSTEM -> "检查系统运行库"
        GuideStep.FILES -> "下载或导入文件"
        GuideStep.CONTROLS -> "熟悉操作键位"
    }
    Panel("新手教程 · $title", Mark.INFO, "${step.ordinal + 1} / ${GuideStep.entries.size}") {
        Action("跳过教程", app::finishGuide)
        when (step) {
            GuideStep.SYSTEM -> {
                Body("先检查 Windows 系统目录里是否存在 D3D12Core.dll。启动器不会自动升级 Windows，也不会通过显卡 Shader Model 数值决定是否开始下载。")
                SystemD3D12Result(app.systemD3D12)
                Action("检查系统运行库", app::checkSystemD3D12, symbol=Mark.CHIP)
            }
            GuideStep.FILES -> {
                Body("已有文件不用重下。转译器先完整解压，保留配套目录；游戏入口须和本体数据放在一起。下方可选择 EXE，也可选择其所在目录。")
                Body("可用上方「游戏文件与系统检查」直接导入。缺少文件时，启动前会提示下载；也可到下载中心手动下载。")
            }
            GuideStep.CONTROLS -> {
                GameControls(app.selected(mouseCapture).value == "1", full = true)
                Body("完成教程后，从上方选择启动方式；鼠标和菜单语言在「操控与界面」设置。")
            }
        }
        Actions {
            if (step != GuideStep.SYSTEM) Action("上一步", app::previousGuideStep)
            if (step == GuideStep.CONTROLS) Action("完成教程", app::finishGuide, primary=true)
            else Action("下一步", app::nextGuideStep, primary=true)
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

@Composable private fun GameControls(captureSelected: Boolean, full: Boolean = false) {
    var expanded by remember { mutableStateOf(full) }
    var captured by remember(captureSelected) { mutableStateOf(captureSelected) }
    var bindings = if (expanded) gameKeys else gameKeys.take(3)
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
    if (expanded) {
        Body("F1 菜单：↑ / ↓ 选择，← / → 修改，Enter 执行，F1 或 Esc 关闭。")
        Body("可在「操控与界面」选择鼠标捕获，也可在转译器 F1 菜单里设置、保存并重启。")
    }
    if (!full) Action(if (expanded) "收起完整键位" else "查看完整键位", { expanded = !expanded }, symbol = Mark.CHEVRON)
}

@Composable private fun OptionMenu(opt:Option,selected:Choice,choices:List<Choice>,select:(Choice)->Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement=Arrangement.spacedBy(5.dp)) {
        Text(opt.label,color=Muted,fontSize=13.sp,fontWeight=FontWeight.Medium)
        Box {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Paper)
                .border(1.dp,Line,RoundedCornerShape(10.dp)).clickable(role=Role.DropdownList,onClickLabel="选择${opt.label}") { expanded=true }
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
@Composable internal fun DownloadPage(app:LauncherState) {
    val engineBusy=app.downloads.slotInUse(DownloadKind.ENGINE)
    val gameBusy=app.downloads.slotInUse(DownloadKind.GAME)
    val count=listOf(executable(app.engine,ENGINE),executable(app.game,GAME)).count { it }
    Hero("02   /   LIBRARY", "下载中心", "查看后台任务与进度。已有文件可直接导入；开始下载前会再次确认保存位置。")
    DownloadTasks(app)
    SeedingCard(app, gameBusy)
    Panel("本地文件",Mark.BOX,"$count / 2 已就绪") {
        Tiles(listOf(true,false)) { engine ->
            if(engine) FileTile("转译器",ENGINE,app.engine) { app.choose(true) }
            else FileTile("游戏入口",GAME,app.game) { app.choose(false) }
        }
        if(engineBusy || gameBusy) Body("安装仍会在原目录继续；现在重新选择的文件不会被安装结果替换。")
        ArchiveLocation(app, gameBusy)
    }
    Panel("启动器与转译器下载来源", Mark.DOWN) {
        val priority = app.downloadPriority
        OptionMenu(downloadPriorityOption, Choice(priority.key, priority.label), downloadPriorityOption.choices, app::setDownloadPriority)
        Body("当前顺序：${priority.describe()}。自动模式下，北京时间用 gh-proxy 优先，其他时区用 GitHub 官方优先。")
        Body("每轮用尽来源后只再试一轮；支持分段的 ZIP 默认用 8 线程。修改仅对之后的检查和新任务生效。")
    }
    Panel("下载位置",Mark.FOLDER) {
        SelectionContainer { Body(app.destination.toString(),color=Ink) }
        Body("新目录仅用于之后新建的任务，不会移动已下载的文件。")
        Actions {
            Action("更改目录",app::changeDirectory,symbol=Mark.FOLDER); Action("恢复安装目录",app::resetDirectory)
        }
    }
    Panel("获取转译器",Mark.DOWN,"GitHub Releases") {
        SelectionContainer { Body(app.releaseMessage) }
        Actions {
            Action(if(engineBusy) "任务已在下载中心" else "下载此版本",app::installEngine,!engineBusy && !app.lookup && app.release!=null,true,Mark.DOWN)
            Action("检查最新版本",app::discover,!app.lookup)
        }
        if (app.releaseLookupFailed) ManualDownloadFallback(app, launcher = false)
    }
    Panel("获取游戏文件",Mark.BOX,"qBittorrent EE") {
        Body("分别下载游戏本体和运行程序 ZIP。安装时会解压运行程序并保留原始 ZIP；安装完成后不会自动做种。内置 Enhanced Edition 默认断开命中已知迅雷特征的公开种子节点。")
        Actions { Pill("单任务 1000 连接"); Pill("下载不限速"); Pill("两项共用上传上限设置 ${app.seeds.uploadMiB} MiB/s") }
        val seeding = app.seeds.working || app.seeds.activePlan
        Action(when { gameBusy -> "任务已在下载中心"; app.seeds.activePlan -> "请先结束未完成的做种项"; seeding -> "正在结束做种"; else -> "下载或继续下载" },
            app::installGame,!gameBusy && !seeding,true,Mark.DOWN)
    }
    Panel("传输记录",Mark.LOG) {
        val tail=app.logs.trimEnd().lines().takeLast(3).joinToString("\n").ifBlank { "任务消息将在这里显示。" }
        Body(tail); Action("查看完整记录",{ app.showLogs=true })
    }
}
@Composable private fun ArchiveLocation(app: LauncherState, gameSlotInUse: Boolean) {
    val game = app.game ?: return
    // Refresh even when a completed installation republishes the same selected path. This is a
    // bounded offline receipt lookup, never a guessed ZIP path or a scan of an imported folder.
    val zip = remember(game, gameSlotInUse) { SeedInstall.archivePath(stateDir, game) }
    Eyebrow("当前游戏  /  原始运行程序 ZIP")
    if (zip == null) {
        Body("未能确认当前游戏的原始 ZIP 位置。")
    } else {
        SelectionContainer { Body(zip.toString(), color = Ink) }
        Action("打开所在文件夹", {
            EventQueue.invokeLater {
                try {
                    check(app.game == game && SeedInstall.archivePath(stateDir, game) == zip) { "游戏选择或原始 ZIP 位置已更改，请重新确认。" }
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
    Action("重看新手教程", app::showGuide, symbol=Mark.INFO)
    Panel("启动器更新", Mark.DOWN, "当前 v${LauncherUpdates.current}") {
        val task = app.downloads.rows.firstOrNull { it.kind == DownloadKind.LAUNCHER }
        val update = app.launcherUpdate
        if (task == null || (task.phase == DownloadPhase.DONE && update !is LauncherUpdateStatus.Installed)) {
            SelectionContainer { Body(update.message) }
        }
        Actions {
            Action(if (update == LauncherUpdateStatus.Checking) "正在检查……" else "检查更新", app::checkLauncherUpdate,
                enabled = app.canCheckLauncherUpdate, primary = !app.canInstallLauncherUpdate, symbol = Mark.DOWN)
            if (app.canInstallLauncherUpdate) Action("下载并安装新版", app::installLauncherUpdate, primary = true)
            if (update is LauncherUpdateStatus.Installed && task == null) {
                Action("打开新版目录", { app.openNewLauncherFolder(update.exe) }, enabled = !app.downloads.closing, symbol = Mark.FOLDER)
            }
            Action("查看发布页", { link("$LAUNCHER_REPOSITORY/releases") }, symbol = Mark.LINK)
        }
        if (task != null) TransferCard(task, app)
        if (update is LauncherUpdateStatus.Failed) ManualDownloadFallback(app, launcher = true)
    }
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
