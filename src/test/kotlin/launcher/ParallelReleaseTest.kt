// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ssl.HttpsURLConnection
import kotlin.random.Random
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

/** In-memory HTTP responses and inert archives. No network, processes or game data. */
class ParallelReleaseTest {
    @TempDir lateinit var root: Path
    private val payload = Random(11).nextBytes(MIN_PARALLEL_RELEASE_BYTES.toInt() + 71).apply { "MZ".toByteArray().copyInto(this) }
    private val version = LauncherVersion(9, 8, 7)
    private val engineArchive = zip(LarpAdapter.required.associate { path ->
        "Larp/$path" to when (path) {
            "BUILD.txt" -> "LarpCity v1.3.1 - Windows NVIDIA (FULL)".toByteArray()
            "bin/larp.exe" -> payload
            else -> byteArrayOf(1)
        }
    })

    private fun zip(entries: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { out ->
            out.setLevel(0)
            for ((path, data) in entries) { out.putNextEntry(ZipEntry(path)); out.write(data); out.closeEntry() }
        }
    }.toByteArray()

    private fun engineJob(server: Server, priority: DownloadPriority = DownloadPriority.GITHUB, dest: String = "dest"): ManagedTransfer {
        val release = Release("v1.3.1", false, LarpAdapter.asset("v1.3.1", "NVIDIA"), EngineBuild(LarpAdapter, "NVIDIA"))
        return ReleaseTransfer(release, root.resolve(dest), root.resolve("state"), priority = priority, open = server::open)
    }

    private data class Request(val host: String, val range: IntRange?, val ifRange: String?)
    private class Server(private val bytes: ByteArray) {
        val requests = ConcurrentLinkedQueue<Request>()
        val activeBodies = AtomicInteger()
        val fullBodies = AtomicInteger()
        var ignoreRange = false
        var changedTag = false
        var beforeRange: (IntRange) -> Unit = {}
        var rangeClosed: (IntRange) -> Unit = {}
        private val tag = "\"parallel-v1\""

        fun open(uri: URI): HttpsURLConnection = object : HttpsURLConnection(uri.toURL()) {
            private val range by lazy {
                getRequestProperty("Range")?.let { field ->
                    val m = checkNotNull(Regex("bytes=([0-9]+)-([0-9]+)").matchEntire(field)) { "Unexpected request: $field" }
                    m.groupValues[1].toInt()..m.groupValues[2].toInt()
                }
            }
            override fun getResponseCode(): Int {
                requests.add(Request(uri.host, range, getRequestProperty("If-Range")))
                return if (range != null && !ignoreRange) 206 else 200
            }
            override fun getHeaderField(name: String): String? = when (name) {
                "ETag" -> if (changedTag && range != null) "\"other\"" else tag
                "Content-Range" -> range?.takeUnless { ignoreRange }?.let { "bytes ${it.first}-${it.last}/${bytes.size}" }
                else -> null // A server can honor Range without advertising Accept-Ranges.
            }
            override fun getContentLengthLong() = range?.takeUnless { ignoreRange }?.count()?.toLong() ?: bytes.size.toLong()
            override fun getInputStream(): InputStream {
                val span = range
                if (span == null || ignoreRange) {
                    fullBodies.incrementAndGet()
                    return ByteArrayInputStream(bytes)
                }
                beforeRange(span)
                activeBodies.incrementAndGet()
                return object : ByteArrayInputStream(bytes, span.first, span.count()) {
                    override fun close() { activeBodies.decrementAndGet(); rangeClosed(span) }
                }
            }
            override fun disconnect() {}
            override fun connect() = error("No real network")
            override fun usingProxy() = false
            override fun getCipherSuite() = "fixture"
            override fun getLocalCertificates() = null
            override fun getServerCertificates() = null
        }
    }

    private fun checkEightRanges(server: Server, expectedSize: Int, host: String) {
        assertEquals(0, server.fullBodies.get())
        assertEquals(0, server.activeBodies.get())
        assertEquals(1, server.requests.count { it.range == null })
        assertTrue(server.requests.all { it.host == host })
        val intervals = server.requests.mapNotNull { it.range }.sortedBy { it.first }
        assertEquals(8, intervals.size)
        assertEquals(0, intervals.first().first)
        assertEquals(expectedSize - 1, intervals.last().last)
        assertTrue(intervals.zipWithNext().all { (left, right) -> left.last + 1 == right.first })
        assertTrue(server.requests.filter { it.range != null }.all { it.ifRange == "\"parallel-v1\"" })
    }

    @Test fun translatorUsesEightConcurrentRangeResponses() {
        val allStarted = CountDownLatch(8)
        val server = Server(engineArchive).apply {
            beforeRange = { allStarted.countDown(); assertTrue(allStarted.await(8, TimeUnit.SECONDS), "ranges ran serially") }
        }
        val meters = mutableListOf<TransferMeter>()
        val exe = engineJob(server).run(TransferControl(meters::add)) {}
        assertContentEquals(payload, Files.readAllBytes(exe))
        checkEightRanges(server, engineArchive.size, "github.com")
        assertTrue(meters.any { it.phase == "下载中" && "8 线程" in it.detail && it.done == it.total })
    }

    @Test fun launcherUsesEightRangesOnItsPreferredMirror() {
        val image = zip(buildMap {
            for (file in listOf(LAUNCHER_EXE, "app/VIctoryLauncher.cfg", "runtime/lib/modules", "runtime/bin/server/jvm.dll",
                "tools/gpu-probe.exe", "tools/larp-profile.exe", "tools/launch-game.exe", "tools/private-qbit.dll", "tools/qbittorrent.exe")) {
                put("VIctoryLauncher/$file", if (file == LAUNCHER_EXE) payload else byteArrayOf(1))
            }
            put("VIctoryLauncher/app/launcher.jar", zip(mapOf(LAUNCHER_VERSION_RESOURCE to "$version\n".toByteArray())))
        })
        val server = Server(image)
        val update = LauncherUpdates.Candidate(version)
        val job = LauncherUpdateImage(update).transfer(root.resolve("portable"), root.resolve("state"),
            priority = DownloadPriority.MIRROR, open = server::open)
        assertContentEquals(payload, Files.readAllBytes(job.run(TransferControl({})) {}))
        checkEightRanges(server, image.size, "gh-proxy.com")
    }

    @Test fun pausedParallelTransferRetainsProvenRangesEvenAtFullFileSize() {
        val control = TransferControl({})
        val highDone = CountDownLatch(1)
        val resumed = AtomicBoolean()
        val server = Server(engineArchive).apply {
            rangeClosed = { if (it.last == engineArchive.lastIndex) highDone.countDown() }
            beforeRange = { span ->
                if (!resumed.get() && span.last != engineArchive.lastIndex) {
                    assertTrue(highDone.await(8, TimeUnit.SECONDS), "final interval not written")
                    control.request(TransferStop.PAUSE)
                    throw IOException("Stopped stub body")
                }
            }
        }
        val job = engineJob(server)
        assertFailsWith<TransferInterrupted> { job.run(control) {} }
        assertEquals(0, server.activeBodies.get())
        val workspace = Files.list(root.resolve("dest")).use { it.findFirst().orElseThrow() }
        // Positions at the end of a sparse file do not imply complete lower intervals.
        assertEquals(engineArchive.size.toLong(), Files.size(workspace.resolve("official.part")))
        resumed.set(true)
        assertContentEquals(payload, Files.readAllBytes(job.run(TransferControl({})) {}))
        assertEquals(1, server.requests.count { it.range?.last == engineArchive.lastIndex })
        assertEquals(1, server.requests.count { it.range == null })
        assertEquals(0, server.fullBodies.get())
    }

    @Test fun ignoredRangesOrChangedValidatorFallBackToACleanSingleStream() {
        for (ignore in listOf(true, false)) {
            val server = Server(engineArchive).apply { ignoreRange = ignore; changedTag = !ignore }
            val exe = engineJob(server, dest = "fallback-$ignore").run(TransferControl({})) {}
            assertContentEquals(payload, Files.readAllBytes(exe))
            assertTrue(server.requests.any { it.range != null })
            assertEquals(2, server.requests.count { it.range == null }) // probe then clean GET, not append
            assertEquals(1, server.fullBodies.get())
            assertEquals(0, server.activeBodies.get())
        }
    }

    @Test fun defaultPriorityUsesTheZoneNotJustAnEightHourOffset() {
        assertEquals(DownloadPriority.MIRROR, DownloadPriority.AUTO.resolved("Asia/Shanghai"))
        assertEquals(DownloadPriority.MIRROR, DownloadPriority.AUTO.resolved("China Standard Time"))
        for (zone in listOf("UTC", "Asia/Singapore", "Etc/GMT-8", "America/Los_Angeles")) {
            assertEquals(DownloadPriority.GITHUB, DownloadPriority.AUTO.resolved(zone))
        }
        assertEquals(DownloadPriority.GITHUB, DownloadPriority.GITHUB.resolved("Asia/Shanghai"))
        assertEquals(DownloadPriority.MIRROR, DownloadPriority.MIRROR.resolved("UTC"))
    }
}
