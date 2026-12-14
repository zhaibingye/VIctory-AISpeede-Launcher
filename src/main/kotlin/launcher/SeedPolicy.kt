// SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.util.UUID

internal enum class SeedMode { TIMED, RATIO, ALWAYS }
internal enum class SeedSource { AUTHORIZED, PAUSED, CANCELED, CLEARED }
internal enum class SeedIntent { RUN, HOLD, REMOVE }

internal data class SeedDemand(val running: Set<SeedPart>, val removed: Set<SeedPart> = emptySet()) {
    fun intent(part: SeedPart) = when (part) {
        in running -> SeedIntent.RUN
        in removed -> SeedIntent.REMOVE
        else -> SeedIntent.HOLD
    }
}

internal fun interface SeedControl {
    fun demand(): SeedDemand
    /** Acknowledges an observed native state, not a successful POST. REMOVE also ends the counter segment. */
    fun observed(part: SeedPart, intent: SeedIntent) {}
}

internal data class SeedPartStats(val uploaded: Long = 0, val total: Long = 0) {
    init { require(uploaded >= 0 && total >= 0) }
}

internal data class SeedStats(val nanos: Long = 0, val game: SeedPartStats = SeedPartStats(), val archive: SeedPartStats = SeedPartStats()) {
    init { require(nanos >= 0) }
    operator fun get(part: SeedPart) = when (part) { SeedPart.GAME -> game; SeedPart.ARCHIVE -> archive }
    fun cleared(part: SeedPart) = if (part == SeedPart.GAME) copy(game = SeedPartStats()) else copy(archive = SeedPartStats())
}

internal data class SeedPlan(
    val game: Path, val receipt: String, val mode: SeedMode, val minutes: Int, val gameRatio: Double, val archiveRatio: Double,
    val enabled: Boolean = true, val stats: SeedStats = SeedStats(),
    val gameSource: SeedSource = SeedSource.AUTHORIZED, val archiveSource: SeedSource = SeedSource.AUTHORIZED,
) {
    init {
        require(game.isAbsolute && game.normalize() == game && !game.root.toString().startsWith("\\\\") &&
            game.none { part -> part.toString().any { it.code < 32 } } && game.fileName.toString().equals(TorrentPayload.EXE, true))
        require(UUID.fromString(receipt).toString() == receipt)
        require(minutes > 0 && minutes <= Long.MAX_VALUE / 60_000_000_000L)
        for (part in SeedPart.entries) {
            require(targetRatio(part).let { it.isFinite() && it > 0 }) { "${part.title}的目标分享率须为有限正数。" }
            require(source(part) != SeedSource.CLEARED || stats[part] == SeedPartStats()) { "已清除的做种项含有无效计数。" }
        }
    }

    fun targetRatio(part: SeedPart) = when (part) { SeedPart.GAME -> gameRatio; SeedPart.ARCHIVE -> archiveRatio }
    fun reached(part: SeedPart, s: SeedStats = stats): Boolean = when (mode) {
        SeedMode.TIMED -> s.nanos >= minutes * 60_000_000_000L
        SeedMode.RATIO -> s[part].let { it.total > 0 && BigDecimal.valueOf(it.uploaded) >= BigDecimal.valueOf(targetRatio(part)) * BigDecimal.valueOf(it.total) }
        SeedMode.ALWAYS -> false
    }
    fun source(part: SeedPart) = if (part == SeedPart.GAME) gameSource else archiveSource
    fun withSource(part: SeedPart, source: SeedSource): SeedPlan {
        val next = if (source == SeedSource.CLEARED) stats.cleared(part) else stats
        return if (part == SeedPart.GAME) copy(gameSource = source, stats = next) else copy(archiveSource = source, stats = next)
    }
    fun included(part: SeedPart) = source(part) == SeedSource.AUTHORIZED || source(part) == SeedSource.PAUSED
    fun wanted(s: SeedStats = stats) = SeedPart.entries.filterTo(mutableSetOf()) { enabled && source(it) == SeedSource.AUTHORIZED && !reached(it, s) }
    fun demand() = SeedDemand(wanted(), SeedPart.entries.filterTo(mutableSetOf()) { !included(it) })
    fun complete() = SeedPart.entries.filter(::included).let { parts -> parts.isNotEmpty() && parts.all { reached(it) } }
    fun dormant() = SeedPart.entries.none { included(it) && !reached(it) }
    /** A subsequent one-source ADD must never revive other sources from a globally disarmed plan. */
    fun disarmed() = copy(enabled = false,
        gameSource = if (included(SeedPart.GAME) && !reached(SeedPart.GAME)) SeedSource.CANCELED else gameSource,
        archiveSource = if (included(SeedPart.ARCHIVE) && !reached(SeedPart.ARCHIVE)) SeedSource.CANCELED else archiveSource)
}

internal data class SeedPolicy(val uploadMiB: Int = 4, val plan: SeedPlan? = null, val needsRenewal: Boolean = false) {
    init {
        require(uploadMiB in 1..2047) { "上传限速必须在 1–2047 MiB/s 之间。" }
        require(!needsRenewal || plan == null)
    }
}

/** One meter per backend.run(). uploaded is a session counter starting at zero, NOT a fastresume lifetime total.
 * A decreasing counter starts a new segment; a confirmed detach ends it even if a re-added counter
 * starts higher than the old one. Never persist raw counters across backend runs.
 * Credit monotonic time between confirmed seeding samples only; never bridge an unobserved sleep/poll outage. */
internal class SeedMeter(initial: SeedStats) {
    var stats = initial
        private set
    private val raw = mutableMapOf<SeedPart, Long>()
    private var lastSeed: Long? = null

    fun detached(part: SeedPart) { raw.remove(part) }
    fun clear(part: SeedPart) { stats = stats.cleared(part); detached(part) }

    fun sample(s: SeedSample, now: Long) {
        fun next(part: SeedPart): SeedPartStats {
            val old = stats[part]
            val row = s.streams[part] ?: return old // not observed, not a reset
            // Positive totals come from verified metainfo, even in the pre-start (not seeding) report.
            require((!row.seeding || row.total > 0) && (row.total == 0L || old.total == 0L || old.total == row.total)) { "${part.title}已校验的载荷大小不一致。" }
            val prior = raw[part] ?: 0L
            val delta = if (row.uploaded >= prior) row.uploaded - prior else row.uploaded
            return SeedPartStats(Math.addExact(old.uploaded, delta), if (row.total > 0L) row.total else old.total)
        }
        val seeding = s.streams.values.any { it.seeding }
        val dt = lastSeed?.let { now - it } ?: 0L
        val credit = if (seeding && dt in 0..10_000_000_000L) dt else 0L
        stats = SeedStats(Math.addExact(stats.nanos, credit), next(SeedPart.GAME), next(SeedPart.ARCHIVE))
        for ((part, row) in s.streams) raw[part] = row.uploaded
        lastSeed = now.takeIf { seeding }
    }
}

/** A copied library setting is never consent. Pin both the canonical EXE path and the install generation;
 * hold the receipt read-only/non-replaceable for the lifetime of the verified backend run on Windows. */
internal fun <T> withSeedReceipt(game: Path, body: (String) -> T): T {
    require(game.isAbsolute && game == game.normalize() && game.fileName.toString().equals(TorrentPayload.EXE, true))
    require(Files.size(LocalFiles.file(game)) > 0) { "游戏入口为空。" }
    // Must select exactly the publication root that SeedInstall.locate verifies, never an incidental
    // .victory-install-id inside a nested executable directory.
    val root = generateSequence(game.parent) { it.parent }.take(130)
        .firstOrNull { it.fileName?.toString().equals(SeedInstall.NAME, true) } ?: error("未找到此游戏的本机安装目录。")
    val receipt = LocalFiles.file(root.resolve(TorrentPayload.RECEIPT))
    return FileChannel.open(receipt, READ, NOFOLLOW_LINKS, NOSHARE_WRITE, NOSHARE_DELETE).use { ch ->
        val n = ch.size(); require(n in 1..16384)
        val bytes = ByteBuffer.allocate(n.toInt())
        while (bytes.hasRemaining()) require(ch.read(bytes) > 0)
        val lines = bytes.array().decodeToString(throwOnInvalidSequence = true).split('\n')
        require(lines.size == 2 && UUID.fromString(lines[0]).toString() == lines[0] &&
            root.resolve(TorrentFiles.relative(lines[1])) == game) { "安装凭据与所选游戏不匹配。" }
        body(lines[0])
    }
}

/** Small local metadata only. Single writer per user (also between launcher processes); no library properties,
 * executable-side settings, payload hashes or network I/O. Reject duplicate/missing keys and unknown versions. */
internal class SeedPolicyStore(state: Path) : AutoCloseable {
    // Keep the original location and inter-process lock; replace old consent in place, not beside an armed v1 file.
    private val home = state.toAbsolutePath().normalize().resolve("seed-policy-v1")
    private val file = home.resolve("plan.txt")
    private var channel: FileChannel? = null

    fun open() {
        if (channel != null) return
        LocalFiles.directories(home)
        val lock = home.resolve("controller.lock")
        if (!Files.notExists(lock, NOFOLLOW_LINKS)) LocalFiles.file(lock)
        val ch = FileChannel.open(lock, CREATE, WRITE, NOFOLLOW_LINKS, NOSHARE_DELETE)
        try {
            requireNotNull(ch.tryLock()) { "另一个启动器正在管理此用户的做种计划。" }
            channel = ch
        } catch (e: Throwable) { ch.close(); throw e }
    }

    fun load(): SeedPolicy {
        check(channel != null)
        if (Files.notExists(file, NOFOLLOW_LINKS)) return SeedPolicy()
        val fields = mutableMapOf<String, String>()
        for (line in LocalFiles.read(file, 65536).removeSuffix("\n").split('\n')) {
            val at = line.indexOf('='); require(at > 0 && fields.put(line.substring(0, at), line.substring(at + 1)) == null)
        }
        val version = requireNotNull(fields.remove("version")) { "做种计划缺少字段：version" }
        val policy = when (version) {
            "1" -> migrateAggregate(fields)
            "2", "3" -> readParts(fields, version == "3")
            else -> throw IllegalArgumentException("未知的做种计划版本。")
        }
        if (version != "3") try { save(policy) } catch (e: Exception) {
            disarmAfterWriteFailure()
            throw e
        }
        return policy
    }

    // An aggregate record carries no consent for individual files. Preserve only
    // the preference and whether the user should be prompted for a new decision.
    private fun migrateAggregate(fields: MutableMap<String, String>): SeedPolicy {
        val limit = fields.remove("uploadMiB")?.toIntOrNull()?.takeIf { it in 1..2047 } ?: SeedPolicy().uploadMiB
        return SeedPolicy(limit, needsRenewal = fields.remove("enabled") != "false" || fields.isNotEmpty())
    }

    private fun readParts(fields: MutableMap<String, String>, hasSources: Boolean): SeedPolicy {
        fun take(name: String) = requireNotNull(fields.remove(name)) { "做种计划缺少字段：$name" }
        fun source(name: String) = if (hasSources) SeedSource.valueOf(take(name)) else SeedSource.AUTHORIZED
        val limit = take("uploadMiB").toInt()
        val enabled = take("enabled").toBooleanStrict()
        val needsRenewal = take("needsRenewal").toBooleanStrict()
        fun partStats(prefix: String) = SeedPartStats(take("${prefix}Uploaded").toLong(), take("${prefix}Total").toLong())
        val plan = if (!enabled && fields.isEmpty()) null else SeedPlan(Path.of(take("exe")), take("receipt"),
            SeedMode.valueOf(take("mode")), take("minutes").toInt(), take("gameRatio").toDouble(), take("archiveRatio").toDouble(), enabled,
            SeedStats(take("nanos").toLong(), partStats("game"), partStats("archive")),
            source("gameSource"), source("archiveSource"))
        require(fields.isEmpty())
        return SeedPolicy(limit, plan?.let { if (it.enabled) it else it.disarmed() }, needsRenewal)
    }

    fun save(policy: SeedPolicy) {
        check(channel != null)
        LocalFiles.save(file, buildString {
            appendLine("version=3"); appendLine("uploadMiB=${policy.uploadMiB}"); appendLine("enabled=${policy.plan?.enabled == true}")
            appendLine("needsRenewal=${policy.needsRenewal}")
            policy.plan?.let { p ->
                appendLine("exe=${p.game}"); appendLine("receipt=${p.receipt}"); appendLine("mode=${p.mode}"); appendLine("minutes=${p.minutes}")
                appendLine("gameRatio=${p.gameRatio}"); appendLine("archiveRatio=${p.archiveRatio}"); appendLine("nanos=${p.stats.nanos}")
                appendLine("gameUploaded=${p.stats.game.uploaded}"); appendLine("gameTotal=${p.stats.game.total}")
                appendLine("archiveUploaded=${p.stats.archive.uploaded}"); appendLine("archiveTotal=${p.stats.archive.total}")
                appendLine("gameSource=${p.gameSource}"); appendLine("archiveSource=${p.archiveSource}")
            }
        })
    }

    // A failed replace must not leave a previous opt-in silently armed. Touch only our own locked metadata file.
    fun disarmAfterWriteFailure() {
        check(channel != null)
        if (!Files.notExists(file, NOFOLLOW_LINKS)) Files.delete(LocalFiles.file(file))
    }

    override fun close() { channel?.close(); channel = null }
}
