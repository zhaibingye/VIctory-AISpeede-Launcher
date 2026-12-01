package launcher

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/** Offline integrity checks only. The real binaries, when present in a maintainer's verified cache,
 * are copied as data; these tests do not spawn qBittorrent or touch a user's profile. */
class QbitRuntimeTest {
    @TempDir lateinit var root: Path

    @Test fun crtPinsAgreeWithThePublicPackageAndCiPinsAreIndependent() {
        val ci = javaClass.getResourceAsStream("/ee-ci-runtime.sha256")!!.bufferedReader().readLines()
        assertEquals(23, ci.size)
        assertTrue("${QbitRuntime.CI_EXE}  qbittorrent.exe" in ci)
        val crt = Files.readAllLines(Path.of("scripts/public/msvc-redist.sha256"))
            .associate { it.substringAfter("  ") to it.substringBefore("  ") }
        assertEquals(crt, QbitRuntime.crt)
        assertTrue(ci.none { it.substringAfter("  ") in crt })
    }

    @Test fun untrustedExecutablesAndCancelledHashChecksCannotLeaveLocks() {
        val exe = Files.writeString(root.resolve("qbittorrent.exe"), "synthetic")
        assertFails { QbitRuntime.open(exe) {} }
        val cancel = IllegalStateException("cancelled")
        assertEquals(cancel, assertFails { QbitRuntime.open(exe) { throw cancel } })
        Files.delete(exe)
    }

    private fun copy(src: Path, dest: Path) {
        Files.walk(src).use { paths ->
            paths.forEach { p ->
                val target = dest.resolve(src.relativize(p))
                if (Files.isDirectory(p)) Files.createDirectories(target) else Files.copy(p, target)
            }
        }
    }

    @Test fun ciAcceptsOnlyTheCompleteAppAndLocksEveryFileIncludingPluginsAndCrt() {
        val src = Path.of(".build-tools/ee-ci/runtime")
        val vc = Path.of(".build-tools/ee-ci/vs-crt-cache/CRT")
        assumeTrue(Files.isRegularFile(src.resolve("qbittorrent.exe")) && Files.isDirectory(vc), "No verified local CI/CRT fixture")
        copy(src, root); for (name in QbitRuntime.crt.keys) Files.copy(vc.resolve(name), root.resolve(name))
        val exe = root.resolve("qbittorrent.exe")
        QbitRuntime.open(exe) {}.use {
            Files.walk(root).use { paths -> paths.filter(Files::isRegularFile).forEach { path ->
                assertFails { Files.newOutputStream(path, WRITE).close() }
                assertFails { Files.delete(path) }
            } }
        }
        QbitRuntime.open(exe) {}.use { lease ->
            val late = Files.writeString(root.resolve("plugins/platforms/late.dll"), "unexpected")
            assertFails { lease.confirmBeforeStart() }; Files.delete(late)
            lease.confirmBeforeStart()
        }
        Files.newOutputStream(root.resolve("plugins/platforms/qwindows.dll"), WRITE).use {
            assertFails { QbitRuntime.open(exe) {}.close() } // pre-existing writer prevents even starting verification
        }
        for (extra in listOf("qt6.conf", "version.dll", "qbittorrent.exe.local", "plugins/platforms/x", "platforms", "profile")) {
            val unknown = root.resolve(extra)
            if ('.' in extra) Files.writeString(unknown, "untrusted") else Files.createDirectory(unknown)
            assertFails { QbitRuntime.open(exe) {}.close() }; Files.delete(unknown)
        }
        for (name in listOf("qt.conf", "Qt6Core.dll", "plugins/platforms/qwindows.dll", "msvcp140.dll")) {
            val file = root.resolve(name); val data = Files.readAllBytes(file); Files.delete(file)
            assertFails { QbitRuntime.open(exe) {}.close() }
            Files.write(file, byteArrayOf(0))
            assertFails { QbitRuntime.open(exe) {}.close() }; Files.write(file, data)
        }
        QbitRuntime.open(exe) {}.close()

        // Same legitimate plugin bytes behind a directory junction are not an app-local runtime.
        val plugins = root.resolve("plugins"); val moved = Files.move(plugins, root.resolve("saved"))
        val cmd = Path.of(System.getenv("SystemRoot"), "System32", "cmd.exe").toString()
        val link = ProcessBuilder(cmd, "/d", "/c", "mklink", "/J", plugins.toString(), moved.toString()).start()
        check(link.waitFor() == 0)
        try { assertFails { QbitRuntime.open(exe) {}.close() } } finally { Files.delete(plugins) }
    }

    @Test fun staticReleaseStillAcceptsItsShippedQtConfigAndTranslationsButNotDynamicPlugins() {
        val src = Path.of("build/qbittorrent")
        assumeTrue(Files.isRegularFile(src.resolve("qbittorrent.exe")), "No verified static release cache")
        copy(src, root)
        val exe = root.resolve("qbittorrent.exe")
        QbitRuntime.open(exe) {}.close()
        val qt = root.resolve("qt.conf"); val original = Files.readAllBytes(qt)
        Files.writeString(qt, "[Paths]\nPlugins=C:/unexpected\n")
        assertFails { QbitRuntime.open(exe) {}.close() }; Files.write(qt, original)
        Files.createDirectory(root.resolve("plugins"))
        assertFails { QbitRuntime.open(exe) {}.close() }
    }
}
