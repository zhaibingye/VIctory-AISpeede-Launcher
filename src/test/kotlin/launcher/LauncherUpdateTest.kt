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
    private val noMeter get() = TransferControl({})

    private class Reply(uri: URI, val status: Int, val bytes: ByteArray) : HttpsURLConnection(uri.toURL()) {
        override fun getResponseCode() = status
        override fun getInputStream() = ByteArrayInputStream(bytes)
        override fun getOutputStream() = ByteArrayOutputStream()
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
            "tools/gpu-probe.exe", "tools/larp-profile.exe", "tools/launch-game.exe", "tools/private-qbit.dll", "tools/qbittorrent.exe")) {
            put("VIctoryLauncher/$entry", "inert $entry".toByteArray())
        }
        put("VIctoryLauncher/app/launcher.jar", zip(mapOf(LAUNCHER_VERSION_RESOURCE to "$version\n".toByteArray())))
        extra?.let { put(it, "foreign".toByteArray()) }
    })
    private fun meta(version: LauncherVersion, hash: String?, prerelease: Boolean = false, includeFull: Boolean = true,
                     sumsDigest: String? = null): ByteArray {
        val base = "VIctoryLauncher-v$version-windows-x64"
        val source = """{"name":"$base-launcher-source.zip","state":"uploaded","digest":"sha256:${"1".repeat(64)}"}"""
        val full = if (includeFull) """,{"name":"$base.zip","state":"uploaded","digest":${hash?.let { "\"sha256:$it\"" } ?: "null"}}""" else ""
        val sums = sumsDigest?.let { """,{"name":"SHA256SUMS.txt","state":"uploaded","digest":"sha256:$it"}""" }.orEmpty()
        return """{"tag_name":"v$version","draft":false,"prerelease":$prerelease,"assets":[$source$full$sums]}""".toByteArray()
    }

    private fun discover(bytes: ByteArray, installed: LauncherVersion = current): LauncherUpdateStatus = LauncherUpdates.check(parent, installed) { uri ->
        if (uri.path.endsWith("/repos/zhaibingye/VIctory-AISpeede-Launcher/releases/latest")) Reply(uri, 200, bytes)
        else Reply(uri, 404, byteArrayOf())
    }
    private fun transfer(open: (URI) -> HttpsURLConnection): ManagedTransfer {
        val candidate = assertIs<LauncherUpdateStatus.Available>(discover(meta(latest, null))).candidate
        return LauncherUpdateImage(candidate).transfer(parent, state, DownloadPriority.GITHUB, open)
    }

    @Test fun numericOrderAndOnlyNewerStablePortableAssetCanAuthorizeUpdate() {
        assertTrue(latest > current)
        assertNotNull(LauncherVersion.parse(LauncherUpdates.current.toString()))
        for (version in listOf("01.0.0", "1.0", "1.0.0-beta", "1.0.0+local")) assertNull(LauncherVersion.parse(version))
        assertEquals(LauncherUpdateStatus.NoUpdate(current, current), discover(meta(current, null)))
        assertIs<LauncherUpdateStatus.NoUpdate>(discover(meta(LauncherVersion(1, 8, 99), null)))
        val digest = "ab".repeat(32)
        val update = assertIs<LauncherUpdateStatus.Available>(discover(meta(latest, digest))).candidate
        assertTrue(update.url.endsWith("/v1.10.0/VIctoryLauncher-v1.10.0-windows-x64.zip"))
        assertIs<LauncherUpdateStatus.Available>(discover(meta(latest, null)))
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
        val job = transfer { uri -> attempts += uri.host; Reply(uri, 200, bytes) }
        val result = job.run(noMeter) {}
        assertEquals(parent, result.parent.parent)
        assertTrue(result.parent.fileName.toString().startsWith(".vlu-"))
        assertEquals(LAUNCHER_EXE, result.fileName.toString())
        assertEquals(listOf("github.com"), attempts)
        assertEquals("old executable", Files.readString(old.resolve(LAUNCHER_EXE)))
        assertEquals("old settings", Files.readString(old.resolve("launcher.properties")))
        assertFalse(Files.exists(result.parent.resolve("launcher.properties")))
        assertTrue(Files.exists(result.parent.resolve("runtime/lib/modules")))
        assertEquals("foreign", Files.readString(result.parent.resolve(notice.substringAfter('/'))))
        assertFailsWith<IOException> { job.run(noMeter) {} }
        job.cancel(true) {}
        assertTrue(Files.exists(result))
        assertEquals(listOf("github.com"), attempts)
        assertEquals(parent, assertIs<LauncherUpdateStatus.Available>(discover(meta(latest, null))).target)
    }

    @Test fun unrelatedVersionDirectoryNeverControlsInPlaceUpdates() {
        Files.createDirectories(parent)
        val target = Files.writeString(parent.resolve("VIctoryLauncher-v1.10.0"), "user file, not an install")
        assertEquals(parent, assertIs<LauncherUpdateStatus.Available>(discover(meta(latest, "12".repeat(32)))).target)
        assertEquals("user file, not an install", Files.readString(target))
    }

    // Exercise the real Windows helper against inert files, without the process handoff or restart.
    private fun replace(stage: Path, hash: String): Int {
        val shell = Path.of(System.getenv("SystemRoot")).resolve("System32/WindowsPowerShell/v1.0/powershell.exe")
        val helper = LauncherReplacement.command(shell, stage, hash, state, 0)
        val args = helper.command()
        args[args.lastIndex] = args.last().substringBefore("# Process handoff") + "\nReplace-Launcher"
        val process = helper.redirectErrorStream(true).start()
        process.inputStream.use { it.transferTo(java.io.OutputStream.nullOutputStream()) }
        return process.waitFor()
    }

    @Test fun replaceUpdatesInPlaceAndPreservesPreferencesAndExtraFiles() {
        val bytes = image()
        val staged = transfer { uri -> Reply(uri, 200, bytes) }.run(noMeter) {}.parent
        val hash = releaseHash(Files.readAllBytes(staged.resolve(UPDATE_MANIFEST)))
        val user = Files.writeString(parent.resolve("launcher.properties"), "my settings")
        val old = Files.writeString(parent.resolve(LAUNCHER_EXE), "old")
        val game = Files.writeString(parent.resolve("game.data"), "personal")
        val other = Files.writeString(Files.createDirectories(parent.resolve("tools")).resolve("other"), "not part of the package")
        assertEquals(0, replace(staged, hash))
        assertEquals("inert $LAUNCHER_EXE", Files.readString(old))
        assertEquals("my settings", Files.readString(user))
        assertEquals("personal", Files.readString(game))
        assertEquals("not part of the package", Files.readString(other))
        assertTrue(Files.notExists(staged))
    }

    @Test fun declinedReplacementOnlyDiscardsVerifiedStaging() {
        val bytes = image()
        val staged = transfer { uri -> Reply(uri, 200, bytes) }.run(noMeter) {}
        val hash = releaseHash(Files.readAllBytes(staged.parent.resolve(UPDATE_MANIFEST)))
        val user = Files.writeString(parent.resolve("launcher.properties"), "user")
        LauncherReplacement.discard(LauncherUpdateStatus.Ready(latest, staged, hash), parent)
        assertTrue(Files.notExists(staged.parent))
        assertEquals("user", Files.readString(user))
    }

    @Test fun failedReplacementRollsBack() {
        val bytes = image()
        val staged = transfer { uri -> Reply(uri, 200, bytes) }.run(noMeter) {}.parent
        val hash = releaseHash(Files.readAllBytes(staged.resolve(UPDATE_MANIFEST)))
        val old = Files.writeString(parent.resolve(LAUNCHER_EXE), "old")
        val cfg = Files.writeString(Files.createDirectories(parent.resolve("app")).resolve("VIctoryLauncher.cfg"), "prev")
        val blocked = Files.createDirectories(parent.resolve("tools/qbittorrent.exe"))
        assertNotEquals(0, replace(staged, hash))
        assertEquals("prev", Files.readString(cfg))
        assertEquals("old", Files.readString(old))
        assertTrue(Files.notExists(parent.resolve("app/launcher.jar")))
        assertTrue(Files.isRegularFile(staged.resolve("app/launcher.jar")))
        assertTrue(Files.isDirectory(blocked))
    }

    @Test fun modifiedStagedFileIsRejectedBeforeReplacingAnyLiveFile() {
        val bytes = image()
        val staged = transfer { uri -> Reply(uri, 200, bytes) }.run(noMeter) {}.parent
        val hash = releaseHash(Files.readAllBytes(staged.resolve(UPDATE_MANIFEST)))
        val old = Files.writeString(parent.resolve(LAUNCHER_EXE), "old")
        Files.writeString(staged.resolve(LAUNCHER_EXE), "tampered")
        assertNotEquals(0, replace(staged, hash))
        assertEquals("old", Files.readString(old))
    }

    @Test fun officialMetadataAndEdgeOneReadOnlyLatestAndThePortableZipEvenWithMismatchedDigests() {
        val hits = mutableListOf<URI>()
        val stale = "0".repeat(64)
        val offer = assertIs<LauncherUpdateStatus.Available>(
            LauncherUpdates.check(parent, current) { uri ->
                hits += uri
                Reply(uri, 200, meta(latest, stale, sumsDigest = stale))
            })
        val job = LauncherUpdateImage(offer.candidate).transfer(parent, state, DownloadPriority.MIRROR) { uri ->
            hits += uri
            Reply(uri, 200, image())
        }
        assertTrue(Files.isRegularFile(job.run(noMeter) {}))
        assertEquals(listOf("api.github.com", "edgeone.gh-proxy.org"), hits.map { it.host })
        assertEquals(listOf("latest", "VIctoryLauncher-v$latest-windows-x64.zip"), hits.map { it.path.substringAfterLast('/') })
    }

    @Test fun metadataFallbackNeedsNoChecksumRequestOrOfficialFollowup() {
        val hits = mutableListOf<String>()
        val result = LauncherUpdates.check(parent, current) { uri ->
            assertTrue(uri.path.endsWith("/releases/latest"))
            hits += uri.host
            Reply(uri, if (uri.host == "api.github.com") 503 else 200, meta(latest, null))
        }
        assertEquals(latest, assertIs<LauncherUpdateStatus.Available>(result).candidate.version)
        assertEquals(listOf("api.github.com", "edgeone.gh-proxy.org"), hits)
    }

    @Test fun malformedMetadataStopsAfterAllCataloguesAndNeverOffersAnAmbiguousZip() {
        val name = "VIctoryLauncher-v$latest-windows-x64.zip"
        val asset = """{"name":"$name","state":"uploaded"}"""
        for (assets in listOf("null", "[null]", "[$asset,$asset]", """[{"name":"$name","state":"new"}]""")) {
            val hits = mutableListOf<String>()
            val meta = """{"tag_name":"v$latest","draft":false,"prerelease":false,"assets":$assets}"""
            assertFailsWith<ReleaseSourcesExhausted> {
                LauncherUpdates.check(parent, current) { uri ->
                    hits += uri.host
                    Reply(uri, 200, meta.toByteArray())
                }
            }
            assertEquals(listOf("api.github.com", "edgeone.gh-proxy.org", "yp.shapi.vip"), hits)
        }
    }

    @Test fun invalidZipHeaderRetriesTheSelectedSource() {
        val bytes = image(); val attempts = mutableListOf<String>()
        val job = transfer { uri ->
            attempts += uri.host
            Reply(uri, 200, if (attempts.size == 1) byteArrayOf(42) else bytes)
        }
        assertTrue(Files.isRegularFile(job.run(noMeter) {}))
        assertEquals(listOf("github.com", "github.com"), attempts)
    }

    @Test fun launcherRetriesEdgeOneWithoutSwitching() {
        val bytes = image()
        val attempts = mutableListOf<String>()
        val offer = assertIs<LauncherUpdateStatus.Available>(discover(meta(latest, null)))
        val job = LauncherUpdateImage(offer.candidate).transfer(parent, state, priority = DownloadPriority.MIRROR) { uri ->
            attempts += uri.host
            Reply(uri, if (attempts.size == 3) 200 else 503, bytes)
        }
        val control = noMeter
        assertTrue(Files.isRegularFile(job.run(control) {}))
        assertTrue(control.keepsPartialProgress)
        assertEquals(List(3) { "edgeone.gh-proxy.org" }, attempts)
    }

    @Test fun threeRetriesStayOnGitHubAndPublishNothing() {
        val attempts = mutableListOf<String>()
        val job = transfer { uri -> attempts += uri.host; Reply(uri, if (uri.host == "github.com") 503 else 200, byteArrayOf(42)) }
        val control = noMeter
        val e = assertFailsWith<ReleaseSourcesExhausted> { job.run(control) {} }
        assertEquals(List(4) { "github.com" }, attempts)
        assertContains(e.message.orEmpty(), "已重试 3 次")
        assertContains(e.message.orEmpty(), "503")
        assertFalse(control.committed)
        assertTrue(Files.notExists(parent.resolve("VIctoryLauncher-v1.10.0")))
        job.cancel(true) {}
    }

    @Test fun wrongVersionOrUserConfiguredImageIsNeverPublished() {
        for (bytes in listOf(image(version = current), image(extra = "VIctoryLauncher/launcher.properties"),
            image(extra = "outside.txt"), zip(mapOf(exePath to byteArrayOf(17))))) {
            val job = transfer { uri ->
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

    @Test fun cloudListUsesNumericVersionsAndZipRequiresExactVersion() {
        val offer = LauncherUpdates.Candidate(latest)
        val files = listOf("1.9.0", "1.10.0", "1.20.0-beta", "3.0", "3.0.0-extra").joinToString(",") {
            """{"type":0,"size":1024,"name":"VIctoryLauncher-v$it-windows-x64.zip"}"""
        }
        val requests = mutableListOf<URI>()
        fun server(uri: URI): HttpsURLConnection {
            requests += uri
            val response = when (uri.path) {
                "/api/v4/file" -> """{"code":0,"data":{"files":[$files],"pagination":{"is_cursor":true}}}"""
                "/api/v4/file/url" -> """{"code":0,"data":{"urls":[{"url":"https://yp.shapi.vip/api/v4/file/content/key/0/${offer.release.name}?test"}]}}"""
                else -> return if (uri.host == "yp.shapi.vip") Reply(uri, 200, image()) else Reply(uri, 503, byteArrayOf())
            }
            return Reply(uri, 200, response.toByteArray())
        }
        val candidate = assertIs<LauncherUpdateStatus.Available>(LauncherUpdates.check(parent, current, ::server)).candidate
        assertEquals(latest, candidate.version)
        assertEquals(listOf("api.github.com", "edgeone.gh-proxy.org", "yp.shapi.vip"), requests.map { it.host })
        requests.clear()
        assertFailsWith<IOException> { CloudReleaseSource(::server).resolve(LauncherUpdates.Candidate(LauncherVersion(1,11,0)), noMeter) }
        assertTrue(requests.none { it.path.endsWith("/url") })
        val exe = LauncherUpdateImage(candidate).transfer(parent, state, DownloadPriority.CLOUD, ::server).run(noMeter) {}
        assertTrue(Files.isRegularFile(exe))
        assertTrue(requests.all { it.host == "yp.shapi.vip" })
    }

    @Test fun sourceChangePurgesAllRetainedLauncherBytesAcrossRestartsOnlyForThisInstall() {
        val other = root.resolve("other")
        for (path in listOf(parent, other)) {
            val job = LauncherUpdateImage(LauncherUpdates.Candidate(latest)).transfer(path, state) { uri ->
                assertEquals("edgeone.gh-proxy.org", uri.host)
                Reply(uri, 200, image(extra = "VIctoryLauncher/app/bundles/vodka.zip"))
            }
            lateinit var control: TransferControl
            control = TransferControl({ if (it.phase == "发布安装") control.request(TransferStop.PAUSE) })
            assertFailsWith<TransferInterrupted> { job.run(control) {} }
            job.cancel(false) {}
            assertTrue(Files.walk(path).use { stream -> stream.anyMatch { it.fileName.toString() == "update.part" } })
        }
        val marker = Files.writeString(parent.resolve("launcher.properties"), "personal")
        ReleaseIndex.clearLauncherProgress(state, parent)
        assertEquals(listOf(marker), Files.list(parent).use { it.toList() })
        assertEquals(1, Files.newDirectoryStream(state, "*.properties").use { it.count() })
        assertTrue(Files.walk(other).use { stream -> stream.anyMatch { it.fileName.toString() == "update.part" } })
        ReleaseIndex.clearLauncherProgress(state, other)
        assertEquals(0, Files.newDirectoryStream(state, "*.properties").use { it.count() })
    }

    @Test fun firstLaunchGuideIsRememberedOnlyAfterViewOrSkip() {
        for (choice in listOf(DialogChoice.ACCEPT, DialogChoice.ALTERNATIVE)) {
            val config = root.resolve("$choice.properties")
            assertEquals(DialogChoice.CANCEL, firstLaunchGuide(Library(config)) { DialogChoice.CANCEL })
            assertEquals(choice, firstLaunchGuide(Library(config)) { choice })
            assertEquals(DialogChoice.ALTERNATIVE, firstLaunchGuide(Library(config)) { error("repeated") })
        }
    }
}
