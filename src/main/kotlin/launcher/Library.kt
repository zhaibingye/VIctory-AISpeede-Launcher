// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.IOException
import java.io.StringWriter
import java.nio.file.*
import java.util.Properties

internal const val ENGINE = "victory.exe"
internal const val GAME = "game_scarlett_master.exe"
internal const val ORIGINAL_AUTHOR = "烨染霜华"
internal const val GUIDE_SEEN = "guideSeen"
internal const val DOWNLOAD_PRIORITY = "downloadPriority"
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

    /** Captured on the EDT when the user approves an update; never copies private task state. */
    fun portableSettings(): ByteArray {
        val props = Properties()
        for (key in listOf("engine", "game", "destination", GUIDE_SEEN, DOWNLOAD_PRIORITY) + options.map { it.key }) {
            p.getProperty(key)?.let { props.setProperty(key, it) }
        }
        return StringWriter().also { props.store(it, "VIctoryLauncher") }.toString().toByteArray(Charsets.UTF_8)
    }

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
private const val INHERIT = "default"
private const val INHERIT_LABEL = "跟随转译器"
private val inherited = INHERIT to INHERIT_LABEL
internal val console = Option("console", "主机模式", inherited, "series-s" to "Xbox Series S", "series-x" to "Xbox Series X")
internal val bvh = Option("bvh", "BVH 光线追踪", inherited, "1" to "开启", "0" to "关闭")
internal val sr = Option("sr", "超分辨率", inherited, "auto" to "自动选择", "dlss" to "NVIDIA DLSS", "fsr" to "AMD FSR", "off" to "关闭")
internal val quality = Option("quality", "超分画质", inherited, "quality" to "质量", "balanced" to "均衡", "performance" to "性能", "dlaa" to "原生分辨率抗锯齿")

internal enum class FrameGeneration(val key: String, val label: String, val backend: String? = null, val multiplier: Int = 0) {
    FOLLOW(INHERIT, INHERIT_LABEL),
    FSR("fsr", "FSR · 2×", "fsr", 2),
    DLSS_2("dlss", "DLSS · 2×", "dlss", 2), // preserve existing launcher.properties value
    DLSS_3("dlss-3", "DLSS · 3×", "dlss", 3),
    DLSS_4("dlss-4", "DLSS · 4×", "dlss", 4),
    DLSS_5("dlss-5", "DLSS · 5×", "dlss", 5),
    DLSS_6("dlss-6", "DLSS · 6×", "dlss", 6),
    LEGACY_OFF("off", "关闭（旧设置）"),
    LEGACY_AUTO("auto", "自动 · 2×（旧设置）", "auto", 2);

    val choice get() = Choice(key, label)
    fun available(report: GpuReport?, saved: FrameGeneration): Boolean = when (this) {
        FOLLOW -> true
        FSR -> report?.frameGenerationGpu != null
        LEGACY_OFF, LEGACY_AUTO -> saved == this // do not silently change old explicit selections
        else -> multiplier <= (report?.frameGenerationGpu?.maxDlssFrameGeneration ?: 0)
    }
    fun effective(report: GpuReport?) = if (available(report, this)) this else FOLLOW

    companion object {
        fun from(choice: Choice) = entries.firstOrNull { it.key == choice.value } ?: FOLLOW
    }
}

internal val fg = Option("fg", "插帧", *FrameGeneration.entries.map { it.key to it.label }.toTypedArray())
internal val language = Option("language", "F1 菜单语言", inherited, "zh-CN" to "简体中文", "en" to "English")
internal val mouseCapture = Option("mouseCapture", "鼠标操作（捕获）", inherited, "1" to "开启鼠标捕获", "0" to "关闭鼠标捕获")
internal val options = listOf(console, bvh, sr, quality, fg, language, mouseCapture)
internal val downloadPriorityOption = Option(DOWNLOAD_PRIORITY, "优先下载来源",
    *DownloadPriority.entries.map { it.key to it.label }.toTypedArray())

internal fun playArguments(game: Path, frame: FrameGeneration, selected: (Option) -> Choice): List<String> = buildList {
    addAll(listOf("play", game.toString()))
    fun explicit(opt: Option) = selected(opt).value.takeUnless { it == INHERIT }
    explicit(console)?.let { addAll(listOf("--console", it)) }
    val upscaler = explicit(sr)
    upscaler?.let { addAll(listOf("--upscaler", it)) }
    explicit(quality)?.let {
        when (upscaler) {
            null -> addAll(listOf("--set", "VICTORY_DLSS_MODE=$it")) // --dlss alone forces the backend
            "off" -> Unit
            else -> addAll(listOf("--dlss", it))
        }
    }
    if (frame.backend != null) addAll(listOf("--framegen", frame.multiplier.toString(), "--fg-type", frame.backend))
    else if (frame == FrameGeneration.LEGACY_OFF) addAll(listOf("--set", "VICTORY_MENU_FRAMEGEN=0"))
    explicit(bvh)?.let { addAll(listOf("--set", "VICTORY_BVH_BUILDER=$it")) }
    explicit(language)?.let { addAll(listOf("--set", "VICTORY_F1_LANGUAGE=$it")) }
    explicit(mouseCapture)?.let { addAll(listOf("--set", "VICTORY_MOUSE_CAPTURE=$it")) }
}

internal fun configuredFolder(key: String, fallback: Path, engine: Path?): Path {
    val p = pathFrom(System.getenv(key)) ?: return fallback
    return if (p.isAbsolute) p else (engine?.parent ?: installDir).resolve(p).normalize()
}
