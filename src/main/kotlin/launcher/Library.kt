// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.IOException
import java.nio.file.*
import java.util.Properties

internal const val GAME = "game_scarlett_master.exe"
internal const val ORIGINAL_AUTHOR = "烨染霜华"
internal const val DOWNLOAD_PRIORITY = "downloadPriority"
internal val local: Path = Path.of(requireNotNull(System.getenv("LOCALAPPDATA")))
internal val installDir: Path = System.getProperty("jpackage.app-path")?.let { Path.of(it).toAbsolutePath().parent }
    ?: Path.of("").toAbsolutePath().normalize()
internal val toolsDir = installDir.resolve("tools")
internal val dataDir = installDir.resolve("LauncherData")
internal val engineRoot = installDir.resolve("engines")
private val owner = listOf(System.getenv("COMPUTERNAME"), com.sun.security.auth.module.NTSystem().userSID)
    .joinToString("|")
internal val stateDir = dataDir.resolve("State").resolve(releaseHash(owner.toByteArray()).take(16))
internal fun pathFrom(text: String?): Path? = text?.takeIf(String::isNotBlank)?.let { runCatching { Path.of(it) }.getOrNull() }
internal fun executable(path: Path?, name: String) = path != null && path.isAbsolute &&
    path.fileName?.toString().equals(name, true) && Files.isRegularFile(path)

/** Portable preferences live next to VIctoryLauncher.exe. Per-user torrent state stays private. */
internal class Library(private val file: Path = installDir.resolve("launcher.properties")) {
    private val p = Properties().apply {
        val legacy = local.resolve("VIctoryLauncher").resolve(file.fileName)
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(legacy)) {
            publish(replace = false) { tmp -> Files.copy(legacy, tmp, StandardCopyOption.REPLACE_EXISTING) }
        }
        if (!Files.notExists(file)) Files.newBufferedReader(file).use(::load)
    }

    private fun publish(replace: Boolean, write: (Path) -> Unit) {
        try {
            val tmp = Files.createTempFile(file.parent, "options-", ".tmp")
            try {
                write(tmp)
                if (replace) {
                    try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
                    catch (_: AtomicMoveNotSupportedException) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING) }
                } else {
                    // If another launcher already migrated/saved preferences, its copy wins.
                    try { Files.move(tmp, file) } catch (_: FileAlreadyExistsException) { }
                }
            } finally { Files.deleteIfExists(tmp) }
        } catch (e: IOException) {
            throw IOException("无法写入配置 $file，请确认启动器目录可写：${e.message}", e)
        }
    }
    fun get(key: String): String = p.getProperty(key, "")
    val adapter get() = adapters.firstOrNull { it.id == get("translator") } ?: DarnerAdapter
    val engine get() = pathFrom(get("${adapter.id}.engine"))
    val imports get() = p.stringPropertyNames().filter { it.startsWith("darner.import.") }.mapNotNull { pathFrom(get(it)) }
    fun select(exe: Path) {
        if (adapter == DarnerAdapter && !exe.startsWith(engineRoot))
            set("darner.import." + releaseHash(exe.toString().toByteArray()).take(16), exe.toString())
        set("${adapter.id}.engine", exe.toString())
    }
    val game get() = pathFrom(get("game"))
    val destination get() = pathFrom(get("destination"))?.takeIf { Files.isDirectory(it) } ?: installDir
    val ready get() = executable(engine, adapter.binary) && executable(game, GAME)

    fun set(key: String, value: String) {
        if (get(key) == value) return
        val updated = Properties().apply { putAll(p); setProperty(key, value) }
        publish(replace = true) { tmp -> Files.newBufferedWriter(tmp).use { updated.store(it, "VIctoryLauncher") } }
        p.setProperty(key, value)
    }
}

internal data class Choice(val value: String, val label: String) { override fun toString() = label }
internal class Option(val key: String, val label: String, vararg choices: Pair<String, String>) {
    val choices = choices.map { Choice(it.first, it.second) }
    fun selected(lib: Library) = choices.firstOrNull { it.value == lib.get(key) } ?: choices.first()
}
internal val downloadPriorityOption = Option(DOWNLOAD_PRIORITY, "优先下载来源",
    *DownloadPriority.entries.map { it.key to it.label }.toTypedArray())
