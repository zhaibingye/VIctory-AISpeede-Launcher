// SPDX-License-Identifier: GPL-3.0-only
package launcher

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class ProgressStoreTest {
    @TempDir lateinit var root: Path
    private val data get() = root.resolve("便携 data & test")
    private val store get() = ProgressStore(data)

    private fun plan(larp: Boolean): RuntimePlan {
        val game = Files.writeString(root.resolve(GAME), "dummy")
        fakeManifest(game)
        val engines = root.resolve("engines")
        val engine = if (larp) importEngine(fakeLarp(root.resolve("original")), engines)
            else importEngine(fakeVodka(root.resolve("vodka-src")), engines)
        return planLaunch(engine.build.adapter, engine.exe, game, larpEntry.choices.first(), data, engines)
    }

    private fun writePair(folder: Path, text: String) {
        for (part in listOf("saves", "storage"))
            Files.writeString(Files.createDirectories(folder.resolve(part)).resolve("slot"), text + part)
    }
    private fun checkPair(folder: Path, text: String) {
        for (part in listOf("saves", "storage"))
            assertEquals(text + part, Files.readString(folder.resolve("$part/slot")))
    }
    @Test fun importBacksUpEachContentOnceAndKeepsThePreviousPairAvailable() {
        val source = root.resolve("from")
        writePair(store.current, "before")
        writePair(source, "after")
        store.importPair(source, false) { true }
        checkPair(store.current, "after")
        checkPair(source, "after")
        val snapshots = Files.list(store.backups).use { it.toList() }
        assertEquals(2, snapshots.size)
        assertEquals(setOf("beforesaves", "aftersaves"),
            snapshots.map { Files.readString(it.resolve("saves/slot")) }.toSet())
    }

    @Test fun changedProgressDuringConfirmationIsNotReplaced() {
        val source = root.resolve("incoming")
        writePair(store.current, "before")
        writePair(source, "after")
        assertFailsWith<IllegalStateException> {
            store.importPair(source, false) {
                writePair(store.current, "newer")
                true
            }
        }
        checkPair(store.current, "newer")
        checkPair(source, "after")
    }

    // Unlink before JUnit recursively cleans its isolated temp folder.
    private fun unlink(folder: Path) {
        for (name in listOf("saves", "storage")) {
            val link = folder.resolve(name)
            if (Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                (Files.getAttribute(link, "dos:attributes", java.nio.file.LinkOption.NOFOLLOW_LINKS) as Int) and 0x400 != 0)
                Files.delete(link)
        }
    }

    @Test fun actualWindowsJunctionsShareBothDirectionsAndRestoreAnIntactSnapshot() {
        val vodka = plan(false)
        val larp = plan(true)
        writePair(vodka.profile, "first")
        Files.writeString(vodka.profile.resolve("settings.ini"), "private")
        try {
            store.bind(vodka) { error("no conflict") }
            store.bind(larp) { error("no conflict") }
            checkPair(larp.profile, "first")
            assertTrue(Files.notExists(larp.profile.resolve("settings.ini")))
            val saved = store.backupNow()
            writePair(larp.profile, "second")
            store.bind(vodka) { false }
            checkPair(vodka.profile, "second")
            writePair(vodka.profile, "third")
            checkPair(larp.profile, "third")
            store.importPair(saved, true) { true }
            checkPair(larp.profile, "first")
            val exported = store.export(root)
            checkPair(exported, "first")
            Files.writeString(saved.resolve("storage/slot"), "modified")
            assertFails { store.importPair(saved, true) { true } }
            checkPair(vodka.profile, "first")
            Files.createDirectory(vodka.profile.resolve("import-pending"))
            assertFails { store.bind(vodka) { true } }
            Files.delete(larp.profile.resolve("saves"))
            Files.createDirectory(larp.profile.resolve("saves"))
            assertFails { store.bind(larp) { true } }
            checkPair(store.current, "first")
        } finally { unlink(vodka.profile); unlink(larp.profile) }
    }

    @Test fun bothTranslatorsSwitchRegisteredProfilesWithoutTouchingOtherData() {
        val vodka = plan(false)
        val larp = plan(true)
        val second = ProgressStore(data, "p2")
        writePair(second.current, "other")
        writePair(vodka.profile, "first")
        try {
            store.bind(vodka) { true }
            store.bind(larp) { true }
            assertEquals(listOf("main", "p2"), store.profiles())
            second.bind(vodka) { true }
            checkPair(larp.profile, "first")
            second.bind(larp) { true }
            checkPair(larp.profile, "other")
            checkPair(vodka.profile, "other")
            store.bind(larp) { true }
            store.bind(vodka) { true }
            checkPair(larp.profile, "first")
            checkPair(vodka.profile, "first")
            checkPair(second.current, "other")
            assertFails { ProgressStore(data, "missing").bind(vodka) { true } }
        } finally { unlink(vodka.profile); unlink(larp.profile) }
    }

    @Test fun secondLinkFailurePreservesTheOriginalPair() {
        val vodka = plan(false)
        writePair(vodka.profile, "original")
        var count = 0
        val failing = ProgressStore(data) { link, target ->
            if (++count == 2) error("simulated failure")
            createJunction(link, target)
        }
        assertFails { failing.bind(vodka) { true } }
        assertEquals(2, count)
        checkPair(vodka.profile, "original")
        checkPair(store.current, "original")
        assertTrue(LocalFiles.attrs(vodka.profile.resolve("saves")).isDirectory)
    }

    @Test fun incompleteAndConflictingProgressAreNeverSilentlyCombined() {
        val vodka = plan(false)
        writePair(store.current, "A")
        Files.createDirectories(vodka.profile.resolve("saves"))
        assertFails { store.bind(vodka) { true } }
        writePair(vodka.profile, "B")
        var asked = false
        assertFails { store.bind(vodka) { asked = true; false } }
        assertTrue(asked)
        checkPair(store.current, "A")
        checkPair(vodka.profile, "B")
        assertEquals(2L, Files.list(store.backups).use { it.count() })
    }

    @Test fun lockExcludesSimultaneousDataOperations() {
        GameLock.use(data) { assertFails { GameLock.use(data) {} } }
        GameLock.use(data) {}
    }
}
