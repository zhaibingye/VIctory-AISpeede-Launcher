// SPDX-License-Identifier: GPL-3.0-only
package launcher

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class LaunchOptionsTest {
    @TempDir lateinit var root: Path
    private val data get() = root.resolve("LauncherData")
    private val installs get() = root.resolve("engines")
    private val game get() = Files.writeString(Files.createDirectories(root.resolve("游戏 & files")).resolve(GAME),"sample")

    @Test fun vodkaUsesOfficialFrontendAndRejectsChangedBuilds() {
        val exe = importEngine(fakeVodka(root.resolve("source")), installs).exe
        fakeManifest(game)
        fun plan() = planLaunch(VodkaAdapter, exe, game, larpEntry.choices.last(), data, installs)
        val first = plan()
        val env = mutableMapOf("LARP_DATA_DIR" to "elsewhere", "LARP_CONSOLE" to "manual")
        first.configure(env)
        assertEquals("vodka", first.entry)
        assertEquals("vodka-launcher.exe", first.engine.exe.fileName.toString())
        assertTrue(env.isEmpty())
        assertEquals(exe.parent.resolve("cache"), first.cache)
        Files.writeString(exe, "replaced")
        assertFails { plan() }
    }

    @Test fun larpUsesBothScriptsAndNeverWritesBackToTheOriginal() {
        val original = fakeLarp(root.resolve("Larp"))
        Files.writeString(original.folder.resolve("options.ini"), "menu")
        val copy = importEngine(original, installs)
        for (entry in larpEntry.choices) {
            val plan = planLaunch(LarpAdapter, copy.exe, game, entry, data, installs)
            assertEquals(entry.value, plan.entry)
            assertTrue(plan.environment.isEmpty())
            assertEquals("menu", Files.readString(copy.folder.resolve("options.ini")))
            assertEquals(game.parent.toString(), Files.readString(copy.folder.resolve("game-dir.txt")).removePrefix("\uFEFF").trim())
            assertTrue(Files.notExists(original.folder.resolve("game-dir.txt")))
            assertFails { planLaunch(LarpAdapter, original.exe, game, entry, data, installs) }
        }
    }

    @Test fun clearAConfirmedCacheRejectsALinkWithoutRemovingAnything() {
        val exe = importEngine(fakeVodka(root.resolve("source")), installs).exe
        fakeManifest(game)
        val plan = planLaunch(VodkaAdapter, exe, game, larpEntry.choices.first(), data, installs)
        val cache = EngineCache(data, installs)
        cache.register(plan)
        val item = Files.writeString(plan.cache.resolve("shader"), "cache")
        val info = cache.inspect(plan.engine)
        assertEquals(5L, info.bytes)
        val link = plan.cache.resolve("unsafe")
        createJunction(link, game.parent)
        try {
            assertFails { cache.clear(info, game) }
            assertTrue(Files.isRegularFile(item))
        } finally { Files.delete(link) }
        cache.clear(info, game)
        assertFalse(Files.exists(item))
        assertTrue(Files.isDirectory(plan.profile))
    }
}
