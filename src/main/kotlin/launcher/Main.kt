// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import java.awt.Window as AwtWindow
import java.util.Locale
import javax.swing.JOptionPane
import javax.swing.UIManager

fun main() {
    Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
    val library = try {
        require(System.getProperty("os.name").startsWith("Windows")) { "此启动器仅支持 Windows x64。" }
        LauncherInstance.acquire(stateDir)
        UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) // platform file chooser only
        Library()
    } catch (e: Exception) { JOptionPane.showMessageDialog(null,e.message,"无法初始化启动器",JOptionPane.ERROR_MESSAGE); return }
    application {
        val app = remember {
            val host = HostDialogs()
            LauncherState(library, host) { exitApplication() }
        }
        val screen = remember { GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds }
        val windowState = rememberWindowState(position=WindowPosition(Alignment.Center),
            width=minOf(1130,screen.width).dp, height=minOf(820,screen.height).dp)
        Window(onCloseRequest=app::requestClose, state=windowState, icon=launcherIcon(), title="VIctory AISpeede  ·  启动器", onPreviewKeyEvent={ e ->
            if (e.type == KeyEventType.KeyDown && e.isAltPressed && !e.isCtrlPressed) {
                val index=listOf(Key.One,Key.Two,Key.Three,Key.Four).indexOf(e.key)
                if (index >= 0) { app.page=Section.entries[index]; true } else false
            } else false
        }) {
            DisposableEffect(window) {
                app.dialogs.owner=window as AwtWindow
                window.minimumSize=Dimension(minOf(560,screen.width),minOf(420,screen.height))
                onDispose { app.dialogs.owner=null; app.dispose() }
            }
            LaunchedEffect(app) { app.start() }
            StudioTheme { LauncherView(app) }
        }
    }
}
