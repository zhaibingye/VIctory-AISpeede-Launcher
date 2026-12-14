// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal class DataController(private val lib: Library, tasks: BackgroundTasks, private val log: (String) -> Unit) {
    private data class Overview(val backup: String, val caches: List<CacheInfo>, val profiles: List<String>)
    var profileId by mutableStateOf(lib.get("profile").ifBlank { "main" })
        private set
    val store get() = ProgressStore(dataDir, profileId)
    var lastBackup by mutableStateOf("暂无备份")
        private set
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
        refresh()
    }

    fun refresh() {
        val selected = store
        reads.submit({
            val last = selected.lastBackup()?.fileName?.toString()?.take(15)?.let {
                it.replace(Regex("""(\d{4})(\d\d)(\d\d)-(\d\d)(\d\d)(\d\d)"""), "$1-$2-$3 $4:$5:$6")
            } ?: "暂无备份"
            val rows = adapters.flatMap { localEngines(it, log = log) }.mapNotNull { engine ->
                runCatching { cache.inspect(engine) }.onFailure { log("无法核对缓存 ${engine.label}：${it.message}") }.getOrNull()
            }
            Overview(last, rows, selected.profiles())
        }) { result ->
            result.onSuccess { (last, rows, ids) -> lastBackup = last; caches = rows; profiles = ids }
                .onFailure { log("读取数据失败：${it.message}") }
        }
    }
}
