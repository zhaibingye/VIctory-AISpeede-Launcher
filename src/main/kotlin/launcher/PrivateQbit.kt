// SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.time.Instant
import java.util.UUID
import javax.swing.SwingUtilities

/** These handles never come from disk. The DLL and bundled tools are part of the trusted application image. */
internal object QbitKernel {
    private var loaded: Path? = null
    @Synchronized fun load(tools: Path) {
        val dll = TorrentFiles.file(tools.toAbsolutePath().normalize().resolve("private-qbit.dll"))
        if (dll == loaded) return
        check(loaded == null) { "Private qBittorrent runtime changed during launch" }
        try { System.load(dll.toString()) } catch (e: UnsatisfiedLinkError) { throw IOException("Cannot load the Windows x64 private process guard: $dll", e) }
        loaded = dll
    }
    external fun spawn(exe: String, profile: String, name: String, port: Int, result: LongArray)
    external fun waitExit(process: Long, ms: Int): Boolean
    external fun finish(job: Long, process: Long)
    external fun candidates(): LongArray
    external fun inspect(pid: Long): Array<String>?
    external fun waitMatch(pid: Long, born: Long, ms: Int): Boolean
    external fun stopMatch(pid: Long, born: Long, exe: String, profile: String, name: String, port: Int)
}

// JDK 17's Windows ProcessHandle.Info.startInstant has millisecond resolution. Preserve exact native creation
// time as well for new records. compare-and-stop on the native side ALWAYS uses the exact FILETIME.
private fun started(ticks: Long): String = Instant.ofEpochMilli(ticks / 10000L - 11644473600000L).toString()

internal class ContainedQbit {
    private val handles = LongArray(4)
    val pid get() = handles[2]
    val born get() = handles[3]
    val startTime get() = started(born)
    fun launch(exe: Path, profile: Path, name: String, port: Int) =
        QbitKernel.spawn(exe.toString(), profile.toString(), name, port, handles)
    @Synchronized fun exited(ms: Int = 0) = handles[0] == 0L || QbitKernel.waitExit(handles[1], ms)
    @Synchronized fun finish() {
        if (handles[0] != 0L) {
            QbitKernel.finish(handles[0], handles[1]); handles[0] = 0L
        }
    }
}

internal object PrivateQbit {
    private var runtime: QbitRuntime.Lease? = null
    private var live: TorrentClient? = null
    private var previousState: Path? = null
    private fun offEdt() = check(!SwingUtilities.isEventDispatchThread()) { "Checking or stopping private qBittorrent must run off the UI thread" }

    private inline fun <T> locked(body: () -> T): T {
        offEdt() // before even waiting for the launch mutex
        return synchronized(this, body)
    }

    fun start(exe: Path, job: Path, active: () -> Unit, prepare: ((TorrentClient) -> Unit) -> TorrentClient): TorrentClient = locked {
        require(exe.isAbsolute && exe.normalize() == exe && job.isAbsolute && job.normalize() == job)
        check(live == null && runtime == null) { "A private qBittorrent session already exists" }
        runtime = QbitRuntime.open(exe, active)
        try {
            QbitKernel.load(exe.parent)
            // Don't overwrite a prior control.json or private INI while a legacy client could still own them.
            recover(exe, previousState ?: stateDir, job)
            active()
            prepare { client ->
                checkNotNull(runtime).confirmBeforeStart()
                live = client // register BEFORE spawn, including a failed control-record write
            }
        } catch (e: Throwable) {
            try { live?.close() } catch (stop: Throwable) { stop.addSuppressed(e); throw stop }
            throw e
        } finally {
            // If kernel teardown failed, keep both owner and lease for the shutdown barrier's retry.
            if (live == null) releaseRuntime()
        }
    }

    private fun releaseRuntime() {
        val lease = runtime; runtime = null; lease?.close()
    }

    fun close(client: TorrentClient): Unit = locked {
        client.stopOwned()
        if (live === client) { live = null; releaseRuntime() }
    }

    /** Enter only after the singleton's task producers have been quiesced. Throws unless all private sessions
     * were confirmed gone. A stale/missing PID is never deletion authority (here or for TorrentOwnership).
     * Call on a worker at startup, before launch and on exit, even if the controller has no active plan. */
    fun ensureStopped(tools: Path, state: Path): Unit = locked {
        live?.close()
        val root = state.toAbsolutePath().normalize(); previousState = root
        val exe = tools.toAbsolutePath().normalize().resolve("qbittorrent.exe")
        QbitKernel.load(exe.parent); recover(exe, root, null)
    }

    private data class Match(val pid: Long, val born: Long, val profile: Path, val id: String, val port: Int, val name: String)
    private fun recover(exe: Path, state: Path, currentJob: Path?) {
        // Read the bounded OS process snapshot, NOT arbitrary destinations, profile contents or huge ledgers.
        // A second pass after a recovery also handles a process exiting during inspection. No disk changes.
        repeat(2) { pass ->
            var count = 0
            for (pid in QbitKernel.candidates()) {
                val info = QbitKernel.inspect(pid) ?: continue
                val born = info[0].toLong(); val image = Path.of(info[1]); val args = info.drop(2)
                val profile = args.firstNotNullOfOrNull { arg ->
                    if (!arg.startsWith("--profile=")) null else runCatching { Path.of(arg.substringAfter('=')) }.getOrNull()
                        ?.takeIf { it.isAbsolute && it.fileName?.toString().equals("profile", true) &&
                            (it.parent == currentJob || it.normalize().startsWith(state)) }
                } ?: continue // includes a user's normal session, even if it uses the bundled executable
                require(++count <= 8) { "Too many private qBittorrent candidates" }
                try {
                    require(pass == 0 && profile == profile.normalize() && image == exe && args.size == 6 &&
                        args[0] == exe.toString() && args[1] == "--profile=$profile" && args[2].startsWith("--configuration=Victory") &&
                        args[3].startsWith("--webui-port=") && args[4] == "--confirm-legal-notice" && args[5] == "--no-splash")
                    val name = args[2].substringAfter('='); val digits = name.removePrefix("Victory")
                    require(digits.matches(Regex("[0-9a-f]{32}")))
                    val id = "${digits.take(8)}-${digits.substring(8,12)}-${digits.substring(12,16)}-${digits.substring(16,20)}-${digits.substring(20)}"
                    val port = args[3].substringAfter('=').toInt(); require(port in 1..65535)
                    val m = Match(pid, born, profile, id, port, name)
                    if (confirmRecord(m, state)) {
                        // A new-format session was atomically contained. The singleton ensures its owner
                        // is gone; wait for kernel rundown rather than treating disk metadata as authority.
                        require(QbitKernel.waitMatch(pid, born, 5000)) { "Private job still active" }
                    } else {
                        // Legacy clients have no trusted authenticated connection in this JVM. Do not reuse a
                        // port/password from disk to send shutdown to someone's WebUI. Stop only the pinned handle.
                        QbitRuntime.open(exe, {}).use { QbitKernel.stopMatch(pid, born, exe.toString(), profile.toString(), name, port) }
                    }
                } catch (e: Exception) {
                    // The old JVM may have died between atomic job creation and writing control.json.
                    // Allow bounded kernel rundown; never kill on partial evidence.
                    if (!QbitKernel.waitMatch(pid, born, 500)) throw IOException(
                        "无法确认或停止旧的独立 qBittorrent（PID $pid，$profile）。请核查该实例并手动关闭；未按名称或记录中的 PID 强制结束进程。", e)
                }
            }
            if (count == 0) return
        }
    }

    private fun confirmRecord(m: Match, state: Path): Boolean {
        val job = m.profile.parent; val home = job.parent
        val control = JsonParser.parseString(TorrentFiles.read(job.resolve("control.json"))).asJsonObject
        require(control["pid"]?.toString() == m.pid.toString() && control["started"]?.asString == started(m.born))
        TorrentFiles.directories(m.profile.resolve("qBittorrent_${m.name}").resolve("config"), false)
        when {
            // All contained sessions, including dedicated seed profiles. The original kernel owner normally
            // closed with the old JVM; any leftover check must also match its precise generation and job record.
            control.has("jobTicks") -> require(job.startsWith(state) && control["jobTicks"].toString() == m.born.toString() &&
                control["id"].asString == m.id && control["port"].asInt == m.port && control["profile"].asString == m.profile.toString())
            home == state.resolve("torrent-install-v2") -> {
                val key = job.fileName.toString().removeSuffix("-${m.id}"); require(job.fileName.toString() == "$key-${m.id}" && key.matches(Regex("[a-f0-9]{64}")))
                // This writer's manifest starts with version/id. Never load a potentially huge assets map.
                val manifest = TorrentFiles.file(home.resolve("$key.json"))
                val prefix = Files.newInputStream(manifest, NOFOLLOW_LINKS).use { it.readNBytes(4096) }.toString(Charsets.UTF_8)
                JsonReader(prefix.reader()).use { r ->
                    r.beginObject()
                    require(r.nextName() == "version" && r.nextInt() == 1 && r.nextName() == "id" && r.nextString() == m.id)
                }
                val ads = Files.getFileAttributeView(job, UserDefinedFileAttributeView::class.java, NOFOLLOW_LINKS)
                val mark = "VictoryTorrentOwner2"; require(ads.size(mark) == 73)
                val buf = ByteBuffer.allocate(73); require(ads.read(mark, buf) == 73)
                val value = buf.array().toString(Charsets.US_ASCII)
                require(value.startsWith("${m.id}:") && UUID.fromString(value.substringAfter(':')).toString() == value.substringAfter(':'))
            }
            home == state.resolve("torrent-install-v1") -> {
                require(job.fileName.toString() == m.id && control["port"]?.asInt == m.port)
                // v1 used <destination hash>.id -> UUID (not a v2 filename and not an ADS mark).
                var entries = 0; var ids = 0
                require(Files.newDirectoryStream(home).use { files -> files.any { p ->
                    require(++entries <= 2048) { "Too many legacy state entries" }
                    if (!p.fileName.toString().matches(Regex("[a-f0-9]{64}\\.id"))) false else {
                        require(++ids <= 256) { "Too many legacy records" }
                        TorrentFiles.read(p, 128) == m.id
                    }
                } })
            }
            else -> error("Unknown private profile layout")
        }
        return control.has("jobTicks")
    }
}
