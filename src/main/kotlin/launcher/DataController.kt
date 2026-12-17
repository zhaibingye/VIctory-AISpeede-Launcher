// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal class DataController(private val lib: Library, tasks: BackgroundTasks, private val log: (String) -> Unit) {
    private data class Overview(val history: List<SaveSnapshot>, val caches: List<CacheInfo>, val profiles: List<String>)
    var profileId by mutableStateOf(lib.get("profile").ifBlank { "main" })
        private set
    val store get() = ProgressStore(dataDir, profileId).also { it.warn = log }
    var history by mutableStateOf(emptyList<SaveSnapshot>())
        private set
    val lastBackup get() = history.firstOrNull()?.time ?: "暂无备份"
    val cache = EngineCache(dataDir, engineRoot)
    var profiles by mutableStateOf(listOf(profileId))
        private set
    var caches by mutableStateOf(emptyList<CacheInfo>())
        private set
    private val reads = LatestRead(tasks)

    fun changeProfile(id: String) {
        require(id in profiles)
        lib.set("profile", id)
        profileId = id
        history = emptyList()
        refresh()
    }

    fun refresh() {
        val selected = store
        reads.submit({
            val snapshots = selected.history.list(log)
            val rows = adapters.flatMap { localEngines(it, log = log) }.mapNotNull { engine ->
                runCatching { cache.inspect(engine) }.onFailure { log("无法核对缓存 ${engine.label}：${it.message}") }.getOrNull()
            }
            Overview(snapshots, rows, selected.profiles())
        }) { result ->
            result.onSuccess { (items, rows, ids) -> history = items; caches = rows; profiles = ids }
                .onFailure { log("读取数据失败：${it.message}") }
        }
    }
}
