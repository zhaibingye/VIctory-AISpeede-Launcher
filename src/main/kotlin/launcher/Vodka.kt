// SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.Strictness
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.concurrent.TimeUnit
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

internal const val VODKA_CORE = "vodka.exe"
internal const val VODKA_ZIP = "vodka-win64.zip"

internal object VodkaAdapter : TranslatorAdapter("vodka", "VODKA", "git.gtahub.st/skuza/vodka",
    EngineLayout(Path.of("app"), Path.of("vodka-launcher.exe"))) {
    override fun importPath(selected: Path) = when {
        Files.isDirectory(selected) -> selected.resolve(binary)
        executable(selected, VODKA_CORE) -> selected.resolveSibling(binary)
        else -> selected
    }

    override fun copyProgram(original: LocalEngine, root: Path) = VodkaPackage.copy(original, root)
    override fun changed(engine: LocalEngine) = !VodkaPackage.matches(engine)
    override fun checkLaunch(engine: LocalEngine, root: Path, game: Path, confirm: (String) -> Boolean) =
        VodkaPackage.verify(engine, root)

    override fun checkPackageFile(path: String) {
        releaseCheck(VodkaPackage.packageFile(path) || path.startsWith("linux/")) {
            "VODKA 便携包包含尚未适配的文件：$path"
        }
    }

    override fun validateBundle(engine: LocalEngine, release: Release) =
        PackageReceipt(VodkaPackage.RECEIPT, VodkaPackage.receipt(engine.folder))

    // Imported directory names contain build IDs, not ordered release tags.
    override fun cacheTag(engine: LocalEngine, downloadedTag: String?) = downloadedTag ?: vodkaProductVersion(engine.exe)

    override val variants = listOf("windows")
    override fun asset(tag: String, variant: String) = VODKA_ZIP

    // Only promote a tag after the GUI, components and real save round trip have passed.
    val verifiedTags = emptySet<String>()
    fun recommended(versions: List<Release>) = versions.firstOrNull { it.tag in verifiedTags }

    override fun inspect(exe: Path): LocalEngine {
        require(executable(exe, binary)) { "请选择 VODKA 便携包解压后的目录或 $binary。" }
        val folder = exe.parent
        for (name in listOf(binary, VODKA_CORE, "scripts/get-runtimes.ps1")) {
            val file = folder.resolve(name)
            require(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(LocalFiles.file(file)) > 0) {
                "VODKA 缺少 $name，请完整解压 $VODKA_ZIP。"
            }
        }
        require(Files.isDirectory(folder.resolve(VodkaPackage.SHADER_DIR), NOFOLLOW_LINKS)) {
            "缺少 shader-replace，请完整解压 $VODKA_ZIP。"
        }
        return LocalEngine(exe, EngineBuild(this, variants.single()), folder)
    }

    override fun prepare(engine: LocalEngine, game: Path, entry: Choice, data: Path): RuntimePlan {
        checkGame(game)
        VodkaConfig.check(engine.folder)
        return RuntimePlan(engine, id, emptyMap(), engine.folder.resolve("data/$TITLE_ID"),
            engine.cache, engine.folder.resolve("logs"))
    }

    fun checkGame(game: Path) {
        require(executable(game, GAME)) { "请选择游戏主程序 $GAME。" }
        val manifest = game.resolveSibling("MicrosoftGame.config")
        val issue = "无法确认游戏 ID $TITLE_ID，请选择含有正确 MicrosoftGame.config 的完整游戏目录：${game.parent}"
        require(Files.isRegularFile(manifest, NOFOLLOW_LINKS)) { issue }
        val xml = LocalFiles.read(manifest, 2L shl 20).removePrefix("\uFEFF")
        val parser = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }.newDocumentBuilder()
        val root = runCatching { parser.parse(InputSource(StringReader(xml))).documentElement }
            .getOrElse { throw IllegalArgumentException(issue, it) }
        // The upstream parser reads the first direct text, not CDATA, attributes or nested tags.
        val ids = root.getElementsByTagName("TitleId")
        val id = ids.item(0)
        require(root.nodeName == "Game" && ids.length == 1 && id?.parentNode == root &&
            id.firstChild?.nodeType == org.w3c.dom.Node.TEXT_NODE &&
            id.firstChild.nodeValue.trim().equals(TITLE_ID, true) &&
            Regex("""<TitleId(?:\s[^>]*)?>\s*$TITLE_ID\s*<""", RegexOption.IGNORE_CASE).containsMatchIn(xml)) { issue }
    }
}

internal object VodkaConfig {
    private val gson = GsonBuilder().setStrictness(Strictness.STRICT).setPrettyPrinting().disableHtmlEscaping().create()
    private const val MAX = 2L shl 20
    private fun file(folder: Path) = folder.resolve("launcher-config.json")
    private fun read(path: Path): String? = if (Files.notExists(path, NOFOLLOW_LINKS)) null else LocalFiles.read(path, MAX)
    private fun parse(raw: String?, path: Path): JsonObject {
        if (raw == null) return JsonObject()
        try {
            val config = requireNotNull(gson.fromJson(raw.removePrefix("\uFEFF"), JsonObject::class.java))
            for (key in listOf("launch", "paths", "theme")) require(!config.has(key) || config[key].isJsonObject)
            require(!config.has("language") || config["language"].asJsonPrimitive.isString)
            val paths = config.getAsJsonObject("paths")
            for (name in listOf("gameDir", "larpExe", "dataDir", "cacheDir", "bindings", "shaderReplace", "modsDir"))
                require(paths?.has(name) != true || paths[name].asJsonPrimitive.isString)
            return config
        } catch (e: Exception) {
            throw IllegalArgumentException("VODKA 配置损坏或格式不兼容，保留了原文件。请先检查 $path", e)
        }
    }

    fun check(folder: Path) {
        val path = file(folder)
        parse(read(path), path)
    }

    // Only run under the save lock in a managed copy. Omitting language preserves the GUI's system default.
    fun sync(folder: Path, game: Path): Path? {
        val path = file(folder)
        val original = read(path)
        val config = parse(original, path)
        val before = config.deepCopy()
        val paths = config.getAsJsonObject("paths") ?: JsonObject().also { config.add("paths", it) }
        val previous = paths.get("dataDir")?.asString
        val data = folder.resolve("data")
        paths.addProperty("gameDir", game.parent.toString())
        paths.addProperty("larpExe", folder.resolve(VODKA_CORE).toString())
        paths.addProperty("dataDir", data.toString())
        paths.addProperty("cacheDir", folder.resolve("cache").toString())
        fun ensureFile(p: Path, content: String) {
            if (Files.notExists(p, NOFOLLOW_LINKS)) Files.writeString(p, content, CREATE_NEW)
            else LocalFiles.file(p)
        }
        ensureFile(folder.resolve("vodka-portable.txt"), "")
        if (original == null) {
            val bindings = folder.resolve("bindings.ini")
            ensureFile(bindings, "# VODKA\n")
            paths.addProperty("bindings", bindings.toString())
        }
        if (config == before) return null
        val updated = gson.toJson(config) + "\n"
        require(updated.toByteArray().size <= MAX && parse(updated, path) == config)
        if (original != null) LocalFiles.save(folder.resolve("launcher-config.json.bak"), original)
        check(read(path) == original) { "配置已被其他程序更改，请关闭 VODKA 后重试。" }
        LocalFiles.save(path, updated)
        if (read(path) != updated) error("配置写入后发生变化，请检查 $path 和备份文件。")
        return pathFrom(previous)?.takeIf { it.isAbsolute && it != data }
    }
}

// Read the Windows version resource without executing the imported launcher.
private fun vodkaProductVersion(exe: Path): String? {
    val shell = Path.of(System.getenv("SystemRoot"), "System32/WindowsPowerShell/v1.0/powershell.exe")
    val builder = ProcessBuilder(shell.toString(), "-NoProfile", "-NonInteractive", "-Command",
        "[Diagnostics.FileVersionInfo]::GetVersionInfo(\$env:VICTORY_ENGINE_FILE).ProductVersion")
    builder.environment()["VICTORY_ENGINE_FILE"] = LocalFiles.file(exe).toString()
    val process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start()
    try {
        if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0) return null
        return process.inputStream.bufferedReader().use { it.readLine()?.trim() }
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}
