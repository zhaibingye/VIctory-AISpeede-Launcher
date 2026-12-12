// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import javax.net.ssl.HttpsURLConnection
import kotlin.math.ceil

/** Phase-local rates, excluding retained bytes. Never invent a total for a chunked response. */
internal class ReleaseMeter(private val control: TransferControl, private val name: String, private val phase: String,
                            initial: Long, private val total: Long?, private val source: String) {
    private var at = System.nanoTime()
    private var last = initial
    private var speed: Long? = null
    init { control.report(TransferMeter(name, phase, initial, total, detail = source)) }
    fun update(done: Long, finish: Boolean = false) {
        control.checkpoint()
        val now = System.nanoTime()
        val elapsed = now - at
        if (!finish && elapsed < 300_000_000L) return
        if (elapsed > 0 && done > last) speed = ((done - last) * 1e9 / elapsed).toLong().takeIf { it > 0 }
        val eta = total?.let { size -> speed?.let { ceil((size - done).coerceAtLeast(0) / it.toDouble()).toLong() } }
        control.report(TransferMeter(name, phase, done, total, speed, eta, source))
        at = now; last = done
    }
}

/** Injectable TLS transport only for offline synthetic tests. No I/O until run. */
internal class ReleaseTransfer(private val release: Release, destination: Path, stateHome: Path,
                              private val launcher: LauncherUpdateImage? = null,
                              private val cloud: CloudReleaseSource? = null,
                              private val priority: DownloadPriority = DownloadPriority.GITHUB,
                              private val open: (URI) -> HttpsURLConnection = Releases::connect) : ManagedTransfer {
    private val root = destination.toAbsolutePath().normalize()
    private val index = ReleaseIndex(stateHome.toAbsolutePath().normalize(), root, release,
        if (launcher == null) ReleaseWorkspaceKind.ENGINE else ReleaseWorkspaceKind.LAUNCHER)
    private val version: Path get() {
        return launcher?.staging(root) ?: engineDirectory(root, release.tag)
    }

    private val cloudOnly get() = launcher?.update?.fromCloud ?: release.fromCloud
    override val keepsPartialProgress get() = !cloudOnly

    override fun cancel(purge: Boolean, log: (String) -> Unit) {
        if (purge) index.locked { index.purge() }
    }

    override fun run(control: TransferControl, log: (String) -> Unit): Path = index.locked {
        control.checkpoint()
        Releases.validateIdentity(release)
        releaseDirs(root, create = true)
        releaseCheck(Files.notExists(version, NOFOLLOW_LINKS)) { "Install directory already exists: $version (not overwritten)" }
        val w = index.acquire()
        val archive = stageArchive(w, control, log)
        val exe = archive.lease.use {
            control.checkpoint()
            log(if (archive.shaChecked) "SHA-256 校验通过，正在解压 ${release.name}"
                else "备用网盘 ZIP 已完整下载，正在检查 ZIP 结构并解压（不查 SHA-256）：${release.name}")
            extractRelease(w, archive.file, version, control, release.name, archive.source, launcher)
        }
        // Once published, a cleanup failure is NOT an installation failure. Never target version.
        try { index.purge() } catch (e: Exception) { log("已安装；保留无法安全清理的暂存数据：${e.message}") }
        log("Installed: $exe"); exe
    }

    private class StagedArchive(val file: Path, val lease: FileChannel, val source: String, val shaChecked: Boolean)

    private fun stageArchive(w: ReleaseWorkspace, control: TransferControl, log: (String) -> Unit): StagedArchive {
        // A version known only through the netdisk has not been confirmed on either GitHub route.
        val routes = if (cloudOnly) listOf(ReleaseSource.CLOUD) else priority.sources(cloud != null)
        var slots: Map<ReleaseSource, Slot>? = null
        var digestFailure: Pair<Int, IOException>? = null
        return Releases.cycleSources("下载 ${release.name}", routes, log, control) { route, detail, round ->
            if (route == ReleaseSource.CLOUD) {
                stageCloud(w, control, cloud ?: throw IOException("备用网盘不可用。"), detail)
            } else {
                control.retainPartialProgress(true)
                if (slots == null) {
                    digestFailure?.takeIf { it.first == round }?.let { throw it.second }
                    val expected = try {
                        launcher?.update?.digest ?: Releases.expectedDigest(release, control, log, open, rounds = 1)
                    } catch (e: IOException) { digestFailure = round to e; throw e }
                    slots = routes.filter { it != ReleaseSource.CLOUD }.associateWith { Slot(w, it, expected, control) }
                    // A pause during checksum/extraction needs no network, even if the other source is preferred.
                    slots.values.firstNotNullOfOrNull { it.verifiedIfComplete("${it.source} · 本地缓存") }?.let { return@cycleSources it }
                }
                val slot = checkNotNull(slots).getValue(route)
                control.report(TransferMeter(release.name, "连接下载源", detail = detail))
                slot.download(detail)
                slot.verifiedIfComplete(detail) ?: throw IOException("SHA-256 mismatch for ${release.name}")
            }
        }
    }

    private fun stageCloud(w: ReleaseWorkspace, control: TransferControl, source: CloudReleaseSource, detail: String): StagedArchive {
        val product = if (launcher == null) CloudPackage.TRANSLATOR else CloudPackage.LAUNCHER
        val pin = launcher?.update?.digest
        val label = if (pin == null) "$detail · 不查 SHA-256" else "$detail · 校验 SHA-256"
        control.restartOnResume()
        control.report(TransferMeter(release.name, "连接下载源", detail = label))
        val asset = source.matching(product, release, control)
        // Never reuse another source's bytes or stale/partial no-hash bytes.
        val file = w.dir.resolve("netdisk.part")
        source.download(asset, control) { c ->
            val meter = ReleaseMeter(control, release.name, "下载中", 0, asset.size, label)
            c.inputStream.use { input ->
                w.writer(file, create = Files.notExists(file, NOFOLLOW_LINKS)).use { out ->
                    out.truncate(0)
                    val size = receiveBody(input, out, 0, asset.size, control, meter)
                    meter.update(size, finish = true)
                }
            }
        }
        val lease = releaseChannel(file, write = false)
        try {
            w.check(file, false)
            releaseCheck(lease.size() == asset.size) { "网盘 ZIP 的本地长度已变化。" }
            if (pin != null) {
                val digest = MessageDigest.getInstance("SHA-256")
                val buf = ByteBuffer.allocate(256 * 1024)
                while (lease.read(buf) >= 0) {
                    control.checkpoint()
                    buf.flip(); digest.update(buf); buf.clear()
                }
                releaseCheck(HexFormat.of().formatHex(digest.digest()) == pin) { "备用网盘启动器 SHA-256 不匹配" }
            }
            return StagedArchive(file, lease, label, shaChecked = pin != null)
        } catch (t: Throwable) { lease.close(); throw t }
    }

    private fun receiveBody(input: InputStream, out: FileChannel, start: Long, total: Long?, control: TransferControl,
                            meter: ReleaseMeter): Long {
        val buf = ByteArray(128 * 1024)
        var pos = start
        while (true) {
            control.checkpoint()
            val n = input.read(buf)
            control.checkpoint()
            if (n < 0) break
            releaseCheck(pos + n <= (total ?: MAX_RELEASE_ARCHIVE_BYTES)) { "Release body exceeds declared size" }
            val bytes = ByteBuffer.wrap(buf, 0, n)
            while (bytes.hasRemaining()) out.write(bytes)
            pos += n; meter.update(pos)
        }
        releaseCheck(pos > 0 && (total == null || pos == total)) { "Truncated release response ($pos / $total)" }
        out.force(false)
        return pos
    }

    private sealed interface BodyReceipt {
        data object Complete : BodyReceipt
        data object RetryFull : BodyReceipt
        data class Parallel(val representation: RangeRepresentation) : BodyReceipt
    }

    /** Sources have separate, digest-bound representations. Never carry If-Range across mirrors. */
    private inner class Slot(val w: ReleaseWorkspace, route: ReleaseSource, val expected: String, val control: TransferControl) {
        val source = route.title
        private val proxy = route.proxy
        private val key = if (proxy) "mirror." else "official."
        private val file = w.dir.resolve("${key}part")
        private val url = launcher?.update?.url ?: Releases.assetUrl(release, release.name)
        private fun get(name: String) = w.state.getProperty(key + name)
        private fun set(name: String, value: String?) {
            if (value == null) w.state.remove(key + name) else w.state.setProperty(key + name, value)
        }
        private fun size(): Long {
            w.check(file, false)
            return releaseAttrs(file).size()
        }

        fun verifiedIfComplete(detail: String): StagedArchive? {
            if (get("sha256") != expected || Files.notExists(file, NOFOLLOW_LINKS)) return null
            val size = size()
            if (size !in 1..MAX_RELEASE_ARCHIVE_BYTES) return null
            if (get("ranges") != null) {
                // Parallel writes can extend a file to its full size before earlier ranges are present.
                if (get("complete") != "yes" || retainedRanges()?.finished() != true) return null
            } else if (get("complete") != "yes" && get("total")?.toLongOrNull() != size) return null
            val lease = releaseChannel(file, write = false)
            try {
                w.check(file, false)
                val meter = ReleaseMeter(control, release.name, "校验 SHA-256", 0, size, detail)
                val digest = MessageDigest.getInstance("SHA-256")
                val bytes = ByteBuffer.allocate(256 * 1024)
                while (true) {
                    control.checkpoint()
                    bytes.clear()
                    if (lease.read(bytes) < 0) break
                    bytes.flip(); digest.update(bytes); meter.update(lease.position())
                }
                meter.update(lease.position(), finish = true)
                if (HexFormat.of().formatHex(digest.digest()) == expected) return StagedArchive(file, lease, detail, shaChecked = true)
                // Never try Range against a corrupt complete archive.
                set("sha256", null); index.save(w.state)
            } catch (t: Throwable) {
                lease.close(); throw t
            }
            lease.close(); return null
        }

        private fun retainedRanges(): ReleaseRanges? {
            if (get("sha256") != expected || Files.notExists(file, NOFOLLOW_LINKS)) return null
            val offsets = get("ranges")?.split(',')?.map { it.toLongOrNull() ?: return null } ?: return null
            val total = get("total")?.toLongOrNull()?.takeIf { it in MIN_PARALLEL_RELEASE_BYTES..MAX_RELEASE_ARCHIVE_BYTES } ?: return null
            val tag = get("etag")?.takeIf(releaseETag::matches) ?: return null
            val endpoint = get("endpoint") ?: return null
            return ReleaseRanges(RangeRepresentation(total, tag, endpoint), offsets).takeIf { it.consistentWith(size()) }
        }

        private fun receiveRanges(ranges: ReleaseRanges, detail: String, resume: Boolean): Boolean {
            w.writer(file, create = !resume && Files.notExists(file, NOFOLLOW_LINKS)).use { out ->
                val rep = ranges.representation
                if (!resume) {
                    set("sha256", null); index.save(w.state)
                    out.truncate(0)
                } else releaseCheck(ranges.consistentWith(out.size())) { "Parallel staging file changed" }
                set("sha256", expected); set("etag", rep.tag); set("endpoint", rep.endpoint); set("total", rep.total.toString())
                set("complete", null); set("ranges", ranges.positions().joinToString(",")); index.save(w.state)
                var complete = false
                try {
                    ranges.receive(release.name, detail, url, proxy, out, control, open)
                    complete = true
                } catch (_: RangeUnavailable) {
                    return false
                } finally {
                    // Workers have all joined. Save partial intervals only after flushing them to disk.
                    if (!Thread.currentThread().isInterrupted) {
                        out.force(false)
                        set("ranges", ranges.positions().joinToString(","))
                        set("complete", if (complete) "yes" else null)
                        index.save(w.state)
                    }
                }
                return true
            }
        }

        fun download(detail: String) {
            val previous = retainedRanges()
            if (previous != null) {
                if (receiveRanges(previous, detail, resume = true)) return
                downloadFull(detail)
                return
            }
            val retained = if (get("ranges") == null && !Files.notExists(file, NOFOLLOW_LINKS)) size() else 0
            val tag = get("etag")?.takeIf(releaseETag::matches)
            if (get("sha256") == expected && retained in 1 until MAX_RELEASE_ARCHIVE_BYTES && tag != null) {
                if (receive(retained, tag, detail) == BodyReceipt.Complete) return
                // Leave the prefix alone until the full response stream actually opens.
                downloadFull(detail)
                return
            }
            when (val reply = receive(0, null, detail, allowParallel = true)) {
                BodyReceipt.Complete -> Unit
                is BodyReceipt.Parallel -> if (!receiveRanges(ReleaseRanges(reply.representation), detail, resume = false)) downloadFull(detail)
                BodyReceipt.RetryFull -> throw IOException("Invalid full response from $source")
            }
        }

        private fun downloadFull(detail: String) {
            control.checkpoint()
            releaseCheck(receive(0, null, "$detail · 单线程") == BodyReceipt.Complete) { "Invalid full response from $source" }
        }

        private fun receive(offset: Long, tag: String?, detail: String, allowParallel: Boolean = false): BodyReceipt {
            val headers = if (tag == null) emptyMap() else mapOf("Range" to "bytes=$offset-", "If-Range" to tag)
            return Releases.exchange(url, proxy, false, control, headers, open) { c, status ->
                val receivedTag = c.getHeaderField("ETag")?.takeIf(releaseETag::matches)
                val length = c.contentLengthLong.takeIf { it >= 0 }
                val total: Long?
                val start: Long
                val endpoint = endpointKey(c)
                when (status) {
                    416 -> return@exchange BodyReceipt.RetryFull
                    206 -> {
                        val range = releaseContentRange.matchEntire(c.getHeaderField("Content-Range").orEmpty())?.groupValues
                        val end = range?.get(2)?.toLongOrNull()
                        total = range?.get(3)?.toLongOrNull()
                        if (tag == null || receivedTag != tag || get("endpoint") != endpoint ||
                            range?.get(1)?.toLongOrNull() != offset || total == null || total !in (offset + 1)..MAX_RELEASE_ARCHIVE_BYTES ||
                            end != total - 1 || (length != null && length != total - offset) ||
                            (get("total") != null && get("total")?.toLongOrNull() != total)) return@exchange BodyReceipt.RetryFull
                        start = offset
                    }
                    200 -> {
                        releaseCheck(c.getHeaderField("Content-Range") == null) { "Unexpected Content-Range on HTTP 200" }
                        start = 0; total = length // ignored Range: truncate, never append a full body
                    }
                    else -> throw IOException("HTTP $status from $source")
                }
                releaseCheck(c.getHeaderField("Content-Encoding")?.equals("identity", true) != false &&
                    (total == null || total in 1..MAX_RELEASE_ARCHIVE_BYTES)) { "Unsupported or oversized release response" }
                control.checkpoint()
                control.retainPartialProgress(receivedTag != null)
                val advertisedRanges = c.getHeaderField("Accept-Ranges")?.trim()
                if (allowParallel && start == 0L && receivedTag != null && total != null && total >= MIN_PARALLEL_RELEASE_BYTES &&
                    (advertisedRanges == null || advertisedRanges.equals("bytes", true))) {
                    // Close the header probe before opening the range workers; never download the whole body twice.
                    return@exchange BodyReceipt.Parallel(RangeRepresentation(total, receivedTag, endpoint))
                }
                val meter = ReleaseMeter(control, release.name, "下载中", start, total, detail)
                // Establish the response stream before touching a retained partial file.
                c.inputStream.use { input ->
                    w.writer(file, create = Files.notExists(file, NOFOLLOW_LINKS)).use { out ->
                        if (start == 0L) {
                            // Crash at any point must not pair an old prefix with a new validator.
                            set("sha256", null); index.save(w.state)
                            out.truncate(0)
                        } else releaseCheck(out.size() == start) { "Partial file changed before resume" }
                        out.position(start)
                        set("sha256", expected); set("etag", receivedTag); set("endpoint", endpoint)
                        set("total", total?.toString()); set("complete", null); set("ranges", null); index.save(w.state)
                        val pos = receiveBody(input, out, start, total, control, meter)
                        set("complete", "yes"); index.save(w.state)
                        meter.update(pos, finish = true)
                    }
                }
                BodyReceipt.Complete
            }
        }
    }
}
