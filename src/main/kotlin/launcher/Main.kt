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
import java.util.Properties
import javax.swing.JOptionPane
import javax.swing.UIManager

private const val BASE_WIDTH = 1280
private const val BASE_HEIGHT = 720

/** AWT reports the work area in logical units, already adjusted for Windows DPI and the taskbar. */
internal fun initialWindowSize(workWidth: Int, workHeight: Int): Dimension {
    val fit = minOf(1.25, workWidth * 0.90 / BASE_WIDTH, workHeight * 0.90 / BASE_HEIGHT)
    // Round down in 2.5% steps (32 × 18) to preserve 16:9 and avoid tiny size changes.
    val stepsPerUnit = 40
    val steps = (fit * stepsPerUnit).toInt().coerceAtLeast(1)
    return Dimension(BASE_WIDTH * steps / stepsPerUnit, BASE_HEIGHT * steps / stepsPerUnit)
}

// On Windows at fractional DPI, Skiko 0.9.22.2 can size the D3D buffer and AWT
// canvas differently. The final stretch blurs the entire frame. Use its native
// 1:1 software blit for all launcher windows, without changing Windows scaling.
internal fun configureLauncherRendering(properties: Properties = System.getProperties()) {
    properties.putIfAbsent("skiko.renderApi", "SOFTWARE_FAST")
}

fun main(args: Array<String>) {
    Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
    if (args.firstOrNull() == "--backup-after-exit") {
        kotlin.system.exitProcess(exitBackup(args))
    }
    val library = try {
        require(System.getProperty("os.name").startsWith("Windows")) { "此启动器仅支持 Windows x64。" }
        configureLauncherRendering()
        System.setProperty("skiko.data.path", LocalFiles.directories(dataDir.resolve("Cache/Skiko")).toString())
        System.setProperty("java.io.tmpdir", LocalFiles.directories(dataDir.resolve("Temp")).toString())
        LauncherInstance.acquire(dataDir.resolve("State"))
        GameLock.use(dataDir) { }
        UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) // platform file chooser only
        Library()
    } catch (e: Exception) { JOptionPane.showMessageDialog(null,e.message,"无法初始化启动器",JOptionPane.ERROR_MESSAGE); return }
    application {
        val app = remember {
            val host = HostDialogs()
            LauncherState(library, host) { exitApplication() }
        }
        val initial = remember {
            val work = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
            initialWindowSize(work.width, work.height)
        }
        val windowState = rememberWindowState(position = WindowPosition(Alignment.Center),
            width = initial.width.dp, height = initial.height.dp)
        Window(onCloseRequest=app::requestClose, state=windowState, icon=launcherIcon(), title="VIctory AISpeede  ·  启动器", onPreviewKeyEvent={ e ->
            if (e.type == KeyEventType.KeyDown && e.isAltPressed && !e.isCtrlPressed) {
                val index=listOf(Key.One,Key.Two,Key.Three,Key.Four,Key.Five,Key.Six).indexOf(e.key)
                if (index >= 0) { app.page=Section.entries[index]; true } else false
            } else false
        }) {
            DisposableEffect(window) {
                app.dialogs.owner=window as AwtWindow
                window.minimumSize = Dimension(minOf(560, initial.width), minOf(420, initial.height))
                onDispose { app.dialogs.owner=null; app.dispose() }
            }
            LaunchedEffect(app) { app.start() }
            StudioTheme { LauncherView(app) }
        }
    }
}
