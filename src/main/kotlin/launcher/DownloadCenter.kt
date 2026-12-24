// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.awt.EventQueue
import java.nio.file.Path
import javax.swing.Timer

internal enum class DownloadKind { ENGINE, GAME, LAUNCHER, RUNTIME }
internal enum class DownloadPhase { RUNNING, PAUSING, PAUSED, CANCELLING, FINALIZING, FAILED, DONE }
internal data class DownloadCompletion(val path: Path?, val warning: String? = null)

internal data class DownloadRow(
    val kind: DownloadKind, val title: String, val target: String, val phase: DownloadPhase,
    val meters: List<TransferMeter>, val message: String, val managed: Boolean,
    val cleanup: TransferStop? = null,
    val parts: Map<SeedPart, PartState> = emptyMap(), val split: Boolean = parts.isNotEmpty(), val dormant: Boolean = false,
    val keepsPartialProgress: Boolean = true, val completion: DownloadCompletion? = null,
    val sourcesExhausted: Boolean = false,
) {
    val installedPath get() = completion?.path
    val working get() = phase in workingPhases
    val allRemoved get() = parts.isNotEmpty() && parts.values.all { it.removed }
    val canPause get() = managed && !split && phase == DownloadPhase.RUNNING
    // Do not disguise retrying a failed, possibly destructive part cleanup as resuming a transfer.
    val canResume get() = managed && cleanup == null && parts.values.none { it.cleaning && !it.pending } &&
        (phase == DownloadPhase.FAILED || phase == DownloadPhase.PAUSED && (!dormant || parts.values.any { it.pending }))
    val canControlParts get() = split && (phase == DownloadPhase.RUNNING || phase == DownloadPhase.PAUSED || phase == DownloadPhase.FAILED)
    // FINALIZING and DONE reject all commands. After a failed attempt, the worker's ownership
    // rules (not its former commit barrier) decide which staging files can be cleaned.
    fun canCancel(purge: Boolean): Boolean {
        if (!managed || split) return false
        // A cleanup failure can only retry its original cancel mode.
        if (cleanup != null) return phase == DownloadPhase.FAILED && purge == (cleanup == TransferStop.PURGE)
        return canPause || canResume
    }
    val canDismiss get() = phase == DownloadPhase.DONE || (!managed && phase == DownloadPhase.FAILED)

    private companion object {
        val workingPhases = setOf(DownloadPhase.RUNNING, DownloadPhase.PAUSING, DownloadPhase.CANCELLING, DownloadPhase.FINALIZING)
    }
}

/** Commands are EDT-only. Workers own all transfer/cleanup I/O; callbacks and observable snapshots are on the EDT. */
internal class DownloadCenter(val log: (String) -> Unit, val changed: () -> Unit = {}) {
    private class Attempt(allowPartialResume: Boolean, onCommit: (Attempt) -> Unit) {
        private val latest = linkedMapOf<String, TransferMeter>()
        private var dirty = false
        @Synchronized private fun offer(meter: TransferMeter) { latest[meter.name] = meter; dirty = true }
        @Synchronized fun drain(): List<TransferMeter>? {
            if (!dirty) return null
            dirty = false
            return latest.values.toList()
        }
        val control = TransferControl(::offer) { onCommit(this) }.apply {
            if (!allowPartialResume) restartOnResume()
        }
    }

    // Keep the published path separate from the EDT callback (e.g. saving the selected executable).
    private data class Completion(val path: Path?, val apply: () -> Unit)
    private class Slot(var row: DownloadRow, val job: ManagedTransfer?, val run: (TransferControl, (String) -> Unit) -> Completion) {
        val split = job as? SplitTransfer
        var attempt: Attempt? = null
        // A failed worker may lose its transient pending flag. Only a removal acknowledgement discharges cleanup.
        val cleanups = mutableMapOf<SeedPart, PartAction>()
        var commandDuringRun = false
        var onPurged: ((Throwable?) -> Unit)? = null
    }
    private val slots = mutableMapOf<DownloadKind, Slot>()
    var closing by mutableStateOf(false)
        private set
    private var disposed = false
    private var ready: (() -> Unit)? = null
    private var onDrainFailure: ((String) -> Unit)? = null
    private var drainError: String? = null
    private val timer = Timer(125) {
        var dirty = false
        for (slot in slots.values) {
            if (flush(slot)) dirty = true
            if (closing && pauseDrained(slot)) dirty = true
        }
        if (dirty) publish()
    }
    var rows: List<DownloadRow> by mutableStateOf(emptyList())
        private set
    val hasWorking get() = rows.any { it.working }
    val hasExternalWorking get() = rows.any { !it.managed && it.working }
    fun occupied(kind: DownloadKind) = rows.any { it.kind == kind && !it.canDismiss }

    private fun edt() = check(EventQueue.isDispatchThread()) { "DownloadCenter commands must run on the EDT" }
    private fun note(message: String) {
        try { log(message) } catch (_: Exception) { /* Logging must not interrupt a transfer. */ }
    }
    private fun detail(e: Throwable) = e.localizedMessage ?: e.toString()
    private fun current(slot: Slot, attempt: Attempt) = slots[slot.row.kind] === slot && slot.attempt === attempt
    private fun parts(slot: Slot): Map<SeedPart, PartState> {
        val raw = slot.split?.partStates().orEmpty()
        slot.cleanups.keys.removeAll { raw[it]?.let { state -> state.removed && !state.pending } == true }
        return if (slot.cleanups.isEmpty()) raw else raw.mapValues { (part, state) ->
            slot.cleanups[part]?.let { state.copy(actions = state.actions.intersect(setOf(it)), cleaning = true) } ?: state
        }
    }
    private fun flush(slot: Slot): Boolean {
        val parts = parts(slot)
        val attempt = slot.attempt
        val meters = attempt?.drain()
        val keepsProgress = attempt?.control?.keepsPartialProgress ?: slot.row.keepsPartialProgress
        if (meters == null && parts == slot.row.parts && keepsProgress == slot.row.keepsPartialProgress) return false
        slot.row = slot.row.copy(meters = meters ?: slot.row.meters, parts = parts, keepsPartialProgress = keepsProgress)
        return true
    }
    private fun publish() {
        rows = DownloadKind.entries.mapNotNull { slots[it]?.row }
        // Even unexpected disposal must let an accepted part cleanup finish before pausing its sibling.
        if (hasWorking) timer.start() else timer.stop()
        if (!disposed) runCatching(changed).onFailure { note("下载视图更新失败：${detail(it)}") }
        if (closing && !hasWorking) {
            val callback = ready
            val failed = onDrainFailure
            val error = drainError
            ready = null; onDrainFailure = null; drainError = null // consume before calling out
            // A coordinator with a failure callback still needs to finish its other producer and OS sweep.
            if (error != null && failed == null && !disposed) closing = false
            if (callback != null) runCatching { if (error == null) callback() else failed?.invoke(error) }
                .onFailure { note("退出回调失败：${detail(it)}"); closing = disposed }
        }
    }

    fun start(kind: DownloadKind, title: String, target: String, job: ManagedTransfer, onSuccess: (Path) -> Unit): Boolean =
        add(kind, title, target, job) { control, report ->
            val path = job.run(control, report)
            Completion(path) { onSuccess(path) }
        }

    fun external(kind: DownloadKind, title: String, target: String, work: ((TransferMeter) -> Unit) -> Unit, onSuccess: () -> Unit): Boolean =
        add(kind, title, target, null) { control, _ -> work(control::report); Completion(null, onSuccess) }

    private fun add(kind: DownloadKind, title: String, target: String, job: ManagedTransfer?, run: (TransferControl, (String) -> Unit) -> Completion): Boolean {
        edt()
        if (disposed || closing || occupied(kind)) return false
        val slot = Slot(DownloadRow(kind, title, target, DownloadPhase.RUNNING, emptyList(), "正在执行", job != null,
            split = job is SplitTransfer), job, run)
        slots[kind] = slot
        launch(slot)
        return true
    }

    private fun launch(slot: Slot) {
        val attempt = Attempt(slot.job?.keepsPartialProgress ?: true) { started -> EventQueue.invokeLater {
            if (current(slot, started) && slot.row.phase == DownloadPhase.RUNNING) {
                slot.row = slot.row.copy(phase = DownloadPhase.FINALIZING, message = "正在完成安装，不能中断")
                publish()
            }
        } }
        check(slot.attempt == null)
        slot.attempt = attempt
        slot.commandDuringRun = false
        slot.row = slot.row.copy(phase = DownloadPhase.RUNNING, message = "正在执行", meters = emptyList(), dormant = false,
            sourcesExhausted = false)
        flush(slot)
        val report = logger(slot, attempt)
        background(slot.row.kind) {
            val result = runCatching {
                attempt.control.checkpoint()
                slot.run(attempt.control, report).also {
                    // Jobs must enter the barrier *before* publishing. Also seal read-only / no-op successes.
                    if (slot.job != null && !attempt.control.committed) attempt.control.beginCommit()
                }
            }
            EventQueue.invokeLater { if (current(slot, attempt)) finished(slot, attempt, result) }
        }
        publish()
    }

    private fun logger(slot: Slot, attempt: Attempt): (String) -> Unit = { line ->
        EventQueue.invokeLater { if (current(slot, attempt) && !disposed) note(line) }
    }
    // At most one live operation per kind. No idle pool threads or shutdownNow interrupting external work or purge.
    private fun background(kind: DownloadKind, action: () -> Unit) =
        Thread(action, "victory-transfer-${kind.name.lowercase()}").apply { isDaemon = false; start() }

    private fun finished(slot: Slot, attempt: Attempt, result: Result<Completion>) {
        flush(slot)
        slot.attempt = null
        val error = result.exceptionOrNull()
        // Only an accepted request authorizes cancellation, never an exception from a nested/external operation.
        val stop = attempt.control.reason
        when {
            stop == TransferStop.KEEP || stop == TransferStop.PURGE -> {
                // The worker has left run(), including its finally blocks. Only now may cleanup touch its files.
                if (error != null && error !is TransferInterrupted) note("停止传输时：${detail(error)}")
                clean(slot, stop)
            }
            slot.split != null && error is PairRemoved -> slots.remove(slot.row.kind)
            slot.split != null && error is PairDormant -> {
                // The worker can decide to unwind just before a command arrives on the EDT.
                val moreWork = slot.row.parts.values.any { it.pending || it.running }
                if (moreWork && slot.commandDuringRun) { launch(slot); return }
                // A blocked resource (including failed cleanup) can be retried on its tile.
                val unfinished = needsDrain(slot)
                val message = if (unfinished) "资源操作尚未完成，请查看对应资源并重试。"
                    else "正在等待资源；请在对应资源下继续下载或重新添加。"
                slot.row = slot.row.copy(phase = DownloadPhase.PAUSED, dormant = true, message = message)
                if (closing && unfinished && drainError == null) drainError = "${slot.row.title}：$message"
            }
            slot.cleanups.isNotEmpty() && (error == null || error is TransferInterrupted) ->
                fail(slot, "资源清理尚未完成，请重试原操作。")
            error is TransferInterrupted && error.reason == TransferStop.PAUSE && stop == TransferStop.PAUSE ->
                slot.row = slot.row.copy(phase = DownloadPhase.PAUSED, message = if (slot.row.keepsPartialProgress)
                    "已暂停，保留进度" else "已暂停；未完成的下载不能续传。")
            error != null -> fail(slot, "任务失败：${detail(error)}", sourcesExhausted = error is ReleaseSourcesExhausted)
            else -> {
                // Keep the slot occupied while applying the result, even if onSuccess opens a modal dialog.
                val completion = result.getOrThrow()
                val callbackError = if (disposed) null else runCatching(completion.apply).exceptionOrNull()
                val warning = callbackError?.let { "任务已完成，但处理结果失败：${detail(it)}" }
                slot.row = slot.row.copy(phase = DownloadPhase.DONE, message = warning ?: "已完成",
                    completion = DownloadCompletion(completion.path, warning))
                warning?.let(::note)
            }
        }
        publish()
    }

    fun pause(kind: DownloadKind) {
        edt(); if (disposed || closing) return
        val slot = slots[kind] ?: return
        if (slot.row.canPause && request(slot, TransferStop.PAUSE)) publish()
    }
    fun resume(kind: DownloadKind) {
        edt(); if (disposed || closing) return
        val slot = slots[kind] ?: return
        val dirty = flush(slot)
        if (slot.row.canResume) launch(slot) else if (dirty) publish()
    }

    fun part(kind: DownloadKind, part: SeedPart, action: PartAction, authorize: () -> Boolean = { true }) {
        edt()
        val slot = slots[kind] ?: return
        val job = slot.split ?: return
        fun allowed(): Boolean {
            if (disposed || closing || slots[kind] !== slot || !slot.row.canControlParts || slot.attempt?.control?.committed == true) return false
            return action in parts(slot)[part]?.actions.orEmpty() // live command set, not the last UI snapshot
        }
        // A confirmation pumps the EDT: another payload may change, the selected action may expire,
        // or the entire installation may be replaced. Never carry approval into the replacement.
        if (!allowed() || !authorize() || !allowed() || !job.requestPart(part, action)) return
        if (action == PartAction.CANCEL || action == PartAction.PURGE) slot.cleanups[part] = action
        if (slot.attempt == null) launch(slot) else {
            slot.commandDuringRun = true
            flush(slot); publish()
        }
    }

    // Only the exit/launch drain can retry an accepted but failed cleanup without a new click
    // on the exact part action. Manual whole-task resume never requests another cleanup.
    private fun retryForDrain(slot: Slot) {
        flush(slot)
        for ((part, action) in slot.cleanups) {
            val state = slot.row.parts[part]
            if (state?.pending != true && (action !in state?.actions.orEmpty() || slot.split?.requestPart(part, action) != true)) {
                fail(slot, "${part.title}的清理未确认，无法重试原操作。")
                return
            }
        }
        launch(slot)
    }
    /** Reuse the cancellation barrier. Only notify the updater once all range workers and
     * file handles are gone and purge has finished. A committed install cannot be switched. */
    fun purgeLauncherForSwitch(done: (Throwable?) -> Unit): Boolean {
        edt()
        if (disposed || closing) return false
        val slot = slots[DownloadKind.LAUNCHER]
        if (slot == null || slot.row.canDismiss) {
            done(null)
            return true
        }
        if (!slot.row.canCancel(true) || slot.onPurged != null) return false
        if (slot.attempt != null && !request(slot, TransferStop.PURGE)) return false
        slot.onPurged = done
        if (slot.attempt == null) clean(slot, TransferStop.PURGE)
        publish()
        return true
    }

    fun cancel(kind: DownloadKind, purge: Boolean, authorize: () -> Boolean = { true }) {
        edt(); if (disposed || closing) return
        val slot = slots[kind]?.takeIf { it.row.canCancel(purge) } ?: return
        // A confirmation pumps the EDT. Never apply it to a replacement task, or past a commit barrier.
        if (!authorize() || disposed || closing || slots[kind] !== slot || !slot.row.canCancel(purge)) return
        val stop = if (purge) TransferStop.PURGE else TransferStop.KEEP
        if (slot.attempt == null) clean(slot, stop) else if (!request(slot, stop)) return
        publish()
    }
    fun dismiss(kind: DownloadKind) {
        edt(); if (disposed || closing || slots[kind]?.row?.canDismiss != true) return
        slots.remove(kind); publish()
    }
    private fun request(slot: Slot, stop: TransferStop): Boolean {
        if (slot.attempt?.control?.request(stop) != true) return false // synchronous barrier, even if FINALIZING is still queued
        slot.row = if (stop == TransferStop.PAUSE) slot.row.copy(phase = DownloadPhase.PAUSING, message = "正在安全暂停")
        else slot.row.copy(phase = DownloadPhase.CANCELLING, message = "正在安全取消", cleanup = stop)
        return true
    }

    private fun clean(slot: Slot, stop: TransferStop) {
        val job = checkNotNull(slot.job)
        val attempt = Attempt(slot.row.keepsPartialProgress) {} // ignore delayed events from the previous attempt
        slot.attempt = attempt
        slot.row = slot.row.copy(phase = DownloadPhase.CANCELLING, cleanup = stop,
            message = when {
                stop == TransferStop.PURGE -> "正在清理临时文件"
                slot.row.keepsPartialProgress -> "正在取消并保留进度"
                else -> "正在取消并保留缓存"
            })
        val report = logger(slot, attempt)
        background(slot.row.kind) {
            val error = runCatching { job.cancel(stop == TransferStop.PURGE, report) }.exceptionOrNull()
            EventQueue.invokeLater {
                if (current(slot, attempt)) {
                    slot.attempt = null
                    if (error == null) slots.remove(slot.row.kind)
                    else fail(slot, "取消未完成，请重试相同的取消操作：${detail(error)}")
                    val callback = slot.onPurged
                    slot.onPurged = null
                    publish()
                    if (!disposed && !closing) callback?.invoke(error)
                }
            }
        }
    }

    private fun fail(slot: Slot, message: String, sourcesExhausted: Boolean = false) {
        slot.row = slot.row.copy(phase = DownloadPhase.FAILED, message = message, dormant = false, sourcesExhausted = sourcesExhausted)
        // Report a failed flush/cleanup separately from a successful pause. The coordinator decides
        // whether to leave the failure behind, but only after the process sweep.
        if (closing && !disposed && drainError == null) drainError = "${slot.row.title}：$message"
        note("${slot.row.title}：$message")
    }

    /** Always use this for orderly exit, even if !hasWorking: an earlier cancellation may still need cleanup.
     * Paused jobs keep their durable resume data. External work, commits and previously accepted cancellations
     * drain (a failed cleanup retries its original mode once). Report any remaining failure to the coordinator. */
    fun pauseForExit(onReady: () -> Unit) = pauseForExit(null, onReady)
    fun pauseForExit(onFailure: ((String) -> Unit)?, onReady: () -> Unit) {
        edt(); if (closing || disposed) return
        closing = true
        ready = onReady; onDrainFailure = onFailure; drainError = null
        quiesce()
    }
    /** The coordinator abandoned a verified handoff (e.g. play failed). Preserve paused tasks for explicit resume. */
    fun reopen() {
        edt(); check(!disposed && !hasWorking && ready == null)
        closing = false
    }
    fun dispose() {
        edt(); if (disposed) return
        val alreadyDrained = closing && ready == null && !hasWorking
        disposed = true; closing = true; ready = null
        // Do not start another retry after the coordinator finished its last process sweep.
        if (!alreadyDrained) quiesce() // handle unexpected disposal without joining workers on the EDT
    }
    private fun pauseDrained(slot: Slot): Boolean {
        if (slot.job == null || slot.row.phase != DownloadPhase.RUNNING) return false
        val parts = slot.row.parts.values
        // Wait for pending commands to settle (acknowledged or explicitly failed), and do not
        // race PairRemoved with a global pause after the last removal.
        if (parts.any { it.pending } || slot.row.allRemoved) return false
        return request(slot, TransferStop.PAUSE)
    }
    // A failed final retirement is also unfinished cleanup: both per-part removals may already
    // be acknowledged, but only PairRemoved confirms release of the shared workspace.
    private fun needsDrain(slot: Slot) = slot.cleanups.isNotEmpty() || slot.row.parts.values.any { it.pending } || slot.row.allRemoved
    private fun quiesce() {
        for (slot in slots.values.toList()) {
            flush(slot)
            val cleanup = slot.row.cleanup
            when {
                slot.row.phase == DownloadPhase.RUNNING -> pauseDrained(slot)
                slot.row.phase in setOf(DownloadPhase.FAILED, DownloadPhase.PAUSED) && needsDrain(slot) -> retryForDrain(slot)
                slot.row.phase == DownloadPhase.FAILED && cleanup != null -> clean(slot, cleanup)
                // PAUSED and ordinary FAILED already relinquished their files; leave resume data untouched.
            }
        }
        publish()
    }
}
