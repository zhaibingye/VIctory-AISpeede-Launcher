// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.awt.ComposeDialog
import androidx.compose.ui.unit.dp
import java.awt.Desktop
import java.awt.Dialog
import java.awt.GraphicsEnvironment
import java.awt.Window
import java.awt.event.KeyEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.*

internal enum class DialogChoice { CANCEL, ACCEPT, ALTERNATIVE }

/** Native file picker; confirmations use the same Material theme as the main window.
 * A modal ComposeDialog pumps the EDT while existing synchronous permission gates await an answer. */
internal class HostDialogs {
    // Both ComposeDialog and JFileChooser's JDialog inherit the owning frame's icon.
    var owner: Window? = null
    fun message(text: String, title: String = "VIctory 启动器") {
        prompt(text, title, "知道了", null, false)
    }
    fun confirm(text: String, title: String): Boolean =
        choose(text, title, "确认并继续") == DialogChoice.ACCEPT

    fun choose(text: String, title: String, accept: String, alternative: String? = null): DialogChoice =
        prompt(text, title, accept, alternative, true)

    private fun prompt(text: String, title: String, accept: String, alternative: String?, ask: Boolean): DialogChoice {
        var result = DialogChoice.CANCEL
        modal(title, if (text.length > 180) 378 else 298) { close ->
            Prompt(text, title, accept, alternative, ask) { choice ->
                result = choice
                close()
            }
        }
        return result
    }

    fun offerKeys(adapter: TranslatorAdapter) = prompt(
        "第一次启动前，可以先看看 $adapter 的键鼠操作和手柄按键。以后也能在启动页查看。", "查看按键教程？",
        "查看按键教程", "跳过", false
    )

    fun nameBackup(title: String, initial: String, accept: String): String? {
        var result: String? = null
        modal(title, 306) { close ->
            BackupNamePrompt(title, initial, accept) { name -> result = name; close() }
        }
        return result
    }

    fun compareProgress(pair: SaveComparison): Boolean {
        var result = false
        val title = if (pair.restore) "恢复存档" else "导入存档"
        modal(title, if (pair.preserve == null) 458 else 526) { close ->
            CompareProgressPrompt(title, pair) { ok -> result = ok; close() }
        }
        return result
    }

    fun selectGpu(cards: List<HeapGpu>): HeapGpu? {
        var result: HeapGpu? = null
        val title = "选择用于计算 Shader Heap 的显卡"
        modal(title, if (cards.size <= 2) 378 else 450) { close ->
            HeapGpuPrompt(title, cards) { selected ->
                result = selected
                close()
            }
        }
        return result
    }

    private fun modal(title: String, height: Int, content: @Composable (() -> Unit) -> Unit) {
        val dialog = ComposeDialog(owner, Dialog.ModalityType.APPLICATION_MODAL)
        try {
            dialog.title=title; dialog.defaultCloseOperation=WindowConstants.DISPOSE_ON_CLOSE
            val screen=GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
            dialog.setSize(minOf(540,screen.width),minOf(height,screen.height))
            dialog.setLocationRelativeTo(owner)
            dialog.rootPane.registerKeyboardAction({ dialog.dispose() },KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE,0),JComponent.WHEN_IN_FOCUSED_WINDOW)
            dialog.setContent { StudioTheme { content { dialog.dispose() } } }
            dialog.isVisible=true
        } finally { dialog.dispose() }
    }
    fun select(current: Path,title: String,directoryOnly: Boolean): Path? {
        val start=generateSequence(current) { it.parent }.firstOrNull { Files.isDirectory(it) } ?: installDir
        val picker=JFileChooser(start.toFile()).apply {
            dialogTitle=title; approveButtonText="选择"; fileSelectionMode=if (directoryOnly) JFileChooser.DIRECTORIES_ONLY else JFileChooser.FILES_AND_DIRECTORIES
        }
        return if (picker.showOpenDialog(owner)==JFileChooser.APPROVE_OPTION) picker.selectedFile.toPath().toAbsolutePath().normalize() else null
    }
    fun openFolder(path: Path) {
        if (!Files.isDirectory(path)) {
            require(!Files.exists(path)) { "此路径不是文件夹：$path" }
            if (!confirm("文件夹尚不存在，要创建并打开吗？\n$path","打开文件夹")) return
            Files.createDirectories(path)
        }
        Desktop.getDesktop().open(path.toFile())
    }
}
@Composable internal fun Prompt(text: String, title: String, accept: String, alternative: String?,
                                ask: Boolean, answer: (DialogChoice) -> Unit) {
    Surface(color=Paper) {
        Column(Modifier.fillMaxSize().padding(24.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
            Text(title,style=MaterialTheme.typography.titleLarge,color=Ink)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { SelectionContainer { Body(text) } }
            Box(Modifier.fillMaxWidth(), contentAlignment = androidx.compose.ui.Alignment.CenterEnd) { Actions {
                if (ask) Action("取消", { answer(DialogChoice.CANCEL) })
                if (alternative != null) Action(alternative, { answer(DialogChoice.ALTERNATIVE) })
                Action(accept, { answer(DialogChoice.ACCEPT) }, primary = true)
            } }
        }
    }
}

@Composable internal fun HeapGpuPrompt(title: String, cards: List<HeapGpu>, answer: (HeapGpu?) -> Unit) {
    var selected by remember(cards) { mutableStateOf<HeapGpu?>(null) }
    Surface(color = Paper) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge, color = Ink)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).selectableGroup()) {
                Body("本次选择只用于计算推荐值。Windows 和 LarpCity 决定实际渲染显卡。修改会保留，影响共用该配置的所有版本。")
                Spacer(Modifier.height(10.dp))
                cards.forEach { card ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(if (selected == card) Mint else Paper)
                        .selectable(selected == card, role = Role.RadioButton, onClick = { selected = card })
                        .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected == card, onClick = null)
                        Column(Modifier.padding(start = 12.dp)) {
                            Text(card.label, color = Ink, style = MaterialTheme.typography.titleSmall)
                            Body(card.detail)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                Action("跳过本次调整", { answer(null) })
                Action("确认并继续", { answer(selected) }, enabled = selected != null, primary = true)
            }
        }
    }
}

/** Closing the dialog defers the choice. Viewing or skipping acknowledges it across upgrades. */
internal fun firstLaunchGuide(library: Library, choose: () -> DialogChoice): DialogChoice {
    val key = "guide.keys.offered"
    if (library.get(key) == "true") return DialogChoice.ALTERNATIVE
    val result = choose()
    if (result != DialogChoice.CANCEL) library.set(key, "true")
    return result
}
