// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import java.nio.file.Path
import java.util.Locale
import kotlin.math.floor

@Composable internal fun DownloadTasks(app: LauncherState) {
    val rows = app.downloads.rows
    Panel("传输任务", Mark.DOWN, "${rows.size} 项") {
        if (app.lookup) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            Body("正在按来源顺序检查转译器版本……")
        }
        if (rows.isEmpty()) Body("暂无传输任务。可在下方导入已有文件，或选择要下载的内容。")
        for (row in rows) key(row.kind) { TransferCard(row, app) }
    }
}

private val DownloadPhase.label: String get() = when (this) {
    DownloadPhase.RUNNING -> "进行中"
    DownloadPhase.PAUSING -> "正在暂停"
    DownloadPhase.PAUSED -> "已暂停"
    DownloadPhase.CANCELLING -> "正在取消"
    DownloadPhase.FINALIZING -> "正在收尾"
    DownloadPhase.FAILED -> "失败"
    DownloadPhase.DONE -> "已结束"
}

private val DownloadKind.service: String get() = when (this) {
    DownloadKind.ENGINE -> "GitHub Releases"
    DownloadKind.GAME -> "qBittorrent EE"
    DownloadKind.DLSS -> "转译器 · get-dlss"
    DownloadKind.LAUNCHER -> "启动器 · GitHub Releases"
}

@Composable internal fun TransferCard(row: DownloadRow, app: LauncherState) {
    val installed = row.installedPath
    if (row.kind in setOf(DownloadKind.ENGINE, DownloadKind.LAUNCHER) && row.phase == DownloadPhase.DONE && installed != null) {
        InstallCompletion(row, installed, app)
        return
    }
    val running = row.phase == DownloadPhase.RUNNING
    Column(Modifier.fillMaxWidth().background(CanvasBg, RoundedCornerShape(12.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Eyebrow(row.kind.service, Muted)
                Text(row.title, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
            Pill(row.phase.label, running)
        }
        SelectionContainer { Body("目标：${row.target.ifBlank { "未提供" }}") }
        if (row.message.isNotBlank()) SelectionContainer {
            Body(row.message, color = if (row.phase == DownloadPhase.FAILED) MaterialTheme.colorScheme.error else Ink)
        }
        val game = row.kind == DownloadKind.GAME
        if (game) Tiles(SeedPart.entries, 680.dp) { part ->
            val state = row.parts[part]
            val live = running && (!row.split || (state?.running == true && !state.pending && !state.removed)) &&
                row.meters.none { it.name == "安装文件" }
            val meter = row.meters.firstOrNull { payload(it.name) == part && state?.removed != true }
                ?.copy(name = part.title) ?: TransferMeter(part.title, if (live) "等待进度信息" else "")
            key(part) {
                StreamMeter(meter, live, payload = true) {
                    if (state != null && !row.canDismiss) {
                        Body(when {
                            state.running && row.phase == DownloadPhase.PAUSED -> "任务已暂停，保留进度"
                            state.running && row.phase == DownloadPhase.FAILED -> "任务已停止，可重试"
                            else -> state.message
                        })
                        if (row.canControlParts && !app.downloads.closing) Actions {
                            for (action in PartAction.entries) if (action in state.actions) {
                                Action(if (state.cleaning && action == PartAction.PURGE) "重试清理（删除暂存数据）" else action.label,
                                    { app.controlPart(part, action) })
                            }
                        }
                    }
                }
            }
        }
        val meters = if (game) row.meters.filter { payload(it.name) == null } else row.meters
        if (meters.isEmpty() && running && !game) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Body(if (row.managed) "正在等待进度信息。" else "外部服务未提供传输进度。")
        }
        if (meters.isNotEmpty()) Tiles(meters, 680.dp) { meter ->
            key(meter.name) { StreamMeter(meter, running, payload = false) }
        }
        if (!row.managed && running) Body("此任务由外部服务执行，无法在启动器内暂停或取消。")
        TransferActions(row, app)
        if (row.sourcesExhausted && row.kind in setOf(DownloadKind.ENGINE, DownloadKind.LAUNCHER)) {
            ManualDownloadFallback(app, launcher = row.kind == DownloadKind.LAUNCHER)
        }
    }
}

@Composable internal fun ManualDownloadFallback(app: LauncherState, launcher: Boolean) {
    val instructions = if (launcher) "下载完整 Windows x64 便携包，解压到新目录。退出旧版后再打开新版。"
        else "下载转译器 ZIP，完整解压后在「本地文件」导入 victory.exe。"
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), color = Mist) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("自动来源不可用？", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Body("$instructions 请自行核对文件来源、版本和校验值。")
            Action("夸克网盘手动下载", app::openManualDownload, enabled = !app.downloads.closing, symbol = Mark.LINK)
        }
    }
}

@Composable private fun InstallCompletion(row: DownloadRow, exe: Path, app: LauncherState) {
    val launcher = row.kind == DownloadKind.LAUNCHER
    val selected = app.engine == exe
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = Mint) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                IconTile(Mark.CHECK)
                Column(Modifier.weight(1f)) {
                    Eyebrow("下载、解压和安装均已完成")
                    Text(row.title, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                }
                Surface(color = Paper, shape = RoundedCornerShape(50)) {
                    Text("已安装", Modifier.padding(horizontal = 10.dp, vertical = 4.dp), color = Accent, fontSize = 12.sp)
                }
            }
            SelectionContainer { Body(exe.toString(), color = Ink) }
            Body(when {
                launcher -> "旧版与用户数据未改动。请退出当前启动器，再从新版目录打开 $LAUNCHER_EXE。"
                selected -> "此版本已选用，可返回启动台。"
                else -> "此版本已保存，当前选用的转译器未更改。"
            })
            row.completion?.warning?.let { Body(it, color = MaterialTheme.colorScheme.error) }
            Actions {
                if (launcher) {
                    Action("打开新版目录", { app.openNewLauncherFolder(exe) }, enabled = !app.downloads.closing, primary = true, symbol = Mark.FOLDER)
                } else {
                    Action(if (selected) "返回启动台" else "选用并返回启动台", { app.useCompletedEngine(exe) },
                        enabled = !app.downloads.closing, primary = true, symbol = Mark.PLAY)
                    Action("打开安装目录", { app.openCompletedEngine(exe) }, enabled = !app.downloads.closing, symbol = Mark.FOLDER)
                }
                TextButton(onClick = { app.downloads.dismiss(row.kind) }, enabled = !app.downloads.closing) { Text("关闭提示") }
            }
        }
    }
}

@Composable private fun TransferActions(row: DownloadRow, app: LauncherState) {
    val kind = row.kind
    if (row.canDismiss) {
        Action("移除记录", { app.downloads.dismiss(kind) }); return
    }
    if (row.split) {
        // A failed shared install (or a global exit pause) may need to re-enter run(). This never
        // changes either payload's mode. A normally dormant pair wakes only via its own part buttons.
        if (row.canResume) Action(when {
            row.parts.values.any { it.cleaning } -> "继续先前确认的清理"
            row.phase == DownloadPhase.FAILED -> "重试任务"
            else -> "继续安装任务"
        }, { app.resumeDownload(kind) }, enabled = !app.downloads.closing)
        return
    }
    val keep = row.canCancel(purge = false)
    val purge = row.canCancel(purge = true)
    if (!row.canPause && !row.canResume && !keep && !purge) return
    val retryCleanup = row.phase == DownloadPhase.FAILED && row.cleanup != null
    Actions {
        if (row.canPause) Action("暂停", { app.pauseDownload(kind) })
        if (row.canResume) Action(when {
            row.phase == DownloadPhase.FAILED -> "重试任务"
            row.keepsPartialProgress -> "继续下载"
            else -> "继续任务"
        }, { app.resumeDownload(kind) }, primary = true)
        if (keep) {
            val label = if (row.keepsPartialProgress) "取消并保留进度" else "取消并保留缓存"
            Action(if (retryCleanup) "重试$label" else label, { app.cancelDownload(kind, false) })
        }
        if (purge) Action(if (retryCleanup) "重试清理临时文件" else "取消并清理临时文件", { app.cancelDownload(kind, true) })
    }
}

// The installer reports the two torrent payloads independently, keyed by name, not by list order.
// Other meters (e.g. assembling the install image) are separate work, never substitutes for a payload.
private fun payload(name: String): SeedPart? = when (name) {
    SeedPart.GAME.title, "GTA6.Xbox.v1.0.2.1-CYBERLEEK" -> SeedPart.GAME
    SeedPart.ARCHIVE.title, "运行程序压缩包", "early_xmas.zip" -> SeedPart.ARCHIVE
    else -> null
}
private val PartAction.label: String get() = when (this) {
    PartAction.PAUSE -> "暂停"
    PartAction.RESUME -> "继续下载"
    PartAction.CANCEL -> "取消（保留数据）"
    PartAction.PURGE -> "清除下载内容"
    PartAction.ADD -> "重新添加"
}

@Composable private fun StreamMeter(meter: TransferMeter, running: Boolean, payload: Boolean, footer: @Composable () -> Unit = {}) {
    val done = meter.done?.takeIf { it >= 0 }
    val total = meter.total?.takeIf { it >= 0 }
    // Downloaded bytes are not piece-verification progress.
    val unknownPhase = payload && meter.phase != "下载" && meter.phase != "校验下载文件"
    val fraction = if (!unknownPhase && done != null && total != null && total > 0 && done <= total) done.toDouble() / total else null
    val percent = when {
        total == null -> "总量未知"
        fraction == null -> if (total == 0L && done == 0L) "数据量为零" else "进度未知"
        done == total -> "100%"
        done == 0L -> "0%"
        fraction < 0.001 -> "< 0.1%"
        else -> "%.1f%%".format(Locale.ROOT, minOf(99.9, floor(fraction * 1000) / 10))
    }
    Column(Modifier.fillMaxWidth().background(Paper, RoundedCornerShape(9.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(meter.name, Modifier.weight(1f), color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(if (payload && fraction != null) "已下载 $percent" else percent,
                color = if (fraction != null) Accent else Muted, fontSize = 13.sp)
        }
        // The same stream may switch from network bytes to checksum or extraction bytes.
        if (meter.phase.isNotBlank()) Body("${if (running) "阶段" else "最后阶段"}：${meter.phase}")
        if (fraction != null) LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
        else if (running && total != 0L) LinearProgressIndicator(Modifier.fillMaxWidth())
        else Spacer(Modifier.fillMaxWidth().height(4.dp).background(Line, RoundedCornerShape(2.dp)))
        Actions {
            Body("${if (payload) "已下载" else "已处理"} ${formatBytes(done)} / ${formatBytes(total)}")
            val transferring = running && (!payload || meter.phase == "下载")
            val speed = meter.bytesPerSecond?.takeIf { transferring && it >= 0 }
            Body("速度 ${if (speed == null) "—" else "${formatBytes(speed)}/s"}")
            Body("剩余 ${formatDuration(meter.etaSeconds?.takeIf { transferring })}")
        }
        if (meter.detail.isNotBlank()) SelectionContainer { Body(meter.detail) }
        footer()
    }
}

private val units = listOf("B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
internal fun formatBytes(bytes: Long?): String {
    if (bytes == null || bytes < 0) return "—"
    if (bytes < 1024) return "$bytes B"
    var n = bytes.toDouble()
    var unit = 0
    while (n >= 1024 && unit < units.lastIndex) { n /= 1024; unit++ }
    return "%.1f %s".format(Locale.ROOT, n, units[unit])
}

internal fun formatDuration(seconds: Long?): String = when {
    seconds == null || seconds < 0 -> "—"
    seconds < 60 -> "${seconds}秒"
    seconds < 3600 -> "${seconds / 60}分${seconds % 60}秒"
    seconds < 86400 -> "${seconds / 3600}小时${seconds % 3600 / 60}分"
    else -> "${seconds / 86400}天${seconds % 86400 / 3600}小时"
}
