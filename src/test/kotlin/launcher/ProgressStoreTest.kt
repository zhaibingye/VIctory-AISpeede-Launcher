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
        val engines = root.resolve("engines")
        val engine = if (larp) importEngine(fakeLarp(root.resolve("original")), engines)
            else DarnerAdapter.inspect(Files.writeString(root.resolve("darner.exe"), "dummy"))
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
        val darner = plan(false)
        val larp = plan(true)
        writePair(darner.profile, "first")
        Files.writeString(darner.profile.resolve("settings.ini"), "private")
        try {
            store.bind(darner) { error("no conflict") }
            store.bind(larp) { error("no conflict") }
            checkPair(larp.profile, "first")
            assertTrue(Files.notExists(larp.profile.resolve("settings.ini")))
            val saved = store.backupNow()
            writePair(larp.profile, "second")
            store.bind(darner) { false }
            checkPair(darner.profile, "second")
            writePair(darner.profile, "third")
            checkPair(larp.profile, "third")
            store.importPair(saved, true) { true }
            checkPair(larp.profile, "first")
            val exported = store.export(root)
            checkPair(exported, "first")
            Files.writeString(saved.resolve("storage/slot"), "modified")
            assertFails { store.importPair(saved, true) { true } }
            checkPair(darner.profile, "first")
            Files.createDirectory(darner.profile.resolve("import-pending"))
            assertFails { store.bind(darner) { true } }
            Files.delete(larp.profile.resolve("saves"))
            Files.createDirectory(larp.profile.resolve("saves"))
            assertFails { store.bind(larp) { true } }
            checkPair(store.current, "first")
        } finally { unlink(darner.profile); unlink(larp.profile) }
    }

    @Test fun separateProfilesSwitchOnlyLarpAndDoNotBindOtherDarnerProfiles() {
        val darner = plan(false)
        val larp = plan(true)
        val second = ProgressStore(data, "p2")
        val other = darner.profile.resolve("profiles/p2")
        writePair(other, "other")
        writePair(darner.profile, "first")
        try {
            store.bind(darner) { true }
            store.bind(larp) { true }
            second.bind(darner) { true }
            second.bind(larp) { true }
            checkPair(larp.profile, "other")
            checkPair(darner.profile, "first")
            store.bind(larp) { true }
            checkPair(larp.profile, "first")
            checkPair(other, "other")
        } finally { unlink(darner.profile); unlink(larp.profile); unlink(other) }
    }

    @Test fun secondLinkFailurePreservesTheOriginalPair() {
        val darner = plan(false)
        writePair(darner.profile, "original")
        var count = 0
        val failing = ProgressStore(data) { link, target ->
            if (++count == 2) error("simulated failure")
            createJunction(link, target)
        }
        assertFails { failing.bind(darner) { true } }
        assertEquals(2, count)
        checkPair(darner.profile, "original")
        checkPair(store.current, "original")
        assertTrue(TorrentFiles.attrs(darner.profile.resolve("saves")).isDirectory)
    }

    @Test fun incompleteAndConflictingProgressAreNeverSilentlyCombined() {
        val darner = plan(false)
        writePair(store.current, "A")
        Files.createDirectories(darner.profile.resolve("saves"))
        assertFails { store.bind(darner) { true } }
        writePair(darner.profile, "B")
        var asked = false
        assertFails { store.bind(darner) { asked = true; false } }
        assertTrue(asked)
        checkPair(store.current, "A")
        checkPair(darner.profile, "B")
        assertEquals(2L, Files.list(store.backups).use { it.count() })
    }

    @Test fun lockExcludesSimultaneousDataOperations() {
        GameLock.use(data) { assertFails { GameLock.use(data) {} } }
        GameLock.use(data) {}
    }
}
