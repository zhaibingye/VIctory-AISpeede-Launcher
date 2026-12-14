// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.awt.Desktop
import java.net.URI
import java.nio.file.Path

internal data class RuntimeTask(val title: String, val job: ManagedTransfer)

internal data class RuntimeRequirements(val local: LocalEngine, val sdk: RuntimeStatus, val webView: Boolean) {
    val ready get() = webView && sdk == RuntimeStatus.INSTALLED

    // Install one dependency at a time, then re-read actual state on disk.
    fun request(dialogs: HostDialogs, priority: DownloadPriority): RuntimeTask? {
        if (!webView) {
            val choice = dialogs.choose(
                "VODKA 需要 Microsoft Edge WebView2。这是 Windows 共享组件，删除启动器后仍会保留。可以从微软自动下载并安装，也可以打开官网下载。",
                "安装 Microsoft WebView2", "下载并安装", "打开微软官网")
            if (choice == DialogChoice.ALTERNATIVE) Desktop.getDesktop().browse(URI(WebViewRuntime.DOWNLOAD))
            val job = WebViewRuntime.Install.request { choice == DialogChoice.ACCEPT } ?: return null
            return RuntimeTask("Microsoft WebView2", job)
        }
        if (ready) return null
        if (sdk == RuntimeStatus.REPAIR && !dialogs.confirm(
                "此版本的 D3D12 运行库缺少文件或文件格式异常。是否下载并修复？\n${local.folder}", "修复 D3D12")) return null
        return RuntimeTask("D3D12 Agility SDK", RuntimeTransfer(local, listOf(VodkaRuntime.D3D12), priority))
    }
}

internal class RuntimeController(private val tasks: BackgroundTasks) {
    private val scan = LatestRead(tasks)
    var status by mutableStateOf(emptyMap<VodkaRuntime, RuntimeStatus>())
        private set
    var note by mutableStateOf("")
        private set

    fun reset() {
        scan.invalidate()
        status = emptyMap()
        note = ""
    }

    fun refresh(exe: Path?) {
        reset()
        if (exe == null) return
        note = "正在检查已安装的组件……"
        scan.submit({
            val local = VodkaAdapter.inspect(exe)
            VodkaPackage.verify(local)
            VodkaRuntime.entries.associateWith { it.status(local.folder) }
        }) { result ->
            status = result.getOrDefault(emptyMap())
            note = result.exceptionOrNull()?.message.orEmpty()
        }
    }

    fun check(files: LaunchFiles, done: (Result<RuntimeRequirements>) -> Unit) = tasks.background({
        val local = VodkaAdapter.inspect(checkNotNull(files.engine))
        GameLock.use(dataDir) {
            VodkaPackage.verify(local)
            VodkaAdapter.checkGame(checkNotNull(files.game))
            VodkaConfig.check(local.folder)
        }
        RuntimeRequirements(local, VodkaRuntime.D3D12.status(local.folder), WebViewRuntime.present())
    }, done)
}
