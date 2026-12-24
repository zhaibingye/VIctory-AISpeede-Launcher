// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal const val TITLE_ID = "7952987A"
internal val adapters = listOf(VodkaAdapter, LarpAdapter)
internal val larpEntry = Option("larp.entry", "官方入口",
    "series-s.cmd" to "XSS 入口", "series-x.cmd" to "XSX 入口（优先沿用菜单）")

internal data class EngineBuild(val adapter: TranslatorAdapter, val variant: String) {
    val title get() = if (adapter == LarpAdapter) "${adapter.title} · $variant" else adapter.title
}

/** Paths below a managed version directory, shared by import, scan and ZIP installation. */
internal class EngineLayout(val folder: Path, val entry: Path) {
    val executable = folder.resolve(entry)
    fun containerOf(program: Path): Path? {
        var parent = program
        repeat(folder.nameCount) { parent = parent.parent ?: return null }
        return parent
    }
}

internal data class PackageReceipt(val name: String, val text: String)

internal sealed class TranslatorAdapter(
    val id: String, val title: String, val repo: String, val layout: EngineLayout
) {
    val site = "https://$repo"
    val binary = layout.entry.fileName.toString()
    abstract fun importPath(selected: Path): Path
    abstract fun copyProgram(original: LocalEngine, root: Path): LocalEngine
    abstract fun validateBundle(engine: LocalEngine, release: Release): PackageReceipt?
    abstract fun checkLaunch(engine: LocalEngine, root: Path, game: Path, confirm: (String) -> Boolean)
    abstract fun cacheTag(engine: LocalEngine, downloadedTag: String?): String?
    open fun checkPackageFile(path: String) {}
    open fun changed(engine: LocalEngine) = false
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
        env.keys.removeIf { it.startsWith("LARP_", true) }
        env.putAll(environment)
    }
}

internal object LarpAdapter : TranslatorAdapter("larp", "LarpCity", "git.larpcity.xyz/larpcity/larp",
    EngineLayout(Path.of("app/Larp"), Path.of("bin/larp.exe"))) {
    override fun importPath(selected: Path) = when {
        !Files.isDirectory(selected) -> selected
        Files.isDirectory(selected.resolve("Larp/bin")) -> selected.resolve("Larp").resolve(layout.entry)
        Files.isDirectory(selected.resolve("bin")) -> selected.resolve(layout.entry)
        else -> selected.resolve(binary)
    }

    override fun copyProgram(original: LocalEngine, root: Path) = copyLarp(original, root)

    override fun validateBundle(engine: LocalEngine, release: Release): PackageReceipt? {
        releaseCheck(engine.build == release.build && engine.tag == release.tag) { "LarpCity 版本或显卡包不匹配" }
        return null
    }

    override fun cacheTag(engine: LocalEngine, downloadedTag: String?) =
        engine.tag?.lowercase()?.removeSuffix(suffix(engine.build.variant))

    override fun checkLaunch(engine: LocalEngine, root: Path, game: Path, confirm: (String) -> Boolean) {
        val config = engine.folder.resolve("game-dir.txt")
        if (!Files.notExists(config, NOFOLLOW_LINKS)) {
            val old = LocalFiles.read(config).removePrefix("\uFEFF").lineSequence().first().trim()
            val previous = pathFrom(old)?.takeIf { it.isAbsolute }?.resolve(GAME)
            if (previous == null || !Files.isRegularFile(previous) || !Files.isSameFile(previous, game)) {
                check(confirm("运行副本原游戏目录：$old\n当前选择：${game.parent}\n更新副本的 game-dir.txt 并继续？")) {
                    "保留原游戏目录，已取消本次启动。"
                }
            }
        }
    }

    override val variants = listOf("NVIDIA", "AMD", "Intel Arc")
    val required = listOf("BUILD.txt", "series-s.cmd", "series-x.cmd", "bin/launch.ps1", "bin/larp.exe")
    private fun suffix(variant: String) = when (variant) {
        "NVIDIA" -> ""
        "AMD" -> "-amd"
        "Intel Arc" -> "-arc"
        else -> error("不支持的显卡包")
    }

    // RC archives insert the vendor before "-rc.N" in both the filename and BUILD.txt.
    // The release URL, installation directory and selection always use the common tag.
    override fun asset(tag: String, variant: String): String {
        val vendor = suffix(variant)
        val build = if ("-rc." in tag) tag.replace("-rc.", "$vendor-rc.") else tag + vendor
        return "larp-$build-windows$vendor-FULL.zip"
    }

    override fun inspect(exe: Path): LocalEngine {
        val root = exe.parent?.parent
        require(root != null && exe == root.resolve(layout.entry) &&
            required.all { Files.isRegularFile(root.resolve(it), NOFOLLOW_LINKS) &&
                Files.size(LocalFiles.file(root.resolve(it))) > 0 }) {
            "请选择 LarpCity Windows FULL 完整包的 Larp 目录或 bin/larp.exe，需保留官方启动脚本。"
        }
        val line = LocalFiles.read(root.resolve("BUILD.txt"), 256 * 1024L).removePrefix("\uFEFF").lineSequence().first()
        val build = Regex("""LarpCity (v[\w.-]+) - Windows (NVIDIA|AMD|Intel Arc) \(FULL\)(?: \[Test])?""", RegexOption.IGNORE_CASE)
            .matchEntire(line.trim()) ?: error("无法识别 LarpCity Windows FULL 版本：$line")
        val variant = variants.single { it.equals(build.groupValues[2], true) }
        val tag = build.groupValues[1].replace("${suffix(variant)}-rc.", "-rc.", ignoreCase = true)
        return LocalEngine(exe, EngineBuild(this, variant), root, tag)
    }

    override fun prepare(engine: LocalEngine, game: Path, entry: Choice, data: Path): RuntimePlan {
        require(entry in larpEntry.choices)
        val root = engine.folder
        for (name in listOf("user.env", "user.ps1")) require(Files.notExists(root.resolve(name), NOFOLLOW_LINKS)) {
            "$name 可能更改数据位置。请先从运行副本移出此文件，再使用统一存档。"
        }
        val config = root.resolve("game-dir.txt")
        LocalFiles.save(config, "\uFEFF${game.parent}\r\n")
        val configured = Path.of(LocalFiles.read(config).removePrefix("\uFEFF").trim()).resolve(GAME)
        require(Files.isSameFile(configured, game)) { "官方脚本的游戏路径 $configured 与 $game 不一致。" }
        return RuntimePlan(engine, entry.value, emptyMap(), engine.profile,
            engine.cache, root.resolve("logs"))
    }
}

internal fun planLaunch(adapter: TranslatorAdapter, exe: Path, game: Path, entry: Choice,
                        data: Path = dataDir, root: Path = engineRoot,
                        confirmChange: (String) -> Boolean = { false }): RuntimePlan {
    require(executable(game, GAME)) { "未找到游戏主程序 $game" }
    val installation = adapter.inspect(exe)
    require(installation.managedBy(root)) { "请先导入 ${adapter.title} 完整包。" }
    adapter.checkLaunch(installation, root, game, confirmChange)
    return adapter.prepare(installation, game, entry, data).also { plan ->
        for (folder in listOf(plan.cache, plan.logs, plan.profile)) LocalFiles.directories(folder)
    }
}
