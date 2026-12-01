// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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

/** Native file picker; confirmations use the same Material theme as the main window.
 * A modal ComposeDialog pumps the EDT while existing synchronous permission gates await an answer. */
internal class HostDialogs {
    // Both ComposeDialog and JFileChooser's JDialog inherit the owning frame's icon.
    var owner: Window? = null
    fun message(text: String, title: String = "VIctory 启动器") { prompt(text,title,false) }
    fun confirm(text: String, title: String): Boolean = prompt(text,title,true)
    private fun prompt(text: String,title: String,ask: Boolean): Boolean {
        var accepted=false
        val dialog=ComposeDialog(owner,Dialog.ModalityType.APPLICATION_MODAL)
        try {
            dialog.title=title; dialog.defaultCloseOperation=WindowConstants.DISPOSE_ON_CLOSE
            val screen=GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
            dialog.setSize(minOf(540,screen.width),minOf(if (text.length>180) 378 else 298,screen.height))
            dialog.setLocationRelativeTo(owner)
            dialog.rootPane.registerKeyboardAction({ dialog.dispose() },KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE,0),JComponent.WHEN_IN_FOCUSED_WINDOW)
            dialog.setContent { StudioTheme { Prompt(text,title,ask,{ dialog.dispose() },{ accepted=true; dialog.dispose() }) } }
            dialog.isVisible=true
        } finally { dialog.dispose() }
        return accepted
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
@Composable private fun Prompt(text:String,title:String,ask:Boolean,cancel:()->Unit,accept:()->Unit) {
    Surface(color=Paper) {
        Column(Modifier.fillMaxSize().padding(24.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
            Text(title,style=MaterialTheme.typography.titleLarge,color=Ink)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { SelectionContainer { Body(text) } }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp,androidx.compose.ui.Alignment.End)) {
                if (ask) Action("取消",cancel)
                Action(if(ask) "确认并继续" else "知道了",accept,primary=true)
            }
        }
    }
}
