// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.awt.EventQueue
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*
import launcher.SeedPart.ARCHIVE
import launcher.SeedPart.GAME
import org.junit.jupiter.api.io.TempDir

/** Offline: temporary local records, inert installation receipt and a synchronous fake backend. */
class SeedPolicyTest {
    @TempDir lateinit var root: Path
    private val id = UUID.randomUUID().toString()
    private val state get() = root.resolve("private-state")
    private val file get() = state.resolve("seed-policy-v1/plan.txt")
    private val installRoot get() = root.resolve(SeedInstall.NAME)
    private val game get() = installRoot.resolve("bin").resolve(TorrentPayload.EXE)
    private val both = setOf(GAME, ARCHIVE)
    private fun install() {
        Files.createDirectories(game.parent)
        Files.writeString(game, "inert text")
        receipt(id)
    }
    private fun receipt(value: String) = Files.writeString(installRoot.resolve(TorrentPayload.RECEIPT), "$value\nbin/${TorrentPayload.EXE}")
    private fun sample(gameBytes: Long? = null, archiveBytes: Long? = null, seed: Boolean = true) = SeedSample(if (seed) "seed" else "check", buildMap {
        if (gameBytes != null) put(GAME, SeedTraffic(gameBytes, if (seed) 100 else 0, 4, 1, seed))
        if (archiveBytes != null) put(ARCHIVE, SeedTraffic(archiveBytes, if (seed) 20 else 0, 7, 3, seed))
    })
    private fun persist(plan: SeedPlan) = SeedPolicyStore(state).use { it.open(); it.save(SeedPolicy(plan = plan)) }
    private fun readPolicy() = SeedPolicyStore(state).use { it.open(); it.load() }
    private fun <T> edt(f: () -> T): T = FutureTask(f).also(EventQueue::invokeAndWait).get()
    private fun CountDownLatch.waitFor() = assertTrue(await(5, TimeUnit.SECONDS), "Timed out waiting for worker")
    private fun until(f: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!edt(f)) { check(System.nanoTime() < deadline); Thread.sleep(5) }
    }
    private fun idle(c: SeedCenter) = until { !c.working }

    @Test fun oneClockAndIndependentSessionDeltasIncludingMissingRows() {
        val meter = SeedMeter(SeedStats())
        fun put(seconds: Long, s: SeedSample) = meter.sample(s, seconds * 1_000_000_000)
        put(0, sample(0, 0, false)); put(30, sample(0, 20)); put(32, sample(10)); put(33, sample(10, seed = false))
        put(333, sample(archiveBytes = 22)); put(335, sample(2, 3)); put(9999, sample(archiveBytes = 4))
        // No double credit for simultaneous sharing, unconfirmed intervals or the long gap. A missing
        // archive row did not reset its raw 20; decreases (10->2 and 22->3) start per-source segments.
        val expected = SeedStats(4_000_000_000, SeedPartStats(12, 100), SeedPartStats(26, 20))
        assertEquals(expected, meter.stats)
        val fresh = SeedMeter(meter.stats)
        fresh.sample(sample(3, 3), 1)
        val next = SeedStats(expected.nanos, SeedPartStats(15, 100), SeedPartStats(29, 20))
        assertEquals(next, fresh.stats)
        val invalid = SeedSample("bad total", mapOf(GAME to SeedTraffic(6, 100, 0, 0, true), ARCHIVE to SeedTraffic(6, 100, 0, 0, true)))
        assertFails { fresh.sample(invalid, 2) }; assertEquals(next, fresh.stats)
        fresh.sample(sample(6, 6), 2); assertEquals(18L, fresh.stats.game.uploaded); assertEquals(32L, fresh.stats.archive.uploaded)
        assertFailsWith<ArithmeticException> { fresh.sample(sample(Long.MAX_VALUE), 3) }
    }

    @Test fun timedGoalIsSharedAndAlwaysIgnoresBothRatiosAndTime() {
        val timed = SeedPlan(game, id, SeedMode.TIMED, 1, 0.1, 0.1)
        val always = timed.copy(mode = SeedMode.ALWAYS)
        val meter = SeedMeter(SeedStats())
        for (seconds in 0..60 step 10) {
            meter.sample(sample(1000, 1000), seconds * 1_000_000_000L)
            assertEquals(if (seconds == 60) emptySet() else both, timed.wanted(meter.stats))
            assertEquals(both, always.wanted(meter.stats))
        }
    }

    @Test fun verifiedSizeBeforeStartResolvesUnknownGoalWithoutCreditingTime() {
        val plan = SeedPlan(game, id, SeedMode.RATIO, 1, 0.5, 2.0, stats = SeedStats(game = SeedPartStats(50, 0)))
        assertEquals(both, plan.wanted())
        val meter = SeedMeter(plan.stats)
        meter.sample(SeedSample("verified", mapOf(GAME to SeedTraffic(0, 100, 0, 0, false))), 10_000_000_000)
        assertEquals(setOf(ARCHIVE), plan.wanted(meter.stats)); assertEquals(0L, meter.stats.nanos)
    }

    @Test fun asymmetricRatioCutsOffEachSourceWithoutCrossSubsidy() {
        install()
        val partial = CountDownLatch(1); val finish = CountDownLatch(1); val starts = AtomicInteger(); val pastThreshold = AtomicInteger()
        val c = SeedCenter(state, {}, { true }, { _, _, active, wanted, report ->
            starts.incrementAndGet(); check(wanted.demand().running == both)
            report(sample(500, 44)) // much more than both targets combined, but archive still needs one byte
            active(); check(wanted.demand().running == setOf(ARCHIVE)); partial.countDown(); finish.waitFor()
            report(sample(archiveBytes = 45)); pastThreshold.incrementAndGet(); Unit
        }, { 0L }) // no periodic checkpoint; reaching one goal itself checkpoints the plan
        try {
            edt { c.start(game, SeedMode.RATIO, 1, 1.5, 2.25, 4) }; partial.waitFor()
            until { c.reached(GAME) && "gameUploaded=500\n" in Files.readString(file) }
            edt {
                assertTrue(c.activePlan && c.working); assertFalse(c.reached(ARCHIVE))
                assertEquals(1.5, c.targetRatio(GAME)); assertEquals(2.25, c.targetRatio(ARCHIVE))
                assertEquals(100L, c.total(GAME)); assertEquals(20L, c.total(ARCHIVE)); assertEquals(500L, c.uploaded(GAME))
                assertEquals(4L, c.speed(GAME)); assertEquals(7L, c.speed(ARCHIVE)); assertEquals(3, c.peers(ARCHIVE))
            }
            finish.countDown(); idle(c)
            edt { assertFalse(c.activePlan); assertTrue(c.reached(ARCHIVE)); assertEquals(45L, c.uploaded(ARCHIVE)); assertEquals(0, c.peers(ARCHIVE)); c.restore() }
            assertEquals(0, pastThreshold.get()); assertEquals(1, starts.get())
        } finally { finish.countDown(); edt { c.dispose() }; idle(c) }
        val saved = assertNotNull(readPolicy().plan); assertTrue(saved.complete()); assertFalse(saved.enabled)
        assertEquals(id, saved.receipt); assertEquals(game, saved.game); assertEquals(2.25, saved.archiveRatio)
    }

    @Test fun rateChangeQuiesceAndFreshRestoreOnlyRunUnfinishedPart() {
        install()
        val starts = AtomicInteger(); val live = AtomicInteger(); val clock = AtomicLong()
        val running = List(2) { CountDownLatch(1) }; val closing = CountDownLatch(1); val releaseClose = CountDownLatch(1)
        val c = SeedCenter(state, {}, { true }, { exe, limit, active, wanted, report ->
            val i = starts.getAndIncrement(); check(exe == game && live.incrementAndGet() == 1)
            try {
                check(limit == if (i == 0) 4 else 7)
                check(wanted.demand().running == if (i == 0) both else setOf(GAME))
                report(sample(if (i == 0) 12 else 3, if (i == 0) 10 else null)); check(wanted.demand().running == setOf(GAME))
                clock.addAndGet(1_000_000_000L); report(sample(if (i == 0) 2 else 3))
                running[i].countDown(); while (true) { active(); Thread.sleep(5) }
            } finally {
                if (i == 1) { closing.countDown(); releaseClose.waitFor() }
                live.decrementAndGet()
            }
        }, clock::get)
        try {
            edt { c.restore(); assertFalse(c.activePlan); c.start(game, SeedMode.RATIO, 1, 2.0, 0.5, 4) }
            running[0].waitFor(); edt { c.updateLimit(7) }; running[1].waitFor()
            val stopped = CountDownLatch(1)
            edt { c.quiesce { if (live.get() == 0) stopped.countDown() } }
            closing.waitFor(); assertEquals(1L, stopped.count); assertTrue(edt { c.working }); releaseClose.countDown(); stopped.waitFor()
            assertEquals(17L, edt { c.uploaded(GAME) }); assertEquals(10L, edt { c.uploaded(ARCHIVE) })
            assertEquals(2L, edt { c.elapsedSeconds }); assertTrue(edt { c.activePlan })
        } finally { releaseClose.countDown(); edt { c.dispose() }; idle(c) }
        clock.addAndGet(86_400_000_000_000L) // offline day earns no elapsed time
        val next = SeedCenter(state, {}, { true }, { _, limit, _, wanted, report ->
            starts.incrementAndGet(); check(limit == 7 && wanted.demand().running == setOf(GAME))
            report(sample(3)); clock.addAndGet(1_000_000_000L); report(sample(3)); error("simulated client failure")
        }, clock::get)
        try {
            edt { next.restore() }; idle(next)
            edt {
                assertFalse(next.activePlan); assertEquals(20L, next.uploaded(GAME)); assertEquals(10L, next.uploaded(ARCHIVE))
                assertTrue(next.reached(ARCHIVE)); assertFalse(next.reached(GAME)); assertContains(next.status, "simulated client failure")
                assertEquals(3L, next.elapsedSeconds); next.restore()
            }
            assertEquals(3, starts.get())
        } finally { edt { next.dispose() } }
        assertFalse(assertNotNull(readPolicy().plan).enabled) // unexpected failures still require explicit opt-in
    }

    @Test fun periodicCheckpointAndImmediateDurableOptOut() {
        install()
        val clock = AtomicLong(); val ready = CountDownLatch(1); val releaseClose = CountDownLatch(1)
        val c = SeedCenter(state, {}, { true }, { _, _, active, wanted, report ->
            try {
                check(wanted.demand().running == both); report(sample(1, 12)); clock.addAndGet(6_000_000_000L); report(sample(39, 16)); ready.countDown()
                while (true) { active(); Thread.sleep(5) }
            } finally { releaseClose.waitFor() }
        }, clock::get)
        try {
            edt { c.start(game, SeedMode.TIMED, 1, 1.0, 1.0, 4) }; ready.waitFor()
            until { c.elapsedSeconds == 6L }
            val checkpoint = Files.readString(file); assertContains(checkpoint, "gameUploaded=39\n"); assertContains(checkpoint, "archiveUploaded=16\n")
            edt { c.stop(); assertTrue(c.working) }
            assertContains(Files.readString(file), "enabled=false\n") // even while shutdown is blocked
        } finally { releaseClose.countDown(); edt { c.dispose() }; idle(c) }
    }

    @Test fun liveSourceCommandsAndRestoreNeverResetOrAuthorizeTheSibling() {
        install()
        val starts = AtomicInteger(); val closes = AtomicInteger()
        val queue = LinkedBlockingQueue<(SeedControl, (SeedSample) -> Unit) -> Unit>()
        fun step(body: (SeedControl, (SeedSample) -> Unit) -> Unit) {
            val done = java.util.concurrent.CompletableFuture<Unit>()
            queue.add { control, report -> try { body(control, report); done.complete(Unit) } catch (e: Throwable) { done.completeExceptionally(e) }; Unit }
            done.get(5, TimeUnit.SECONDS)
        }
        fun center() = SeedCenter(state, {}, { true }, { _, _, active, control, report ->
            starts.incrementAndGet()
            try { while (true) { active(); queue.poll(10, TimeUnit.MILLISECONDS)?.invoke(control, report) } }
            finally { closes.incrementAndGet() }
        })
        val c = center()
        try {
            edt { c.start(game, SeedMode.RATIO, 1, 10.0, 10.0, 4) }
            step { control, report -> assertEquals(SeedDemand(both), control.demand()); report(sample(40, 12)) }
            edt { c.act(GAME, PartAction.PAUSE); assertTrue(c.partState(GAME).pending); c.act(GAME, PartAction.RESUME) }
            assertContains(Files.readString(file), "gameSource=PAUSED\n")
            step { control, _ -> assertEquals(SeedDemand(setOf(ARCHIVE)), control.demand()); control.observed(GAME, SeedIntent.HOLD) }
            edt { c.act(GAME, PartAction.RESUME) }
            step { control, report -> assertEquals(SeedDemand(both), control.demand()); control.observed(GAME, SeedIntent.RUN); report(sample(42, 14)) }
            edt { c.act(GAME, PartAction.CANCEL); assertTrue(c.partState(GAME).removed); assertNull(c.sampledUploadRate(GAME)) }
            step { control, report ->
                assertEquals(SeedDemand(setOf(ARCHIVE), setOf(GAME)), control.demand())
                report(sample(99, 20)); control.observed(GAME, SeedIntent.REMOVE)
            }
            edt { c.act(GAME, PartAction.ADD); assertEquals(42L, c.uploaded(GAME)); assertEquals(20L, c.uploaded(ARCHIVE)) }
            step { control, report -> assertEquals(SeedDemand(both), control.demand()); control.observed(GAME, SeedIntent.RUN); report(sample(9, 25)) }
            edt { c.act(GAME, PartAction.PAUSE); assertEquals(51L, c.uploaded(GAME)) } // fresh native counter after cancel/add
            step { control, _ -> control.observed(GAME, SeedIntent.HOLD) }
            edt { c.act(GAME, PartAction.PURGE); assertEquals(0L, c.uploaded(GAME)); assertEquals(0L, c.total(GAME)) }
            step { control, report ->
                assertEquals(SeedDemand(setOf(ARCHIVE), setOf(GAME)), control.demand()); report(sample(999, 31)); control.observed(GAME, SeedIntent.REMOVE)
            }
            val stopped = CountDownLatch(1); edt { c.quiesce { stopped.countDown() } }; stopped.waitFor()
            edt { assertEquals(0L, c.uploaded(GAME)); assertEquals(0L, c.total(GAME)); assertEquals(31L, c.uploaded(ARCHIVE)) }
            assertEquals(1, starts.get()); assertEquals(1, closes.get())
        } finally { edt { c.dispose() }; idle(c) }
        val next = center()
        try {
            edt { next.restore() }; step { control, report ->
                assertEquals(SeedDemand(setOf(ARCHIVE), setOf(GAME)), control.demand())
                report(sample(9999, 1)); assertEquals(SeedDemand(setOf(ARCHIVE), setOf(GAME)), control.demand())
            }
            edt { next.act(ARCHIVE, PartAction.PAUSE) }; idle(next)
            edt { next.restore(); assertFalse(next.working); assertEquals(0L, next.total(GAME)); assertEquals(32L, next.uploaded(ARCHIVE)) }
        } finally { edt { next.dispose() }; idle(next) }
        val again = center()
        try {
            edt { again.restore(); assertFalse(again.working); assertTrue(PartAction.RESUME in again.partState(ARCHIVE).actions); again.act(GAME, PartAction.ADD) }
            step { control, report -> assertEquals(SeedDemand(setOf(GAME)), control.demand()); report(sample(7)) }
            edt { again.act(GAME, PartAction.CANCEL) }; idle(again)
            edt { again.restore(); assertFalse(again.working); assertTrue(PartAction.RESUME in again.partState(ARCHIVE).actions) }
            assertEquals(3, starts.get()); assertEquals(3, closes.get()); assertTrue(Files.exists(game))
        } finally { edt { again.dispose() }; idle(again) }
        val saved = assertNotNull(readPolicy().plan); assertEquals(SeedSource.PAUSED, saved.archiveSource); assertEquals(SeedSource.CANCELED, saved.gameSource)
        assertEquals(7L, saved.stats.game.uploaded); assertEquals(32L, saved.stats.archive.uploaded)
    }

    @Test fun clearingOneTimedRecordPreservesSharedClockAndCannotExtendOrRestartThePlan() {
        install()
        val s = SeedStats(55_000_000_000L, SeedPartStats(8, 100), SeedPartStats(12, 20))
        persist(SeedPlan(game, id, SeedMode.TIMED, 1, 1.0, 1.0, stats = s, gameSource = SeedSource.PAUSED, archiveSource = SeedSource.PAUSED))
        val clock = AtomicLong(); val starts = AtomicInteger()
        val c = SeedCenter(state, {}, { true }, { _, _, _, control, report ->
            starts.incrementAndGet(); assertEquals(SeedDemand(setOf(ARCHIVE), setOf(GAME)), control.demand())
            report(sample(archiveBytes = 1)); clock.addAndGet(5_000_000_000L); report(sample(archiveBytes = 2))
        }, clock::get)
        try {
            edt {
                c.restore(); c.act(GAME, PartAction.PURGE); c.restore(); assertFalse(c.working)
                assertEquals(55L, c.elapsedSeconds); assertEquals(0L, c.total(GAME)); assertEquals(12L, c.uploaded(ARCHIVE))
                c.act(ARCHIVE, PartAction.RESUME)
            }; idle(c)
            edt {
                assertFalse(c.activePlan); assertEquals(60L, c.elapsedSeconds); assertEquals(14L, c.uploaded(ARCHIVE))
                assertFalse(PartAction.ADD in c.partState(GAME).actions); c.act(GAME, PartAction.ADD); c.restore()
            }; assertEquals(1, starts.get())
        } finally { edt { c.dispose() }; idle(c) }
    }

    @Test fun v2UpgradesOnlyExistingConsentAndUnfinishedGoals() {
        install(); val p = SeedPlan(game, id, SeedMode.RATIO, 1, 1.0, 1.0, stats = SeedStats(game = SeedPartStats(101, 100)))
        for (enabled in listOf(false, true)) {
            persist(p.copy(enabled = enabled))
            val legacy = Files.readAllLines(file).filterNot { it.startsWith("gameSource=") || it.startsWith("archiveSource=") }
                .joinToString("\n", postfix = "\n").replace("version=3", "version=2")
            Files.writeString(file, legacy)
            val migrated = assertNotNull(readPolicy().plan)
            assertEquals(if (enabled) setOf(ARCHIVE) else emptySet(), migrated.wanted()); assertEquals(p.stats, migrated.stats)
            assertContains(Files.readString(file), "version=3\n")
            if (!enabled) assertEquals(SeedSource.CANCELED, migrated.archiveSource)
        }
    }

    @Test fun legacyConsentIsRemovedButLimitAndMigrationMessageSurviveRelaunch() {
        install(); Files.createDirectories(file.parent)
        Files.writeString(file, "version=1\nuploadMiB=19\nenabled=true\nexe=$game\nreceipt=$id\nmode=RATIO\nminutes=10\nratio=1.1\nnanos=20\nuploaded=320\ntotal=100\n")
        val starts = AtomicInteger()
        repeat(2) {
            val c = SeedCenter(state, {}, { true }, { _, _, _, _, _ -> starts.incrementAndGet(); Unit })
            try {
                edt {
                    c.restore(); assertFalse(c.working || c.activePlan); assertEquals(19, c.uploadMiB); assertNull(c.mode)
                    assertEquals(0L, c.uploaded(GAME)); assertEquals(0L, c.total(ARCHIVE)); assertContains(c.status, "重新设置")
                }
            } finally { edt { c.dispose() } }
            val text = Files.readString(file); assertContains(text, "enabled=false\n"); assertFalse(text.contains(id))
        }
        assertEquals(0, starts.get())
    }

    @Test fun rejectsInvalidRatiosEvenForNonRatioModes() {
        install()
        var starts = 0
        val c = SeedCenter(state, {}, { true }, { _, _, _, _, _ -> starts++ })
        try {
            edt {
                for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, 0.0, -1.0)) {
                    c.start(game, SeedMode.ALWAYS, 1, bad, 1.0, 4); assertFalse(c.activePlan || c.working)
                    c.start(game, SeedMode.RATIO, 1, 1.0, bad, 4); assertFalse(c.activePlan || c.working)
                }
            }
        } finally { edt { c.dispose() } }
        assertEquals(0, starts); assertNull(readPolicy().plan)
    }

    @Test fun completedTamperedOrReplacedInstallNeverRuns() {
        install()
        val plan = SeedPlan(game, id, SeedMode.TIMED, 1, 1.0, 2.0, stats = SeedStats(60_000_000_000L))
        val starts = AtomicInteger()
        fun rejected() {
            val c = SeedCenter(state, {}, { true }, { _, _, _, _, _ -> starts.incrementAndGet(); Unit })
            try { edt { c.restore() }; idle(c); assertFalse(edt { c.activePlan }) } finally { edt { c.dispose() } }
            assertEquals(0, starts.get())
        }
        persist(plan); rejected() // already complete on disk, including a checkpoint immediately before exit
        persist(plan.copy(stats = SeedStats())); receipt(UUID.randomUUID().toString()); rejected()
        receipt(id); rejected() // receipt mismatch disarmed the old authorization
        persist(plan.copy(stats = SeedStats()))
        Files.writeString(file, "enabled=true\n", java.nio.file.StandardOpenOption.APPEND)
        rejected() // malformed/duplicate fields cannot turn into consent
    }
}
