// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import launcher.DownloadKind.ENGINE
import launcher.DownloadKind.GAME

/** Local, scripted snapshots only. No executable, GPU probe, downloads, or native process. */
class LaunchPreparationTest {
    private val engine = Path.of("translator", launcher.ENGINE)
    private val game = Path.of("game", launcher.GAME)
    private val neither = LaunchFiles(null, null)
    private val gameOnly = LaunchFiles(null, game)
    private val engineOnly = LaunchFiles(engine, null)
    private val ready = LaunchFiles(engine, game)
    private fun row(kind: DownloadKind, phase: DownloadPhase) =
        DownloadRow(kind, kind.name, "test", phase, emptyList(), "", managed = true)

    @Test fun onlyTheSystem32DllPassesTheWindowsRuntimeCheck() {
        val root = Files.createTempDirectory("模拟 Windows-")
        try {
            Files.createFile(root.resolve("D3D12Core.dll"))
            val dll = Files.createDirectory(root.resolve("System32")).resolve("D3D12Core.dll")
            val missing = SystemD3D12.check(root)
            assertFalse(missing.present)
            assertEquals(dll, missing.dll)
            val message = assertNotNull(missing.issue)
            assertTrue(message.contains("系统需要升级"))
            assertTrue(message.contains("高于 Windows 10 1909"))

            Files.createDirectory(dll)
            assertFalse(SystemD3D12.check(root).present)
            Files.delete(dll)
            Files.createFile(dll) // contents are never read or loaded
            assertTrue(SystemD3D12.check(root).present)
            assertNull(SystemD3D12.check(root).issue)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun missingWindowsDirectoryDoesNotCheckTheWorkingDirectory() {
        assertFalse(SystemD3D12.check(null).present)
        assertFalse(SystemD3D12.check(Path.of("relative")).present)
    }

    @Test fun shaderScanIsAnExplicitAlternativeToDirectPlay() {
        val directory = Path.of("游戏目录 & 空格").toAbsolutePath().normalize()
        val exe = directory.resolve(launcher.GAME)
        assertNull(LaunchMode.DIRECT.shaderArguments(exe))
        assertEquals(listOf("shaders", directory.toString()), LaunchMode.PRECOMPILE.shaderArguments(exe))
        val atDriveRoot = directory.root.resolve(launcher.GAME)
        assertNull(LaunchMode.DIRECT.shaderArguments(atDriveRoot))
        assertFailsWith<IllegalArgumentException> { LaunchMode.PRECOMPILE.shaderArguments(atDriveRoot) }
    }

    @Test fun onlyQueuesMissingResources() {
        assertEquals(LaunchFileStep.Ready, LaunchFilePlan(ready).next(ready, emptyList()))
        assertEquals(LaunchFileStep.Pending(setOf(ENGINE)), LaunchFilePlan(gameOnly).next(gameOnly, emptyList()))
        assertEquals(LaunchFileStep.Pending(setOf(GAME)), LaunchFilePlan(engineOnly).next(engineOnly, emptyList()))
        assertEquals(LaunchFileStep.Pending(setOf(ENGINE, GAME)), LaunchFilePlan(neither).next(neither, emptyList()))
    }

    @Test fun waitsForExistingAndOwnJobsAndRequiresPublishedPaths() {
        val plan = LaunchFilePlan(neither)
        val downloading = row(GAME, DownloadPhase.RUNNING)
        assertEquals(LaunchFileStep.Pending(setOf(ENGINE)), plan.next(neither, listOf(downloading)))
        plan.watch(ENGINE)
        assertEquals(LaunchFileStep.Pending(emptySet()), plan.next(neither,
            listOf(downloading, row(ENGINE, DownloadPhase.FINALIZING))))
        assertEquals(LaunchFileStep.Pending(emptySet()), plan.next(engineOnly,
            listOf(downloading, row(ENGINE, DownloadPhase.DONE))))
        assertEquals(LaunchFileStep.Ready, plan.next(ready,
            listOf(row(GAME, DownloadPhase.DONE), row(ENGINE, DownloadPhase.DONE))))
    }

    @Test fun completedSinglePartCanRequestTheOtherButNeverRetriesAnUnappliedExe() {
        val plan = LaunchFilePlan(engineOnly)
        plan.watch(GAME)
        val archiveOnly = row(GAME, DownloadPhase.DONE).copy(
            parts = mapOf(SeedPart.GAME to PartState("未选择", emptySet(), omitted = true)),
            completion = DownloadCompletion(Path.of(SeedInstall.ZIP)))
        assertEquals(LaunchFileStep.Pending(setOf(GAME)), plan.next(engineOnly, listOf(archiveOnly)))
        val unapplied = archiveOnly.copy(completion = DownloadCompletion(game))
        assertIs<LaunchFileStep.Blocked>(plan.next(engineOnly, listOf(unapplied)))
    }

    @Test fun pausedFailedCancelledOrUnappliedInstallDoesNotSpawnAnotherJob() {
        for (phase in listOf(DownloadPhase.PAUSING, DownloadPhase.PAUSED, DownloadPhase.FAILED, DownloadPhase.CANCELLING)) {
            assertIs<LaunchFileStep.Blocked>(LaunchFilePlan(gameOnly).next(gameOnly, listOf(row(ENGINE, phase))))
        }
        val plan = LaunchFilePlan(gameOnly)
        assertEquals(LaunchFileStep.Pending(emptySet()), plan.next(gameOnly, listOf(row(ENGINE, DownloadPhase.RUNNING))))
        assertIs<LaunchFileStep.Blocked>(plan.next(gameOnly, emptyList()))
        assertIs<LaunchFileStep.Blocked>(plan.next(gameOnly, listOf(row(ENGINE, DownloadPhase.DONE))))
    }

    @Test fun losingOrReplacingAPreviouslyUsablePathRequiresNewApproval() {
        assertIs<LaunchFileStep.Blocked>(LaunchFilePlan(ready).next(gameOnly, emptyList()))
        assertIs<LaunchFileStep.Blocked>(LaunchFilePlan(gameOnly).next(ready.copy(game = Path.of("other", launcher.GAME)), emptyList()))
    }

}
