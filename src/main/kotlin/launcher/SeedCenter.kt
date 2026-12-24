// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.awt.EventQueue
import java.nio.file.Path
import java.util.concurrent.CancellationException
import javax.swing.Timer

/** EDT-owned commands, UI snapshots and small local policy file. Workers own verification, time accounting,
 * backend I/O and graceful qBit shutdown. No waiting/joining on the EDT. */
internal class SeedCenter internal constructor(
    state: Path, private val log: (String) -> Unit, private val available: (Path) -> Boolean,
    private val backendRun: (Path, Int, () -> Unit, SeedControl, (SeedSample) -> Unit) -> Unit,
    private val clock: () -> Long = System::nanoTime,
) {
    private constructor(backend: SeedBackend, state: Path, log: (String) -> Unit) :
        this(state, log, backend::available, backend::run)
    constructor(tools: Path, state: Path, log: (String) -> Unit) : this(SeedBackend(tools, state), state, log)

    private class Halt : CancellationException()
    // Under the attempt monitor: policy edits, meter segments and command acknowledgements are one
    // timeline. Never perform backend I/O, hash files, or wait for qBit while holding this monitor.
    private class Attempt(var plan: SeedPlan, val limit: Int) {
        @Volatile var cancelled = false
        val meter = SeedMeter(plan.stats)
        var phase = "正在验证已授权的安装……"
        var streams = emptyMap<SeedPart, SeedTraffic>()
        val pending = mutableSetOf<SeedPart>()
        var restartAfter = false // EDT only
    }

    private val store = SeedPolicyStore(state)
    private var policy by mutableStateOf(SeedPolicy())
    private var current: Attempt? = null
    private var opened = false
    private var disposed = false
    private var saveError = false
    private val waiters = mutableListOf<() -> Unit>()
    private var saved: SeedPolicy? = null
    private var lastSave = 0L
    private val timer = Timer(250) { current?.let(::tick) }

    var working by mutableStateOf(false)
        private set
    var planGeneration: Long = 0
        private set
    fun hasRecord(part: SeedPart) = policy.plan?.let { it.source(part) != SeedSource.CLEARED } == true
    val activePlan get() = policy.plan?.enabled == true
    val mode get() = policy.plan?.mode
    val game get() = policy.plan?.game
    val minutes get() = policy.plan?.minutes ?: 60
    val uploadMiB get() = policy.uploadMiB
    val elapsedSeconds get() = (policy.plan?.stats?.nanos ?: 0L) / 1_000_000_000L
    private var live by mutableStateOf(emptyMap<SeedPart, SeedTraffic>())
    private var pending by mutableStateOf(emptySet<SeedPart>())
    private var closing by mutableStateOf(false)

    fun partState(part: SeedPart): PartState {
        val p = policy.plan ?: return PartState("无做种记录", emptySet(), removed = true)
        val source = p.source(part)
        val done = p.reached(part)
        val removed = !p.included(part)
        val busy = closing || part in pending
        val actions = buildSet {
            if (busy || disposed) return@buildSet
            if (!done) when (source) {
                SeedSource.AUTHORIZED -> if (p.enabled) add(PartAction.PAUSE)
                SeedSource.PAUSED -> if (p.enabled) add(PartAction.RESUME)
                SeedSource.CANCELED, SeedSource.CLEARED -> add(PartAction.ADD)
            }
            if (!removed) add(PartAction.CANCEL)
            if (source != SeedSource.CLEARED) add(PartAction.PURGE)
        }
        val running = live[part]?.seeding == true && working
        val message = when {
            busy -> "正在应用操作……"
            source == SeedSource.CLEARED -> "已清除做种记录"
            source == SeedSource.CANCELED -> "已取消（保留历史）"
            done -> "已达到目标"
            source == SeedSource.PAUSED -> "已暂停"
            running -> "正在做种"
            else -> "等待做种"
        }
        return PartState(message, actions, running, removed, busy)
    }

    fun targetRatio(part: SeedPart): Double = policy.plan?.targetRatio(part) ?: 1.0
    fun uploaded(part: SeedPart): Long = policy.plan?.stats?.get(part)?.uploaded ?: 0L
    fun total(part: SeedPart): Long = policy.plan?.stats?.get(part)?.total ?: 0L
    /** Absent while verifying/stopped; a real idle seeding sample is 0 B/s. */
    fun sampledUploadRate(part: SeedPart): Long? = live[part]?.takeIf { working && it.seeding }?.bytesPerSecond
    fun speed(part: SeedPart): Long = live[part]?.bytesPerSecond ?: 0L
    fun peers(part: SeedPart): Int = live[part]?.peers ?: 0
    fun reached(part: SeedPart): Boolean = policy.plan?.reached(part) ?: false
    var status by mutableStateOf("未启用做种")
        private set

    private fun edt() = check(EventQueue.isDispatchThread()) { "SeedCenter commands must run on the EDT" }
    private fun note(message: String) {
        status = message
        try { log(message) } catch (_: Exception) { /* The status is still visible in the UI. */ }
    }
    private fun load(): Boolean {
        if (opened) return true
        try { store.open() } catch (e: Exception) { note("无法管理做种计划：${e.message ?: e}"); return false }
        opened = true
        try {
            policy = store.load(); saved = policy
            if (policy.needsRenewal) note("旧版做种计划已停用，当前上传上限为 $uploadMiB MiB/s。如需分享游戏本体和运行程序 ZIP，请重新设置目标并同意做种。")
        } catch (e: Exception) {
            // No opt-in from a malformed file. An explicit command may replace it with a valid policy.
            note("做种计划记录无效，未启用：${e.message ?: e}")
        }
        return true
    }

    private fun disable() {
        val a = current
        if (a != null) synchronized(a) { a.plan = a.plan.disarmed(); collect(a) }
        else policy = policy.copy(plan = policy.plan?.disarmed())
    }

    private fun save(): Boolean = try {
        if (saved != policy) store.save(policy)
        saved = policy; lastSave = clock(); saveError = false; true
    } catch (e: Exception) {
        current?.let { it.cancelled = true; it.restartAfter = false }
        disable(); saved = null; saveError = true
        val failure = runCatching { store.disarmAfterWriteFailure() }.exceptionOrNull()
        note(if (failure == null) "做种计划保存失败，已禁用：${e.message ?: e}"
             else "无法写入或撤销磁盘上的做种授权！请修复用户状态目录：${failure.message ?: failure}")
        false
    }

    /** Quick, local receipt + manifest availability only. Backend.run still independently checks the payload. */
    fun canSeed(game: Path?): Boolean = game != null && runCatching { available(game.toAbsolutePath().normalize()) }.getOrDefault(false)

    fun restore() {
        edt(); if (disposed || working || !load()) return
        val plan = policy.plan ?: return
        if (!plan.enabled) { status = if (plan.complete()) "做种目标已完成" else "已停止做种"; return }
        if (plan.wanted().isEmpty()) {
            if (plan.dormant()) { disable(); if (save()) status = if (plan.complete()) "做种目标已完成" else "已停止做种" }
            else status = "已暂停做种，等待手动继续"
            return
        }
        launch(plan)
    }

    /** Explicit opt-in starts a NEW counter for exactly this installation. Never adopt an imported path. */
    fun start(game: Path, mode: SeedMode, minutes: Int, gameRatio: Double, archiveRatio: Double, uploadMiB: Int) {
        edt(); if (disposed || working || !load() || activePlan) return
        val plan: SeedPlan
        try {
            val p = game.toAbsolutePath().normalize()
            plan = withSeedReceipt(p) { id ->
                require(available(p)) { "缺少已验证安装的做种清单。" }
                SeedPlan(p, id, mode, minutes, gameRatio, archiveRatio)
            }
            policy = SeedPolicy(uploadMiB, plan)
            planGeneration++
        } catch (e: Exception) { note("无法启用做种：${e.message ?: e}"); return }
        if (save()) launch(plan)
    }

    private fun launch(plan: SeedPlan) {
        check(current == null && plan.wanted().isNotEmpty())
        val attempt = Attempt(plan, uploadMiB)
        current = attempt; working = true; live = emptyMap(); pending = emptySet(); closing = false
        status = "正在验证已授权的安装……"; timer.start(); lastSave = clock()
        Thread({
            val failure = runCatching { run(attempt) }.exceptionOrNull()
            // backendRun has returned/thrown, including its finally/close. Never restart or acknowledge exit earlier.
            EventQueue.invokeLater { if (current === attempt) finished(attempt, failure) }
        }, "victory-seed").apply { isDaemon = false; start() }
    }

    private fun run(a: Attempt) {
        val plan = synchronized(a) { a.plan }
        fun active() { if (a.cancelled) throw Halt() }
        val control = object : SeedControl {
            override fun demand() = synchronized(a) { active(); a.plan.demand() }
            override fun observed(part: SeedPart, intent: SeedIntent) = synchronized(a) {
                if (intent == SeedIntent.REMOVE) a.meter.detached(part)
                if (a.plan.demand().intent(part) == intent) a.pending.remove(part)
                Unit
            }
        }
        active()
        withSeedReceipt(plan.game) { receipt ->
            require(plan.receipt == receipt && available(plan.game)) { "做种授权与当前安装或清单不匹配。" }
            active()
            backendRun(plan.game, a.limit, ::active, control) { sample ->
                val newGoal = synchronized(a) {
                    active()
                    // In-flight polls may arrive after PURGE. Never copy their old counts/size back.
                    val streams = sample.streams.filterKeys(a.plan::included)
                    a.meter.sample(sample.copy(streams = streams), clock())
                    val before = a.plan
                    a.plan = before.copy(stats = a.meter.stats)
                    a.streams = streams; a.phase = sample.phase
                    if (a.plan.wanted().isEmpty()) a.cancelled = true
                    SeedPart.entries.any { !before.reached(it) && a.plan.reached(it) }
                }
                // Persist each newly satisfied goal before the backend acknowledges this sample or
                // issues further commands. No monitor is held and the EDT never joins this worker.
                if (newGoal) EventQueue.invokeAndWait { if (current === a && !saveError) tick(a, checkpoint = true) }
                active()
            }
        }
    }

    private fun collect(a: Attempt) = synchronized(a) {
        policy = policy.copy(plan = a.plan)
        live = a.streams; pending = a.pending.toSet(); closing = a.cancelled
        if (!a.cancelled && !saveError) status = a.phase
    }

    /** EDT command. Save before the worker can observe new consent. Cancelling/clearing a source
     * never delegates filesystem cleanup, even for the last source of a plan. */
    fun act(part: SeedPart, action: PartAction) {
        edt(); if (disposed || !load()) return
        val a = current
        synchronized(a ?: this) {
            if (a != null) collect(a)
            if (action !in partState(part).actions) return
            val old = checkNotNull(policy.plan)
            val source = when (action) {
                PartAction.PAUSE -> SeedSource.PAUSED
                PartAction.RESUME, PartAction.ADD -> SeedSource.AUTHORIZED
                PartAction.CANCEL -> SeedSource.CANCELED
                PartAction.PURGE -> SeedSource.CLEARED
            }
            var next = old.withSource(part, source)
            next = next.copy(enabled = !next.dormant() && (old.enabled || action == PartAction.ADD))
            if (a != null) {
                a.plan = next; a.pending.add(part)
                if (action == PartAction.PURGE) a.meter.clear(part)
                if (!next.included(part)) a.streams = a.streams - part
                if (next.wanted().isEmpty()) a.cancelled = true
                collect(a)
            } else policy = policy.copy(plan = next)
            if (!save()) return
            if (a == null && action in setOf(PartAction.ADD, PartAction.RESUME)) launch(next)
            else if (a == null) status = if (next.enabled) "做种进度已保存" else "已停止做种"
        }
    }

    private fun tick(a: Attempt, checkpoint: Boolean = false) {
        collect(a)
        val plan = policy.plan ?: return
        if (plan.enabled && plan.complete()) {
            a.cancelled = true; a.restartAfter = false; disable(); if (save()) status = "目标已达到，正在关闭做种客户端……"
        } else if (!saveError && policy != saved && (checkpoint || clock() - lastSave >= 5_000_000_000L)) save()
    }

    fun updateLimit(uploadMiB: Int) {
        edt(); if (disposed || !load() || uploadMiB == policy.uploadMiB) return
        val next = try { policy.copy(uploadMiB = uploadMiB) } catch (e: IllegalArgumentException) {
            note(e.message ?: "无效的上传限速"); return
        }
        policy = next
        val a = current
        if (a != null) collect(a)
        if (!save() || a == null || !activePlan || a.cancelled) return
        a.restartAfter = true; a.cancelled = true; closing = true
        status = "正在安全应用新的上传限速……"
    }

    fun stop() {
        edt(); if (disposed || !load()) return
        current?.let { it.restartAfter = false; it.cancelled = true; collect(it) }
        disable() // revoke durably now, not only when qBit eventually returns
        if (save()) status = if (working) "正在关闭做种客户端……" else "已停止做种"
    }

    fun quiesce(onStopped: () -> Unit) {
        edt(); waiters.add(onStopped)
        val a = current
        if (a == null) drain() else {
            a.restartAfter = false; a.cancelled = true; closing = true
            status = "正在保存做种进度并关闭客户端……"
        }
    }

    private fun finished(a: Attempt, failure: Throwable?) {
        collect(a); timer.stop(); current = null; working = false; live = emptyMap(); closing = false; pending = emptySet()
        val plan = checkNotNull(policy.plan)
        val completed = plan.complete()
        val unexpected = (failure != null && failure !is Halt) || (!completed && !a.cancelled)
        if (unexpected || completed) disable()
        val restart = a.restartAfter && policy.plan?.wanted()?.isNotEmpty() == true && !disposed && waiters.isEmpty()
        val alreadyReported = saveError
        if (save() && !alreadyReported) {
            when {
                unexpected -> note("做种已停止，需重新授权：${failure?.message ?: "客户端意外结束"}")
                completed -> note("做种目标已完成，已停止上传。")
                restart -> launch(checkNotNull(policy.plan))
                activePlan && plan.wanted().isEmpty() -> status = "已暂停做种，等待手动继续"
                activePlan -> status = "做种进度已保存"
                else -> status = "已停止做种"
            }
        }
        try { if (disposed) store.close() } finally { drain() }
    }

    private fun drain() {
        val callbacks = waiters.toList(); waiters.clear()
        for (callback in callbacks) runCatching(callback).onFailure { note("做种停止回调失败：${it.message ?: it}") }
    }

    fun dispose() {
        edt(); if (disposed) return
        disposed = true
        val a = current
        if (a == null) store.close() else { a.restartAfter = false; a.cancelled = true }
    }
}
