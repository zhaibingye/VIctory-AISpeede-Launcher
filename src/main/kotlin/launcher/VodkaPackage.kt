// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Read package metadata as data. No script or executable is run during inspection. */
internal object VodkaPackage {
    const val RECEIPT = "vodka-build.txt"
    const val SHADER_DIR = "shader-replace"
    private const val SCRIPT = "scripts/get-runtimes.ps1"
    private const val BASELINE = "ad61e45734ef-20261212201213"
    private const val SHADERS = "0a68e7721ad8519e92ac6ab22d5739d1e4792c13b4d7d63585a5a35e46241805"
    private val id = Regex("VODKA-BUILD-ID:([0-9a-f]{12}-[0-9]{14});")
    private val required = listOf(VodkaAdapter.binary, VODKA_CORE, SCRIPT)
    private val extras = listOf("LICENSE", "README.md", "CHANGELOG.md")

    // VODKA owns the layout and binding formats in this tree. Archive paths are
    // checked by extractRelease, and inventoryTree rejects links on local import.
    private fun shaderResource(name: String) = name.startsWith("$SHADER_DIR/") && name.split('/').all(Releases::safePart)

    fun packageFile(name: String) = name in required || name in extras || name.startsWith("licenses/") || shaderResource(name)

    private fun licenseFiles(root: Path): List<String> {
        val dir = root.resolve("licenses")
        if (Files.notExists(dir, NOFOLLOW_LINKS)) return emptyList()
        return inventoryTree(dir).filterNot { Files.isDirectory(it, NOFOLLOW_LINKS) }
            .map { root.relativize(it).joinToString("/") }.sorted()
    }

    private fun buildId(path: Path): String {
        require(Files.size(LocalFiles.file(path)) in 2..(128L shl 20)) { "VODKA 程序大小异常：$path" }
        val ids = mutableSetOf<String>()
        Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
            require(input.read() == 77 && input.read() == 90) { "无效的 Windows 程序：$path" }
            val block = ByteArray(128 * 1024)
            var tail = ""
            while (true) {
                val n = input.read(block)
                if (n < 0) break
                val s = tail + String(block, 0, n, Charsets.ISO_8859_1)
                id.findAll(s).forEach { ids.add(it.groupValues[1]) }
                tail = s.takeLast(64)
            }
        }
        return ids.singleOrNull() ?: error("无法确认官方构建标识：$path。请使用完整的官方便携包。")
    }

    private fun shaderFiles(root: Path): List<String> {
        val names = inventoryTree(root.resolve(SHADER_DIR)).filterNot { Files.isDirectory(it, NOFOLLOW_LINKS) }
            .map { root.relativize(it).joinToString("/") }.sorted()
        require(names.all(::shaderResource)) { "shader-replace 中含有无效的资源路径。" }
        val programs = names.filter { it.endsWith(".dxil", ignoreCase = true) }
        require(programs.isNotEmpty() && programs.all { Files.size(root.resolve(it)) > 0 }) {
            "shader-replace 缺少有效的 DXIL 着色器，请重新解压完整官方包。"
        }
        return names
    }

    fun receipt(root: Path): String = receipt(root, shaderFiles(root))

    private fun receipt(root: Path, resources: List<String>): String {
        val build = buildId(root.resolve(VodkaAdapter.binary))
        require(build == buildId(root.resolve(VODKA_CORE))) { "VODKA 两个 EXE 的版本不一致，请重新导入完整包。" }
        // Keep the existing sorted path + digest format so older installs still match.
        val shaders = releaseHash(resources.joinToString("\n") { "$it ${fileDigest(root.resolve(it))}" }.toByteArray())
        require(build != BASELINE || shaders == SHADERS) { "VODKA v0.7.0 着色器缺失或已被修改。" }
        val script = LocalFiles.read(root.resolve(SCRIPT), 512 * 1024L)
        require(EngineComponent.baseline.all { it.compatible(script) }) {
            "当前包的运行库清单与已适配版本不同，未写入组件。请改用 VODKA v0.7.0 或更新启动器。"
        }
        return (listOf(build, shaders) + required.map { fileDigest(root.resolve(it)) }).joinToString("\n")
    }

    fun matches(engine: LocalEngine): Boolean = matchesReceipt(engine) { receipt(engine.folder) }

    private fun matchesReceipt(engine: LocalEngine, expected: () -> String): Boolean = try {
        LocalFiles.read(engine.folder.parent.resolve(RECEIPT)) == expected()
    } catch (_: Exception) {
        false
    }

    fun verify(engine: LocalEngine, root: Path = engineRoot) {
        require(engine.build.adapter == VodkaAdapter && engine.managedBy(root)) { "请先导入完整 VODKA 便携包。" }
        check(matches(engine)) { "VODKA 版本已变更或文件不完整，请从启动页重新导入整个目录。原进度和缓存已保留。" }
    }

    fun copy(original: LocalEngine, root: Path): LocalEngine {
        val source = original.folder
        val resources = shaderFiles(source)
        val stamp = receipt(source, resources)
        if (original.managedBy(root) && matchesReceipt(original) { stamp }) return original
        val names = required + resources + extras.filter { Files.exists(source.resolve(it), NOFOLLOW_LINKS) } + licenseFiles(source) +
            EngineComponent.vodka.flatMap { component ->
                component.members.filter { it.presentAt(source) }.map { it.path }
            }
        val manifest = names.associateWith { fileDigest(source.resolve(it)) }
        val key = releaseHash(manifest.toString().toByteArray()).take(16)
        val base = LocalFiles.directories(original.build.base(root))
        val label = if (stamp.substringBefore('\n') == BASELINE) "v0.7.0" else stamp.take(12)
        val dest = base.resolve("import-$label-$key")
        fun checkCopy(dir: Path): LocalEngine {
            val target = dir.resolve(VodkaAdapter.layout.folder)
            val engine = VodkaAdapter.inspect(target.resolve(VodkaAdapter.binary))
            require(LocalFiles.read(dir.resolve(RECEIPT)) == stamp && receipt(target) == stamp &&
                manifest.all { (name, hash) -> fileDigest(target.resolve(name)) == hash }) { "副本与导入包不一致：$target" }
            return engine
        }
        if (!Files.notExists(dest, NOFOLLOW_LINKS)) return checkCopy(dest)
        val stage = Files.createTempDirectory(base, ".import-")
        try {
            for (name in names) {
                val out = stage.resolve(VodkaAdapter.layout.folder).resolve(name)
                LocalFiles.directories(out.parent)
                Files.copy(LocalFiles.file(source.resolve(name)), out, NOFOLLOW_LINKS)
            }
            LocalFiles.save(stage.resolve(RECEIPT), stamp)
            checkCopy(stage)
            Files.move(stage, dest)
        } finally {
            if (Files.exists(stage, NOFOLLOW_LINKS)) removePrivateTree(stage)
        }
        return VodkaAdapter.inspect(dest.resolve(VodkaAdapter.layout.executable))
    }
}
