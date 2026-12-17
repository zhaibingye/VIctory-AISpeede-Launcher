// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.zip.ZipFile

internal data class RuntimeMember(val path: String, val url: String, val source: String) {
    // A CDN can return an HTML error with HTTP 200. This is a format check, not proof of origin.
    fun presentAt(folder: Path): Boolean {
        val file = folder.resolve(path)
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return false
        if (!path.endsWith(".dll")) return Files.size(file) > 0
        return Files.size(file) >= 64 && Files.newInputStream(file, NOFOLLOW_LINKS).use {
            it.read() == 'M'.code && it.read() == 'Z'.code
        }
    }
}

internal enum class RuntimeStatus(val label: String) { MISSING("未安装"), INSTALLED("已安装"), REPAIR("需要修复") }

internal enum class EngineComponent(val group: String, val title: String) {
    D3D12("必需", "D3D12 Agility SDK"),
    SDL3("手柄输入", "SDL3"),
    DLSS("超分与光线重建", "NVIDIA DLSS"),
    DLSSRR("超分与光线重建", "DLSS Ray Reconstruction"),
    FSR("超分与帧生成", "AMD FidelityFX"),
    XeSS("超分与帧生成", "Intel XeSS"),
    Streamline("帧生成与低延迟", "NVIDIA Streamline"),
    MFG("帧生成与低延迟", "Universal MFG-Unlocker"),
    DLSSINT8("DLSS 加速", "DLSS INT8 Accelerator"),
    FrameWarp("帧生成与低延迟", "NVIDIA Reflex 2 Frame Warp"),
    NR("实验性神经渲染", "DLSS 5 NR · RTX 50"),
    NRCompat("实验性神经渲染", "DLSS 5 NR · RTX 20/30/40（未签名）"),
    OptiScaler("超分与帧生成", "OptiScaler · DXGI");

    val version get() = catalog.getValue(name).first()[1]
    val members by lazy {
        catalog.getValue(name).map { row ->
            require(row.size == 5 && row[1] == version)
            TorrentFiles.relative(row[2])
            RuntimeMember(row[2], row[3], row[4])
        }
    }
    // Never use download locations supplied by an imported package.
    fun compatible(script: String) = script.contains(version) && members.all {
        script.contains(it.path.substringAfter('/'), true)
    }

    fun files(adapter: TranslatorAdapter): List<RuntimeMember> {
        require(this in forAdapter(adapter))
        return members.map { item ->
            val path = if (adapter == LarpAdapter && this != MFG) "bin/${item.path}" else item.path
            item.copy(path = path, source = "$name/${item.path}")
        }
    }

    fun status(folder: Path, adapter: TranslatorAdapter = VodkaAdapter): RuntimeStatus {
        val members = files(adapter)
        // The GUI may have installed fewer supplementary license files than the PowerShell package.
        val required = members.filter { it.path.endsWith(".dll") }
        return when {
            required.all { it.presentAt(folder) } -> RuntimeStatus.INSTALLED
            members.any { !Files.notExists(folder.resolve(it.path), NOFOLLOW_LINKS) } -> RuntimeStatus.REPAIR
            else -> RuntimeStatus.MISSING
        }
    }
    companion object {
        val vodka = entries.filter { it != OptiScaler }
        // The official 0.7.0 script predates the GUI-only components. Its original nine
        // requirements still apply to previously installed builds.
        val baseline = vodka.filterNot { it in setOf(FrameWarp, NR, NRCompat) }
        private val larp = listOf(SDL3, Streamline, MFG, OptiScaler)
        fun forAdapter(adapter: TranslatorAdapter) = if (adapter == LarpAdapter) larp else vodka

        private val catalog by lazy {
            checkNotNull(EngineComponent::class.java.getResourceAsStream("/vodka-runtimes.txt"))
                .bufferedReader().useLines { lines ->
                    lines.filterNot { it.startsWith('#') || it.isBlank() }.map { it.split('|') }.groupBy { it[0] }
                }
        }
    }
}

private const val MAX_MEMBER = 512L shl 20

internal fun saveRuntimeFile(input: InputStream, file: Path, limit: Long, control: TransferControl,
                             meter: ReleaseMeter? = null, expectedSize: Long = -1) {
    var size = 0L
    val block = ByteArray(128 * 1024)
    Files.newOutputStream(file, CREATE_NEW, NOFOLLOW_LINKS).use { out ->
        while (true) {
            control.checkpoint()
            val count = input.read(block)
            if (count < 0) break
            size += count
            releaseCheck(size <= limit) { "运行库文件超过大小限制。" }
            out.write(block, 0, count)
            meter?.update(size)
        }
    }
    releaseCheck(expectedSize < 0 || size == expectedSize) { "运行库文件未完整下载（$size / $expectedSize）。" }
    meter?.update(size, finish = true)
}

internal fun extractRuntimeArchive(source: Path, items: List<RuntimeMember>, stage: Path, control: TransferControl) {
    ZipFile(source.toFile()).use { zip ->
        for (item in items) {
            val entry = zip.getEntry(item.source) ?: throw IOException("压缩包缺少 ${item.source}")
            val target = stage.resolve(item.path)
            LocalFiles.directories(target.parent)
            if (Files.exists(target, NOFOLLOW_LINKS)) Files.delete(LocalFiles.file(target))
            zip.getInputStream(entry).use { saveRuntimeFile(it, target, MAX_MEMBER, control, expectedSize = entry.size) }
            releaseCheck(item.presentAt(stage)) { "运行库文件缺失或格式错误：${item.path}" }
        }
    }
}

/** Stage only known files. Never move entire shared directories, including dlss/ and the executable root. */
internal fun publishRuntime(folder: Path, stage: Path, items: List<RuntimeMember>, control: TransferControl) {
    val previous = Files.createDirectory(stage.resolve("previous"))
    val moved = mutableListOf<Pair<Path, Path>>()
    val installed = mutableListOf<Path>()
    for (item in items) {
        control.checkpoint()
        require(item.presentAt(stage)) { "运行库文件缺失或格式错误：${item.path}" }
        val target = folder.resolve(item.path)
        LocalFiles.directories(target.parent)
        if (!Files.notExists(target, NOFOLLOW_LINKS)) LocalFiles.file(target)
    }
    if (!control.committed) control.beginCommit()
    try {
        for ((i, item) in items.withIndex()) {
            val target = folder.resolve(item.path)
            LocalFiles.directories(target.parent, false)
            if (!Files.notExists(target, NOFOLLOW_LINKS)) {
                val old = Files.move(LocalFiles.file(target), previous.resolve(i.toString()))
                moved.add(old to target)
            }
            installed.add(Files.move(LocalFiles.file(stage.resolve(item.path)), target))
        }
        require(items.all { it.presentAt(folder) }) { "运行库文件写入不完整。" }
    } catch (failure: Exception) {
        try {
            for (file in installed.asReversed()) Files.move(LocalFiles.file(file), stage.resolve(folder.relativize(file)))
            for ((old, target) in moved.asReversed()) Files.move(LocalFiles.file(old), target)
        } catch (e: Exception) {
            failure.addSuppressed(e)
            throw IOException("无法完整回滚，已保留原文件：$previous", failure)
        }
        throw failure
    }
}

internal class RuntimeTransfer(
    private val engine: LocalEngine, private val components: List<EngineComponent>,
    private val root: Path = engineRoot, private val data: Path = dataDir,
    private val bundle: Path = OfflineBundles.components
) : ManagedTransfer {
    override val keepsPartialProgress = false
    override fun cancel(purge: Boolean, log: (String) -> Unit) = Unit

    private val adapter = engine.build.adapter
    private fun verify() {
        require(engine.managedBy(root) && adapter.inspect(engine.exe).build == engine.build) { "请选择受管的转译器版本。" }
        if (adapter == VodkaAdapter) VodkaPackage.verify(engine, root)
    }

    override fun run(control: TransferControl, log: (String) -> Unit): Path {
        val folder = engine.folder
        require(components.isNotEmpty() && components.all { it in EngineComponent.forAdapter(adapter) })
        GameLock.use(data) { verify() }
        val temp = Files.createTempDirectory(folder.parent, ".runtime-")
        val staged = linkedMapOf<EngineComponent, Path>()
        val failed = mutableListOf<String>()
        val preserve = mutableListOf<Path>()
        fun attempt(component: EngineComponent, action: () -> Unit) {
            control.checkpoint()
            try { action() }
            catch (e: TransferInterrupted) { throw e }
            catch (e: Exception) {
                val message = "${component.title}：${e.message}"
                log(message)
                failed += message
                control.report(TransferMeter(component.title, "未完成"))
            }
        }
        try {
            for (component in components.distinct()) attempt(component) {
                // On retry, leave components that were installed successfully alone.
                if (component.status(folder, adapter) == RuntimeStatus.INSTALLED) return@attempt
                val stage = Files.createDirectory(temp.resolve(component.name))
                control.report(TransferMeter(component.title, "正在解压内置组件"))
                extractRuntimeArchive(LocalFiles.file(bundle), component.files(adapter), stage, control)
                staged[component] = stage
            }
            if (staged.isNotEmpty()) GameLock.use(data) {
                verify()
                for ((component, stage) in staged) attempt(component) {
                    try {
                        val files = component.files(adapter).filterNot {
                            it.path.endsWith(".ini") && Files.exists(folder.resolve(it.path), NOFOLLOW_LINKS)
                        }
                        publishRuntime(folder, stage, files, control)
                        control.report(TransferMeter(component.title, "已安装"))
                    } catch (e: Exception) {
                        // Never discard the originals if rollback itself was interrupted.
                        val old = stage.resolve("previous")
                        if (!Files.notExists(old, NOFOLLOW_LINKS) && runCatching {
                            Files.newDirectoryStream(LocalFiles.directories(old, false)).use { it.iterator().hasNext() }
                        }.getOrDefault(true)) preserve.add(old)
                        throw e
                    }
                }
            }
            control.checkpoint()
            if (failed.isNotEmpty()) throw IOException("部分组件未完成，重试时将跳过已安装的组件。\n" + failed.joinToString("\n"))
            return folder
        } finally {
            if (preserve.isEmpty()) runCatching { removePrivateTree(temp) }
                .onFailure { log("保留运行库暂存：$temp · ${it.message}") }
            else log("保留未能恢复的原件：$preserve")
        }
    }
}
