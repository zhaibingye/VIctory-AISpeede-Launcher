// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal const val TITLE_ID = "7952987A"
internal val adapters = listOf(DarnerAdapter, LarpAdapter)
internal val larpEntry = Option("larp.entry", "官方入口",
    "series-s.cmd" to "XSS 入口", "series-x.cmd" to "XSX 入口（优先沿用菜单）")

internal data class EngineBuild(val adapter: TranslatorAdapter, val variant: String) {
    val title get() = if (adapter == DarnerAdapter) "Darner" else "LarpCity · $variant"
}

internal sealed class TranslatorAdapter(val id: String, val title: String, val repo: String, val binary: String) {
    abstract val variants: List<String>
    abstract fun asset(tag: String, variant: String): String
    abstract fun inspect(exe: Path): LocalEngine
    abstract fun prepare(engine: LocalEngine, game: Path, entry: Choice, data: Path): RuntimePlan
    override fun toString() = title
}

internal data class RuntimePlan(
    val engine: LocalEngine, val entry: String, val environment: Map<String,String>,
    val profile: Path, val cache: Path, val logs: Path
) {
    fun configure(env: MutableMap<String,String>) {
        env.keys.removeIf { it.startsWith("DARNER_", true) || it.startsWith("LARP_", true) }
        env.putAll(environment)
    }
}

internal object DarnerAdapter : TranslatorAdapter("darner", "Darner", "tyr0nsur/Darner", "darner.exe") {
    override val variants = listOf("windows")
    override fun asset(tag: String, variant: String) = binary
    override fun inspect(exe: Path): LocalEngine {
        require(executable(exe, binary) && Files.size(TorrentFiles.file(exe)) > 0) { "请选择 darner.exe。" }
        return LocalEngine(exe, EngineBuild(this, variants.single()), exe.parent)
    }

    override fun prepare(engine: LocalEngine, game: Path, entry: Choice, data: Path): RuntimePlan {
        val adjacent = engine.folder.resolve(GAME)
        require(Files.notExists(adjacent, NOFOLLOW_LINKS) || Files.isSameFile(adjacent, game)) {
            "Darner 会优先启动同目录游戏 $adjacent，和所选游戏 $game 不一致。请更换安装或选择匹配游戏。"
        }
        val home = data.resolve("Darner")
        val cache = engine.cache(data)
        val saves = home.resolve("data")
        return RuntimePlan(engine, "darner", mapOf(
            "LOCALAPPDATA" to data.toString(), "DARNER_GAME_DIR" to game.parent.toString(),
            "DARNER_HOME" to home.toString(), "DARNER_DATA_DIR" to saves.toString(),
            "DARNER_CACHE_DIR" to cache.toString(), "DARNER_PIPELINE_CACHE_DIR" to cache.resolve("pipeline").toString()
        ), saves.resolve(TITLE_ID), cache, home.resolve("logs"))
    }
}

internal object LarpAdapter : TranslatorAdapter("larp", "LarpCity", "larpcity/larp", "larp.exe") {
    override val variants = listOf("NVIDIA", "AMD", "Intel Arc")
    val required = listOf("BUILD.txt", "series-s.cmd", "series-x.cmd", "bin/launch.ps1", "bin/larp.exe")
    override fun asset(tag: String, variant: String) = when (variant) {
        "NVIDIA" -> "larp-$tag-windows-FULL.zip"
        "AMD" -> "larp-$tag-amd-windows-amd-FULL.zip"
        "Intel Arc" -> "larp-$tag-arc-windows-arc-FULL.zip"
        else -> error("不支持的显卡包")
    }

    override fun inspect(exe: Path): LocalEngine {
        val root = exe.parent?.parent
        require(root != null && exe == root.resolve("bin/larp.exe") &&
            required.all { Files.isRegularFile(root.resolve(it), NOFOLLOW_LINKS) &&
                Files.size(TorrentFiles.file(root.resolve(it))) > 0 }) {
            "请选择 LarpCity Windows FULL 完整包的 Larp 目录或 bin/larp.exe，需保留官方启动脚本。"
        }
        val line = TorrentFiles.read(root.resolve("BUILD.txt"), 256 * 1024L).removePrefix("\uFEFF").lineSequence().first()
        val build = Regex("""LarpCity (v[\w.-]+) - Windows (NVIDIA|AMD|Intel Arc) \(FULL\)""", RegexOption.IGNORE_CASE)
            .matchEntire(line.trim()) ?: error("无法识别 LarpCity Windows FULL 版本：$line")
        return LocalEngine(exe, EngineBuild(this, variants.single { it.equals(build.groupValues[2],true) }),
            root, build.groupValues[1])
    }

    override fun prepare(engine: LocalEngine, game: Path, entry: Choice, data: Path): RuntimePlan {
        require(entry in larpEntry.choices)
        val root = engine.folder
        for (name in listOf("user.env", "user.ps1")) require(Files.notExists(root.resolve(name), NOFOLLOW_LINKS)) {
            "$name 可能更改数据位置。请先从运行副本移出此文件，再使用统一存档。"
        }
        val config = root.resolve("game-dir.txt")
        TorrentFiles.save(config, "\uFEFF${game.parent}\r\n")
        val configured = Path.of(TorrentFiles.read(config).removePrefix("\uFEFF").trim()).resolve(GAME)
        require(Files.isSameFile(configured, game)) { "官方脚本的游戏路径 $configured 与 $game 不一致。" }
        return RuntimePlan(engine, entry.value, emptyMap(), root.resolve("data/$TITLE_ID"),
            engine.cache(data), root.resolve("logs"))
    }
}

internal fun planLaunch(adapter: TranslatorAdapter, exe: Path, game: Path, entry: Choice,
                        data: Path = dataDir, root: Path = engineRoot,
                        confirmChange: (String) -> Boolean = { false }): RuntimePlan {
    require(executable(game, GAME)) { "未找到游戏主程序 $game" }
    val installation = adapter.inspect(exe)
    require(adapter != LarpAdapter || installation.managedBy(root)) { "请先导入 LarpCity 完整包。" }
    if (adapter == LarpAdapter) {
        val config = installation.folder.resolve("game-dir.txt")
        if (!Files.notExists(config, NOFOLLOW_LINKS)) {
            val old = TorrentFiles.read(config).removePrefix("\uFEFF").lineSequence().first().trim()
            val previous = pathFrom(old)?.takeIf { it.isAbsolute }?.resolve(GAME)
            if (previous == null || !Files.isRegularFile(previous) || !Files.isSameFile(previous, game)) {
                check(confirmChange("运行副本原游戏目录：$old\n当前选择：${game.parent}\n更新副本的 game-dir.txt 并继续？")) {
                    "保留原游戏目录，已取消本次启动。"
                }
            }
        }
    }
    return adapter.prepare(installation, game, entry, data).also { plan ->
        for (folder in listOf(plan.cache, plan.logs, plan.profile)) TorrentFiles.directories(folder)
    }
}
