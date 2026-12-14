// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

internal const val MIN_PARALLEL_RELEASE_BYTES = 4L shl 20
internal val releaseContentRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
internal val releaseETag = Regex("\"[!#-~]{0,512}\"") // strong ETags only
internal fun endpointKey(c: HttpsURLConnection) = releaseHash((c.url.host + ":" + c.url.port + c.url.path).toByteArray(UTF_8))

internal data class RangeRepresentation(val total: Long, val tag: String, val endpoint: String)
internal class RangeUnavailable(detail: String) : IOException(detail)

/** Parallel HTTP only. Each range writes its own byte interval through the SAME owned file handle.
 * A file size equal to the total does not prove coverage. Only the joined positions do. */
internal class ReleaseRanges(val representation: RangeRepresentation, offsets: List<Long>? = null) {
    private val boundaries = List(RELEASE_RANGE_WORKERS + 1) { representation.total * it / RELEASE_RANGE_WORKERS }
    private val next = AtomicLongArray((offsets ?: boundaries.dropLast(1)).toLongArray())
    fun positions(): List<Long> = List(next.length()) { next.get(it) }
    fun finished() = (0 until next.length()).all { next.get(it) == boundaries[it + 1] }
    private fun done() = (0 until next.length()).sumOf { i -> next.get(i) - boundaries[i] }

    fun consistentWith(size: Long): Boolean = next.length() == RELEASE_RANGE_WORKERS && size in 0..representation.total &&
        positions().withIndex().all { (i, offset) ->
            offset in boundaries[i]..boundaries[i + 1] && (offset == boundaries[i] || offset <= size)
        }

    fun receive(name: String, detail: String, url: String, proxy: Boolean, out: FileChannel, control: TransferControl,
                open: (URI) -> HttpsURLConnection) {
        val pending = (0 until next.length()).filter { next.get(it) < boundaries[it + 1] }
        if (pending.isEmpty()) return
        val meter = ReleaseMeter(control, name, "下载中", done(), representation.total, "$detail · ${pending.size} 线程")
        val failure = AtomicReference<Throwable>()
        fun active() {
            control.checkpoint()
            if (failure.get() != null) throw CancellationException("Another range did not complete")
        }
        val guardedOpen: (URI) -> HttpsURLConnection = { uri -> active(); open(uri) }
        val threads = pending.map { i ->
            Thread({
                try {
                    active()
                    val start = next.get(i)
                    val end = boundaries[i + 1]
                    val headers = mapOf("Range" to "bytes=$start-${end - 1}", "If-Range" to representation.tag)
                    DownloadHttp.exchange(url, proxy, HttpContent.RELEASE_FILE, control, headers, guardedOpen) { c, status ->
                        active()
                        if (status in setOf(200, 400, 405, 416, 501)) throw RangeUnavailable("下载源不接受分段请求（HTTP $status）")
                        releaseCheck(status == 206) { "分段请求失败：HTTP $status" }
                        val header = releaseContentRange.matchEntire(c.getHeaderField("Content-Range").orEmpty())?.groupValues
                        val length = c.contentLengthLong
                        if (header?.get(1)?.toLongOrNull() != start || header.get(2).toLongOrNull() != end - 1 ||
                            header.get(3).toLongOrNull() != representation.total ||
                            (length >= 0 && length != end - start) || c.getHeaderField("ETag") != representation.tag ||
                            endpointKey(c) != representation.endpoint || c.getHeaderField("Content-Encoding")?.equals("identity", true) == false) {
                            throw RangeUnavailable("下载源的分段范围或校验标识不一致")
                        }
                        c.inputStream.use { input ->
                            val buffer = ByteArray(128 * 1024)
                            var pos = start
                            while (true) {
                                active()
                                val n = input.read(buffer)
                                active()
                                if (n < 0) break
                                if (n == 0) continue
                                releaseCheck(n <= end - pos) { "分段响应超过请求范围" }
                                val bytes = ByteBuffer.wrap(buffer, 0, n)
                                while (bytes.hasRemaining()) {
                                    active()
                                    val written = out.write(bytes, pos)
                                    releaseCheck(written > 0) { "分段写入未完成" }
                                    pos += written
                                }
                                next.set(i, pos)
                                // A progress value cannot go backwards when updates from workers race.
                                synchronized(meter) { meter.update(done()) }
                            }
                            releaseCheck(pos == end) { "分段响应不完整（$pos / $end）" }
                        }
                    }
                } catch (e: Throwable) { failure.compareAndSet(null, e) }
            }, "victory-release-range-${i + 1}")
        }
        var interrupted = false
        try { threads.forEach(Thread::start) }
        catch (e: Throwable) { failure.compareAndSet(null, e) }
        finally {
            // Never release/reuse the workspace while a sibling still has an output handle.
            // Interrupting a FileChannel writer would close the shared handle, so stop cooperatively.
            for (thread in threads) while (thread.isAlive) {
                try { thread.join() }
                catch (e: InterruptedException) {
                    interrupted = true
                    failure.compareAndSet(null, InterruptedIOException("分段下载已中断").apply { initCause(e) })
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
        control.checkpoint()
        failure.get()?.let { throw it }
        releaseCheck(finished()) { "有未完成的下载分段" }
        meter.update(representation.total, finish = true)
    }
}
