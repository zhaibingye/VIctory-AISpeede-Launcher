// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.awt.EventQueue
import java.awt.Toolkit
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.Timer
import kotlin.test.*
import launcher.PartAction.*
import launcher.SeedPart.ARCHIVE
import launcher.SeedPart.GAME

/** Scripted acknowledgements only: no filesystem, qBit, network or launcher. */
class SplitDownloadCenterTest {
    private val kind = DownloadKind.GAME
    private val active = PartState("running", setOf(PAUSE, CANCEL, PURGE), running = true)
    private val paused = PartState("paused", setOf(RESUME, CANCEL, PURGE))
    private val removed = PartState("removed", setOf(ADD), removed = true)
    private fun <T> edt(f: () -> T): T = FutureTask(f).also(EventQueue::invokeAndWait).get()
    private fun CountDownLatch.waitFor() = assertTrue(await(5, TimeUnit.SECONDS), "worker timed out")
    private fun until(f: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!f()) { check(System.nanoTime() < end) { "condition timed out" }; Thread.sleep(5) }
    }

    private inner class PairJob(val work: PairJob.(Int, TransferControl) -> Path) : SplitTransfer {
        private var states = mapOf(GAME to active, ARCHIVE to active)
        val commands = mutableListOf<Pair<SeedPart, PartAction>>() // only accessed on EDT
        val starts = AtomicInteger()
        val cancels = AtomicInteger()
        @Synchronized fun state(part: SeedPart, state: PartState) { states = states + (part to state) }
        @Synchronized override fun partStates(): Map<SeedPart, PartState> { check(EventQueue.isDispatchThread()); return states }
        @Synchronized override fun requestPart(part: SeedPart, action: PartAction): Boolean {
            check(EventQueue.isDispatchThread())
            if (action !in states.getValue(part).actions) return false
            state(part, PartState(action.name, emptySet(), pending = true)); commands += part to action; return true
        }
        override fun run(control: TransferControl, log: (String) -> Unit): Path {
            check(!EventQueue.isDispatchThread()); return work(starts.incrementAndGet(), control)
        }
        override fun cancel(purge: Boolean, log: (String) -> Unit) { cancels.incrementAndGet(); error("global cleanup") }
    }

    @Test fun independentCommandsDormantAddAndRemovalUseOneWorkerAtATime() {
        val center = edt { DownloadCenter({}) }; val installs = AtomicInteger()
        val idle = CountDownLatch(1); val ackAdd = CountDownLatch(1); val finish = CountDownLatch(1)
        val job = PairJob { n, _ ->
            when (n) {
                1 -> { idle.waitFor(); state(GAME, removed); state(ARCHIVE, paused); throw PairDormant() }
                2 -> {
                    ackAdd.waitFor(); state(GAME, active); finish.waitFor()
                    state(GAME, removed); state(ARCHIVE, removed); throw PairRemoved()
                }
                else -> error("unexpected worker")
            }
        }
        try {
            edt {
                assertTrue(center.start(kind, "pair", "unused", job) { installs.incrementAndGet() })
                val row = center.rows.single(); assertFalse(row.canCancel(true)); assertFalse(row.canPause)
                center.cancel(kind, true) { fail("offered global purge") }; center.pause(kind)
                center.part(kind, GAME, ADD) { fail("invalid action offered") }
                center.part(kind, GAME, PURGE) {
                    // A sibling changing while the purge confirmation is open does not invalidate this resource.
                    center.part(kind, ARCHIVE, PAUSE); true
                }
                assertEquals(listOf(ARCHIVE to PAUSE, GAME to PURGE), job.commands)
                assertTrue(center.rows.single().parts.values.all { it.pending })
            }
            idle.countDown(); until { edt { center.rows.single().phase == DownloadPhase.PAUSED } }
            edt {
                assertTrue(center.occupied(kind)); center.resume(kind); assertFalse(center.rows.single().canResume)
                center.part(kind, GAME, ADD); assertEquals(paused, center.rows.single().parts[ARCHIVE])
            }
            ackAdd.countDown(); until { edt { center.rows.single().parts[GAME] == active } } // no meter needed to poll
            edt { center.part(kind, GAME, CANCEL); center.part(kind, ARCHIVE, CANCEL) }
            finish.countDown(); until { edt { center.rows.isEmpty() } }
            assertEquals(0, installs.get()); assertEquals(0, job.cancels.get()); assertEquals(2, job.starts.get())
        } finally { idle.countDown(); ackAdd.countDown(); finish.countDown(); edt { center.dispose() } }
    }

    @Test fun lateResumeWhileGoingDormantIsNotLostAndModalUsesLiveSelectedActions() {
        val center = edt { DownloadCenter({}) }; val unwind = CountDownLatch(1); val finish = CountDownLatch(1)
        val installed = CountDownLatch(1)
        val job = PairJob { n, _ ->
            if (n == 1) { unwind.waitFor(); throw PairDormant() }
            state(GAME, active); finish.waitFor(); Path.of("unused")
        }
        try {
            edt {
                center.start(kind, "pair", "unused", job) { installed.countDown() }
                center.part(kind, GAME, PURGE) { job.state(GAME, paused.copy(actions = setOf(RESUME))); true }
                assertTrue(job.commands.isEmpty(), "must reject an action withdrawn during confirmation")
                center.part(kind, GAME, RESUME); unwind.countDown()
            }
            until { job.starts.get() == 2 }; finish.countDown(); installed.waitFor()
            edt { assertEquals(DownloadPhase.DONE, center.rows.single().phase); assertEquals(listOf(GAME to RESUME), job.commands) }
        } finally { unwind.countDown(); finish.countDown(); edt { center.dispose() } }
    }

    @Test fun modalApprovalCannotPurgeReplacementOfSameKind() {
        val center = edt { DownloadCenter({}) }; val remove = CountDownLatch(1); val finish = CountDownLatch(1)
        val original = PairJob { _, _ -> remove.waitFor(); state(GAME, removed); state(ARCHIVE, removed); throw PairRemoved() }
        val replacement = PairJob { _, _ -> finish.waitFor(); state(GAME, paused); state(ARCHIVE, paused); throw PairDormant() }
        try {
            edt {
                center.start(kind, "original", "unused", original) { error("unexpected install") }
                center.part(kind, GAME, PURGE) {
                    val modal = Toolkit.getDefaultToolkit().systemEventQueue.createSecondaryLoop()
                    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                    val timer = Timer(5) {
                        if (center.rows.isEmpty()) { center.start(kind, "replacement", "unused", replacement) {}; modal.exit() }
                        else if (System.nanoTime() >= end) modal.exit()
                    }
                    remove.countDown(); timer.start(); try { modal.enter() } finally { timer.stop() }
                    assertEquals("replacement", center.rows.single().title); true
                }
                assertTrue(original.commands.isEmpty()); assertTrue(replacement.commands.isEmpty())
            }
        } finally { remove.countDown(); finish.countDown(); edt { center.dispose() } }
    }

    @Test fun exitRetriesFailedFinalRetirementEvenWhenBothPartRemovalsWereAcknowledged() {
        val center = edt { DownloadCenter({}) }; val release = CountDownLatch(1); val drained = CountDownLatch(1)
        val job = PairJob { n, _ ->
            if (n == 1) { release.waitFor(); state(GAME, removed); state(ARCHIVE, removed); error("retirement failed") }
            throw PairRemoved()
        }
        try {
            edt {
                center.start(kind, "pair", "unused", job) { error("unexpected install") }
                center.part(kind, GAME, PURGE); center.part(kind, ARCHIVE, CANCEL)
            }
            release.countDown(); until { edt { center.rows.single().phase == DownloadPhase.FAILED } }
            edt { center.pauseForExit(drained::countDown) }; drained.waitFor()
            edt { assertTrue(center.rows.isEmpty()); assertEquals(listOf(GAME to PURGE, ARCHIVE to CANCEL), job.commands) }
            assertEquals(2, job.starts.get()); assertEquals(0, job.cancels.get())
        } finally { release.countDown(); edt { center.dispose() } }
    }

    @Test fun exitDrainsSelectedPurgeAndRetriesItsExactModeAfterWorkerFailure() {
        val center = edt { DownloadCenter({}) }; val failFirst = CountDownLatch(1); val ack = CountDownLatch(1)
        val failedDrain = CountDownLatch(1); val drained = CountDownLatch(1); val failures = mutableListOf<String>()
        val job = PairJob { n, control ->
            if (n == 1) {
                failFirst.waitFor(); control.checkpoint() // PAUSE here would lose the purge
                state(GAME, active.copy(running = false)); error("synthetic cleanup failure")
            }
            ack.waitFor(); control.checkpoint(); state(GAME, removed)
            // Sibling is still active. Exit may pause the shared worker only AFTER the removal ack.
            while (control.reason == null) Thread.sleep(2)
            control.checkpoint(); error("expected exit pause")
        }
        try {
            edt {
                center.start(kind, "pair", "unused", job) { error("unexpected install") }; center.part(kind, GAME, PURGE)
                center.pauseForExit(onFailure = { failures += it; center.reopen(); failedDrain.countDown() }, onReady = { error("lost cleanup") })
                assertEquals(DownloadPhase.RUNNING, center.rows.single().phase)
            }
            failFirst.countDown(); failedDrain.waitFor()
            edt {
                assertTrue("synthetic cleanup failure" in failures.single()); assertEquals(DownloadPhase.FAILED, center.rows.single().phase)
                assertEquals(setOf(PURGE), center.rows.single().parts.getValue(GAME).actions)
                assertFalse(center.rows.single().canResume)
                center.resume(kind) // the generic resume button must not replay a failed purge
                assertEquals(listOf(GAME to PURGE), job.commands)
                center.pauseForExit(onFailure = { failures += it }, onReady = drained::countDown)
                assertEquals(listOf(GAME to PURGE, GAME to PURGE), job.commands)
                center.part(kind, ARCHIVE, PURGE) { fail("sealed") }
            }
            ack.countDown(); drained.waitFor(); assertEquals(1, failures.size)
            edt { assertEquals(DownloadPhase.PAUSED, center.rows.single().phase); assertEquals(removed, center.rows.single().parts[GAME]) }
            assertEquals(2, job.starts.get()); assertEquals(0, job.cancels.get())
        } finally { failFirst.countDown(); ack.countDown(); edt { center.dispose() } }
    }
}
