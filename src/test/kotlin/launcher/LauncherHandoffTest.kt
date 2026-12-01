// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.awt.EventQueue
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** Synthetic EDT/worker scheduling only. No paths are opened and no helpers, WUA, network or native DLLs run. */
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

    @Test fun pendingPurgeAndExternalJobBothDrainAndFailureReopensForExactRetry() {
        val center = edt { DownloadCenter({}) }
        val entered = CountDownLatch(1); val cleaning = CountDownLatch(1); val releaseCleanup = CountDownLatch(1)
        val driver = CountDownLatch(1); val verified = CountDownLatch(1); val drainFailed = CountDownLatch(1)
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
                assertTrue(center.external(DownloadKind.DRIVER, "driver", "test", { driver.waitFor() }, {}))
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
            driver.countDown(); drainFailed.waitFor(); verified.waitFor()
            edt {
                assertTrue("simulated cleanup failure" in errors.single())
                val row = center.rows.first(); assertFalse(row.canResume); assertTrue(row.canCancel(true)); assertFalse(row.canCancel(false))
                assertTrue(gate.available); assertFalse(center.closing)
            }
            val exited = CountDownLatch(1)
            edt { gate.seal { if (it == null) exited.countDown() } }; exited.waitFor()
            assertEquals(2, attempts.get()); assertTrue(edt { center.rows.none { it.kind == DownloadKind.ENGINE } })
        } finally { releaseCleanup.countDown(); driver.countDown(); edt { center.dispose() } }
    }
}
