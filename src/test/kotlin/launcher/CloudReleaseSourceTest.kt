// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ssl.HttpsURLConnection
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

/** Public Cloudreve response shapes, with no real connections or file execution. */
internal class FakeCloud(private val entries: Map<CloudPackage, List<List<Entry>>>, private val bytes: ByteArray = byteArrayOf(1)) {
    data class Entry(val name: String, val type: Int = 0, val size: Long? = null)
    val calls = mutableListOf<String>()
    var offsite = false
    var truncated = false
    var onListRead: (() -> Unit)? = null
    var onRequest: (String) -> Unit = {}
    private var downloadName: String? = null

    val source = CloudReleaseSource { uri ->
        check(uri.host == "yp.shapi.vip") { "Untrusted host reached transport: ${uri.host}" }
        val request = uri.path.substringAfterLast('/').takeUnless { it.endsWith(".zip") } ?: "download"
        calls += request
        onRequest(request)
        object : HttpsURLConnection(uri.toURL()) {
            private val post = ByteArrayOutputStream()
            private val body by lazy {
                when (uri.path.substringAfterLast('/')) {
                    "file" -> {
                        val query = uri.rawQuery.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), UTF_8) }
                        val dir = URLDecoder.decode(query.getValue("uri"), UTF_8)
                        assertTrue(dir.startsWith("cloudreve://JmtD@share/"))
                        val product = CloudPackage.entries.single { dir.endsWith("/${it.folder}") }
                        val pages = entries.getValue(product)
                        val page = query["next_page_token"]?.toInt() ?: query.getValue("page").toInt()
                        val items = JsonArray().apply {
                            for (entry in pages[page]) add(JsonObject().apply {
                                addProperty("name", entry.name); addProperty("type", entry.type); addProperty("size", entry.size ?: bytes.size.toLong())
                            })
                        }
                        val pagination = JsonObject().apply {
                            addProperty("page_size", 100); addProperty("is_cursor", true)
                            if (page + 1 < pages.size) addProperty("next_token", (page + 1).toString())
                        }
                        wrap(JsonObject().apply { add("files", items); add("pagination", pagination) })
                    }
                    "url" -> {
                        assertEquals("POST", requestMethod)
                        val data = JsonParser.parseString(post.toString(UTF_8)).asJsonObject
                        assertTrue(data["download"].asBoolean)
                        val key = data["uris"].asJsonArray.single().asString
                        assertTrue(key.startsWith("cloudreve://JmtD@share/"))
                        val name = key.substringAfterLast('/')
                        downloadName = name
                        val host = if (offsite) "elsewhere.invalid" else "yp.shapi.vip"
                        wrap(JsonObject().apply { add("urls", JsonArray().apply { add(JsonObject().apply {
                            addProperty("url", "https://$host/api/v4/file/content/id/0/$name?sign=synthetic")
                        }) }) })
                    }
                    downloadName -> if (truncated) bytes.copyOf(bytes.size - 1) else bytes
                    else -> error("Unexpected Cloudreve request: $uri")
                }
            }
            override fun getResponseCode() = 200
            override fun getContentLengthLong() = if (truncated && uri.path.endsWith(".zip")) -1L else body.size.toLong()
            override fun getInputStream() = object : ByteArrayInputStream(body) {
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also { if (uri.path.endsWith("/file") && it > 0) onListRead?.invoke() }
            }
            override fun getOutputStream() = post
            override fun disconnect() {}
            override fun usingProxy() = false
            override fun connect() = error("real network forbidden")
            override fun getCipherSuite() = "synthetic"
            override fun getLocalCertificates() = null
            override fun getServerCertificates() = null
        }
    }

    private fun wrap(data: JsonObject) = JsonObject().apply { addProperty("code", 0); add("data", data) }.toString().toByteArray()
}

class CloudReleaseSourceTest {
    @TempDir lateinit var root: Path
    private val engineName = "Victory-AISpeed-XSS-beta.0.1.31-windows-x64.zip"
    private fun engineZip(): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("inert/victory.exe")); zip.write("test translator".toByteArray()); zip.closeEntry()
        }
    }.toByteArray()
    private val noMeter get() = TransferControl({})
    private fun cloudEngine(bytes: ByteArray = engineZip(), name: String = engineName) =
        FakeCloud(mapOf(CloudPackage.TRANSLATOR to listOf(listOf(FakeCloud.Entry(name)))), bytes)
    private fun unavailable(uri: URI): HttpsURLConnection = throw java.io.IOException("synthetic offline: ${uri.host}")

    @Test fun selectsNumericNewestAcrossPagesAndExcludesSourceFilesAndDirectories() {
        val cloud = FakeCloud(mapOf(
            CloudPackage.LAUNCHER to listOf(
                listOf(FakeCloud.Entry("VIctoryLauncher-v1.9.99-windows-x64.zip"), FakeCloud.Entry("VIctoryLauncher-v9.0.0-windows-x64-launcher-source.zip")),
                listOf(FakeCloud.Entry("VIctoryLauncher-v1.10.0-windows-x64.zip"), FakeCloud.Entry("VIctoryLauncher-v8.0.0-windows-x64.zip", type = 1))
            ),
            CloudPackage.TRANSLATOR to listOf(listOf(
                FakeCloud.Entry("Victory-AISpeed-XSS-beta.0.1.31-windows-x64.zip"),
                FakeCloud.Entry("Victory-AISpeed-XSS-beta.0.1.9-windows-x64.zip"),
                FakeCloud.Entry("Victory-AISpeed-XSS-0.1.31-windows-x64.zip"),
                FakeCloud.Entry("Victory-AISpeed-XSS-beta.0.1.28-windows-x64.zip")
            ))
        ))
        assertEquals(LauncherVersion(1, 10, 0), cloud.source.latest(CloudPackage.LAUNCHER).version)
        assertEquals("v0.1.31", cloud.source.latest(CloudPackage.TRANSLATOR).release.tag)
        assertEquals(listOf("file", "file", "file"), cloud.calls)
    }

    @Test fun offlineVersionCheckOffersNetdiskButNeverDowngradesLauncher() {
        val disk = FakeCloud(mapOf(CloudPackage.LAUNCHER to listOf(listOf(FakeCloud.Entry("VIctoryLauncher-v1.10.0-windows-x64.zip")))))
        val hits = mutableListOf<String>()
        val offer = LauncherUpdates.check(root, LauncherVersion(1, 9, 99), disk.source) { uri -> hits += uri.host; unavailable(uri) }
        assertEquals(listOf("api.github.com", "gh-proxy.com"), hits)
        assertTrue(assertIs<LauncherUpdateStatus.Available>(offer).candidate.fromCloud)
        assertIs<LauncherUpdateStatus.NoUpdate>(LauncherUpdates.check(root, LauncherVersion(1, 11, 0), disk.source, open = ::unavailable)).let {
            assertTrue(it.fromCloud)
            assertEquals(LauncherVersion(1, 10, 0), it.latest)
        }
        val release = Releases.latest({}, cloudEngine().source, open = ::unavailable)
        assertTrue(release.fromCloud)
        assertEquals("v0.1.31-beta", release.tag)
    }

    @Test fun cloudMetadataReadObservesAnAcceptedPause() {
        val disk = cloudEngine()
        val control = noMeter
        disk.onListRead = { assertTrue(control.request(TransferStop.PAUSE)) }
        val e = assertFailsWith<TransferInterrupted> {
            disk.source.matching(CloudPackage.TRANSLATOR, Release("v0.1.31-beta", true, engineName), control)
        }
        assertEquals(TransferStop.PAUSE, e.reason)
        assertEquals(listOf("file"), disk.calls)
    }

    @Test fun netdiskIsThirdSourceAndDoesNotReuseGitHubDigest() {
        val bytes = engineZip(); val disk = cloudEngine(bytes)
        val release = Release("v0.1.31-beta", true, engineName).apply { officialProof = ReleaseProof("0".repeat(64), null, null) }
        val hosts = mutableListOf<String>(); val messages = mutableListOf<String>()
        val job = ReleaseTransfer(release, root.resolve("dest"), root.resolve("state"), cloud = disk.source) { uri ->
            assertTrue(disk.calls.isEmpty()); hosts += uri.host; unavailable(uri)
        }
        val exe = job.run(noMeter, messages::add)
        assertEquals("test translator", Files.readString(exe))
        assertEquals(listOf("github.com", "gh-proxy.com"), hosts)
        assertEquals(listOf("file", "url", "download"), disk.calls)
        assertTrue(messages.any { "不查 SHA-256" in it })
    }

    @Test fun bothPriorityOrdersRetryTheEntireCycleIncludingNetdiskBeforeOfferingQuark() {
        val bytes = engineZip()
        for (priority in listOf(DownloadPriority.GITHUB, DownloadPriority.MIRROR)) {
            val disk = cloudEngine(bytes).apply { truncated = true }
            val release = Release("v0.1.31-beta", true, engineName)
            val order = mutableListOf<String>()
            disk.onRequest = { if (it == "file") order += "yp.shapi.vip" }
            val job = ReleaseTransfer(release, root.resolve("dest"), root.resolve("state"), cloud = disk.source, priority = priority) {
                order += it.host; unavailable(it)
            }
            val control = noMeter
            assertFailsWith<ReleaseSourcesExhausted> { job.run(control) {} }
            val cycle = if (priority == DownloadPriority.GITHUB) listOf("github.com", "gh-proxy.com", "yp.shapi.vip")
                else listOf("gh-proxy.com", "github.com", "yp.shapi.vip")
            assertEquals(cycle + cycle, order)
            assertFalse(control.committed)
            job.cancel(true) {}
        }
        assertEquals("https://pan.quark.cn/s/792d4495a8e0", MANUAL_DOWNLOAD_URL)
    }

    @Test fun discoveryIncludesTheUnchangedNetdiskInEachCycle() {
        val emptyShare = FakeCloud(mapOf(CloudPackage.TRANSLATOR to listOf(emptyList())))
        val order = mutableListOf<String>()
        emptyShare.onRequest = { order += "yp.shapi.vip" }
        assertFailsWith<ReleaseSourcesExhausted> {
            Releases.latest({}, emptyShare.source, DownloadPriority.MIRROR) { order += it.host; unavailable(it) }
        }
        val cycle = listOf("gh-proxy.com", "api.github.com", "yp.shapi.vip")
        assertEquals(cycle + cycle, order)
    }

    @Test fun confirmedVersionCannotSwitchToDifferentCloudFile() {
        val disk = cloudEngine(name = "Victory-AISpeed-XSS-beta.0.1.32-windows-x64.zip")
        val release = Release("v0.1.31-beta", true, engineName)
        val job = ReleaseTransfer(release, root.resolve("dest"), root.resolve("state"), cloud = disk.source, open = ::unavailable)
        val e = assertFailsWith<ReleaseSourcesExhausted> { job.run(noMeter) {} }
        assertContains(e.message.orEmpty(), "不会自动改用其他版本")
        assertEquals(listOf("file", "file"), disk.calls)
    }

    @Test fun unpinnedCloudTransferRejectsOffsiteAndShortBody() {
        for (offsite in listOf(true, false)) {
            val disk = cloudEngine().apply { this.offsite = offsite; truncated = !offsite }
            val release = disk.source.latest(CloudPackage.TRANSLATOR).release.apply { fromCloud = true }
            val job = ReleaseTransfer(release, root.resolve("dest"), root.resolve("state"), cloud = disk.source) { error("GitHub should not be contacted") }
            val control = noMeter
            assertFailsWith<ReleaseSourcesExhausted> { job.run(control) {} }
            assertFalse(control.committed)
            assertFalse("download" in disk.calls && offsite)
            job.cancel(true) {}
        }
    }
}
