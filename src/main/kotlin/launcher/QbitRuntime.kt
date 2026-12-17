// SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE
import java.io.Closeable
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale

/** Pins come only from the launcher, never from an install directory, profile, or download.
 * The tools directory (including the launcher's own JNI guard) is part of the trusted app image,
 * not a shared/writable plugin directory. Keep file handles for delayed Qt loads, not just spawn. */
internal object QbitRuntime {
    const val STATIC_EXE = "06bb3c81ff0b8be9c41aa4e579c3015662579e94459096b2874b1d1707c142ac"
    const val CI_EXE = "c1411522640a119fab905d5c7415861db36a06a4205a61d40c6d81249c5bdaa9"
    // Official VS 14.52 x64 Microsoft.VC145.CRT (separate distribution from c0re100 artifact 15276558618).
    // Each is required, not an exception by filename or publisher. See scripts/public/msvc-redist.sha256.
    val crt = mapOf(
        "msvcp140.dll" to "59d325227321d52b9a523ea401ce6787a5d59f78229a0ff3a6f124e5d3445685",
        "msvcp140_1.dll" to "1c6522f4d005539109aa040f063659704bfda94a224142f50942573cfbcf7ec9",
        "msvcp140_2.dll" to "56318c983acc3914f8523be61f6b1f1c91e6c1ae4b6c531169882aa59baaec6b",
        "vcruntime140.dll" to "eb1ee979bf02324712346e5bdbfc59c785388bc50d18cc2688aae4b0734915a0",
        "vcruntime140_1.dll" to "a14b4a42a2c6df04d6d53a8340816023d953406f7f3d94996c7cab30c414ff63"
    )
    private val helpers = setOf("private-qbit.dll", "gpu-probe.exe", "larp-profile.exe", "launch-game.exe",
        "unpack.exe", "7z.dll")
    private val ci by lazy {
        val row = Regex("([0-9a-f]{64})  ([A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*)")
        val pins = mutableMapOf<String, String>()
        val lines = checkNotNull(javaClass.getResourceAsStream("/ee-ci-runtime.sha256"))
            .bufferedReader(Charsets.US_ASCII).use { it.readLines() }
        val canonical = lines.joinToString("\n", postfix = "\n").toByteArray(Charsets.US_ASCII)
        check(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical)) ==
            "cf10bd5b6b7800d26a90181889c234f8df37fe79f265d270c0e58b79b4a576ba") { "Untrusted EE CI inventory" }
        for (line in lines) {
            val (hash, path) = requireNotNull(row.matchEntire(line)).destructured
            val key = TorrentFiles.key(TorrentFiles.relative(path))
            require(pins.put(key, hash) == null && key !in helpers && key !in crt)
        }
        check(pins.size == 23 && pins["qbittorrent.exe"] == CI_EXE && pins.containsKey("qt.conf"))
        pins.toMap()
    }

    class Lease internal constructor() : Closeable {
        private val files = ArrayList<InputStream>()
        internal var beforeStart: (() -> Unit)? = null
        fun confirmBeforeStart() { checkNotNull(beforeStart)(); beforeStart = null }
        internal fun hash(file: Path, active: () -> Unit): String {
            val input = Files.newInputStream(LocalFiles.file(file), NOFOLLOW_LINKS, NOSHARE_WRITE, NOSHARE_DELETE)
            files.add(input)
            val digest = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(128 * 1024)
            while (true) {
                active(); val n = input.read(buf); if (n < 0) break
                digest.update(buf, 0, n)
            }
            return HexFormat.of().formatHex(digest.digest())
        }

        override fun close() {
            var first: Exception? = null
            for (input in files.asReversed()) try { input.close() }
            catch (e: Exception) { if (first == null) first = e else first.addSuppressed(e) }
            files.clear()
            first?.let { throw it }
        }
    }

    private fun layout(root: Path, required: Set<String>, dynamic: Boolean, active: () -> Unit): Set<String> {
        val dirs = required.flatMap { path ->
            path.indices.filter { path[it] == '/' }.map { path.substring(0, it) }
        }.toSet()
        val seen = mutableSetOf<String>()
        fun inspect(dir: Path, prefix: String) {
            Files.newDirectoryStream(dir).use { entries ->
                for (p in entries) {
                    active()
                    val name = prefix + p.fileName.toString().lowercase(Locale.ROOT)
                    require(seen.size < 256 && seen.add(name)) { "Oversized or case-ambiguous private qBittorrent runtime" }
                    val attrs = LocalFiles.attrs(p)
                    when {
                        name in dirs || (!dynamic && name == "translations") -> {
                            require(attrs.isDirectory); inspect(p, "$name/")
                        }
                        name in required || name in helpers || (!dynamic && name == "qt.conf") || (!dynamic && prefix == "translations/" &&
                            name.matches(Regex("translations/qt(?:base)?_[a-z_]+\\.qm"))) -> require(attrs.isRegularFile)
                        else -> error("Unexpected private qBittorrent runtime entry: $p")
                    }
                }
            }
        }
        inspect(root, "")
        require(seen.containsAll(required)) { "Private qBittorrent runtime changed or used a filesystem alias" }
        return seen
    }

    fun open(exe: Path, active: () -> Unit): Lease {
        require(exe.isAbsolute && exe == exe.normalize() && exe.fileName.toString().equals("qbittorrent.exe", true))
        // Qt treats semicolons in its plugin environment as additional search directories.
        require(';' !in exe.toString()) { "Move the launcher to a path without ';' for private qBittorrent" }
        val pins = Lease()
        try {
            val hash = pins.hash(exe, active)
            val dynamic = when (hash) {
                CI_EXE -> true
                STATIC_EXE -> false
                else -> error("Unexpected bundled qBittorrent Enhanced Edition executable: $exe")
            }
            val required = if (dynamic) ci + crt else mapOf("qbittorrent.exe" to STATIC_EXE)
            val root = exe.parent
            // Pin from positive list FIRST. Then inspect the entire local loader/plugin namespace.
            // Reject unknown directories and non-DLL sidecars (.local, qt6.conf, manifests, etc.) too.
            for ((name, expected) in required) if (name != "qbittorrent.exe") {
                require(pins.hash(root.resolve(name), active) == expected) { "Untrusted private qBittorrent runtime file: $name" }
            }
            val initial = layout(root, required.keys, dynamic, active)
            if (!dynamic && "qt.conf" in initial) {
                require(pins.hash(root.resolve("qt.conf"), active) == ci.getValue("qt.conf")) { "Untrusted static qBittorrent qt.conf" }
            }
            // Recovery and writing the private profile can take time. Re-enumerate immediately
            // before spawn while every hash-checked file is still pinned.
            pins.beforeStart = {
                require(layout(root, required.keys, dynamic, active) == initial) { "Private qBittorrent runtime changed before spawn" }
            }
            return pins
        } catch (e: Throwable) {
            try { pins.close() } catch (close: Throwable) { e.addSuppressed(close) }
            throw e
        }
    }
}
