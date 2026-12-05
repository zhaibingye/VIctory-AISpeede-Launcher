// SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CancellationException

/** Version 2 describes an installer-owned pair, not permission to upload. Version 1 described only
 * the game; it is never upgraded, adopted, or used as a reason to start a client. */
internal object SeedInstall {
    const val HASH = "465d6a0eac381e68ca77115f44f19f0c968b9590"
    const val ARCHIVE_HASH = "63f14810a30e8263d58a15468a3ad3a501ce8c57"
    const val NAME = "GTA6.Xbox.v1.0.2.1-CYBERLEEK"
    const val ZIP = "early_xmas.zip"
    fun key(dest: Path): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(TorrentFiles.key(dest).toByteArray()))

    fun capture(o: TorrentOwnership, exe: Path, gameEntries: List<TorrentEntry>, archiveEntries: List<TorrentEntry>, zip: TorrentEntry,
                gameHash: String, archiveHash: String, active: () -> Unit, log: (String) -> Unit) {
        require(!o.sealed); o.prepared = false; active()
        val game = o.work.resolve("game"); val archive = o.work.resolve("archive")
        require(zip in archiveEntries && zip.rel.fileName.toString().equals(ZIP, true) && zip.size > 0)
        fun create(path: Path, bytes: ByteArray) {
            val out = Files.newOutputStream(path, CREATE_NEW, WRITE, NOFOLLOW_LINKS)
            try { out.use { it.write(bytes) } } finally { o.created(path) }
        }
        val m = JsonObject().apply {
            addProperty("version", 2); addProperty("id", o.id)
            addProperty("gameHash", gameHash); addProperty("archiveHash", archiveHash)
            addProperty("exe", exe.toString().replace('\\', '/')); addProperty("archiveRel", zip.rel.toString().replace('\\', '/'))
            addProperty("imageStamp", o.fingerprint(o.image)); addProperty("exeStamp", o.fingerprint(o.image.resolve(exe)))
            addProperty("receiptStamp", o.fingerprint(o.image.resolve(TorrentPayload.RECEIPT)))
            addProperty("gameStamp", o.fingerprint(game)); addProperty("archiveStamp", o.fingerprint(archive))
            addProperty("zipStamp", o.fingerprint(archive.resolve(zip.rel)))
        }
        // The encrypted ZIP stays exactly where qBit downloaded it. Neither missing/unsupported
        // metainfo nor disabled seeding is a reason to delete it or to abandon publication.
        fun captureOne(role: String, hash: String, entries: List<TorrentEntry>, local: Path) {
            val backup = o.job.resolve("profile/qBittorrent_Victory${o.id.replace("-", "")}/data/BT_backup/$hash.torrent")
            o.fingerprint(backup)
            val meta = SeedMetadata.read(backup, hash, active)
            require(meta.layout == entries) { "$role .torrent 与下载布局不符" }
            for (entry in entries) { active(); o.fingerprint(o.work.resolve(role).resolve(entry.rel)) }
            create(local, meta.torrent)
            m.addProperty("${role}Total", meta.total); m.addProperty("${role}MetaStamp", o.fingerprint(local))
        }
        val ready = try {
            require(archiveEntries.singleOrNull() == zip) { "程序种子不是单一原始 ZIP，不会共享其他文件" }
            captureOne("game", gameHash, gameEntries, o.seedMeta)
            captureOne("archive", archiveHash, archiveEntries, o.archiveMeta)
            true
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { log("无法准备双任务做种：${e.message}。游戏仍可安装并保留原始 ZIP，不会补下载。"); false }
        try { create(o.seedManifest, m.toString().toByteArray()); o.prepared = ready }
        catch (e: java.io.IOException) {
            // A missing descriptor/manifest cannot authorize cleanup or seeding. The install path
            // still reports the verified ZIP directly, even if later offline lookup is unavailable.
            log("无法保存做种清单，已停用做种：${e.message}")
        }
    }

    /** Post-commit cleanup is never purge. Without BOTH verified layouts, leave both originals alone.
     * Legacy or missing markers are read-only and cannot authorize any cleanup or new seed scope. */
    fun clean(o: TorrentOwnership, gameHash: String, archiveHash: String) {
        require(o.sealed)
        if (Files.notExists(o.seedManifest, NOFOLLOW_LINKS)) return
        o.fingerprint(o.seedManifest)
        val m = manifest(o.seedManifest)
        if (m["version"].asInt != 2) return
        require(m["id"].asString == o.id && m["gameHash"].asString == gameHash && m["archiveHash"].asString == archiveHash)
        val game = o.work.resolve("game"); val archive = o.work.resolve("archive")
        val keep = mutableSetOf(o.work, game, archive, o.job, o.seedManifest)
        if (o.prepared) keep.addAll(listOf(o.seedMeta, o.archiveMeta))
        // The download preflight reserves these two exact native sidecar names, so even without
        // captured metadata they cannot name a payload. As always, remove() checks ownership.
        val caches = setOf(game.resolve(".$gameHash.parts"), archive.resolve(".$archiveHash.parts"))
        o.remove { it in caches || (it !in keep && !it.startsWith(game) && !it.startsWith(archive) && !it.startsWith(o.seedClient)) }
        if (o.prepared) {
            val zipRel = archiveRel(m)
            for ((root, path, hash) in listOf(Triple(archive, o.archiveMeta, archiveHash), Triple(game, o.seedMeta, gameHash))) {
                o.fingerprint(path); val layout = SeedMetadata.readLocal(path, hash).layout
                if (root == archive) require(layout.single().rel == zipRel)
                for (entry in layout) {
                    var p = root.resolve(entry.rel)
                    while (keep.add(p)) p = p.parent
                }
            }
            o.remove { it !in keep && !it.startsWith(o.seedClient) }
        }
        o.verify({}, requireComplete = true)
    }

    data class Located(val home: Path, val record: Path, val dest: Path, val job: Path, val id: String,
                       val zip: Path, val prepared: Boolean, val manifest: JsonObject) {
        val work = dest.resolve(".victory-download-$id")
        val game = work.resolve("game"); val archive = work.resolve("archive")
    }
    private fun manifest(p: Path) = JsonParser.parseString(TorrentFiles.read(p, 64L * 1024)).asJsonObject
    private fun archiveRel(m: JsonObject) = TorrentFiles.relative(m["archiveRel"].asString).also {
        require(it.fileName.toString().equals(ZIP, true)) { "程序压缩包名称不符" }
    }

    /** Cheap, offline, bounded lookup. No directory scans, payload reads or (re)creation of files. */
    fun archivePath(state: Path, selectedExe: Path): Path? = try { publication(state, selectedExe).zip } catch (_: Exception) { null }

    private fun publication(state: Path, selected: Path): Located {
        val exe = selected.toAbsolutePath().normalize(); TorrentFiles.file(exe)
        require(exe.fileName.toString().equals(TorrentPayload.EXE, true))
        val final = generateSequence(exe.parent) { it.parent }.take(130).firstOrNull { it.fileName?.toString().equals(NAME, true) }
            ?: error("此游戏不是启动器发布的完整安装")
        val receipt = final.resolve(TorrentPayload.RECEIPT); val fields = TorrentFiles.read(receipt).split('\n'); require(fields.size == 2)
        val id = UUID.fromString(fields[0]).toString(); require(id == fields[0]); val rel = TorrentFiles.relative(fields[1]); require(final.resolve(rel) == exe)
        val dest = final.parent; val home = state.toAbsolutePath().normalize().resolve("torrent-install-v2"); val k = key(dest)
        val record = TorrentFiles.file(home.resolve("$k.json"))
        val header = Files.newInputStream(record, NOFOLLOW_LINKS).use { it.readNBytes(256) }
        val (prepared, compact) = JsonReader(header.inputStream().reader(Charsets.UTF_8)).use { r ->
            r.beginObject(); require(r.nextName() == "version")
            val version = r.nextInt()
            require(version in 1..2 && r.nextName() == "id" && r.nextString() == id && r.nextName() == "sealed" && r.nextBoolean() &&
                r.nextName() == "prepared") { "当前安装代或发布状态不匹配" }
            r.nextBoolean() to (version == 2)
        }
        val job = TorrentFiles.directories(torrentJobPath(record, id, compact), false)
        val marker = TorrentFiles.file(job.resolve("seed.json")); torrentStamp(id, marker)
        val m = manifest(marker)
        require(m["version"].asInt == 2 && m["id"].asString == id) { "不是支持双任务的安装清单" }
        val archive = TorrentFiles.directories(dest.resolve(".victory-download-$id/archive"), false)
        val zip = TorrentFiles.file(archive.resolve(archiveRel(m)))
        require(TorrentFiles.relative(m["exe"].asString) == rel && m["imageStamp"].asString == torrentStamp(id, final) &&
            m["receiptStamp"].asString == torrentStamp(id, receipt) && m["exeStamp"].asString == torrentStamp(id, exe) &&
            m["archiveStamp"].asString == torrentStamp(id, archive) && m["zipStamp"].asString == torrentStamp(id, zip)) {
            "安装回执或原始 ZIP 已变更"
        }
        return Located(home, record, dest, job, id, zip, prepared, m)
    }

    fun locate(state: Path, selected: Path, gameHash: String, archiveHash: String): Located = publication(state, selected).also { loc ->
        val m = loc.manifest
        require(loc.prepared && m["gameHash"].asString == gameHash && m["archiveHash"].asString == archiveHash &&
            m["gameTotal"].asLong > 0 && m["archiveTotal"].asLong == Files.size(loc.zip) && m["archiveTotal"].asLong > 0 &&
            m["gameStamp"].asString == torrentStamp(loc.id, TorrentFiles.directories(loc.game, false)) &&
            listOf("game", "archive").all { m["${it}MetaStamp"].asString == torrentStamp(loc.id, TorrentFiles.file(loc.job.resolve("$it.torrent"))) } &&
            Files.notExists(loc.job.resolve("profile"), NOFOLLOW_LINKS)) { "双任务做种数据不可用或安装待清理" }
    }
}
