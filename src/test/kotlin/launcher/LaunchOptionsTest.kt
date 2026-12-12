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

    @Test fun darnerUsesOnlyPortableDirectoriesAndDetectsChangedBinary() {
        val exe = Files.writeString(root.resolve("darner.exe"), "first")
        val imported = importEngine(resolveImport(DarnerAdapter, exe), installs)
        assertEquals(exe, imported.exe)
        fun plan() = planLaunch(DarnerAdapter, exe, game, larpEntry.choices.last(), data, installs)
        val first = plan()
        val env = mutableMapOf("DARNER_DATA_DIR" to "elsewhere", "DARNER_CONSOLE" to "manual")
        first.configure(env)
        assertEquals("darner", first.entry)
        assertEquals(game.parent.toString(), env["DARNER_GAME_DIR"])
        assertFalse(env.contains("DARNER_CONSOLE"))
        for ((key, value) in env) if (key != "DARNER_GAME_DIR") assertTrue(Path.of(value).startsWith(data))
        Files.writeString(exe, "second")
        assertNotEquals(first.cache, plan().cache)
        Files.writeString(root.resolve(GAME), "wrong game")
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
        val exe = Files.writeString(root.resolve("darner.exe"), "first")
        val plan = planLaunch(DarnerAdapter, exe, game, larpEntry.choices.first(), data, installs)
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
