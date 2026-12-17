// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable internal fun SavePanel(app: LauncherState) {
    val ready = app.busy == null
    Panel("统一存档", Mark.FOLDER) {
        val ids = app.profiles.map { Choice(it, if (it == "main") "主档案 · main" else it) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.weight(1f)) {
                ChoiceMenu("当前档案", ids.firstOrNull { it.value == app.profileId } ?: Choice(app.profileId, app.profileId), ids) {
                    app.changeProfile(it.value)
                }
            }
            Action("打开目录", app::openSaves, ready, symbol = Mark.FOLDER)
        }
        SelectionContainer { Text(app.store.current.toString(), color = Muted, fontSize = 14.sp, lineHeight = 20.sp) }
        Actions {
            Action("立即备份", app::backup, ready, primary = true)
            Action("导入存档", { app.importProgress() }, ready)
            Action("导出存档", { app.exportProgress() }, ready)
        }
        Body("删除启动器前，请先将需要的存档导出到其他位置。")
    }
    val automatic = app.history.filter { it.kind == BackupKind.AUTO }
    val quota = if (automatic.size > SAVE_LIMIT) "待整理 · ${automatic.size} 份" else "已保留 ${automatic.size} / $SAVE_LIMIT"
    Panel("自动备份", Mark.SHIELD, quota) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Body(automatic.firstOrNull()?.let { "最近自动备份 · ${it.time}" } ?: "当前档案暂无自动备份", Modifier.weight(1f), color = Ink)
            Action("查看历史存档", { app.dataTab = DataTab.HISTORY }, symbol = Mark.LOG)
        }
        Body("启动前、退出后有变化才备份，保留最近 $SAVE_LIMIT 份。手动备份不自动清理。")
        if (automatic.any { it.reason == "旧版备份" }) {
            Body("旧版备份也计入上限。下次创建自动备份时会清理超额记录，重要进度请先转为手动备份。", color = Ink)
        }
    }
    Panel("存档联接", Mark.SLIDERS) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Body("启动时自动修复。手动修复会将所有已安装版本接入当前档案。", Modifier.weight(1f))
            Action("修复存档联接", app::repairSaves, ready)
        }
    }
}

@Composable internal fun SaveHistoryPage(app: LauncherState) {
    var filter by remember(app.profileId) { mutableStateOf<BackupKind?>(null) }
    val all = app.history
    val rows = all.filter { filter == null || filter == it.kind }
    Panel("历史存档", Mark.LOG, formatBytes(all.sumOf { it.bytes })) {
        Body("当前档案 · ${app.profileId}    自动备份和操作前备份各保留 $SAVE_LIMIT 份。")
        Actions {
            for (kind in listOf(null) + BackupKind.entries) {
                val count = if (kind == null) all.size else all.count { it.kind == kind }
                FilterChip(selected = filter == kind, onClick = { filter = kind },
                    label = { Text("${kind?.title ?: "全部"}  $count") },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Mint, selectedLabelColor = Accent))
            }
            TextButton(onClick = app::refreshData) { Text("刷新") }
        }
        if (rows.isEmpty()) {
            Body(if (all.isEmpty()) "还没有备份。在「存档管理」中可以随时创建一份手动备份。" else "当前分类暂无备份。")
        }
        for (item in rows) key(item.path) {
            HorizontalDivider(color = Line)
            HistoryRow(item, app)
        }
    }
}

@Composable private fun HistoryRow(item: SaveSnapshot, app: LauncherState) {
    val ready = app.busy == null
    var menu by remember { mutableStateOf(false) }
    val options: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Action("恢复", { app.importProgress(item) }, ready)
            Box {
                TextButton(onClick = { menu = true }, enabled = ready) { Text("更多"); Symbol(Mark.CHEVRON, Modifier.size(15.dp)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Paper) {
                    if (item.kind != BackupKind.MANUAL) DropdownMenuItem(text = { Text("转为手动备份") },
                        onClick = { menu = false; app.renameBackup(item, keep = true) })
                    DropdownMenuItem(text = { Text("重命名") }, onClick = { menu = false; app.renameBackup(item) })
                    DropdownMenuItem(text = { Text("导出此备份") }, onClick = { menu = false; app.exportProgress(item) })
                    DropdownMenuItem(text = { Text("打开所在目录") }, onClick = { menu = false; app.openBackup(item) })
                    HorizontalDivider(color = Line)
                    DropdownMenuItem(text = { Text("删除备份", color = MaterialTheme.colorScheme.error) },
                        onClick = { menu = false; app.deleteBackup(item) })
                }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val narrow = maxWidth < 500.dp
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Actions {
                    Text(item.title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                    Pill(item.kind.title, item.kind == BackupKind.MANUAL)
                    if (item.kind != BackupKind.MANUAL) Body(item.reason)
                }
                Body((if (item.name.isNotEmpty()) "${item.time}  ·  " else "") + item.detail)
                if (narrow) options()
            }
            if (!narrow) options()
        }
    }
}

@Composable internal fun BackupNamePrompt(title: String, initial: String, accept: String, answer: (String?) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    val valid = runCatching { saveName(text) }.isSuccess
    Surface(color = Paper) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge, color = Ink)
            OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().focusRequester(focus), singleLine = true,
                label = { Text("备份名称（可选）") }, isError = !valid)
            Body(if (valid) "留空使用备份时间，最多 $SAVE_NAME_LIMIT 个字符。" else "请使用不超过 $SAVE_NAME_LIMIT 个字符的单行文字。")
            Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
                Action("取消", { answer(null) })
                Action(accept, { answer(saveName(text)) }, valid, primary = true)
            }
        }
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
}

@Composable private fun ProgressCard(title: String, info: Manifest?) {
    Column(Modifier.fillMaxWidth().background(CanvasBg, RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Eyebrow(title)
        if (info == null) Body("尚无存档")
        else {
            Body(if (info.incomplete) "存档不完整" else if (info.time == 0L) "空白存档"
                else Instant.ofEpochMilli(info.time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")), color = Ink)
            Body("${formatBytes(info.bytes)}  ·  ${info.count} 个文件")
        }
    }
}

@Composable internal fun CompareProgressPrompt(title: String, pair: SaveComparison, answer: (Boolean) -> Unit) {
    val same = pair.existing?.hash == pair.incoming.hash
    Surface(color = Paper) {
        Column(Modifier.fillMaxSize().padding(22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("$title · ${pair.current.fileName}", style = MaterialTheme.typography.titleLarge, color = Ink)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Tiles(listOf(true, false), 430.dp) { before ->
                    if (before) ProgressCard("当前进度", pair.existing)
                    else ProgressCard(if (pair.restore) "即将恢复的进度" else "即将导入的进度", pair.incoming)
                }
                SelectionContainer { Body("来源目录\n${pair.source}") }
                Body(when {
                    same -> "两份进度相同，无需替换。"
                    pair.preserve != null -> "当前存档不完整，原有文件将保留在\n${pair.preserve}"
                    pair.existing == null || pair.existing.count == 0 -> "将使用选中的整份进度。"
                    else -> "将先保存操作前备份，再整对替换当前进度，不合并文件。"
                }, color = Ink)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
                if (!same) Action("取消", { answer(false) })
                Action(if (same) "知道了" else if (pair.restore) "确认恢复" else "确认导入", { answer(!same) }, primary = true)
            }
        }
    }
}
