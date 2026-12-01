package launcher

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE

/** Authenticate the original bencoded info bytes (not a decoded/re-encoded dictionary). Only v1,
 * original UTF-8 paths and ordinary files/BEP47 zero pads are supported. Unsupported != incomplete install. */
internal class SeedMetadata private constructor(val torrent: ByteArray, private val files: List<File>,
                                                private val pieceSize: Int, private val hashes: ByteArray) {
    private data class File(val entry: TorrentEntry, val pad: Boolean)
    val layout = files.filterNot { it.pad }.map { it.entry }
    val total = layout.fold(0L) { n, e -> Math.addExact(n, e.size) }
    val paddedTotal = files.fold(0L) { n, f -> Math.addExact(n, f.entry.size) }
    val count get() = hashes.size / 20

    /** Hold mandatory Windows sharing restrictions on every file (including zero-byte files) until the
     * native client has exited. These apply to all hard links to the inode; a running writer refuses our
     * open. No readonly attribute changes, no writes into the installation, no stale-check-then-repair. */
    fun <T> withVerifiedFiles(root: Path, owned: (Path) -> Unit, active: () -> Unit, body: () -> T): T {
        val guards = ArrayList<FileChannel>()
        try {
            val sha = MessageDigest.getInstance("SHA-1")
            val data = ByteArray(256 * 1024); val zeros = ByteArray(data.size)
            var used = 0; var piece = 0
            fun finish() {
                require(piece < count && sha.digest().withIndex().all { (i, b) -> hashes[20 * piece + i] == b }) {
                    "原始数据的分片 ${piece + 1} 不匹配；不会下载或修复文件。"
                }
                piece++; used = 0
            }
            for ((entry, pad) in files) {
                active()
                val ch = if (pad) null else {
                    val p = TorrentFiles.file(root.resolve(entry.rel))
                    val locked = try { FileChannel.open(p, READ, NOFOLLOW_LINKS, NOSHARE_WRITE, NOSHARE_DELETE) }
                    catch (e: java.io.IOException) { throw java.io.IOException("无法保护原始文件，请关闭可能写入它的程序后重试：$p", e) }
                    guards.add(locked); owned(p); require(locked.size() == entry.size) { "原始文件大小已变更：$p" }; locked
                }
                var left = entry.size
                while (left > 0) {
                    active(); val n = minOf(left, data.size.toLong(), (pieceSize - used).toLong()).toInt()
                    if (ch != null) {
                        val buf = ByteBuffer.wrap(data, 0, n)
                        while (buf.hasRemaining()) { active(); require(ch.read(buf) > 0) { "原始文件读取不完整" } }
                    }
                    sha.update(if (pad) zeros else data, 0, n); used += n; left -= n
                    if (used == pieceSize) finish()
                }
            }
            if (used != 0) finish()
            require(piece == count); active(); return body()
        } finally { guards.asReversed().forEach { it.close() } }
    }

    companion object {
        private const val LIMIT = 32 * 1024 * 1024
        fun read(path: Path, expected: String, active: () -> Unit = {}): SeedMetadata {
            require(Files.size(TorrentFiles.file(path)) in 1..LIMIT.toLong()) { ".torrent 不存在或过大" }
            return parse(Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(LIMIT + 1) }, expected, active)
        }
        /** Unlike a backup, the file passed to qBit must contain no unauthenticated top-level keys. */
        fun readLocal(path: Path, expected: String, active: () -> Unit = {}): SeedMetadata {
            require(Files.size(TorrentFiles.file(path)) in 1..LIMIT.toLong())
            val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(LIMIT + 1) }
            return parse(bytes, expected, active).also { require(bytes.contentEquals(it.torrent)) { "本地种子描述已更改" } }
        }
        fun parse(bytes: ByteArray, expected: String, active: () -> Unit = {}): SeedMetadata {
            require(bytes.size in 1..LIMIT)
            active(); val b = Bencode(bytes, active); val top = b.dict(0); require(b.at == bytes.size)
            val start = top.getValue("info"); b.at = start; b.skip(); val end = b.at
            val digest = MessageDigest.getInstance("SHA-1").apply { update(bytes, start, end - start) }.digest()
            require(HexFormat.of().formatHex(digest) == expected) { "种子 infohash 不符" }
            val info = b.dict(start); require("meta version" !in info && "symlink path" !in info) { "仅支持普通 v1 种子" }
            fun component(s: String): String {
                require('/' !in s && '\\' !in s); TorrentFiles.relative(s); return s
            }
            val name = component(b.string(info["name.utf-8"] ?: info.getValue("name")))
            val list = ArrayList<File>(); val names = HashSet<Path>()
            fun add(path: String, record: Map<String,Int>) {
                val attrs = record["attr"]?.let(b::string).orEmpty()
                require('l' !in attrs && "symlink path" !in record) { "种子包含链接" }
                val rel = TorrentFiles.relative(path); require(names.add(rel) && list.size < 250000)
                val size = b.number(record.getValue("length")); require(size >= 0)
                list.add(File(TorrentEntry(rel, size), 'p' in attrs))
            }
            if ("files" !in info) add(name, info) else {
                require("length" !in info)
                b.list(info.getValue("files")) { pos ->
                    val record = b.dict(pos); val parts = mutableListOf(name)
                    b.list(record["path.utf-8"] ?: record.getValue("path")) { idx ->
                        require(parts.size < 128); parts.add(component(b.string(idx)))
                    }
                    require(parts.size > 1); add(parts.joinToString("/"), record)
                }
            }
            val pieceSize = Math.toIntExact(b.number(info.getValue("piece length"))); require(pieceSize > 0)
            val pieces = b.blobAt(info.getValue("pieces")); val size = list.fold(0L) { n, f -> Math.addExact(n, f.entry.size) }
            require(size > 0 && pieces.size % 20 == 0 && (size - 1) / pieceSize + 1 == (pieces.size / 20).toLong()) { "种子分片表不完整" }
            // Strip web seeds, peers, trackers and other unauthenticated top-level values. The seed
            // session receives only the info dictionary and our bundled tracker list.
            val local = ByteArrayOutputStream(end - start + 8).apply {
                write("d4:info".toByteArray()); write(bytes, start, end - start); write('e'.code)
            }.toByteArray()
            return SeedMetadata(local, list, pieceSize, pieces).also { require(it.total > 0) }
        }
    }
}

/** Offset cursor: skip unneeded values without materializing nested attacker-controlled collections. */
private class Bencode(val bytes: ByteArray, private val active: () -> Unit) {
    var at = 0
    private var budget = 20_000_000
    private fun peek(): Char { require(at in bytes.indices) { "种子元数据被截断" }; return bytes[at].toInt().toChar() }
    private fun take(c: Char) { require(peek() == c); at++ }
    private fun integer(until: Char): Long {
        val start = at; while (peek() != until) { require(at - start < 20 && peek() in '0'..'9'); at++ }
        require(at > start && (at == start + 1 || bytes[start] != '0'.code.toByte()))
        val result = String(bytes, start, at - start, Charsets.US_ASCII).toLong(); at++; return result
    }
    private fun span(): IntRange {
        val n = Math.toIntExact(integer(':')); require(n <= bytes.size - at); val start = at; at += n; return start until at
    }
    fun number(pos: Int): Long { at = pos; take('i'); return integer('e') }
    fun string(pos: Int): String {
        at = pos; val r = span(); require(r.last - r.first < 8192)
        return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, r.first, at - r.first)).toString()
    }
    fun blobAt(pos: Int): ByteArray { at = pos; val start = span().first; return bytes.copyOfRange(start, at) }
    fun skip(depth: Int = 0) {
        require(depth < 192 && --budget > 0); if (budget and 1023 == 0) active()
        when (peek()) {
            'd', 'l' -> { val dict = peek() == 'd'; at++; while (peek() != 'e') { if (dict) span(); skip(depth + 1) }; at++ }
            'i' -> { at++; if (peek() == '-') at++; integer('e') }
            else -> span()
        }
    }
    fun dict(pos: Int): Map<String,Int> {
        at = pos; take('d'); val map = HashMap<String,Int>()
        while (peek() != 'e') { val k = string(at); require(map.size < 128 && map.put(k, at) == null); skip() }; at++; return map
    }
    fun list(pos: Int, visit: (Int) -> Unit) {
        at = pos; take('l'); while (peek() != 'e') { val item = at; skip(); val next = at; visit(item); at = next }; at++
    }
}
