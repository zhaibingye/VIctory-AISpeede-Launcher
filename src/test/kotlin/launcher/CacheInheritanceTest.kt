// SPDX-License-Identifier: GPL-3.0-only
package launcher

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class CacheInheritanceTest {
    @TempDir lateinit var root: Path
    private val installs get() = root.resolve("engines")
    private val data get() = root.resolve("data")
    private val cache get() = EngineCache(data, installs)
    private val game by lazy {
        Files.writeString(Files.createDirectory(root.resolve("游戏")).resolve(GAME), "fixture").also { fakeManifest(it) }
    }

    private fun plan(engine: LocalEngine) =
        planLaunch(engine.build.adapter, engine.exe, game, larpEntry.choices.first(), data, installs)

    private fun larp(tag: String, gpu: String = "NVIDIA", kind: String = "version"): RuntimePlan {
        val base = EngineBuild(LarpAdapter, gpu).base(installs)
        val folder = base.resolve("$kind-$tag-0123456789abcdef/app/Larp")
        fakeLarp(folder, gpu)
        Files.writeString(folder.resolve("BUILD.txt"), "LarpCity $tag - Windows $gpu (FULL)")
        return plan(resolveImport(LarpAdapter, folder))
    }

    private fun vodka(tag: String): RuntimePlan {
        val base = EngineBuild(VodkaAdapter, "windows").base(installs)
        val engine = fakeVodka(base.resolve("version-$tag-0123456789abcdef/app"))
        Files.writeString(engine.folder.parent.resolve(VodkaPackage.RECEIPT), VodkaPackage.receipt(engine.folder))
        return plan(engine)
    }

    private fun seed(plan: RuntimePlan, name: String = "shaders/one.bin", value: String = "compiled"): Path {
        cache.register(plan)
        val file = plan.cache.resolve(name)
        Files.createDirectories(file.parent)
        return Files.writeString(file, value)
    }

    private fun empty(plan: RuntimePlan) = Files.newDirectoryStream(plan.cache).use { !it.iterator().hasNext() }

    @Test fun closestLowerUsesNumericOrderEvenWhenNewerInstalledAndNearestIsEmpty() {
        seed(larp("v1.9.0"), value = "older")
        seed(larp("v1.10.0", kind = "import"), value = "selected")
        seed(larp("v1.10.1"), "images/a")
        seed(larp("v1.10.2"), "shaders/blank", "")
        seed(larp("v1.10.4"), value = "too new")
        seed(larp("v1.10.3", kind = "import"), value = "same")
        val target = larp("v1.10.3")
        cache.prepare(target)
        assertEquals("selected", Files.readString(target.cache.resolve("shaders/one.bin")))
        assertEquals("v1.10.0", cache.inspect(target.engine).inheritedFrom)
    }

    @Test fun vodkaCopiesOnlyShaderAndPipelineTreesAndClearDoesNotRepopulate() {
        val source = vodka("v0.7.0")
        val shader = seed(source)
        val pipeline = seed(source, "pipelines/blobs/data/pso", "pipeline")
        val stamp = Files.getLastModifiedTime(pipeline)
        for (path in listOf("shaders/foo.tmp", "pipelines/pending.part", "images/asset", "dstorage/file",
            "data/old", "pipelines/logs/other", "shaders/saves/file", "misc.txt"))
            seed(source, path)
        val target = vodka("v0.7.1")
        val meters = mutableListOf<CacheProgress>()
        cache.prepare(target, progress = { meters.add(it) })
        val info = cache.inspect(target.engine)
        assertEquals("v0.7.0", info.inheritedFrom)
        assertEquals(16L, info.bytes)
        assertEquals(info.bytes, meters.last().done)
        assertEquals(info.bytes, meters.last().total)
        val copied = target.cache.resolve("pipelines/blobs/data/pso")
        assertEquals(stamp, Files.getLastModifiedTime(copied))
        assertFalse(Files.isSameFile(copied, pipeline))
        Files.writeString(copied, "new")
        assertEquals("pipeline", Files.readString(pipeline))
        Files.writeString(shader, "changed")
        seed(source, "shaders/added")
        cache.prepare(plan(target.engine))
        assertEquals("compiled", Files.readString(target.cache.resolve("shaders/one.bin")))
        assertFalse(Files.exists(target.cache.resolve("shaders/added")))
        cache.clear(cache.inspect(target.engine), game)
        cache.prepare(plan(target.engine))
        assertTrue(empty(target))
        assertNull(cache.inspect(target.engine).inheritedFrom)
        assertEquals("changed", Files.readString(shader))
    }

    @Test fun neverInheritsFromHigherOtherTranslatorOtherGpuOrUnorderedBuilds() {
        seed(larp("v1.2.4"))
        seed(larp("v1.2.2-amd", "AMD"))
        seed(larp("v1.2.2-arc", "Intel Arc"))
        seed(larp("v1.2.2-rc.1"))
        seed(vodka("v0.7.0"))
        for (target in listOf(larp("v1.2.3"), vodka("v0.6.1"), vodka("v0.8.0-preview"))) {
            cache.prepare(target)
            assertTrue(empty(target))
        }
        val target = larp("v1.2.3-amd", "AMD")
        cache.prepare(target)
        assertEquals("v1.2.2", cache.inspect(target.engine).inheritedFrom)
    }

    @Test fun preexistingRegistrationAndFirstLaunchWithoutASourceAreFinal() {
        val old = larp("v1.0.2")
        val used = larp("v1.0.3")
        val fresh = larp("v1.0.4")
        cache.register(old)
        seed(used, "images/existing")
        cache.prepare(fresh)
        seed(larp("v1.0.1"))
        for (target in listOf(old, used, fresh)) {
            cache.prepare(target)
            assertFalse(Files.exists(target.cache.resolve("shaders")))
        }
        assertEquals("compiled", Files.readString(used.cache.resolve("images/existing")))
    }

    @Test fun manuallyRemovedRootDoesNotReinheritAndUnmanagedContentsAreNotAdopted() {
        seed(larp("v1.0.0"))
        val target = larp("v1.0.1")
        cache.prepare(target)
        assertEquals("v1.0.0", cache.inspect(target.engine).inheritedFrom)
        removePrivateTree(target.cache)
        cache.prepare(plan(target.engine))
        assertTrue(empty(target))
        assertNull(cache.inspect(target.engine).inheritedFrom)
        val untracked = larp("v1.0.2")
        val existing = Files.writeString(untracked.cache.resolve("existing"), "user")
        cache.prepare(untracked)
        assertTrue(Files.notExists(untracked.cache.resolve("shaders")))
        assertEquals("user", Files.readString(existing))
        assertFails { cache.inspect(untracked.engine) }
    }

    @Test fun lockedOrMissingFilesCannotPublishHalfACache() {
        val source = larp("v1.1.0")
        seed(source)
        val second = seed(source, "pipelines/missing")
        val target = larp("v1.1.1")
        cache.prepare(target, progress = { if (it.done > 0) Files.deleteIfExists(second) })
        assertTrue(empty(target))
        assertNull(cache.inspect(target.engine).inheritedFrom)
        assertEquals("compiled", Files.readString(source.cache.resolve("shaders/one.bin")))
    }

    @Test fun cancelledCopyLeavesNoPublishedFileAndNoRetry() {
        val source = larp("v2.0.0")
        val file = seed(source, value = "a".repeat(600000))
        val target = larp("v2.0.1")
        var stop = false
        cache.prepare(target, progress = { if (it.done > 0) stop = true }, skip = { stop })
        assertTrue(stop)
        cache.prepare(target)
        assertTrue(empty(target))
        assertEquals(600000L, Files.size(file))
        assertTrue(Files.list(target.engine.folder).use { paths -> paths.noneMatch { it.fileName.toString().startsWith(".victory-cache-") } })
    }

    @Test fun lowSpaceAndMidCopyChangesLeaveOriginalFilesAlone() {
        val source = larp("v1.1.0")
        val file = seed(source)
        val target = larp("v1.1.1")
        cache.register(target)
        val job = CacheInheritance(target.engine, "a".repeat(64), {}, { false }, {}, freeSpace = { 1L })
        assertNull(job.copyFrom({ listOf(source.engine) }) { true })
        assertTrue(empty(target))
        val another = larp("v1.1.2")
        val report = mutableListOf<String>()
        cache.prepare(another, progress = {
            if (it.done > 0) Files.writeString(another.cache.resolve("existing"), "other")
        }, log = { report.add(it) })
        assertTrue(report.any { it.contains("跳过") })
        assertEquals("other", Files.readString(another.cache.resolve("existing")))
        assertTrue(Files.notExists(another.cache.resolve("shaders")))
        assertEquals("compiled", Files.readString(file))
    }

    @Test fun changedSourceOrJunctionIsSkippedWithoutTouchingExternalFiles() {
        val source = larp("v1.0.0")
        seed(source, value = "ok")
        val changed = larp("v1.0.1")
        seed(changed)
        Files.writeString(changed.engine.exe, "changed")
        val linked = larp("v1.0.2")
        seed(linked)
        val external = Files.writeString(root.resolve("important"), "untouched")
        val link = linked.cache.resolve("pipelines")
        createJunction(link, root)
        try {
            val target = larp("v1.0.3")
            cache.prepare(target)
            assertEquals("v1.0.0", cache.inspect(target.engine).inheritedFrom)
            assertEquals("ok", Files.readString(target.cache.resolve("shaders/one.bin")))
            assertEquals("untouched", Files.readString(external))
        } finally { Files.delete(link) }
    }

    @Test fun afterCrashOnlyPrivateStagingIsCleanedAndTheVersionStaysIndependent() {
        val target = larp("v1.0.1")
        cache.register(target)
        val id = releaseHash(Files.getAttribute(target.cache, "user:VictoryCache") as ByteArray)
        val stage = target.engine.folder.resolve(".victory-cache-$id")
        Files.createDirectory(stage)
        val partial = Files.writeString(stage.resolve("partial"), "owned")
        cache.prepare(target)
        assertTrue(Files.exists(partial))
        Files.setAttribute(stage, "user:VictoryCacheCopy", id.toByteArray())
        seed(larp("v1.0.0"))
        cache.prepare(target)
        assertTrue(Files.notExists(stage))
        assertTrue(empty(target))
    }
}
