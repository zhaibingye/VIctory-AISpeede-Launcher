// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

import java.nio.file.Path

internal enum class LaunchStage {
    CHECK_SYSTEM, CHECK_RUNTIME, INSTALL_RUNTIME, CONFIRM, QUEUED,
    FILES, MATCH_ENGINE, FETCH_RELEASE, WAIT_DOWNLOADER, WAIT_FILES
}

internal class LaunchAttempt(val target: Path, files: LaunchFiles, lookupStarted: Boolean) {
    val plan = LaunchFilePlan(files)
    var stage = LaunchStage.CHECK_SYSTEM
        private set
    var message by mutableStateOf("正在检查系统 D3D12Core.dll，请稍候……")
        private set
    private var requested = lookupStarted
    private var observed = emptyMap<DownloadKind, DownloadPhase>()

    fun move(next: LaunchStage, text: String = message) {
        stage = next
        message = text
    }

    fun requestReleaseOnce(discover: () -> Unit) {
        if (!requested) {
            requested = true
            discover()
        }
    }

    fun filesChanged(rows: List<DownloadRow>): Boolean {
        val phases = rows.filter { it.kind == DownloadKind.ENGINE || it.kind == DownloadKind.GAME }
            .associate { it.kind to it.phase }
        if (observed == phases) return false
        observed = phases
        return true
    }
}

/** Owns exactly one Start click. All events are on the EDT, including nested dialog events.
 * Queued work belongs to that click alone. Cancellation never cancels an existing transfer. */
internal class LaunchCoordinator(
    private val post: (() -> Unit) -> Unit,
    private val advance: (LaunchAttempt) -> Unit,
    private val recheck: (LaunchAttempt) -> Unit
) {
    var current by mutableStateOf<LaunchAttempt?>(null)
        private set

    fun begin(target: Path, files: LaunchFiles, lookupStarted: Boolean): LaunchAttempt {
        check(current == null)
        return LaunchAttempt(target, files, lookupStarted).also { current = it }
    }

    fun clear() { current = null }

    fun wake() {
        val attempt = current ?: return
        when (attempt.stage) {
            LaunchStage.FILES, LaunchStage.MATCH_ENGINE, LaunchStage.FETCH_RELEASE,
            LaunchStage.WAIT_DOWNLOADER, LaunchStage.WAIT_FILES -> enqueue(attempt, advance)
            else -> Unit
        }
    }

    private fun enqueue(attempt: LaunchAttempt, action: (LaunchAttempt) -> Unit) {
        attempt.move(LaunchStage.QUEUED)
        post {
            if (current === attempt && attempt.stage == LaunchStage.QUEUED) action(attempt)
        }
    }

    fun onTransfers(rows: List<DownloadRow>, runtimeStopped: () -> Unit) {
        val attempt = current ?: return
        if (attempt.stage != LaunchStage.INSTALL_RUNTIME) {
            if (attempt.filesChanged(rows)) wake()
            return
        }
        when (runtimeStep(rows.firstOrNull { it.kind == DownloadKind.RUNTIME }?.phase)) {
            RuntimeStep.RECHECK -> enqueue(attempt, recheck)
            RuntimeStep.STOP -> { clear(); runtimeStopped() }
            RuntimeStep.WAIT -> Unit
        }
    }
}
