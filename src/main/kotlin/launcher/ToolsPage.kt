// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.foundation.*
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draganddrop.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.awt.datatransfer.DataFlavor
import java.io.File

@Composable internal fun ToolsPage(app: LauncherState) {
    val tool = app.unpack
    val a = tool.archive
    val p = tool.progress
    Panel("原地解压", Mark.BOX, "本地 NTFS") {
        if (a == null) Row(verticalAlignment = Alignment.CenterVertically) {
            Text("游戏装得下，却没有空间同时存放压缩包？", Modifier.weight(1f),
                color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            TextButton(onClick = tool::toggleIntro) { Text(if (tool.expanded) "收起说明" else "展开说明") }
        }
        if (a == null && tool.expanded) {
            Body("原地解压会一边写入游戏文件，一边释放压缩包占用的空间。请把压缩包和解压目录放在同一个盘。")
            Row(Modifier.fillMaxWidth().background(Mist, RoundedCornerShape(12.dp)).padding(14.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Example("举例 · 已下载", "100 GB 压缩包")
                Example("普通解压", "还需 150 GB")
                Example("原地解压", "60 GB 或可完成", true)
            }
            Body("示例中游戏解压后为 150 GB。实际需要多少空间，取决于文件大小和压缩方式。")
        }
        if (a == null) DropArchive(tool)
        else {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Body("${a.format.uppercase()}  ·  ${a.parts.size} 卷    ${a.first}", color = Ink)
                    Body("解压到    ${tool.destination}")
                }
            }
            var list by remember(a) { mutableStateOf(false) }
            if (!tool.busy && !tool.resumable && p?.complete != true) Actions {
                Action("更改解压位置", tool::changeDestination, symbol = Mark.FOLDER)
                if (a.parts.size > 1) TextButton(onClick = { list = !list }) { Text(if (list) "收起分卷" else "核对全部分卷") }
                TextButton(onClick = tool::clear) { Text("重新选择") }
            }
            if (list) SelectionContainer {
                Body(a.parts.joinToString("\n") { it.fileName.toString() },
                    Modifier.heightIn(max = 135.dp).verticalScroll(rememberScrollState()))
            }
        }
        if (p?.complete != true) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Symbol(Mark.INFO, Modifier.size(19.dp), MaterialTheme.colorScheme.error)
            Body("原压缩包会被逐步删除，无法还原。请勿用于唯一一份重要资料。", color = MaterialTheme.colorScheme.error)
        }
        if (tool.message.isNotBlank()) Body(tool.message, color = MaterialTheme.colorScheme.error)
    }
    if (a == null) return
    when {
        p?.complete == true -> Panel("解压完成", Mark.CHECK, formatBytes(p.total)) {
            Body("文件已保存到 ${tool.destination}")
            if (p.phase == "leftover") Body("部分原包未能删除，剩余分卷可能已不完整。", color = MaterialTheme.colorScheme.error)
            Actions {
                if (tool.game != null) Action("设为游戏目录", app::useUnpackedGame, primary = true)
                Action("打开目录", tool::open, symbol = Mark.FOLDER)
                Action("解压其他文件", tool::clear)
            }
        }
        tool.busy && p != null -> UnpackMeter(tool, p)
        p?.phase == "ready" -> SpaceAnalysis(tool, p)
        else -> Panel(if (tool.resumable) "未完成的解压" else "检查压缩包", Mark.INFO) {
            if (p != null) Body(p.detail, color = if (p.phase == "stopped") Ink else MaterialTheme.colorScheme.error)
            var candidates by remember(a, p) { mutableStateOf("") }
            if (p?.phase == "password") {
                // SecureTextField is single-line. Preserve newlines between pasted passwords.
                OutlinedTextField(candidates, { candidates = it }, Modifier.fillMaxWidth(),
                    label = { Text("解压密码") }, visualTransformation = PasswordVisualTransformation(), maxLines = 4)
                Body("可粘贴多个候选密码，每行一个。仅用于本次解压，不会保存。")
            }
            Actions {
                if (p?.phase != "lost") Action(if (tool.resumable) "检查并续解" else "重新分析",
                    { tool.analyze(candidates); candidates = "" }, primary = true)
                if (tool.resumable) {
                    Action("打开目录", tool::open)
                    TextButton(onClick = tool::clear) { Text("放弃续解记录") }
                }
            }
        }
    }
}

@Composable private fun RowScope.Example(label: String, value: String, positive: Boolean = false) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = Muted, fontSize = 13.sp)
        Text(value, color = if (positive) Accent else Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    }
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable private fun DropArchive(tool: UnpackController) {
    var hovered by remember { mutableStateOf(false) }
    val target = remember(tool) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) { hovered = true }
            override fun onExited(event: DragAndDropEvent) { hovered = false }
            override fun onEnded(event: DragAndDropEvent) { hovered = false }
            override fun onDrop(event: DragAndDropEvent): Boolean = runCatching {
                val files = event.awtTransferable.getTransferData(DataFlavor.javaFileListFlavor) as List<*>
                val file = files.firstOrNull() as? File ?: return false
                tool.choose(file.toPath())
                true
            }.getOrDefault(false)
        }
    }
    val shape = RoundedCornerShape(14.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(if (hovered) Mint else CanvasBg)
        .border(1.dp, if (hovered) Accent else Line, shape)
        .dragAndDropTarget({ true }, target)
        .clickable(onClick = tool::select).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Symbol(Mark.FOLDER, Modifier.size(30.dp))
        Text("将压缩包拖到这里，或点击选择", color = Ink, fontWeight = FontWeight.Medium)
        Body("支持 ZIP、7z、RAR。分卷请放在同一目录，选择任意一卷即可。")
        Action("选择压缩包", tool::select, primary = true)
    }
    Body("选择后先检查完整性并估算空间，确认开始前不会修改压缩包。")
}

@Composable private fun SpaceAnalysis(tool: UnpackController, p: UnpackProgress) {
    val need = p.required(tool.fast)
    val enough = p.free >= need
    val normal = p.total - p.done
    Panel("空间分析", Mark.CHIP, if (tool.resumable) "续解" else "已通过完整性检查") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Example("原压缩包", formatBytes(p.packed))
            Example("解压后", formatBytes(p.total))
            Example("当前可用", formatBytes(p.free))
            Example("预计至少需要", formatBytes(need), enough)
        }
        Tiles(listOf(false, true)) { fast ->
            val chosen = fast == tool.fast
            val shape = RoundedCornerShape(12.dp)
            Column(Modifier.fillMaxWidth().clip(shape).background(if (chosen) Mint else Paper)
                .border(1.dp, if (chosen) Accent else Line, shape)
                .selectable(chosen, role = Role.RadioButton, onClick = { tool.fast = fast }).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    RadioButton(chosen, null, Modifier.size(20.dp))
                    Text(if (fast) "极限省空间" else "稳定模式 · 推荐", color = Ink, fontWeight = FontWeight.SemiBold)
                }
                Body(if (fast) "大文件也能分段释放空间。意外中断可能需要重新下载。" else "整组文件写入并核对后再释放空间。中断后可从已完成的组继续。")
            }
        }
        val note = when {
            !enough && !tool.fast && p.free >= p.extreme -> "稳定模式还缺 ${formatBytes(need-p.free)}。可考虑极限省空间模式。"
            !enough -> "预计空间不足，请至少再腾出 ${formatBytes(need-p.free)}。"
            !tool.resumable && p.free >= normal -> "空间充足。若想保留原包，建议使用普通解压软件。"
            else -> "预计可以完成解压。相比直接解压，预计可少占用 ${formatBytes((normal-need).coerceAtLeast(0))} 空间。"
        }
        val after = if (!tool.resumable && enough) "  预计完成后可用 ${formatBytes(p.free + p.packed - p.total)}。" else ""
        Body(note + after, color = if (enough) Accent else MaterialTheme.colorScheme.error)
        Actions {
            Action(if (tool.resumable) "继续原地解压" else "开始原地解压", tool::launch, enough, true, Mark.PLAY)
            if (tool.resumable) TextButton(onClick = tool::clear) { Text("放弃续解记录") }
        }
    }
}

@Composable private fun UnpackMeter(tool: UnpackController, p: UnpackProgress) {
    val title = when {
        p.phase == "paused" -> "已暂停"
        p.phase == "stopping" -> "正在完成当前文件组"
        !tool.running -> "正在检查压缩包和估算空间"
        else -> "正在原地解压"
    }
    val ratio = if (p.total > 0) (p.done.toFloat() / p.total).coerceIn(0f,1f) else null
    Panel(title, Mark.BOX, ratio?.let { "%.1f%%".format(it * 100) }) {
        Text(p.detail, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (ratio != null) LinearProgressIndicator(progress = { ratio }, modifier = Modifier.fillMaxWidth())
        else LinearProgressIndicator(Modifier.fillMaxWidth())
        Body("已处理 ${formatBytes(p.done)} / ${formatBytes(p.total.takeIf { it > 0 })}" +
            if (tool.speed > 0) "    ${formatBytes(tool.speed)}/s    预计剩余 ${formatDuration((p.total-p.done)/tool.speed)}" else "")
        if (tool.running) {
            Body("已释放 ${formatBytes(p.released)}    磁盘可用 ${formatBytes(p.free)}")
            Body("关闭启动器后解压仍会继续。停止时会先完成当前文件组，请勿移动文件或关机。")
            Actions {
                if (p.phase != "stopping") {
                    Action(if (p.phase == "paused") "继续" else "暂停", tool::pauseOrResume)
                    Action("停止并保留进度", tool::requestStop)
                }
                Action("打开目录", tool::open)
            }
        } else {
            Body("预检会读取并解码所有分卷。此时不会修改原包。")
            Action("取消分析", tool::requestStop)
        }
    }
}
