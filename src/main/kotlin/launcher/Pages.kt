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
@Composable internal fun LaunchPage(app:LauncherState) {
    val ready=executable(app.engine,ENGINE) && executable(app.game,GAME)
    val driverBusy=app.downloads.slotInUse(DownloadKind.DRIVER)
    val dlssBusy=app.downloads.slotInUse(DownloadKind.DLSS)
    Hero("01   /   LAUNCH", "启动台", "选择运行档位和图形选项，然后启动 VIctory。")
    Panel("启动前检查",Mark.PLAY,if(ready) "文件已就绪" else "需要配置") {
        Tiles(listOf(true,false)) { engine -> if(engine) FileTile("转译器",ENGINE,app.engine) else FileTile("游戏入口",GAME,app.game) }
        Actions {
            Action(if(ready) "启动游戏" else "准备游戏文件",if(ready) app::launch else ({ app.page=Section.DOWNLOADS }),!ready || (app.busy==null && !driverBusy && !dlssBusy),primary=true,symbol=if(ready) Mark.PLAY else Mark.DOWN)
            if(ready) Action("管理文件",{ app.page=Section.DOWNLOADS })
        }
    }
    GameControls()
    Panel("启动参数",Mark.SLIDERS) {
        Body("「跟随转译器」不会传入对应参数，由转译器读取 F1 设置和本版本默认值。插帧与超分独立。")
        Tiles(options,480.dp) { opt -> OptionMenu(opt,app.selected(opt),app.availableChoices(opt)) { app.setOption(opt,it) } }
        Surface(shape=RoundedCornerShape(10.dp),color=Mist) { Body(app.graphicsHint,Modifier.fillMaxWidth().padding(11.dp)) }
    }
    val r=app.gpu
    Panel("设备与组件",Mark.CHIP) {
        var details by remember { mutableStateOf(false) }
        val device=r?.gpu
        Body(if (r==null) "正在检测默认 D3D12 设备……" else if(device==null) r.summary else "${device.name}   ·   Shader Model ${device.smText}")
        if(r?.needsRepair==true) Body("当前设备报告低于 Shader Model 6.6。可检查是否有匹配的官方驱动。")
        if(details && device!=null) SelectionContainer { Body(r.summary) }
        Actions {
            if(device!=null) Action(if(details) "收起详情" else "检测详情",{details=!details})
            Action("重新检测",app::probe,!driverBusy); Action("检查并修复",app::repair,!driverBusy && r?.needsRepair==true)
            Action("安装 DLSS 组件",app::getDlss,!dlssBusy)
        }
    }
}
// VIctory v0.1.31-beta README: keyboard emulates the Xbox pad; context-specific game
// actions still follow the on-screen prompts, not a launcher-defined remapping.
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

@Composable private fun GameControls() {
    var expanded by remember { mutableStateOf(false) }
    Panel("游戏按键", Mark.PLAY, "键盘 ↔ Xbox 手柄") {
        Body("让游戏窗口保持在前台。账户提示要求按手柄 A 时，键盘按 Enter 即可确认。")
        Tiles(if (expanded) gameKeys else gameKeys.take(3), 540.dp) { (keys, action) ->
            Column(Modifier.fillMaxWidth().background(Mist, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(keys, color = Accent, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Body(action, color = Ink)
            }
        }
        Body("在游戏中：F1 打开转译器设置，F3 切换性能面板。")
        if (expanded) {
            Body("F1 菜单：↑ / ↓ 选择，← / → 修改，Enter 执行，F1 或 Esc 关闭。")
            Body("鼠标捕获默认关闭。可在 F1 中开启「捕获鼠标」，保存并重启游戏。Alt+Tab 可释放光标；鼠标不会模拟右摇杆，游戏不响应鼠标时请用 I / J / K / L。")
        }
        Action(if (expanded) "收起完整键位" else "查看完整键位", { expanded = !expanded }, symbol = Mark.CHEVRON)
    }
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
