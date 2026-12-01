// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.IOException
import java.nio.file.*
import java.util.Properties

internal const val ENGINE = "victory.exe"
internal const val GAME = "game_scarlett_master.exe"
internal const val ORIGINAL_AUTHOR = "烨染霜华"
internal const val REPOSITORY = "https://github.com/zhaibingye/VIctory-AISpeede"
internal val local: Path = Path.of(requireNotNull(System.getenv("LOCALAPPDATA")))
internal val installDir: Path = System.getProperty("jpackage.app-path")?.let { Path.of(it).toAbsolutePath().parent }
    ?: Path.of("").toAbsolutePath().normalize()
internal val toolsDir = installDir.resolve("tools")
internal val stateDir = local.resolve("VIctoryLauncher")
internal fun pathFrom(text: String?): Path? = text?.takeIf(String::isNotBlank)?.let { runCatching { Path.of(it) }.getOrNull() }
internal fun executable(path: Path?, name: String) = path != null && path.isAbsolute &&
    path.fileName?.toString().equals(name, true) && Files.isRegularFile(path)

/** Portable preferences live next to VIctoryLauncher.exe. Per-user torrent state stays private. */
internal class Library {
    private val file = installDir.resolve("launcher.properties")
    private val p = Properties().apply {
        val legacy = stateDir.resolve(file.fileName)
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
    val engine get() = pathFrom(get("engine"))
    val game get() = pathFrom(get("game"))
    val destination get() = pathFrom(get("destination"))?.takeIf { Files.isDirectory(it) } ?: installDir
    val ready get() = executable(engine, ENGINE) && executable(game, GAME)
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
internal val console = Option("console", "主机模式", "default" to "跟随转译器（XSS）", "series-s" to "Xbox Series S", "series-x" to "Xbox Series X")
internal val bvh = Option("bvh", "BVH 光线追踪", "default" to "跟随转译器（开）", "1" to "开启", "0" to "关闭")
internal val sr = Option("sr", "超分辨率", "default" to "跟随转译器（自动）", "auto" to "自动选择", "dlss" to "NVIDIA DLSS", "fsr" to "AMD FSR", "off" to "关闭")
internal val quality = Option("quality", "超分画质", "default" to "跟随转译器（质量）", "quality" to "质量", "balanced" to "均衡", "performance" to "性能", "dlaa" to "原生分辨率抗锯齿")
internal val fg = Option("fg", "插帧", "default" to "跟随转译器（关）", "off" to "关闭", "auto" to "自动 · 2×", "dlss" to "DLSS · 2×", "fsr" to "FSR · 2×")
internal val language = Option("language", "F1 菜单语言", "default" to "跟随转译器（简体中文）", "zh-CN" to "简体中文", "en" to "English")
internal val options = listOf(console, bvh, sr, quality, fg, language)
internal fun playArguments(lib: Library): List<String> = buildList {
    require(lib.ready) { "请先选择有效的转译器和游戏入口。" }
    addAll(listOf("play", lib.game.toString()))
    fun arg(opt: Option, key: String) { val v = opt.selected(lib).value; if (v != "default") addAll(listOf(key, v)) }
    arg(console, "--console"); arg(sr, "--upscaler")
    if (sr.selected(lib).value != "off") arg(quality, "--dlss")
    when (val value = fg.selected(lib).value) {
        "default" -> Unit
        "off" -> addAll(listOf("--set", "VICTORY_MENU_FRAMEGEN=0"))
        else -> addAll(listOf("--framegen", "2", "--fg-type", value))
    }
    for ((opt, env) in listOf(bvh to "VICTORY_BVH_BUILDER", language to "VICTORY_F1_LANGUAGE")) {
        val value = opt.selected(lib).value
        if (value != "default") addAll(listOf("--set", "$env=$value"))
    }
}

internal fun configuredFolder(key: String, fallback: Path, engine: Path?): Path {
    val p = pathFrom(System.getenv(key)) ?: return fallback
    return if (p.isAbsolute) p else (engine?.parent ?: installDir).resolve(p).normalize()
}
