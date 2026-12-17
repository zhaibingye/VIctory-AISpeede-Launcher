// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.HexFormat

internal fun fileDigest(file: Path): String {
    val md = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(LocalFiles.file(file), NOFOLLOW_LINKS).use { input ->
        val block = ByteArray(128 * 1024)
        while (true) {
            val count = input.read(block)
            if (count < 0) break
            md.update(block, 0, count)
        }
    }
    return HexFormat.of().formatHex(md.digest())
}

private val versionName = Regex("""(version|import)-([\w.-]+)-([0-9a-f]{16})""")
internal fun EngineBuild.base(root: Path) = root.resolve(adapter.id).resolve(variant.replace(" ", "-"))
internal fun engineDirectory(root: Path, release: Release): Path {
    val build = requireNotNull(release.build)
    val slug = release.tag.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(48)
    val key = releaseHash("${release.tag}/${release.name}".toByteArray()).take(16)
    return build.base(root).resolve("version-$slug-$key")
}

internal data class LocalEngine(val exe: Path, val build: EngineBuild, val folder: Path, val tag: String? = null, val changed: Boolean = false) {
    private val container = build.adapter.layout.containerOf(folder)
    private val match = container?.fileName?.toString()?.let(versionName::matchEntire)
    val label get() = listOfNotNull(if (changed) "版本已变更，请重新导入" else null, tag ?: match?.groupValues?.get(2) ?: folder.fileName?.toString(),
        if (build.adapter == VodkaAdapter && !changed) {
            if (match?.groupValues?.get(1) == "version" && match.groupValues[2] in VodkaAdapter.verifiedTags) "已验证" else "待验证"
        } else null,
        build.variant.takeIf { build.adapter == LarpAdapter },
        match?.takeIf { it.groupValues[1] == "import" }?.let { "导入 " + it.groupValues[3].take(6) }).joinToString(" · ")
    fun managedBy(root: Path) = match != null && container?.parent == build.base(root) &&
        folder == container?.resolve(build.adapter.layout.folder)
    fun matches(release: Release) = build == release.build && container == engineDirectory(engineRoot, release)
    val cache get() = folder.resolve("cache")
    val profile get() = folder.resolve("data/$TITLE_ID")
    val saveOrigin get() = listOfNotNull(build.title, tag ?: match?.takeIf { it.groupValues[1] == "version" }?.groupValues?.get(2))
        .joinToString(" ")

    fun cacheVersion(): LauncherVersion? {
        val downloaded = match?.takeIf { it.groupValues[1] == "version" }?.groupValues?.get(2)
        val tag = build.adapter.cacheTag(this, downloaded) ?: return null
        return LauncherVersion.parse(tag.lowercase().removePrefix("v"))
    }
    override fun toString() = label
}

internal fun localEngines(adapter: TranslatorAdapter, root: Path = engineRoot,
                          log: (String) -> Unit = {}): List<LocalEngine> {
    val candidates = linkedSetOf<Path>()
    for (variant in adapter.variants) {
        val base = EngineBuild(adapter, variant).base(root)
        if (!Files.isDirectory(base, NOFOLLOW_LINKS)) continue
        Files.newDirectoryStream(LocalFiles.directories(base, false)).use { entries ->
            for (child in entries) if (versionName.matches(child.fileName.toString())) {
                candidates.add(child.resolve(adapter.layout.executable))
            }
        }
    }
    return candidates.mapNotNull { exe ->
        try {
            val local = adapter.inspect(exe)
            if (adapter.changed(local)) local.copy(changed = true) else local
        } catch (e: Exception) {
            log("已跳过无法读取的 ${adapter.title} 副本 $exe：${e.message}")
            null
        }
    }
        .filter { it.managedBy(root) }
        .sortedByDescending { it.label.replace(Regex("[0-9]+")) { n -> n.value.padStart(10, '0') } }
}

internal fun resolveImport(adapter: TranslatorAdapter, selected: Path) = adapter.inspect(adapter.importPath(selected))

internal fun importEngine(original: LocalEngine, root: Path = engineRoot) =
    original.build.adapter.copyProgram(original, root)

// Only import the program tree and fixed entry points. No data, caches, overrides or game payload.
internal fun copyLarp(original: LocalEngine, root: Path): LocalEngine {
    if (original.managedBy(root)) return original
    val source = original.folder
    val files = mutableListOf<Path>()
    for (item in LarpAdapter.required + listOf("options.ini", "configure.cmd", "LICENSE.txt", "README.txt", "controls.example.ini")) {
        val file = source.resolve(item)
        if ('/' !in item && !Files.notExists(file, NOFOLLOW_LINKS)) files.add(LocalFiles.file(file))
    }
    fun collect(dir: Path) {
        Files.newDirectoryStream(LocalFiles.directories(dir, false)).use { children ->
            for (child in children) {
                val name = child.fileName.toString().lowercase()
                if (name in setOf("cache","logs","data","game","saves","storage","temp","user.env","user.ps1",GAME)) continue
                if (LocalFiles.attrs(child).isDirectory) {
                    if (Files.notExists(child.resolve(GAME), NOFOLLOW_LINKS)) collect(child)
                } else files.add(LocalFiles.file(child))
            }
        }
    }
    collect(source.resolve("bin"))
    val manifest = files.sorted().associate { source.relativize(it) to fileDigest(it) }
    val key = releaseHash(manifest.toString().toByteArray()).take(16)
    val base = LocalFiles.directories(original.build.base(root))
    val dest = base.resolve("import-${original.tag}-$key")
    fun verify(folder: Path): LocalEngine {
        val copy = folder.resolve(LarpAdapter.layout.folder)
        require(manifest.all { (rel, digest) -> fileDigest(copy.resolve(rel)) == digest }) { "运行副本与原包不一致：$copy" }
        return LarpAdapter.inspect(copy.resolve(LarpAdapter.layout.entry))
    }
    if (Files.exists(dest, NOFOLLOW_LINKS)) return verify(dest)
    val stage = Files.createTempDirectory(base, ".import-")
    try {
        for (rel in manifest.keys) {
            val out = stage.resolve(LarpAdapter.layout.folder).resolve(rel)
            LocalFiles.directories(out.parent)
            Files.copy(LocalFiles.file(source.resolve(rel)), out, NOFOLLOW_LINKS)
        }
        verify(stage)
        Files.move(stage, dest)
    } finally {
        if (Files.exists(stage, NOFOLLOW_LINKS)) removePrivateTree(stage)
    }
    return verify(dest)
}
