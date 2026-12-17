// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.awt.EventQueue
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

class UnpackTest {
    @TempDir lateinit var root: Path
    private fun file(name: String) = Files.writeString(root.resolve(name), "test")

    @Test fun anyVolumeFindsOrderedSetAndReportsGaps() {
        val last = file("游戏包.7z.003")
        val first = file("游戏包.7z.001")
        assertContains(assertFails { archiveSet(last) }.message!!, "游戏包.7z.002")
        val middle = file("游戏包.7z.002")
        file("游戏包.7z.004.tmp")
        val a = archiveSet(middle)
        assertEquals("7z.001", a.format)
        assertEquals(listOf(first, middle, last), a.parts)
        assertEquals(root.resolve("游戏包"), a.destination(root))
        Files.createDirectory(root.resolve("游戏包"))
        assertEquals(root.resolve("游戏包 (1)"), a.destination(root))
    }
    @Test fun conventionalAndNumberedSetsHaveDifferentEntryPoints() {
        val zip = file("foo.zip")
        val z1 = file("foo.z01")
        val z2 = file("foo.z02")
        assertEquals(listOf(zip, z1, z2), archiveSet(z2).parts)
        val binary = file("foo.zip.001")
        assertEquals(listOf(binary), archiveSet(binary).parts)
        val r1 = file("资料.part01.rar")
        val r2 = file("资料.part02.rar")
        assertEquals(listOf(r1, r2), archiveSet(r2).parts)
        val old = file("bar.rar")
        val more = file("bar.r00")
        assertEquals(listOf(old, more), archiveSet(more).parts)
    }
    @Test fun refuseAmbiguityInstallerAndIncompleteDownloads() {
        val f = file("a.part1.rar")
        file("a.part01.rar")
        assertFails { archiveSet(f) }
        assertFails { archiveSet(file("setup.exe")) }
        assertFails { archiveSet(file("a.r00")) }
        val managed = Files.createDirectory(root.resolve(".victory-download-sample"))
        assertFails { archiveSet(Files.createFile(managed.resolve("input.zip"))) }
    }
    @Test fun statusPreservesLargeSizesAndChinesePaths() {
        val p = UnpackProgress.parse("ready\t80000000000\t120000000000\t90000000000\t45000000000\t0\t0\t60000000000\t2031\t游戏 1")
        assertTrue(p.required(true) < p.free && p.required(false) > p.free)
        assertEquals("游戏 1",p.detail)
        assertFalse(p.complete)
        assertFails { UnpackProgress.parse("done\t-1") }
    }
    @Test fun interruptedTaskRequiresConfirmationAndDoesNotRunOnStartup() {
        val job = root.resolve("unpack")
        val app = LauncherState(Library(file("test.properties")), HostDialogs()) {}
        val source = file("data.zip")
        LocalFiles.save(job.resolve("selection"), "zip\ndata\n${root.resolve("out")}\nextreme\n$source")
        LocalFiles.save(job.resolve("status"), "running\t1024\t2048\t100\t200\t500\t10\t10000\t99999999\t文件")
        LocalFiles.save(job.resolve("checkpoint"),"id 1 hash 0")
        val tool = UnpackController(app,job)
        tool.restore()
        assertTrue(tool.resumable && !tool.active && tool.fast)
        LocalFiles.save(job.resolve("checkpoint"),"id 1 hash 1")
        tool.restore()
        assertEquals("lost", tool.progress?.phase)
        assertEquals("test", Files.readString(source))
        assertFalse(Files.exists(root.resolve("out")))
    }
    @Test fun scanWithNativeWorkerDoesNotExtractOrDeleteWithoutConsent() {
        val worker = Path.of("build/native/unpack.exe").toAbsolutePath()
        if (!Files.isRegularFile(worker)) return // Source-only builds run test-unpack.py after compiling helpers.
        val source = root.resolve("游戏 测试.zip")
        ZipOutputStream(Files.newOutputStream(source)).use {
            it.putNextEntry(ZipEntry("资料/ok.txt")); it.write(ByteArray(20480) { 8 }); it.closeEntry()
        }
        val original = Files.readAllBytes(source)
        val app = LauncherState(Library(file("test.properties")), HostDialogs()) {}
        val job = root.resolve("task")
        val tool = UnpackController(app,job,worker)
        try {
            EventQueue.invokeAndWait { tool.choose(source) }
            val until = System.nanoTime()+10_000_000_000L
            while (tool.busy && System.nanoTime()<until) Thread.sleep(80)
            assertEquals("ready", tool.progress?.phase, "${tool.message} ${tool.progress}")
            assertEquals(20480L, tool.progress?.total)
            EventQueue.invokeAndWait { tool.clear() }
            assertNull(tool.archive,tool.message)
            assertContentEquals(original, Files.readAllBytes(source))
            assertFalse(Files.exists(root.resolve("游戏 测试")))
        } finally { EventQueue.invokeAndWait { tool.dispose() } }
    }
}
