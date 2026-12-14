// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal class UpdateController(
    private val tasks: BackgroundTasks, private val downloads: DownloadCenter, private val log: (String) -> Unit
) {
    var status by mutableStateOf<LauncherUpdateStatus>(LauncherUpdateStatus.Idle)
        private set
    val canCheck get() = status != LauncherUpdateStatus.Checking &&
        status !is LauncherUpdateStatus.Ready &&
        !downloads.closing && !downloads.occupied(DownloadKind.LAUNCHER)
    val canInstall get() = status is LauncherUpdateStatus.Available && canCheck

    fun check(priority: DownloadPriority) {
        if (!canCheck) return
        status = LauncherUpdateStatus.Checking
        tasks.background({ LauncherUpdates.check(installDir, priority = priority) }) { result ->
            status = result.getOrElse { error ->
                LauncherUpdateStatus.Failed((error.localizedMessage ?: error).toString()).also { log(it.message) }
            }
        }
    }

    fun install(offer: LauncherUpdateStatus.Available, priority: DownloadPriority,
                done: (LauncherUpdateStatus.Ready) -> Unit): Boolean {
        if (status !== offer || !canInstall) return false
        val update = offer.candidate
        val target = offer.target
        val image = LauncherUpdateImage(update)
        val job = image.transfer(installDir, priority = priority)
        return downloads.start(DownloadKind.LAUNCHER, "启动器更新 · v${update.version}", target.toString(), job) { exe ->
            val ready = LauncherUpdateStatus.Ready(update.version, exe, image.manifestHash)
            status = ready
            done(ready)
        }
    }
}
