// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

class LaunchFlowTest {
    private class Queue : BackgroundTasks {
        val events = mutableListOf<() -> Unit>()
        override fun <T> background(work: () -> T, done: (Result<T>) -> Unit) {
            events.add { done(runCatching(work)) }
        }
        fun next(index: Int = 0) = events.removeAt(index).invoke()
    }

    private val target = Path.of("test-launch")
    private val files = LaunchFiles(null, null)
    private val releases = LarpAdapter.variants.map { variant ->
        Release("v1.3.1", false, LarpAdapter.asset("v1.3.1", variant), EngineBuild(LarpAdapter, variant))
    }
    private val priority = DownloadPriority.GITHUB

    @Test fun staleReleaseAndLocalScansCannotOverwriteNewerDataEvenAfterSwitchingBack() {
        val q = Queue()
        var notify = 0
        var probes = 0
        val controller = EngineController(LarpAdapter, q, {}, { notify++ },
            probe = { probes++; LarpGpu("AMD", "Radeon") },
            history = { adapter, _ -> if (adapter == LarpAdapter) releases.map { it.copy() } else emptyList() },
            installed = { emptyList() })
        controller.discover(priority)
        controller.scan()
        controller.switchTo(VodkaAdapter)
        controller.discover(priority)
        controller.switchTo(LarpAdapter)
        controller.scan()
        controller.discover(priority)
        q.next(5)
        controller.select(controller.versions.last())
        q.next(4)
        assertFalse(controller.scanning)
        val chosen = controller.release
        assertSame(controller.versions.last(), chosen)
        repeat(3) { q.next(1) }
        assertSame(chosen, controller.release)
        assertEquals(2, notify)
        q.next()
        assertSame(chosen, controller.release)
        controller.discover(priority)
        q.next()
        assertEquals(1, probes)
        assertEquals(chosen, controller.release)
        assertNotSame(chosen, controller.release)
    }

    @Test fun failedLookupStillOffersMatchingLocalWhileVodkaNeverStartsAProbe() {
        val q = Queue()
        val local = LocalEngine(target.resolve("bin/larp.exe"), requireNotNull(releases[1].build), target, "v1.3.1")
        val c = EngineController(VodkaAdapter, q, {}, {}, { LarpGpu("AMD", "Radeon") },
            { _, _ -> throw java.io.IOException("offline") }, { listOf(local) })
        c.discover(priority)
        assertEquals(1, q.events.size)
        q.next()
        assertNull(c.larpSelection.gpu)
        c.switchTo(LarpAdapter)
        c.discover(priority)
        c.scan()
        q.next(2)
        assertTrue(c.matching)
        q.next()
        q.next()
        assertTrue(c.releaseLookupFailed)
        assertFalse(c.matching)
        assertSame(local, c.preferredLocal())
    }

    @Test fun wakeupsAreCoalescedAndAnOldClickCannotAdvanceAnotherLaunch() {
        val queue = Queue()
        var advances = 0
        val flow = LaunchCoordinator({ queue.events.add(it) }, { advances++ }, { fail() })
        val old = flow.begin(target, files, false)
        flow.wake()
        assertTrue(queue.events.isEmpty())
        old.move(LaunchStage.MATCH_ENGINE)
        repeat(4) { flow.wake() }
        assertEquals(1, queue.events.size)
        flow.clear()
        val active = flow.begin(target, files, true)
        active.move(LaunchStage.WAIT_FILES)
        flow.wake()
        queue.next()
        assertEquals(0, advances)
        queue.next()
        assertEquals(1, advances)
    }

    private fun row(kind: DownloadKind, phase: DownloadPhase) =
        DownloadRow(kind, "title", "target", phase, emptyList(), "", true)

    @Test fun nestedDialogEventsDoNotTriggerASecondPrompt() {
        val queue = Queue()
        val flow = LaunchCoordinator({ queue.events.add(it) }, { fail() }, { fail() })
        val p = flow.begin(target, files, false)
        p.move(LaunchStage.CONFIRM)
        flow.onTransfers(listOf(row(DownloadKind.GAME, DownloadPhase.DONE))) { fail() }
        flow.wake()
        assertTrue(queue.events.isEmpty())
        p.move(LaunchStage.WAIT_FILES)
        flow.wake()
        assertEquals(1, queue.events.size)
        flow.clear()
        queue.next()
    }

    @Test fun runtimeCompletionRechecksOnceAndFailureStopsWithoutRequeue() {
        val queue = Queue()
        var checks = 0
        var stops = 0
        val flow = LaunchCoordinator({ queue.events.add(it) }, { fail() }, { checks++ })
        val p = flow.begin(target, files, false)
        p.move(LaunchStage.INSTALL_RUNTIME)
        fun update(phase: DownloadPhase) = flow.onTransfers(listOf(row(DownloadKind.RUNTIME, phase))) { stops++ }
        update(DownloadPhase.RUNNING)
        update(DownloadPhase.FINALIZING)
        flow.wake()
        assertTrue(queue.events.isEmpty())
        repeat(3) { update(DownloadPhase.DONE) }
        queue.next()
        assertEquals(1, checks)
        p.move(LaunchStage.INSTALL_RUNTIME)
        update(DownloadPhase.FAILED)
        update(DownloadPhase.DONE)
        assertNull(flow.current)
        assertEquals(1, stops)
        assertTrue(queue.events.isEmpty())
    }

    @Test fun retryBudgetIsScopedToTheCurrentStartClick() {
        var requests = 0
        for (started in listOf(true, false)) {
            val p = LaunchAttempt(target, files, started)
            repeat(3) { p.requestReleaseOnce { requests++ } }
            assertEquals(if (started) 0 else 1, requests)
        }
    }

    @Test fun staleChoiceIsIgnoredButClickingTheSuggestedReleasePinsIt() {
        val q = Queue()
        var feed = releases
        val c = EngineController(LarpAdapter, q, {}, {}, { LarpGpu("AMD", "Radeon") }, { _, _ -> feed })
        c.discover(priority)
        repeat(2) { q.next() }
        val picked = assertNotNull(c.release)
        assertFalse(c.select(picked))
        val newer = picked.copy(tag = "v1.4.0", name = LarpAdapter.asset("v1.4.0", "AMD"))
        feed = listOf(newer) + releases.map { it.copy() }
        c.discover(priority)
        q.next()
        assertEquals(picked, c.release)
        assertFalse(c.select(releases.first()))
        assertEquals(picked, c.release)
        assertTrue(c.select(newer))
        assertEquals(newer, c.release)
    }

    @Test fun combinedPromptOnlyListsTheGameForDownload(@TempDir dir: Path) {
        val c = EngineController(LarpAdapter, Queue(), {}, {})
        val transfers = DownloadController(DownloadCenter({}), c, Library(Files.createFile(dir.resolve("app.properties"))))
        val local = fakeLarp(dir.resolve("Larp"))
        val both = setOf(DownloadKind.ENGINE, DownloadKind.GAME)
        val request = LaunchRequest(dir, setOf(DownloadKind.GAME), both, LarpAdapter, local, null, null, priority, 4)
        assertTrue(request.offerSelectionOnly)
        val text = request.message(transfers)
        assertContains(text, "选用本地转译器")
        assertContains(text, local.exe.toString())
        assertContains(text, "需要下载游戏文件与主程序")
        assertContains(text, "BitTorrent")
        assertFalse("需要下载转译器" in text)
        val installed = request.copy(requested = emptySet(), missing = setOf(DownloadKind.ENGINE))
        assertTrue(installed.localOnly)
        assertFalse(installed.offerSelectionOnly)
        assertFalse("BitTorrent" in installed.message(transfers))
    }
}
