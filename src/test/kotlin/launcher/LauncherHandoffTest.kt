// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.awt.EventQueue
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** Synthetic EDT/worker scheduling only. No paths are opened and no helpers, network or native DLLs run. */
class LauncherHandoffTest {
    private fun <T> edt(f: () -> T): T = FutureTask(f).also(EventQueue::invokeAndWait).get()
    private fun CountDownLatch.waitFor() = assertTrue(await(5, TimeUnit.SECONDS), "timed out waiting for worker")

    @Test fun lateStartupSweepDoesNotRestoreDuringHandoffAndFailedVerificationCanRetry() = edt {
        val downloads = DownloadCenter({})
        val sweeps = ArrayDeque<(Throwable?) -> Unit>()
        var restores = 0
        var seedStopped: (() -> Unit)? = null
        val gate = PrivateTransferGate(downloads, { seedStopped = it }, { restores++ }, sweeps::addLast)
        val failure = IllegalStateException("private session not verified")
        try {
            gate.startup { fail("stale startup callback") }
            assertFalse(gate.available)
            var result: Throwable? = null
            gate.seal { result = it }
            assertTrue(downloads.closing); assertTrue(gate.sealed)
            seedStopped!!()
            assertEquals(1, sweeps.size, "an older sweep must not overtake a later restore")
            sweeps.removeFirst()(null) // the stale startup callback, not the post-drain sweep
            assertEquals(0, restores); assertEquals(1, sweeps.size)
            sweeps.removeFirst()(failure)
            assertSame(failure, result)
            gate.reopen(); assertFalse(downloads.closing); assertFalse(gate.available); assertEquals(0, restores)
            gate.startup { fail(it.message) }; sweeps.removeFirst()(null)
            assertTrue(gate.available); assertEquals(1, restores)
            gate.seal { assertNull(it) }; seedStopped!!(); sweeps.removeFirst()(null)
            assertFalse(gate.available)
            gate.verifySealed { assertNull(it) }; sweeps.removeFirst()(null)
            gate.reopen() // same operation after a synthetic translator startup failure
            assertTrue(gate.available); assertFalse(downloads.closing); assertEquals(2, restores)
        } finally { downloads.dispose() }
    }

    @Test fun sealedGameDownloadStaysPausedUntilExplicitResumeAfterFailedPlay() {
        val center = edt { DownloadCenter({}) }
        val starts = AtomicInteger(); val restores = AtomicInteger()
        val running = CountDownLatch(1); val ready = CountDownLatch(1); val installed = CountDownLatch(1)
        val job = object : ManagedTransfer {
            override fun run(control: TransferControl, log: (String) -> Unit): Path {
                if (starts.incrementAndGet() == 1) {
                    running.countDown()
                    while (true) { control.checkpoint(); Thread.sleep(2) }
                }
                return Path.of("unused")
            }
            override fun cancel(purge: Boolean, log: (String) -> Unit) = error("unexpected cleanup")
        }
        val gate = PrivateTransferGate(center, { it() }, { restores.incrementAndGet() }, { it(null) })
        try {
            edt { center.start(DownloadKind.GAME, "game", "test", job) { installed.countDown() } }
            running.waitFor()
            edt { gate.seal { if (it == null) ready.countDown() } }; ready.waitFor()
            edt {
                assertEquals(DownloadPhase.PAUSED, center.rows.single().phase)
                center.resume(DownloadKind.GAME); assertEquals(DownloadPhase.PAUSED, center.rows.single().phase)
                gate.reopen()
                assertTrue(gate.available); assertEquals(1, starts.get()); assertEquals(0, restores.get())
                assertTrue(center.rows.single().canResume); center.resume(DownloadKind.GAME)
            }
            installed.waitFor(); assertEquals(2, starts.get())
        } finally { edt { center.dispose() } }
    }

    @Test fun completionExposesPublishedPathEvenWhenSavingSelectionFails() {
        val published = Path.of("synthetic").resolve(VodkaAdapter.binary)
        val entered = CountDownLatch(1); val publish = CountDownLatch(1); val applied = CountDownLatch(1)
        val center = edt { DownloadCenter({}) }
        val job = object : ManagedTransfer {
            override fun run(control: TransferControl, log: (String) -> Unit): Path {
                entered.countDown(); publish.waitFor(); control.beginCommit(); return published
            }
            override fun cancel(purge: Boolean, log: (String) -> Unit) = error("unexpected cleanup")
        }
        try {
            edt { assertTrue(center.start(DownloadKind.ENGINE, "zip", "parent", job) {
                assertEquals(published, it); assertNull(center.rows.single().installedPath)
                applied.countDown()
                error("synthetic configuration write failure")
            }) }
            entered.waitFor()
            edt { assertNull(center.rows.single().installedPath) }
            publish.countDown(); applied.waitFor()
            edt {
                val row = center.rows.single()
                assertEquals(DownloadPhase.DONE, row.phase)
                assertEquals(published, row.installedPath)
                assertContains(row.completion?.warning.orEmpty(), "synthetic configuration write failure")
                center.dismiss(DownloadKind.ENGINE)
                assertTrue(center.rows.isEmpty())
            }
        } finally { publish.countDown(); edt { center.dispose() } }
    }

    @Test fun failedPublicationReleasesCommitBarrierAndPermitsScopedCleanup() {
        val finalizing = CountDownLatch(1); val failMove = CountDownLatch(1); val failed = CountDownLatch(1); val purged = CountDownLatch(1)
        lateinit var center: DownloadCenter
        center = edt { DownloadCenter({}, {
            if (center.rows.singleOrNull()?.phase == DownloadPhase.FAILED) failed.countDown()
        }) }
        val job = object : ManagedTransfer {
            override fun run(control: TransferControl, log: (String) -> Unit): Path {
                control.beginCommit(); finalizing.countDown(); failMove.waitFor()
                error("destination was created by another operation")
            }
            override fun cancel(purge: Boolean, log: (String) -> Unit) {
                check(purge); purged.countDown()
            }
        }
        try {
            edt { assertTrue(center.start(DownloadKind.LAUNCHER, "update", "parent", job) { error("not installed") }) }
            finalizing.waitFor()
            edt {
                assertEquals(DownloadPhase.FINALIZING, center.rows.single().phase)
                center.cancel(DownloadKind.LAUNCHER, true) { fail("must not authorize mid-commit") }
            }
            failMove.countDown(); failed.waitFor()
            edt {
                assertNull(center.rows.single().completion)
                assertTrue(center.rows.single().canCancel(true))
                center.cancel(DownloadKind.LAUNCHER, true)
            }
            purged.waitFor()
        } finally { failMove.countDown(); edt { center.dispose() } }
    }

    @Test fun updatePauseDoesNotClaimPartialDownloadCanResume() {
        val entered = CountDownLatch(1); val paused = CountDownLatch(1)
        lateinit var center: DownloadCenter
        center = edt { DownloadCenter({}, {
            if (center.rows.singleOrNull()?.phase == DownloadPhase.PAUSED) paused.countDown()
        }) }
        val job = object : ManagedTransfer {
            override val keepsPartialProgress = false
            override fun run(control: TransferControl, log: (String) -> Unit): Path {
                entered.countDown()
                while (true) { control.checkpoint(); Thread.sleep(2) }
            }
            override fun cancel(purge: Boolean, log: (String) -> Unit) = error("unexpected cleanup")
        }
        try {
            edt { assertTrue(center.start(DownloadKind.LAUNCHER, "update", "parent", job) { error("not installed") }) }
            entered.waitFor(); edt { center.pause(DownloadKind.LAUNCHER) }; paused.waitFor()
            val row = edt { center.rows.single() }
            assertTrue(row.canResume)
            assertFalse(row.keepsPartialProgress)
            assertContains(row.message, "不能续传")
        } finally { edt { center.dispose() } }
    }

    @Test fun translatorPauseAfterSwitchingSourcesDoesNotPromiseResume() {
        val switched = CountDownLatch(1); val paused = CountDownLatch(1)
        lateinit var center: DownloadCenter
        center = edt { DownloadCenter({}, {
            if (center.rows.singleOrNull()?.phase == DownloadPhase.PAUSED) paused.countDown()
        }) }
        val job = object : ManagedTransfer {
            override fun run(control: TransferControl, log: (String) -> Unit): Path {
                check(control.keepsPartialProgress)
                control.restartOnResume()
                switched.countDown()
                while (true) { control.checkpoint(); Thread.sleep(2) }
            }
            override fun cancel(purge: Boolean, log: (String) -> Unit) = error("unexpected cleanup")
        }
        try {
            edt { assertTrue(center.start(DownloadKind.ENGINE, "translator", "parent", job) { error("not installed") }) }
            switched.waitFor(); edt { center.pause(DownloadKind.ENGINE) }; paused.waitFor()
            val row = edt { center.rows.single() }
            assertFalse(row.keepsPartialProgress)
            assertContains(row.message, "不能续传")
        } finally { edt { center.dispose() } }
    }

    @Test fun manualDownloadAppearsForSourceExhaustionNotLocalInstallFailure() {
        val snapshots = java.util.concurrent.LinkedBlockingQueue<DownloadRow>()
        val attempts = AtomicInteger()
        lateinit var center: DownloadCenter
        center = edt { DownloadCenter({}, {
            center.rows.singleOrNull()?.takeIf { it.phase == DownloadPhase.FAILED }?.let(snapshots::add)
        }) }
        val job = object : ManagedTransfer {
            override fun run(control: TransferControl, log: (String) -> Unit): Path {
                if (attempts.incrementAndGet() == 1) throw ReleaseSourcesExhausted("offline", null)
                error("local disk error")
            }
            override fun cancel(purge: Boolean, log: (String) -> Unit) = error("unexpected cleanup")
        }
        try {
            edt { assertTrue(center.start(DownloadKind.LAUNCHER, "update", "parent", job) { error("not installed") }) }
            assertTrue(assertNotNull(snapshots.poll(5, TimeUnit.SECONDS)).sourcesExhausted)
            edt { center.resume(DownloadKind.LAUNCHER) }
            assertFalse(assertNotNull(snapshots.poll(5, TimeUnit.SECONDS)).sourcesExhausted)
        } finally { edt { center.dispose() } }
    }

    @Test fun exitCanLeaveAnIncompleteCleanupOnlyAfterThePrivateProcessSweepSucceeds() {
        val unverified = IllegalStateException("private process still active")
        for (stopError in listOf(null, unverified)) {
            val center = edt { DownloadCenter({}) }
            val entered = CountDownLatch(1); val cleaning = CountDownLatch(1); val release = CountDownLatch(1)
            val swept = CountDownLatch(1); val finished = CountDownLatch(1)
            val warnings = mutableListOf<String>(); var result: Throwable? = null
            val job = object : ManagedTransfer {
                override fun run(control: TransferControl, log: (String) -> Unit): Path {
                    entered.countDown()
                    while (true) { control.checkpoint(); Thread.sleep(2) }
                }
                override fun cancel(purge: Boolean, log: (String) -> Unit) {
                    check(purge); cleaning.countDown(); release.waitFor(); error("preserved files")
                }
            }
            val gate = PrivateTransferGate(center, { it() }, {}, { swept.countDown(); it(stopError) })
            try {
                edt { center.start(DownloadKind.GAME, "pair", "test", job) { error("unexpected commit") } }
                entered.waitFor(); edt { center.cancel(DownloadKind.GAME, true) }; cleaning.waitFor()
                edt { gate.seal(acceptIncompleteDrain = { warnings += it; true }) { result = it; finished.countDown() } }
                assertEquals(1L, swept.count, "still waiting for cleanup")
                release.countDown(); finished.waitFor()
                edt {
                    assertFalse(center.hasWorking)
                    assertSame(stopError, result)
                    if (stopError == null) {
                        assertContains(warnings.single(), "preserved files")
                        center.dispose()
                        assertFalse(center.hasWorking, "disposing after the sweep must not launch another purge")
                    } else assertTrue(warnings.isEmpty())
                }
            } finally { release.countDown(); edt { center.dispose() } }
        }
    }

    @Test fun pendingPurgeAndExternalJobBothDrainAndFailureReopensForExactRetry() {
        val center = edt { DownloadCenter({}) }
        val entered = CountDownLatch(1); val cleaning = CountDownLatch(1); val releaseCleanup = CountDownLatch(1)
        val external = CountDownLatch(1); val verified = CountDownLatch(1); val drainFailed = CountDownLatch(1)
        val attempts = AtomicInteger(); val errors = mutableListOf<String>()
        val job = object : ManagedTransfer {
            override fun run(control: TransferControl, log: (String) -> Unit): Path {
                entered.countDown()
                while (true) { control.checkpoint(); Thread.sleep(2) }
            }
            override fun cancel(purge: Boolean, log: (String) -> Unit) {
                check(purge); cleaning.countDown(); releaseCleanup.waitFor()
                if (attempts.incrementAndGet() == 1) error("simulated cleanup failure")
            }
        }
        val gate = PrivateTransferGate(center, { it() }, {}, { done -> verified.countDown(); done(null) })
        try {
            edt {
                assertTrue(center.start(DownloadKind.ENGINE, "zip", "test", job) { error("should not install") })
                assertTrue(center.external(DownloadKind.LAUNCHER, "external", "test", { external.waitFor() }, {}))
            }
            entered.waitFor(); edt { center.cancel(DownloadKind.ENGINE, true) }; cleaning.waitFor()
            edt {
                gate.seal { errors += it?.message.orEmpty(); gate.reopen(); drainFailed.countDown() }
                assertTrue(gate.sealed); assertTrue(center.closing)
            }
            releaseCleanup.countDown()
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!edt { center.rows.first().phase == DownloadPhase.FAILED }) {
                check(System.nanoTime() < end); Thread.sleep(2)
            }
            assertEquals(1L, verified.count, "still waiting for external transaction")
            external.countDown(); drainFailed.waitFor(); verified.waitFor()
            edt {
                assertTrue("simulated cleanup failure" in errors.single())
                val row = center.rows.first(); assertFalse(row.canResume); assertTrue(row.canCancel(true)); assertFalse(row.canCancel(false))
                assertTrue(gate.available); assertFalse(center.closing)
            }
            val exited = CountDownLatch(1)
            edt { gate.seal { if (it == null) exited.countDown() } }; exited.waitFor()
            assertEquals(2, attempts.get()); assertTrue(edt { center.rows.none { it.kind == DownloadKind.ENGINE } })
        } finally { releaseCleanup.countDown(); external.countDown(); edt { center.dispose() } }
    }

    @Test fun sourceSwitchJoinsTheWorkerAndPurgesBeforeAcceptingAnotherDownload() {
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val center = edt { DownloadCenter({}) }
        val job = object : ManagedTransfer {
            override fun run(control: TransferControl, log: (String) -> Unit): Path {
                started.countDown()
                try { while (true) { control.checkpoint(); Thread.sleep(1) } }
                finally { events += "closed" }
            }
            override fun cancel(purge: Boolean, log: (String) -> Unit) {
                check(purge)
                events += "purged"
            }
        }
        try {
            edt { assertTrue(center.start(DownloadKind.LAUNCHER, "v3", "folder", job) { error("cancelled") }) }
            started.waitFor()
            edt {
                assertTrue(center.purgeLauncherForSwitch { failure ->
                    events += if (failure == null && !center.occupied(DownloadKind.LAUNCHER)) "ready" else "failed"
                    finished.countDown()
                })
                assertFalse(center.purgeLauncherForSwitch { error("double switch") })
            }
            finished.waitFor()
            assertEquals(listOf("closed", "purged", "ready"), events.toList())
        } finally { edt { center.dispose() } }
    }
}
