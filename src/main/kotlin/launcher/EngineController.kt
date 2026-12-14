// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Catalogue state is session-scoped. Installed selections live in Library. */
internal class EngineController(
    initial: TranslatorAdapter,
    private val tasks: BackgroundTasks,
    private val log: (String) -> Unit,
    private val changed: () -> Unit,
    private val probe: () -> LarpGpu = { LarpGpu.detect() },
    private val history: (TranslatorAdapter, DownloadPriority) -> List<Release> = { repo, priority ->
        Releases.history(repo, log, priority)
    },
    private val installed: (TranslatorAdapter) -> List<LocalEngine> = { localEngines(it, log = log) }
) {
    private val scans = LatestRead(tasks)
    private val releases = LatestRead(tasks)
    var adapter by mutableStateOf(initial)
        private set
    var lookup by mutableStateOf(false)
        private set
    var localVersions by mutableStateOf(emptyList<LocalEngine>())
        private set
    var scanning by mutableStateOf(false)
        private set
    var versions by mutableStateOf(emptyList<Release>())
        private set
    private var gpuStarted = false
    var larpSelection by mutableStateOf(LarpSelection())
        private set
    private var vodkaRelease by mutableStateOf<Release?>(null)
    val release get() = if (adapter == LarpAdapter) larpSelection.download(versions) else vodkaRelease
    private var lookupMessage by mutableStateOf("正在读取 GitHub 正式版本……")
    val releaseMessage get() = if (adapter == LarpAdapter && versions.isNotEmpty() &&
        !larpSelection.pending && release == null) larpSelection.missingMessage else lookupMessage
    var releaseLookupFailed by mutableStateOf(false)
        private set

    fun switchTo(type: TranslatorAdapter) {
        adapter = type
        localVersions = emptyList()
        scans.invalidate()
        releases.invalidate()
        scanning = false
        lookup = false
        versions = emptyList()
        vodkaRelease = null
    }

    /** True only when the selected package changed. Clicking the recommendation
     * still pins it for this session, without invalidating its active download. */
    fun select(version: Release): Boolean {
        if (lookup || versions.none { it === version }) return false
        val switched = version != release
        if (adapter == LarpAdapter) larpSelection = larpSelection.copy(manual = version)
        else vodkaRelease = version
        return switched
    }

    val matching get() = scanning || (adapter == LarpAdapter && larpSelection.pending)

    fun preferredLocal(): LocalEngine? = when (adapter) {
        LarpAdapter -> larpSelection.local(localVersions)
        VodkaAdapter -> localVersions.firstOrNull { !it.changed }
    }

    fun scan() {
        val type = adapter
        scanning = true
        scans.submit({ installed(type) }) { result ->
            scanning = false
            localVersions = result.getOrElse { log("扫描转译器失败：${it.message}"); emptyList() }
            changed()
        }
    }

    fun detectLarpGpu() {
        if (adapter != LarpAdapter || gpuStarted) return
        gpuStarted = true
        tasks.background(probe) { result ->
            // Cache the result even after switching away. Preserve any newer manual choice.
            larpSelection = larpSelection.copy(gpu = result.getOrDefault(LarpGpu.fallback))
            if (adapter == LarpAdapter) changed()
        }
    }

    fun discover(priority: DownloadPriority) {
        if (lookup) return
        val repo = adapter
        detectLarpGpu()
        lookup = true; vodkaRelease = null; versions = emptyList(); releaseLookupFailed = false
        lookupMessage = "正在检查正式版本……"
        releases.submit({ history(repo, priority) }) { result ->
            lookup = false
            versions = result.getOrDefault(emptyList())
            if (repo == VodkaAdapter) vodkaRelease = VodkaAdapter.recommended(versions)
            releaseLookupFailed = result.isFailure
            lookupMessage = result.fold(
                { when {
                    it.isEmpty() -> "暂无可下载的正式版本。"
                    repo == VodkaAdapter && release == null -> "最新 ${it.first().tag} · 暂无实机验证版，请手动选版。"
                    else -> "最新版本：${it.first().tag}"
                } },
                { "版本检查失败：${it.message}\n可重试或在启动页选择本地转译器。" })
            changed()
        }
    }
}
