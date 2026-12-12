// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.HexFormat

internal fun fileDigest(file: Path): String {
    val md = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(TorrentFiles.file(file), NOFOLLOW_LINKS).use { input ->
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

internal data class LocalEngine(val exe: Path, val build: EngineBuild, val folder: Path, val tag: String? = null) {
    private val container get() = if (build.adapter == LarpAdapter) folder.parent?.parent else folder.parent
    private val match get() = container?.fileName?.toString()?.let(versionName::matchEntire)
    val label get() = listOfNotNull(tag ?: match?.groupValues?.get(2) ?: folder.fileName?.toString(),
        build.variant.takeIf { build.adapter == LarpAdapter },
        match?.takeIf { it.groupValues[1] == "import" }?.let { "导入 " + it.groupValues[3].take(6) }).joinToString(" · ")
    fun managedBy(root: Path) = match != null && container?.parent == build.base(root) &&
        folder == container?.resolve(if (build.adapter == LarpAdapter) "app/Larp" else "app")
    fun matches(release: Release) = build == release.build && container == engineDirectory(engineRoot, release)
    fun cache(data: Path): Path {
        if (build.adapter == LarpAdapter) return folder.resolve("cache")
        val id = releaseHash("$exe/${fileDigest(exe)}".toByteArray()).take(24)
        return data.resolve("Darner/Cache/$id")
    }
    override fun toString() = label
}

internal fun localEngines(adapter: TranslatorAdapter, imports: List<Path>, root: Path = engineRoot): List<LocalEngine> {
    val candidates = linkedSetOf<Path>()
    if (adapter == DarnerAdapter) candidates.addAll(imports)
    for (variant in adapter.variants) {
        val base = EngineBuild(adapter, variant).base(root)
        if (!Files.isDirectory(base, NOFOLLOW_LINKS)) continue
        Files.newDirectoryStream(TorrentFiles.directories(base, false)).use { entries ->
            for (child in entries) if (versionName.matches(child.fileName.toString())) {
                candidates.add(child.resolve(if (adapter == LarpAdapter) "app/Larp/bin/larp.exe" else "app/darner.exe"))
            }
        }
    }
    return candidates.mapNotNull { runCatching { adapter.inspect(it) }.getOrNull() }
        .filter { it.managedBy(root) || (adapter == DarnerAdapter && it.exe in imports) }
        .sortedByDescending { it.label.replace(Regex("[0-9]+")) { n -> n.value.padStart(10, '0') } }
}

internal fun resolveImport(adapter: TranslatorAdapter, selected: Path): LocalEngine {
    val exe = when {
        !Files.isDirectory(selected) -> selected
        adapter == DarnerAdapter -> selected.resolve(adapter.binary)
        Files.isDirectory(selected.resolve("Larp/bin")) -> selected.resolve("Larp/bin/larp.exe")
        Files.isDirectory(selected.resolve("bin")) -> selected.resolve("bin/larp.exe")
        else -> selected.resolve("larp.exe")
    }
    return adapter.inspect(exe)
}

// Only import the program tree and fixed entry points. No data, caches, overrides or game payload.
internal fun importEngine(original: LocalEngine, root: Path = engineRoot): LocalEngine {
    if (original.build.adapter == DarnerAdapter || original.managedBy(root)) return original
    val source = original.folder
    val files = mutableListOf<Path>()
    for (item in LarpAdapter.required + listOf("options.ini", "configure.cmd", "LICENSE.txt", "README.txt", "controls.example.ini")) {
        val file = source.resolve(item)
        if ('/' !in item && !Files.notExists(file, NOFOLLOW_LINKS)) files.add(TorrentFiles.file(file))
    }
    fun collect(dir: Path) {
        Files.newDirectoryStream(TorrentFiles.directories(dir, false)).use { children ->
            for (child in children) {
                val name = child.fileName.toString().lowercase()
                if (name in setOf("cache","logs","data","game","saves","storage","temp","user.env","user.ps1",GAME)) continue
                if (TorrentFiles.attrs(child).isDirectory) {
                    if (Files.notExists(child.resolve(GAME), NOFOLLOW_LINKS)) collect(child)
                } else files.add(TorrentFiles.file(child))
            }
        }
    }
    collect(source.resolve("bin"))
    val manifest = files.sorted().associate { source.relativize(it) to fileDigest(it) }
    val key = releaseHash(manifest.toString().toByteArray()).take(16)
    val base = TorrentFiles.directories(original.build.base(root))
    val dest = base.resolve("import-${original.tag}-$key")
    fun verify(folder: Path): LocalEngine {
        val copy = folder.resolve("app/Larp")
        require(manifest.all { (rel, digest) -> fileDigest(copy.resolve(rel)) == digest }) { "运行副本与原包不一致：$copy" }
        return LarpAdapter.inspect(copy.resolve("bin/larp.exe"))
    }
    if (Files.exists(dest, NOFOLLOW_LINKS)) return verify(dest)
    val stage = Files.createTempDirectory(base, ".import-")
    try {
        for (rel in manifest.keys) {
            val out = stage.resolve("app/Larp").resolve(rel)
            TorrentFiles.directories(out.parent)
            Files.copy(TorrentFiles.file(source.resolve(rel)), out, NOFOLLOW_LINKS)
        }
        verify(stage)
        Files.move(stage, dest)
    } finally {
        if (Files.exists(stage, NOFOLLOW_LINKS)) removePrivateTree(stage)
    }
    return verify(dest)
}

// Audit the entire tree before any deletion. Never traverse even a Windows junction.
internal fun inventoryTree(root: Path): List<Path> {
    TorrentFiles.directories(root, false)
    val paths = mutableListOf<Path>()
    fun visit(dir: Path) {
        paths.add(dir)
        Files.newDirectoryStream(dir).use { children ->
            for (child in children) {
                val attrs = TorrentFiles.attrs(child)
                if (attrs.isDirectory) visit(child) else {
                    require(attrs.isRegularFile)
                    paths.add(child)
                }
            }
        }
    }
    visit(root)
    return paths
}

internal fun removePrivateTree(root: Path) {
    for (p in inventoryTree(root).asReversed()) {
        TorrentFiles.attrs(p)
        Files.delete(p)
    }
}
