// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ssl.HttpsURLConnection
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

/** Only inert ZIPs and synthetic TLS responses; no network, executables, or launcher processes. */
class LauncherUpdateTest {
    @TempDir lateinit var root: Path
    private val current = LauncherVersion(1, 9, 0)
    private val latest = LauncherVersion(1, 10, 0)
    private val exePath = "VIctoryLauncher/$LAUNCHER_EXE"
    private val state get() = root.resolve("state")
    private val parent get() = root.resolve("portable")
    private val settings = "# settings\nconsole=series-x\n".toByteArray()
    private val noMeter get() = TransferControl({})

    private class Reply(uri: URI, val status: Int, val bytes: ByteArray) : HttpsURLConnection(uri.toURL()) {
        override fun getResponseCode() = status
        override fun getInputStream() = ByteArrayInputStream(bytes)
        override fun getContentLengthLong() = bytes.size.toLong()
        override fun getHeaderField(name: String) = if (name == "ETag") "\"test-v1\"" else null
        override fun disconnect() {}
        override fun connect() = error("network forbidden")
        override fun usingProxy() = false
        override fun getCipherSuite() = "synthetic"
        override fun getLocalCertificates() = null
        override fun getServerCertificates() = null
    }
    private fun zip(files: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { result ->
        ZipOutputStream(result).use { out ->
            for ((entry, data) in files) { out.putNextEntry(ZipEntry(entry)); out.write(data); out.closeEntry() }
        }
    }.toByteArray()
    private fun image(version: LauncherVersion = latest, extra: String? = null) = zip(buildMap {
        for (entry in listOf(LAUNCHER_EXE, "app/VIctoryLauncher.cfg", "runtime/lib/modules", "runtime/bin/server/jvm.dll",
            "tools/gpu-probe.exe", "tools/launch-game.exe", "tools/private-qbit.dll", "tools/qbittorrent.exe")) {
            put("VIctoryLauncher/$entry", "inert $entry".toByteArray())
        }
        put("VIctoryLauncher/app/launcher.jar", zip(mapOf(LAUNCHER_VERSION_RESOURCE to "$version\n".toByteArray())))
        extra?.let { put(it, "foreign".toByteArray()) }
    })
    private fun meta(version: LauncherVersion, hash: String?, prerelease: Boolean = false, includeFull: Boolean = true): ByteArray {
        val base = "VIctoryLauncher-v$version-windows-x64"
        val source = """{"name":"$base-launcher-source.zip","state":"uploaded","digest":"sha256:${"1".repeat(64)}"}"""
        val full = if (includeFull) """,{"name":"$base.zip","state":"uploaded","digest":${hash?.let { "\"sha256:$it\"" } ?: "null"}}""" else ""
        return """{"tag_name":"v$version","draft":false,"prerelease":$prerelease,"assets":[$source$full]}""".toByteArray()
    }
    private fun discover(bytes: ByteArray, installed: LauncherVersion = current): LauncherUpdateStatus = LauncherUpdates.check(parent, installed) { uri ->
        assertEquals("api.github.com", uri.host)
        assertEquals("/repos/zhaibingye/VIctory-AISpeede-Launcher/releases/latest", uri.path)
        Reply(uri, 200, bytes)
    }
    private fun transfer(bytes: ByteArray, open: (URI) -> HttpsURLConnection): ManagedTransfer {
        val candidate = assertIs<LauncherUpdateStatus.Available>(discover(meta(latest, releaseHash(bytes)))).candidate
        return LauncherUpdateImage(candidate, settings).transfer(parent, state, open)
    }

    @Test fun numericOrderAndOnlyNewerStablePortableAssetCanAuthorizeUpdate() {
        assertTrue(latest > current)
        assertNotNull(LauncherVersion.parse(LauncherUpdates.current.toString()))
        for (version in listOf("01.0.0", "1.0", "1.0.0-beta", "1.0.0+local")) assertNull(LauncherVersion.parse(version))
        assertEquals(LauncherUpdateStatus.NoUpdate(current, current), discover(meta(current, null)))
        assertIs<LauncherUpdateStatus.NoUpdate>(discover(meta(LauncherVersion(1, 8, 99), null)))
        val digest = "ab".repeat(32)
        val update = assertIs<LauncherUpdateStatus.Available>(discover(meta(latest, digest))).candidate
        assertEquals(digest, update.digest)
        assertTrue(update.url.endsWith("/v1.10.0/VIctoryLauncher-v1.10.0-windows-x64.zip"))
        assertFailsWith<IOException> { discover(meta(latest, null)) }
        assertFailsWith<IOException> { discover(meta(latest, digest, prerelease = true)) }
        assertFailsWith<IOException> { discover(meta(latest, digest, includeFull = false)) }
    }

    @Test fun officialSuccessDoesNotUseMirrorOrOverwriteRunningPortableCopy() {
        val old = Files.createDirectories(parent.resolve("VIctoryLauncher"))
        Files.writeString(old.resolve(LAUNCHER_EXE), "old executable")
        Files.writeString(old.resolve("launcher.properties"), "old settings")
        // Pinned real packages include long nested notice names. Model a staging path just below
        // the JDK's Win32 extended-path threshold (before it appends the NTFS stream name).
        val prefix = "VIctoryLauncher/third-party-notices/"
        val staging = parent.resolve("${ReleaseWorkspaceKind.LAUNCHER.prefix}00000000-0000-0000-0000-000000000000/payload/app")
        val notice = prefix + "n".repeat((245 - staging.toString().length - 1 - prefix.length - 4).coerceAtLeast(1)) + ".txt"
        val bytes = image(extra = notice); val attempts = mutableListOf<String>()
        val job = transfer(bytes) { uri -> attempts += uri.host; Reply(uri, 200, bytes) }
        val result = job.run(noMeter) {}
        assertEquals(parent.resolve("VIctoryLauncher-v1.10.0/$LAUNCHER_EXE"), result)
        assertEquals(listOf("github.com"), attempts)
        assertEquals("old executable", Files.readString(old.resolve(LAUNCHER_EXE)))
        assertEquals("old settings", Files.readString(old.resolve("launcher.properties")))
        assertContentEquals(settings, Files.readAllBytes(result.parent.resolve("launcher.properties")))
        assertTrue(Files.exists(result.parent.resolve("runtime/lib/modules")))
        assertEquals("foreign", Files.readString(result.parent.resolve(notice.substringAfter('/'))))
        assertFailsWith<IOException> { job.run(noMeter) {} }
        job.cancel(true) {}
        assertTrue(Files.exists(result))
        assertEquals(listOf("github.com"), attempts)
        // Rechecking after reopening the old launcher must not advertise another installation.
        assertEquals(LauncherUpdateStatus.DestinationOccupied(result.parent), discover(meta(latest, releaseHash(bytes))))
    }

    @Test fun conflictingTargetIsNotAdoptedOrOffered() {
        Files.createDirectories(parent)
        val target = Files.writeString(parent.resolve("VIctoryLauncher-v1.10.0"), "user file, not an install")
        assertEquals(LauncherUpdateStatus.DestinationOccupied(target), discover(meta(latest, "12".repeat(32))))
        assertEquals("user file, not an install", Files.readString(target))
    }

    @Test fun hashMismatchUsesMirrorOnceAndChecksSameOfficialDigest() {
        val bytes = image(); val attempts = mutableListOf<String>()
        val job = transfer(bytes) { uri ->
            attempts += uri.host
            Reply(uri, 200, if (uri.host == "github.com") byteArrayOf(42) else bytes)
        }
        assertTrue(Files.isRegularFile(job.run(noMeter) {}))
        assertEquals(listOf("github.com", "gh-proxy.com"), attempts)
    }

    @Test fun bothSourcesFailOnceAndPublishNothing() {
        val attempts = mutableListOf<String>()
        val job = transfer(image()) { uri -> attempts += uri.host; Reply(uri, if (uri.host == "github.com") 503 else 200, byteArrayOf(42)) }
        val control = noMeter
        val e = assertFailsWith<IOException> { job.run(control) {} }
        assertEquals(listOf("github.com", "gh-proxy.com"), attempts)
        assertContains(e.message.orEmpty(), "各尝试一次")
        assertContains(e.message.orEmpty(), "503")
        assertContains(e.message.orEmpty(), "SHA-256")
        assertFalse(control.committed)
        assertTrue(Files.notExists(parent.resolve("VIctoryLauncher-v1.10.0")))
        job.cancel(true) {}
    }

    @Test fun trustedDigestAloneDoesNotPublishTheWrongOrUserConfiguredImage() {
        for (bytes in listOf(image(version = current), image(extra = "VIctoryLauncher/launcher.properties"),
            image(extra = "outside.txt"), zip(mapOf(exePath to byteArrayOf(17))))) {
            val job = transfer(bytes) { uri ->
                assertEquals("github.com", uri.host) // extraction failure isn't retried over the network
                Reply(uri, 200, bytes)
            }
            val control = noMeter
            assertFailsWith<IOException> { job.run(control) {} }
            assertFalse(control.committed)
            assertTrue(Files.notExists(parent.resolve("VIctoryLauncher-v1.10.0")))
            job.cancel(true) {}
        }
    }
}
