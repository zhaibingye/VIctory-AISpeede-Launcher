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
    private val history: (TranslatorAdapter) -> List<Release> = { repo ->
        Releases.history(repo, log)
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
    var bundled by mutableStateOf(emptyList<Release>())
        private set
    var versions by mutableStateOf(emptyList<Release>())
        private set
    private var gpuStarted = false
    var larpSelection by mutableStateOf(LarpSelection())
        private set
    private var vodkaRelease by mutableStateOf<Release?>(null)
    val release get() = if (adapter == LarpAdapter) larpSelection.download(versions) else vodkaRelease
    private var lookupMessage by mutableStateOf("正在读取版本……")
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
        bundled = emptyList()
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

    fun discover(online: Boolean = false) {
        if (lookup) return
        val repo = adapter
        detectLarpGpu()
        lookup = true
        bundled = emptyList()
        versions = emptyList()
        vodkaRelease = null
        releaseLookupFailed = false
        lookupMessage = if (online) "正在检查官方版本……" else "正在读取内置资源……"
        releases.submit({
            val local = OfflineBundles.available(repo)
            val result = if (online || local.isEmpty()) runCatching { history(repo) } else null
            Triple(local, result?.getOrNull().orEmpty(), result?.exceptionOrNull())
        }) { result ->
            lookup = false
            val (local, remote, error) = result.getOrElse { Triple(emptyList(), emptyList(), it) }
            bundled = local
            versions = (remote + local).distinctBy { it.key }
            if (repo == VodkaAdapter) {
                vodkaRelease = VodkaAdapter.recommended(versions) ?: versions.firstOrNull()
            }
            releaseLookupFailed = error != null
            lookupMessage = when {
                error != null -> "版本检查失败：${error.message}" + if (local.isNotEmpty()) "，仍可安装内置版本。" else ""
                versions.isEmpty() -> "暂无可用版本。"
                remote.isEmpty() -> "内置 ${local.first().tag}，可离线安装。检查更新可查看其他版本。"
                remote.first().prerelease -> "最新可用版本 ${remote.first().tag}（测试版）"
                else -> "最新正式版 ${remote.first().tag}"
            }
            changed()
        }
    }
}
