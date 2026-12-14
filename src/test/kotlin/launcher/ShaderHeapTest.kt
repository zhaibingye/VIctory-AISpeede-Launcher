// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Path
import kotlin.test.*

class ShaderHeapTest {
    private val small = HeapGpu("RTX 3060", "PCI 01:00.0", 5996)
    private val large = HeapGpu("RTX 3060", "PCI 02:00.0", 12288)
    private val nvidia = EngineBuild(LarpAdapter, "NVIDIA")
    private val stamp = "d".repeat(64)
    private fun local(build: EngineBuild = nvidia, tag: String = "v1.3.1"): LocalEngine {
        val dir = Path.of("D:/中文 目录/$tag/Larp")
        return LocalEngine(dir.resolve(build.adapter.layout.entry), build, dir, tag)
    }

    private inner class Scenario : HeapDriver {
        var inventory = HeapInventory(listOf(small), false)
        var profile = HeapProfile(null, stamp, emptyList())
        var answer: HeapGpu? = null
        var consent = false
        var detached = false
        var onSelect = {}
        var onConfirm = {}
        var onSave: (Long) -> Unit = { profile = profile.copy(bytes = it) }
        var failAt = ""
        var scans = 0
        var picks = 0
        var reads = 0
        val prompts = mutableListOf<String>()
        val writes = mutableListOf<Pair<Path, Int>>()
        val messages = mutableListOf<String>()
        override fun inventory(): HeapInventory {
            scans++
            check(failAt != "scan")
            return inventory
        }
        override fun inspect(exe: Path): HeapProfile {
            reads++
            check(failAt != "read" && !(failAt == "verify" && reads > 1))
            return profile
        }
        override fun apply(exe: Path, targetMiB: Int, stamp: String) {
            assertEquals(profile.stamp, stamp)
            writes.add(exe to targetMiB)
            check(failAt != "write")
            onSave(targetMiB.toLong() shl 20)
        }
        val heap = ShaderHeap(this, select = {
            picks++
            assertEquals(inventory.cards, it)
            onSelect()
            answer
        }, confirm = {
            prompts += it
            onConfirm()
            consent
        }, report = { messages += it }, detached = { detached })
        fun launch(engine: LocalEngine = local()) = heap.prepare(engine)
    }

    @Test fun dedicatedMiBBoundaryIsExact() {
        for ((size, expected) in listOf(-1L to null, 0L to null, 1L to 1024, 10999L to 1024,
            11000L to 2048, 11001L to 2048, 24576L to 2048)) {
            assertEquals(expected, small.copy(vramMiB = size).targetMiB)
        }
    }

    @Test fun checkEveryLaunchAcrossVersionsAndOverrideInBothDirections() = with(Scenario()) {
        val old = local(tag = "v1.2.0")
        launch(old)
        launch()
        assertEquals(listOf(old.exe to 1024), writes)
        assertContains(messages.last(), "无需修改")
        inventory = HeapInventory(listOf(large), false)
        launch()
        profile = profile.copy(bytes = 3072L shl 20)
        launch(old)
        profile = profile.copy(bytes = (2048L shl 20) + 1)
        launch()
        assertEquals(listOf(1024, 2048, 2048, 2048), writes.map { it.second })
        assertEquals(5, scans)
        assertEquals(9, reads)
        assertEquals(0, picks)
        assertTrue(prompts.isEmpty())
        assertContains(messages.last(), "核实为 2048")
    }

    @Test fun unselectedAdaptersAndVendorsNeverProbeOrElevate() = with(Scenario()) {
        for (build in listOf(EngineBuild(VodkaAdapter, "NVIDIA"), EngineBuild(LarpAdapter, "AMD"),
            EngineBuild(LarpAdapter, "Intel Arc"))) launch(local(build))
        assertEquals(0, scans)
        assertTrue(messages.isEmpty())
        inventory = HeapInventory(emptyList(), false)
        launch()
        inventory = HeapInventory(listOf(small.copy(vramMiB = 0)), false)
        launch()
        assertEquals(0, reads)
        assertTrue(writes.isEmpty())
    }

    @Test fun ambiguousSelectionOnlyAppliesToOneLaunch() = with(Scenario()) {
        inventory = HeapInventory(listOf(large, small), false)
        launch()
        assertEquals(0, reads)
        answer = small
        launch()
        answer = large
        launch()
        inventory = HeapInventory(listOf(large), true)
        answer = null
        launch()
        assertEquals(4, picks)
        assertEquals(listOf(1024, 2048), writes.map { it.second })
        answer = small.copy(vramMiB = 0)
        inventory = HeapInventory(listOf(large, answer!!), false)
        launch()
        assertContains(messages.last(), "无法读取")
        assertEquals(2, writes.size)
    }

    @Test fun sharedConfigListsEveryProgramAndOnlyPromptsOnChange() = with(Scenario()) {
        profile = HeapProfile(2048L shl 20, stamp, listOf("another.exe", "中文 工具.exe"))
        launch()
        for (text in listOf("another.exe", "中文 工具.exe", "2048 MiB", "1024 MiB")) assertContains(prompts.single(), text)
        assertTrue(writes.isEmpty())
        consent = true
        launch()
        launch()
        assertEquals(2, prompts.size)
        assertEquals(1, writes.size)
    }

    @Test fun uacDenialStaleProfileAndFailedReadbackNeverRetryOrAbortLaunch() {
        for ((code, message) in listOf(2 to "管理员授权", 3 to "已改变", 4 to "关联列表", 1 to "-137")) {
            with(Scenario()) {
                onSave = { NvidiaProfile.checkResult(code, "status=-137") }
                launch()
                assertContains(messages.last(), message)
                assertContains(messages.last(), "继续启动")
                assertEquals(1, writes.size)
                assertEquals(1, reads)
            }
        }
        with(Scenario()) {
            onSave = {}
            launch()
            assertContains(messages.last(), "未生效")
            assertEquals(1, writes.size)
            assertEquals(2, reads)
        }
        for (stage in listOf("scan", "read", "write", "verify")) {
            with(Scenario()) {
                failAt = stage
                launch()
                assertContains(messages.last(), "未确认生效")
                assertEquals(if (stage in listOf("write", "verify")) 1 else 0, writes.size)
            }
        }
    }

    @Test fun closingDuringDialogsCancelsFurtherOperations() {
        with(Scenario()) {
            inventory = HeapInventory(listOf(small, large), false)
            answer = small
            onSelect = { detached = true }
            launch()
            assertEquals(0, reads)
        }
        with(Scenario()) {
            profile = profile.copy(otherPrograms = listOf("abc.exe"))
            onConfirm = { detached = true }
            consent = true
            launch()
            assertTrue(writes.isEmpty())
        }
    }

    @Test fun launchProtocolDistinguishesIntegratedDiscreteAndUnnamedHardware() {
        val line = "10DE\t0000000000000001\t01:00.0\t5996\tnvidia\tRTX 3060"
        val igpu = "8086\t0000000000000002\t-\t128\tuma\tIntel 核显"
        val single = NvidiaProfile.parseInventory("larp-gpus=1\r\n$igpu\r\n$line\r\n")
        assertEquals(HeapInventory(listOf(small), false), single)
        for (type in listOf("unknown", "discrete")) {
            val mixed = NvidiaProfile.parseInventory("larp-gpus=1\n$line\n${igpu.replace("uma", type)}")
            assertTrue(mixed.otherDiscrete)
        }
        val unknown = NvidiaProfile.parseInventory("larp-gpus=1\n${line.replace("5996", "unknown").replace("01:00.0", "-")}")
        assertNull(unknown.cards.single().targetMiB)
        assertContains(unknown.cards.single().slot, "LUID")
        assertFails { NvidiaProfile.parseInventory("adapters=1\n10DE\tRTX 3060") }
        assertFails { NvidiaProfile.parseInventory("larp-gpus=1\n$line\ntruncated") }
    }

    @Test fun profileProtocolRequiresCompleteReplyAndUnsignedBytes() {
        val data = "profile=1\r\nbytes=2147483648\r\nstamp=$stamp\r\nother=程序.exe\r\nend\r\n"
        assertEquals(HeapProfile(2147483648L, stamp, listOf("程序.exe")), NvidiaProfile.parseProfile(data))
        assertNull(NvidiaProfile.parseProfile(data.replace("2147483648", "default")).bytes)
        for (bad in listOf(data.substringBefore("end"), data.replace("other=", "bad="), data.replace(stamp, "x"),
            data.replace("2147483648", "-1"), data.replace("程序.exe", ""))) assertFails { NvidiaProfile.parseProfile(bad) }
    }
}
