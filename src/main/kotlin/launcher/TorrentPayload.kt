package launcher

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.FileHeader
import java.io.IOException
import java.io.InputStream
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** The image is itself the scratch area. Build a fresh one on each attempt; never write into an install. */
internal object TorrentPayload {
    const val EXE = "game_scarlett_master.exe"
    const val RECEIPT = ".victory-install-id"
    private const val MAX_EXPANDED = 128L * 1024 * 1024 * 1024

    fun assemble(o: TorrentOwnership, game: Path, entries: List<TorrentEntry>, archive: Path,
                 active: () -> Unit, report: (TransferMeter) -> Unit): Path {
        val image = o.image
        require(Files.notExists(image, NOFOLLOW_LINKS)) { "Staging image already exists: $image" }
        o.mkdir(image)
        val top = entries.firstOrNull()?.rel?.getName(0) ?: Path.of("")
        val wrapped = entries.all { active(); it.rel.nameCount > 1 && it.rel.getName(0) == top }
        val base = entries.associateBy { active(); if (wrapped) top.relativize(it.rel) else it.rel }
        val roots = base.keys.filter { it.fileName.toString().equals(EXE, true) }
        require(roots.size <= 1) { "Ambiguous executable in game torrent" }
        val manifests = base.keys.filter { it.fileName.toString().lowercase() in setOf("microsoftgame.config", "appxmanifest.xml") }
            .map { it.parent ?: Path.of("") }.distinct()
        val overlayRoot = if (roots.isNotEmpty()) roots.single().parent ?: Path.of("") else {
            require(manifests.size <= 1) { "存在多个游戏清单目录，无法安全确定程序文件应放在哪里。" }
            manifests.singleOrNull() ?: Path.of("")
        }
        val pw = "thankyoucyberleek".toCharArray()
        try {
            ZipFile(TorrentFiles.file(archive).toFile(), pw).use { zip ->
                require(!zip.isSplitArchive && zip.isEncrypted) { "Expected a single encrypted payload ZIP" }
                val headers = zip.fileHeaders
                require(headers.size in 1..100000) { "Invalid payload entry count" }
                val overlays = LinkedHashMap<Path, FileHeader>()
                val directories = mutableSetOf<Path>()
                val paths = headers.map { h ->
                    active(); require(!special(h)) { "Special ZIP entry: ${h.fileName}" }
                    val name = h.fileName.replace('\\', '/')
                    TorrentFiles.relative(if (h.isDirectory) name.removeSuffix("/") else name) to h
                }
                val programs = paths.filter { (p, h) -> !h.isDirectory && p.fileName.toString().equals(EXE, true) }
                require(programs.size <= 1) { "Multiple game executables in ZIP" }
                val wrapper = programs.singleOrNull()?.first?.parent
                var total = 0L
                for ((rel, h) in paths) {
                    active(); if (wrapper != null && h.isDirectory && wrapper.startsWith(rel)) continue
                    require(wrapper == null || rel.startsWith(wrapper)) { "Ambiguous ZIP layout outside the program directory: $rel" }
                    val out = overlayRoot.resolve(wrapper?.relativize(rel) ?: rel)
                    require(out !in overlays && out !in directories) { "Duplicate ZIP entry: $rel" }
                    if (h.isDirectory) directories.add(out) else {
                        require(h.uncompressedSize in 0..(MAX_EXPANDED - total)) { "Payload exceeds extraction budget" }
                        total += h.uncompressedSize; overlays[out] = h
                    }
                }
                require(overlays.isNotEmpty()) { "Empty payload" }
                val files = base.keys + overlays.keys
                val receipt = Path.of(RECEIPT)
                require(receipt !in files && receipt !in directories) { "Reserved installer name in payload" }
                for (rel in files + directories.toList()) {
                    active(); var parent = rel.parent
                    while (parent != null) {
                        require(parent !in files && parent != receipt) { "File/directory conflict: $rel" }
                        directories.add(parent); parent = parent.parent
                    }
                }
                require(files.none { it in directories }) { "File/directory conflict" }
                val exe = files.singleOrNull { it.fileName.toString().equals(EXE, true) }
                    ?: throw IOException("Expected exactly one $EXE in the assembled game")
                for ((rel, file) in base) if (rel !in overlays) total = Math.addExact(total, file.size)
                var done = 0L
                var next = System.nanoTime()
                fun meter(offset: Long, detail: String, force: Boolean = false) {
                    if (force || System.nanoTime() >= next) {
                        report(TransferMeter("安装文件", "组装", done + offset, total, detail = detail))
                        next = System.nanoTime() + 200_000_000L
                    }
                }
                meter(0, "准备目录", true)
                for (dir in directories) { active(); o.mkdir(image.resolve(dir)) }
                fun copy(input: InputStream, rel: Path, size: Long) {
                    val target = image.resolve(rel)
                    TorrentFiles.directories(target.parent, false)
                    require(Files.getFileStore(image).usableSpace >= size) { "Insufficient space for $rel" }
                    var opened = false
                    try { checkedCopy(input, target, size, active, { if (rel != receipt) meter(it, rel.toString()) }, { opened = true }) }
                    finally { if (opened) o.created(target) } // includes short writes, CRC failures, and interrupts
                }
                for ((rel, h) in overlays) {
                    active(); zip.getInputStream(h).use { copy(it, rel, h.uncompressedSize) }; done += h.uncompressedSize
                }
                for ((rel, entry) in base) {
                    active(); if (rel in overlays) continue
                    val target = image.resolve(rel)
                    val source = TorrentFiles.file(game.resolve(entry.rel))
                    require(Files.size(source) == entry.size) { "Game file size changed: $source" }
                    TorrentFiles.directories(target.parent, false)
                    val linked = try { Files.createLink(target, source); true }
                    catch (e: FileAlreadyExistsException) { throw e }
                    catch (_: FileSystemException) { false }
                    catch (_: UnsupportedOperationException) { false }
                    if (linked) o.created(target) else Files.newInputStream(source, NOFOLLOW_LINKS).use { copy(it, rel, entry.size) }
                    done += entry.size; meter(0, rel.toString())
                }
                require(Files.size(TorrentFiles.file(image.resolve(exe))) > 0) { "Game executable is empty" }
                val bytes = "${o.id}\n${exe.toString().replace('\\', '/')}".toByteArray()
                bytes.inputStream().use { copy(it, receipt, bytes.size.toLong()) }
                meter(0, "组装完成", true)
                return exe
            }
        } finally { pw.fill('\u0000') }
    }

    private fun special(h: FileHeader): Boolean {
        val a = h.externalFileAttributes ?: return false
        if (a.size != 4) return true
        val unixType = (a[3].toInt() and 0xf0) ushr 4
        val reparse = a[1].toInt() and 4 != 0
        return reparse || unixType !in setOf(0, 4, 8) || (unixType == 4 && !h.isDirectory) || (unixType == 8 && h.isDirectory)
    }
}
