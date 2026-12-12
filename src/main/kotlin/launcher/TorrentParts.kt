// SPDX-License-Identifier: GPL-3.0-only
package launcher

/** Desired and acknowledged states are deliberately distinct: e.g. a persisted PURGING is a
 * cleanup obligation, not permission to download or an indication that cleanup succeeded. */
internal enum class TorrentIntent { DOWNLOAD, READY, PAUSING, PAUSED, CANCELLING, PURGING, KEPT, PURGED, FAILED, OMITTED;
    val removed get() = this == KEPT || this == PURGED || this == OMITTED
    val cleaning get() = this == CANCELLING || this == PURGING
}

/** Only the worker touches qBit or the ledger. This monitor protects two tiny in-memory rows;
 * never hold it while calling a worker, callback, control barrier, or filesystem operation. */
internal class TorrentParts(private val requested: Set<SeedPart>? = null, private val archiveOnly: Boolean = false) {
    private val modes = SeedPart.entries.associateWith {
        if (requested == null || it in requested) TorrentIntent.DOWNLOAD else TorrentIntent.OMITTED
    }.toMutableMap()
    private val queued = mutableSetOf<SeedPart>()
    private val errors = mutableMapOf<SeedPart, String>()
    private var loaded = false
    private var enabled = false

    @Synchronized fun attach(saved: Map<SeedPart, TorrentIntent>) {
        if (!loaded) {
            for ((part, old) in saved) {
                modes[part] = when {
                    requested == null || old.cleaning || old == TorrentIntent.PAUSING -> old
                    part in requested -> if (old == TorrentIntent.READY) old else TorrentIntent.DOWNLOAD
                    old == TorrentIntent.DOWNLOAD -> TorrentIntent.PAUSED // don't resume an unrequested hash
                    else -> old
                }
            }
            loaded = true
        }
        // Explicit whole-job retry may revalidate a failed integrity/preflight check.
        errors.keys.removeIf { modes[it] in setOf(TorrentIntent.DOWNLOAD, TorrentIntent.READY) }
        enabled = true
    }
    /** A failed/interrupted joint verification/assembly needs a fresh pair of proofs. Never
     * turn a held, removed, failed, or waiting sibling back into a download on a scoped retry. */
    @Synchronized fun invalidateJointProofs() {
        if (modes.values.all { it == TorrentIntent.READY || it == TorrentIntent.DOWNLOAD } && queued.isEmpty())
            modes.replaceAll { _, _ -> TorrentIntent.DOWNLOAD }
    }
    @Synchronized fun enable(allow: Boolean) { enabled = allow && loaded }
    @Synchronized fun plan() = modes.toMap()
    @Synchronized fun error(part: SeedPart, expected: TorrentIntent, detail: String) {
        if (modes[part] == expected) { errors[part] = detail; queued.remove(part) }
    }
    @Synchronized fun blocked(part: SeedPart) = part in errors
    @Synchronized fun acknowledge(part: SeedPart, from: TorrentIntent, to: TorrentIntent) {
        if (modes[part] == from) { modes[part] = to; queued.remove(part); errors.remove(part) }
    }
    /** Linearization point vs the last possible CANCEL/PURGE before assembly. */
    @Synchronized fun freezeIf(predicate: (Collection<TorrentIntent>) -> Boolean): Boolean {
        if (!predicate(modes.values) || queued.isNotEmpty()) return false
        enabled = false; return true
    }
    // Only an intentionally unselected sibling may be absent at successful single-file completion.
    @Synchronized fun finishable() = modes.values.any { it == TorrentIntent.READY } &&
        modes.values.all { it == TorrentIntent.READY || it == TorrentIntent.OMITTED }
    @Synchronized fun states() = SeedPart.entries.associateWith(::state)
    private fun state(part: SeedPart): PartState {
        val mode = modes.getValue(part); val error = errors[part]
        val actions = when {
            !enabled || part in queued -> emptySet()
            mode == TorrentIntent.PAUSING -> if (error == null) emptySet() else setOf(PartAction.PAUSE)
            mode.cleaning -> if (error == null) emptySet() else setOf(if (mode == TorrentIntent.PURGING) PartAction.PURGE else PartAction.CANCEL)
            mode == TorrentIntent.OMITTED -> if (archiveOnly) emptySet() else setOf(PartAction.ADD)
            mode == TorrentIntent.KEPT -> setOf(PartAction.ADD, PartAction.PURGE)
            mode == TorrentIntent.PURGED -> setOf(PartAction.ADD)
            mode == TorrentIntent.READY && error == null -> setOf(PartAction.CANCEL, PartAction.PURGE)
            mode == TorrentIntent.DOWNLOAD && error == null -> setOf(PartAction.PAUSE, PartAction.CANCEL, PartAction.PURGE)
            else -> setOf(PartAction.RESUME, PartAction.CANCEL, PartAction.PURGE)
        }
        val message = error ?: when (mode) {
            TorrentIntent.DOWNLOAD -> if (part in queued) "等待启动" else "下载中"
            TorrentIntent.READY -> "已校验，等待配对资源"
            TorrentIntent.PAUSING -> "正在暂停"
            TorrentIntent.PAUSED -> "已暂停，保留进度"
            TorrentIntent.CANCELLING -> "正在取消，保留数据"
            TorrentIntent.PURGING -> "正在移除任务并清理其暂存文件"
            TorrentIntent.OMITTED -> "未选择"
            TorrentIntent.KEPT -> "已取消，保留下载数据"
            TorrentIntent.PURGED -> "已清理"
            TorrentIntent.FAILED -> "下载失败，可单独重试"
        }
        return PartState(message, actions, running = mode == TorrentIntent.DOWNLOAD && error == null,
            removed = mode.removed, pending = part in queued || error == null && (mode.cleaning || mode == TorrentIntent.PAUSING),
            cleaning = mode.cleaning, omitted = mode == TorrentIntent.OMITTED)
    }
    @Synchronized fun request(part: SeedPart, action: PartAction): Boolean {
        if (action !in state(part).actions) return false
        modes[part] = when (action) {
            PartAction.ADD, PartAction.RESUME -> TorrentIntent.DOWNLOAD
            PartAction.CANCEL -> TorrentIntent.CANCELLING
            PartAction.PURGE -> TorrentIntent.PURGING
            PartAction.PAUSE -> TorrentIntent.PAUSING
        }
        errors.remove(part); queued.add(part); return true
    }
}
