// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import net.lingala.zip4j.ZipFile
import java.io.IOException
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Locale
import java.util.zip.CRC32

private const val MAX_EXPANDED = 32L shl 30
private val shortAlias = Regex("~[0-9]")

/** Only called while the completed download is pinned. All output is staged, CREATE_NEW and marked;
 * a pause can abandon extraction at ANY byte and restart it from the cached archive. */
internal fun extractRelease(w: ReleaseWorkspace, archive: Path, version: Path, control: TransferControl,
                            name: String, source: String, launcher: LauncherUpdateImage?, release: Release): Path {
    val bundle = w.dir.resolve("payload")
    val stage = bundle.resolve("app")
    control.report(TransferMeter(name, if (release.build?.adapter == DarnerAdapter) "准备安装" else "准备解压", detail = source))
    if (!Files.notExists(bundle, NOFOLLOW_LINKS)) w.remove(bundle, control::checkpoint)
    w.mkdir(bundle); w.mkdir(stage)
    val dirs = hashSetOf(bundle, stage)
    val files = hashSetOf<Path>()
    val entries = HashSet<String>()
    val hashes = mutableMapOf<Path, String>()
    w.check(archive, false)
    val darner = release.build?.adapter == DarnerAdapter
    if (darner) {
        val exe = stage.resolve("darner.exe")
        releaseCheck(Files.size(archive) > 0) { "Empty darner.exe" }
        files.add(exe)
        w.writer(exe, create = true).use { channel ->
            Files.newInputStream(archive, NOFOLLOW_LINKS).use { input ->
                val out = Channels.newOutputStream(channel)
                val block = ByteArray(128 * 1024)
                while (true) {
                    control.checkpoint()
                    val n = input.read(block)
                    if (n < 0) break
                    out.write(block, 0, n)
                }
            }
        }
    } else ZipFile(archive.toFile()).use { zip ->
        val headers = zip.fileHeaders
        releaseCheck(!zip.isSplitArchive && headers.size <= 100_000) { "Unsupported ZIP (split or too many entries)" }
        var total = 0L
        for (header in headers) {
            control.checkpoint()
            val n = header.uncompressedSize
            releaseCheck(n in 0..(MAX_EXPANDED - total) && (!header.isDirectory || n == 0L)) { "Invalid ZIP expansion size" }
            total += n
        }
        var done = 0L
        val meter = ReleaseMeter(control, name, "解压中", done, total, source)
        val buf = ByteArray(128 * 1024)
        for (header in headers) {
            control.checkpoint()
            val attrs = header.externalFileAttributes
            val type = attrs[3].toInt() and 0xf0
            val directory = header.isDirectory
            releaseCheck(!header.isEncrypted && (attrs[1].toInt() and 4) == 0 &&
                (type == 0 || type == (if (directory) 0x40 else 0x80))) { "Encrypted, linked or special ZIP entry" }
            val raw = header.fileName.replace('\\', '/')
            val path = if (directory) raw.removeSuffix("/") else raw
            val parts = path.split('/')
            releaseCheck(path.length <= 4096 && parts.size <= 100 &&
                parts.all { Releases.safePart(it) && !shortAlias.containsMatchIn(it) }) { "Unsafe ZIP path: $path" }
            releaseCheck(entries.add(path.lowercase(Locale.ROOT))) { "Duplicate ZIP entry: $path" }
            var parent = stage
            for (i in 0 until (if (directory) parts.size else parts.size - 1)) {
                parent = parent.resolve(parts[i])
                if (dirs.add(parent)) {
                    releaseCheck(dirs.size + files.size <= 240_000) { "Too many expanded paths" }
                    w.mkdir(parent)
                }
            }
            if (directory) continue
            val target = parent.resolve(parts.last())
            files.add(target)
            val crc = CRC32()
            val hash = launcher?.let { java.security.MessageDigest.getInstance("SHA-256") }
            var size = 0L
            zip.getInputStream(header).use { input ->
                Channels.newOutputStream(w.writer(target, create = true)).use { output ->
                    while (true) {
                        control.checkpoint()
                        val n = input.read(buf)
                        if (n < 0) break
                        size += n
                        releaseCheck(size <= header.uncompressedSize) { "ZIP entry larger than declared: $path" }
                        output.write(buf, 0, n); hash?.update(buf, 0, n); crc.update(buf, 0, n); done += n; meter.update(done)
                    }
                }
            }
            releaseCheck(size == header.uncompressedSize && crc.value == header.crc) { "Corrupt ZIP entry: $path" }
            if (hash != null) hashes[target] = java.util.HexFormat.of().formatHex(hash.digest())
        }
        meter.update(done, finish = true)
    }
    val image = launcher?.prepare(w, stage, dirs, files, hashes) ?: bundle
    val rel = when {
        launcher != null -> Path.of(LAUNCHER_EXE)
        darner -> Path.of("app/darner.exe")
        else -> {
            val installed = LarpAdapter.inspect(stage.resolve("Larp/bin/larp.exe"))
            releaseCheck(installed.build == release.build && installed.tag == release.tag) { "LarpCity 版本或显卡包不匹配" }
            Path.of("app/Larp/bin/larp.exe")
        }
    }
    control.report(TransferMeter(name, "发布安装", detail = source))
    for ((p, directory) in w.inventory(bundle, control::checkpoint)) {
        releaseCheck(if (directory) dirs.remove(p) else files.remove(p)) { "Unexpected staged entry: $p" }
    }
    releaseCheck(dirs.isEmpty() && files.isEmpty()) { "Staged files changed before install" }
    releaseDirs(version.parent, create = true)
    // On local Windows this is one same-volume MoveFileEx WITHOUT REPLACE_EXISTING.
    // Don't pre-create version (a failed move must be retryable). ATOMIC_MOVE is NOT a substitute:
    // its target replacement semantics are implementation-defined.
    releaseCheck(Files.notExists(version, NOFOLLOW_LINKS)) { "Install directory already exists: $version (not overwritten)" }
    control.beginCommit()
    w.check(image, true); releaseDirs(version.parent)
    Files.move(image, version)
    return version.resolve(rel)
}
