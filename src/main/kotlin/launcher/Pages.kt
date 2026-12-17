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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import java.awt.Desktop
import java.awt.EventQueue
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
@Composable private fun AdapterMenu(app: LauncherState) {
    val choices = adapters.map { Choice(it.id, it.title) }
    ChoiceMenu("转译器", choices.single { it.value == app.adapter.id }, choices) { choice ->
        app.selectAdapter(adapters.single { it.id == choice.value })
    }
}

@Composable internal fun StartPage(app: LauncherState) {
    Panel("启动游戏", Mark.PLAY, if (app.lib.ready) "文件已就绪" else "待准备") {
        Tiles(listOf(true,false)) { first ->
            if (first) AdapterMenu(app)
            else if (app.adapter == LarpAdapter)
                OptionMenu(larpEntry, app.entry, larpEntry.choices, app::selectEntry)
            else Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Eyebrow("官方启动器")
                Body("在 VODKA 中设置主机和画面，点 Play 开始。")
            }
        }
        if (app.adapter == LarpAdapter) Body("XSS 固定使用 Series S。XSX 入口优先沿用菜单选择，游戏内按 F10 调整。")
        Actions {
            Action(if (app.adapter == VodkaAdapter) "打开 VODKA" else "启动游戏", app::launch, app.canLaunch, primary = true, symbol = Mark.PLAY)
            Action("管理存档", { app.page = Section.DATA })
            Body("统一存档 · ${app.profileId}    最近备份 · ${app.lastBackup}")
        }
        Body(app.preparingMessage ?: app.busy ?: when {
            app.adapter == VodkaAdapter -> "打开时自动同步路径、备份进度并补齐 D3D12。请在这里更换目录，退出游戏后再关闭 VODKA。"
            app.localVersions.any { it.exe == app.engine && it.build == EngineBuild(LarpAdapter, "NVIDIA") } ->
                "启动前会备份进度。每次按显存覆盖 NVIDIA 驱动中的 Shader Heap，自定义值会被替换，跨版本生效。拒绝授权仍可启动。"
            else -> "缺少文件时，确认后自动下载。启动前会备份当前进度。"
        })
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
            if (engine) FileTile("转译器位置", app.adapter.binary, app.engine, choose)
            else FileTile("游戏文件位置", GAME, app.game, choose)
        }
    }
}

@Composable private fun OptionMenu(opt:Option,selected:Choice,choices:List<Choice>,select:(Choice)->Unit) =
    ChoiceMenu(opt.label, selected, choices, select)

@Composable private fun ChoiceMenu(label:String,selected:Choice,choices:List<Choice>,select:(Choice)->Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement=Arrangement.spacedBy(5.dp)) {
        Text(label,color=Muted,fontSize=14.sp,fontWeight=FontWeight.Medium)
        Box {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Paper)
                .border(1.dp,Line,RoundedCornerShape(10.dp)).clickable(role=Role.DropdownList,onClickLabel="选择$label") { expanded=true }
                .padding(horizontal=12.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
                Text(selected.label,Modifier.weight(1f),fontSize=15.sp,color=Ink);Symbol(Mark.CHEVRON,Modifier.size(15.dp))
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
            AdapterMenu(app)
            val localVersion = app.localVersions.firstOrNull { it.exe == app.engine }
            val releases = app.versions
            val selected = app.release
            val larp = app.larpSelection.takeIf { app.adapter == LarpAdapter }
            Body(listOfNotNull(localVersion?.let { "当前选用：${it.label}" }, app.releaseMessage,
                larp?.description).joinToString("\n"))
            if (releases.isNotEmpty()) {
                val items = releases.map { v ->
                    val installed = app.localVersions.any { it.matches(v) }
                    val badge = if (larp != null && v == selected) " · ${larp.badge}" else ""
                    Choice(v.key, v.label + badge + (if (v in app.bundled) " · 内置" else "") + (if (installed) " · 已安装" else ""))
                }
                val prompt = if (larp?.pending == true) "自动匹配中，可手动选择" else "请选择正式版本"
                ChoiceMenu("下载版本", items.firstOrNull { it.value == selected?.key } ?: Choice("", prompt), items) { choice ->
                    releases.firstOrNull { it.key == choice.value }?.let(app::selectRelease)
                }
                larpIntelHint(selected?.build, selected?.tag)?.let { Body(it) }
            }
            Actions {
                Action("检查更新", app::discover, !app.lookup)
                val local = app.localVersions.firstOrNull { selected != null && it.matches(selected) }
                when {
                    engineBusy -> Action("查看进度", app::showDownloadCenter)
                    local != null -> Action(if (app.engine == local.exe) "已选用" else "选用此版本",
                        { app.selectEngine(local) }, app.engine != local.exe, primary = true)
                    else -> Action(if (selected != null && selected in app.bundled) "离线安装" else "下载", app::installEngine, selected != null && !app.lookup, primary = true, symbol = Mark.DOWN)
                }
            }
            if (app.releaseLookupFailed || app.downloads.rows.any { it.kind == DownloadKind.ENGINE && it.sourcesExhausted })
                ManualDownloadFallback(app, launcher = false)
        } else Panel("启动器", Mark.DOWN, "当前 v${LauncherUpdates.current}") {
            val update = app.launcherUpdate
            Body(update.message)
            UpdateSourcePicker(app)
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
    RuntimePanel(app)
}

@Composable internal fun UpdateSourcePicker(app: LauncherState) {
    val selected = app.downloadPriority
    if (app.switchingSource) Body("正在停止旧线路并清理下载进度……")
    else if (app.launcherUpdate !is LauncherUpdateStatus.Ready) {
        OptionMenu(downloadPriorityOption, Choice(selected.key, selected.label), downloadPriorityOption.choices, app::setDownloadPriority)
        Body("同源最多重试 3 次，支持断点续传。切换下载源会删除旧进度，未完成的任务将从头下载。")
    }
}

@Composable private fun RuntimePanel(app: LauncherState) {
    val busy = app.downloads.slotInUse(DownloadKind.RUNTIME)
    val engine = app.engine
    var selected by remember(engine, app.adapter) { mutableStateOf(emptySet<EngineComponent>()) }
    LaunchedEffect(engine, app.adapter, busy) {
        if (!busy) app.refreshRuntimes() else selected = emptySet()
    }
    Panel("${app.adapter} 组件", Mark.CHIP, app.localVersions.firstOrNull { it.exe == engine }?.label) {
        if (engine == null) {
            Body("安装或选用一个本地版本后，可在这里管理内置组件。")
        } else {
            Body(if (app.adapter == VodkaAdapter) "首次启动自动补齐 D3D12。其他组件按需勾选，画面选项请在官方界面启用。"
                else "仅安装到当前版本。外部 MFG 需要 Streamline。OptiScaler 会在 bin 中安装 dxgi.dll，保留已有 INI 设置。")
            if (app.runtimeNote.isNotBlank()) Body(app.runtimeNote)
            val states = app.runtimeStatus
            for ((group, items) in EngineComponent.entries.filter { it in states }.groupBy { it.group }) {
                Eyebrow(group)
                Tiles(items, 730.dp) { item ->
                    val status = states.getValue(item)
                    val checked = item in selected
                    val enabled = !busy && status != RuntimeStatus.INSTALLED
                    Row(Modifier.fillMaxWidth().background(CanvasBg, RoundedCornerShape(10.dp))
                        .clickable(enabled = enabled, role = Role.Checkbox) {
                            selected = if (checked) selected - item else selected + item
                        }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked, null, enabled = enabled)
                        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                            Body(item.title, color = Ink)
                            Eyebrow(item.version, Muted)
                        }
                        Pill(status.label, status == RuntimeStatus.INSTALLED)
                    }
                }
            }
            Actions {
                if (busy) Action("查看安装进度", app::showDownloadCenter)
                else {
                    Action("重新检查", { selected = emptySet(); app.refreshRuntimes() })
                    Action("安装或修复所选项", { app.installRuntimes(selected.toList()) },
                        enabled = selected.isNotEmpty() && selected.all { it in states }, primary = true)
                }
            }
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
        Body("仅影响新游戏任务及原始 ZIP。转译器始终安装到启动器目录的 engines。")
        ArchiveLocation(app, gameBusy)
    }
    Panel("启动器下载", Mark.DOWN) {
        UpdateSourcePicker(app)
        Body("转译器优先使用内置包，其他版本直接从各自的官方发布站下载。")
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
@Composable internal fun DataPage(app:LauncherState) {
    LaunchedEffect(app) { app.refreshData() }
    Panel("统一存档", Mark.FOLDER, app.profileId) {
        SelectionContainer { Body(app.store.current.toString(), color = Ink) }
        Body("最近备份 · ${app.lastBackup}。只共享 saves 和 storage。删除启动器目录会同时删除进度和备份，请先导出。")
        Actions {
            Action("打开存档", app::openSaves, symbol = Mark.FOLDER)
            Action("立即备份", app::backup)
            Action("恢复备份", { app.importProgress(true) })
            Action("导入存档", { app.importProgress(false) })
            Action("导出存档", app::exportProgress, primary = true)
        }
        val ids = app.profiles.map { Choice(it, if (it == "main") "主档案 · main" else it) }
        ChoiceMenu("当前档案", ids.firstOrNull { it.value == app.profileId } ?: Choice(app.profileId, app.profileId), ids) {
            app.changeProfile(it.value)
        }
        Body("下次打开转译器时接入所选进度。独立旧存档请用上方的「导入存档」，请选择同时含 saves 和 storage 的目录。")
    }
    Panel("版本缓存", Mark.CHIP) {
        Body("新版本首次启动时，会从同一转译器、同一显卡包的最近低版本复制着色器和管线缓存。清理后不会自动补回。")
        app.caches.forEach { info ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Body("${info.engine.build.adapter} · ${info.engine.label}    ${info.size}", color = Ink)
                    Body(when {
                        info.inheritedFrom != null -> "继承自 ${info.inheritedFrom}"
                        info.stamp == null -> "尚未启用"
                        info.bytes == 0L -> "暂无缓存"
                        else -> "独立生成"
                    })
                    SelectionContainer { Body(info.path.toString()) }
                }
                Action("清理", { app.clearCache(info) }, info.bytes > 0)
            }
        }
        Actions {
            Action("刷新占用", app::refreshData)
            Action("游戏目录", app::openGame)
            Action("${app.adapter.title} 日志", app::openLogs)
        }
    }
}
