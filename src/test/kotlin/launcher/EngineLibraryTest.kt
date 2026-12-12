// SPDX-License-Identifier: GPL-3.0-only
package launcher

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

internal fun fakeLarp(root: Path, gpu: String = "NVIDIA"): LocalEngine {
    Files.createDirectories(root.resolve("bin"))
    for (file in LarpAdapter.required) Files.writeString(root.resolve(file),
        if (file == "BUILD.txt") "LarpCity v1.3.1 - Windows $gpu (FULL)\n" else "inert")
    return resolveImport(LarpAdapter, root)
}

class EngineLibraryTest {
    @TempDir lateinit var root: Path
    private val installs get() = root.resolve("engines")

    @Test fun importsKeepOriginalAndFilesSeparateAndReuseVerifiedCopy() {
        val source = fakeLarp(root.resolve("outside"))
        for (item in listOf("data", "cache", "logs", "game")) {
            Files.writeString(Files.createDirectories(source.folder.resolve(item)).resolve("private"), "original")
        }
        Files.writeString(source.folder.resolve("user.ps1"), "custom")
        Files.writeString(source.folder.resolve(GAME), "game")
        val copy = importEngine(source, installs)
        assertTrue(copy.managedBy(installs))
        assertEquals(copy, importEngine(source, installs))
        assertEquals(copy, importEngine(copy, installs))
        for (item in listOf("data","cache","logs","game","user.ps1", GAME)) {
            assertTrue(Files.notExists(copy.folder.resolve(item)))
            assertTrue(Files.exists(source.folder.resolve(item)))
        }
        assertEquals(source, resolveImport(LarpAdapter, source.exe))
        assertEquals(source, resolveImport(LarpAdapter, source.exe.parent))
        assertFails { resolveImport(LarpAdapter, Files.writeString(root.resolve("larp.exe"), "bare")) }
        val other = importEngine(fakeLarp(root.resolve("other"), "AMD"), installs)
        assertNotEquals(copy.folder, other.folder)
        assertEquals(setOf(copy, other), localEngines(LarpAdapter, emptyList(), installs).toSet())
    }

    @Test fun oldSettingsAreIgnoredAndSelectionsAreIndependent() {
        val file = root.resolve("launcher.properties")
        val original = Files.writeString(root.resolve("darner.exe"), "test")
        Files.writeString(file, "engine=ignored\nconsole=series-x\ngame=shared\n")
        val lib = Library(file)
        assertNull(lib.engine)
        assertEquals("shared", lib.game.toString())
        assertEquals("series-s.cmd", larpEntry.selected(lib).value)
        lib.select(original)
        lib.set("translator", "larp")
        assertNull(lib.engine)
        val copy = importEngine(fakeLarp(root.resolve("external")), installs)
        lib.select(copy.exe)
        assertEquals(copy.exe, Library(file).engine)
        lib.set("translator", "darner")
        assertEquals(original, Library(file).engine)
        assertEquals("ignored", lib.get("engine"))
    }
}
