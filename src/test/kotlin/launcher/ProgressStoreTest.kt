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
    @Test fun importKeepsTheExternalSourceAndUsesOneUndoSlotForThePreviousPair() {
        val source = root.resolve("from")
        writePair(store.current, "before")
        writePair(source, "after")
        store.importPair(source, false) { true }
        checkPair(store.current, "after")
        checkPair(source, "after")
        val snapshots = Files.list(store.backups).use { it.toList() }
        checkPair(snapshots.single(), "before")
        assertEquals(BackupKind.BEFORE, store.history.list().single().kind)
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
            store.bind(larp) { error("an empty directory is safe to replace") }
            checkPair(larp.profile, "first")
            checkPair(store.current, "first")
        } finally { unlink(vodka.profile); unlink(larp.profile) }
    }

    private fun binding(profile: Path) =
        data.resolve("Bindings/${releaseHash(TorrentFiles.key(profile).toByteArray())}.txt")

    @Test fun renamedCopyAndReinstallAtTheSamePathRecoverIndependently() {
        val vodka = plan(false)
        val folder = vodka.engine.folder.parent
        val other = folder.resolveSibling("renamed")
        val moved = other.resolve(folder.relativize(vodka.profile))
        writePair(store.current, "progress")
        try {
            store.bind(vodka) { error("unexpected conflict") }
            Files.move(folder, other)
            assertFalse(hasIndependentProgress(moved))
            val reinstall = plan(false)
            assertEquals(vodka.profile, reinstall.profile)
            store.importPair(store.backupNow(), true) { true }
            store.bind(reinstall) { error("reinstall must not ask") }
            checkPair(reinstall.profile, "progress")
            store.bind(vodka.copy(profile = moved)) { error("intact pair must not ask") }
            assertEquals(store.current.toString(), Files.readString(binding(moved)))
            writePair(moved, "continued")
            checkPair(reinstall.profile, "continued")
        } finally { unlink(moved); unlink(vodka.profile) }
    }

    @Test fun repairMissingEntryAndStaleRecordWithoutRecreatingHealthyLinks() {
        val larp = plan(true)
        writePair(store.current, "progress")
        try {
            store.bind(larp) { true }
            Files.delete(binding(larp.profile))
            val created = mutableListOf<String>()
            val repairing = ProgressStore(data) { link, target ->
                created.add(link.fileName.toString())
                createJunction(link, target)
            }
            repairing.bind(larp) { error("no conflict") }
            assertTrue(created.isEmpty())
            Files.writeString(binding(larp.profile), root.resolve("old-library/main").toString())
            Files.delete(larp.profile.resolve("storage"))
            repairing.bind(larp) { error("no conflict") }
            assertEquals(listOf("storage"), created)
            assertEquals(store.current.toString(), Files.readString(binding(larp.profile)))
            checkPair(larp.profile, "progress")
            repairing.bind(larp) { error("no conflict") }
            assertEquals(1, created.size)
        } finally { unlink(larp.profile) }
    }

    @Test fun staleBindingDoesNotBypassLocalConflictAndRechecksAfterConfirmation() {
        val vodka = plan(false)
        writePair(store.current, "library")
        try {
            store.bind(vodka) { true }
            unlink(vodka.profile)
            writePair(vodka.profile, "local")
            assertTrue(hasIndependentProgress(vodka.profile))
            var asked = false
            assertFails { store.bind(vodka) { asked = true; false } }
            assertTrue(asked)
            checkPair(vodka.profile, "local")
            checkPair(store.current, "library")
            assertFails { store.bind(vodka) { writePair(vodka.profile, "newer"); true } }
            checkPair(vodka.profile, "newer")
            checkPair(store.current, "library")
            store.bind(vodka) { true }
            checkPair(vodka.profile, "library")
            assertTrue(Files.list(store.backups).use { dirs ->
                dirs.anyMatch { Files.readString(it.resolve("saves/slot")) == "newersaves" }
            })
        } finally { unlink(vodka.profile) }
    }

    @Test fun refusesForeignOrCrossedJunctionsAndPartialLocalData() {
        val vodka = plan(false)
        val external = root.resolve("foreign")
        val other = ProgressStore(data, "other")
        val link = vodka.profile.resolve("saves")
        writePair(external, "private")
        writePair(other.current, "other")
        writePair(store.current, "library")
        try {
            store.bind(vodka) { true }
            for (target in listOf(external.resolve("saves"), store.current.resolve("storage"), other.current.resolve("saves"))) {
                Files.delete(link)
                createJunction(link, target)
                assertFails { store.bind(vodka) { true } }
                assertTrue(Files.isSameFile(link, target))
            }
            Files.delete(link)
            Files.writeString(Files.createDirectory(link).resolve("slot"), "keep")
            assertFails { store.bind(vodka) { true } }
            assertEquals("keep", Files.readString(link.resolve("slot")))
            checkPair(external, "private")
            checkPair(other.current, "other")
            checkPair(store.current, "library")
        } finally { unlink(vodka.profile) }
    }

    @Test fun manualRepairScansBothAdaptersAndLeavesBlockedCopiesAlone() {
        val vodka = plan(false)
        val larp = plan(true)
        val engines = root.resolve("engines")
        val external = root.resolve("foreign")
        val link = vodka.profile.resolve("saves")
        writePair(external, "private")
        writePair(store.current, "progress")
        try {
            store.bind(vodka) { true }
            store.bind(larp) { true }
            unlink(vodka.profile)
            createJunction(link, external.resolve("saves"))
            unlink(larp.profile)
            Files.createDirectory(larp.profile.resolve("storage"))
            val result = store.repairInstalled(engines) { error("unexpected conflict") }
            assertEquals(1, result.repaired)
            assertEquals(1, result.issues.size)
            assertTrue(result.details.contains("VODKA"))
            assertTrue(Files.isSameFile(link, external.resolve("saves")))
            checkPair(larp.profile, "progress")
            Files.delete(link)
            val retry = store.repairInstalled(engines) { error("no conflict") }
            assertEquals(SaveRepairResult(1, 1, emptyList()), retry)
            assertEquals(SaveRepairResult(0, 2, emptyList()), store.repairInstalled(engines) { false })
            checkPair(vodka.profile, "progress")
            checkPair(external, "private")
        } finally { unlink(larp.profile); unlink(vodka.profile) }
    }

    @Test fun missingLibraryRequiresExplicitRecoveryAndAnImportCanRestoreIt() {
        val vodka = plan(false)
        writePair(store.current, "progress")
        try {
            store.bind(vodka) { true }
            val lost = Files.move(store.current, root.resolve("outside"))
            assertFails { store.bind(vodka) { true } }
            assertFails { store.repairInstalled(root.resolve("engines")) { true } }
            assertTrue(Files.notExists(store.current))
            store.importPair(lost, false) { true }
            store.bind(vodka) { error("no conflict") }
            checkPair(vodka.profile, "progress")
        } finally { unlink(vodka.profile) }
    }

    @Test fun explicitRestorePreservesPartialProgressWithoutTreatingItAsABackup() {
        val vodka = plan(false)
        writePair(store.current, "saved")
        try {
            store.bind(vodka) { true }
            val saved = store.backupNow()
            Files.move(store.current.resolve("saves"), root.resolve("lost"))
            Files.writeString(store.current.resolve("storage/slot"), "remaining")
            assertFails { store.bind(vodka) { true } }
            store.importPair(saved, true) { false }
            assertEquals("remaining", Files.readString(store.current.resolve("storage/slot")))
            store.importPair(saved, true) {
                assertNotNull(it.preserve)
                true
            }
            val kept = Files.newDirectoryStream(store.backups, "incomplete-*").use { it.single() }
            assertEquals("remaining", Files.readString(kept.resolve("storage/slot")))
            assertEquals(saved, store.lastBackup())
            store.bind(vodka) { error("restore does not require another confirmation") }
            checkPair(vodka.profile, "saved")
        } finally { unlink(vodka.profile) }
    }

    @Test fun emptyFoldersCanBeRepairedWithoutAnyRegistry() {
        val vodka = plan(false)
        writePair(store.current, "saved")
        Files.createDirectory(vodka.profile.resolve("saves"))
        try {
            store.bind(vodka) { error("no conflict") }
            checkPair(vodka.profile, "saved")
            unlink(vodka.profile)
            for (part in listOf("saves", "storage")) Files.createDirectory(vodka.profile.resolve(part))
            store.bind(vodka) { error("no conflict") }
            checkPair(vodka.profile, "saved")
        } finally { unlink(vodka.profile) }
    }

    @Test fun manualRepairCannotSilentlyImportIntoAnEmptyProfile() {
        val larp = plan(true)
        for (name in listOf("saves", "storage")) Files.createDirectories(store.current.resolve(name))
        writePair(larp.profile, "private")
        var asked = false
        try {
            val result = store.repairInstalled(root.resolve("engines")) { asked = true; false }
            assertTrue(asked)
            assertEquals(1, result.issues.size)
            checkPair(larp.profile, "private")
            assertTrue(Files.notExists(store.current.resolve("saves/slot")))
        } finally { unlink(larp.profile) }
    }

    @Test fun failedRepairRestoresThePreviousProfileAndItsRecord() {
        val vodka = plan(false)
        writePair(store.current, "old")
        val second = ProgressStore(data, "p2") { link, target ->
            createJunction(link, if (link.fileName.toString() == "saves") target else store.current.resolve("storage"))
        }
        writePair(second.current, "new")
        try {
            store.bind(vodka) { true }
            assertFails { second.bind(vodka) { true } }
            checkPair(vodka.profile, "old")
            checkPair(second.current, "new")
            assertEquals(store.current.toString(), Files.readString(binding(vodka.profile)))
        } finally {
            unlink(vodka.profile)
            Files.list(vodka.profile).use { dirs ->
                dirs.filter { it.fileName.toString().startsWith(".binding-") }.forEach(::unlink)
            }
        }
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

    @Test fun firstSwitchToMainDoesNotReuseAnotherProfilesProgress() {
        val vodka = plan(false)
        val second = ProgressStore(data, "p2")
        writePair(second.current, "other")
        try {
            second.bind(vodka) { true }
            store.bind(vodka) { error("no conflict") }
            assertTrue(Files.isSameFile(store.current.resolve("saves"), vodka.profile.resolve("saves")))
            assertTrue(Files.notExists(vodka.profile.resolve("saves/slot")))
            checkPair(second.current, "other")
        } finally { unlink(vodka.profile) }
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
        Files.writeString(Files.createDirectories(vodka.profile.resolve("saves")).resolve("slot"), "partial")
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
