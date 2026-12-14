// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.*

class LarpGpuTest {
    private fun full(variant: String, tag: String = "v1.3.1") =
        Release(tag, false, LarpAdapter.asset(tag, variant), EngineBuild(LarpAdapter, variant))
    private val current = LarpAdapter.variants.map { full(it) }
    private val amd = LarpGpu("AMD", "AMD Radeon RX 7800 XT")
    private val auto = LarpSelection(amd)

    @Test fun windowsPerformanceOrderSelectsTheFirstRecognizedHardwareVendor() {
        fun match(rows: String) = LarpGpu.parse("adapters=1\r\n$rows\r\n")
        assertEquals(amd, match("1002\tAMD Radeon RX 7800 XT\r\n8086\tIntel UHD"))
        assertEquals(LarpGpu("NVIDIA", "GeForce"), match("10DE\tGeForce\n1002\tAMD Radeon Graphics"))
        assertEquals("Intel Arc", match("FFFF\tOther\n8086\tIntel Arc B580\n10DE\tGeForce").variant)
        assertEquals("Intel Arc", match("8086\tIntel UHD Graphics").variant)
        assertEquals("Intel Arc", match("8086\tIntel Arc A770").variant)
        assertEquals("AMD", match("1002\t集成显卡").variant)
    }

    @Test fun unsupportedOrLegacyOutputUsesTheSilentNvidiaDefault() {
        for (output in listOf("", "probe=1\nname=Intel\nstage=done", "adapters=2\n1002\tAMD",
                "adapters=1\n", "adapters=1\n8086\t ", "adapters=1\nFFFF\tAMD Radeon", "adapters=1\nmalformed")) {
            assertEquals(LarpGpu.fallback, LarpGpu.parse(output))
        }
        val fallback = LarpSelection(LarpGpu.fallback)
        assertEquals("默认", fallback.badge)
        assertSame(current.first(), fallback.download(current))
        assertNull(fallback.download(current.drop(1)))
    }

    private class Probe(private val finished: Boolean, private val code: Int) : Process() {
        var killed = false
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            assertEquals(3000, unit.toMillis(timeout))
            return finished
        }
        override fun waitFor(): Int = error("Unbounded wait")
        override fun isAlive() = !finished && !killed
        override fun exitValue() = code
        override fun destroy() { killed = true }
        override fun getInputStream() = "adapters=1\n1002\tAMD Radeon RX 7800 XT\n".byteInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
    }

    @Test fun processFailureTimeoutAndMissingHelperNeverBlockSelection() {
        assertEquals(amd, LarpGpu.detect { Probe(true, 0) })
        assertEquals(LarpGpu.fallback, LarpGpu.detect { Probe(true, 1) })
        assertEquals(LarpGpu.fallback, LarpGpu.detect { throw IOException("missing") })
        val hung = Probe(false, 0)
        assertEquals(LarpGpu.fallback, LarpGpu.detect { hung })
        assertTrue(hung.killed)
    }

    @Test fun exactOfficialFullNamesAndIntelCompatibilityNotice() {
        val names = listOf("larp-v1.3.1-windows-FULL.zip", "larp-v1.3.1-amd-windows-amd-FULL.zip",
            "larp-v1.3.1-arc-windows-arc-FULL.zip")
        for ((index, vendor) in listOf("10DE", "1002", "8086").withIndex()) {
            val selection = LarpSelection(LarpGpu.parse("adapters=1\n$vendor\tGPU"))
            val release = assertNotNull(selection.download(current))
            assertEquals(names[index], release.name)
            assertEquals("推荐", selection.badge)
            val hint = larpIntelHint(release.build, release.tag)
            if (vendor == "8086") assertTrue(hint.orEmpty().contains("Arc A")) else assertNull(hint)
        }
    }

    @Test fun onlyFallBackToEarlierStablePackagesOfTheSameVendor() {
        val other = listOf(full("NVIDIA", "v1.4.0"), full("Intel Arc", "v1.4.0"))
        val newer = full("AMD", "v1.5.0")
        assertNull(auto.download(other))
        assertSame(current[1], auto.download(listOf(newer.copy(prerelease = true)) + other + current))
        assertSame(newer, auto.download(listOf(newer) + other + current))
    }

    @Test fun explicitVersionSurvivesLateDetectionAndRefreshButNotANewSession() {
        val manual = full("Intel Arc", "v1.2.0")
        val initial = LarpSelection()
        assertTrue(initial.pending)
        assertNull(initial.download(current))
        val picked = initial.copy(manual = manual)
        assertFalse(picked.pending)
        assertSame(manual, picked.download(current + manual))
        val detected = picked.copy(gpu = amd)
        val refreshed = manual.copy()
        assertSame(refreshed, detected.download(current + refreshed))
        assertNull(detected.download(current))
        assertEquals("手动选择", detected.badge)
        assertSame(current[1], LarpSelection(amd).download(current + manual))
    }

    @Test fun localOfferRespectsVendorAndExactManualVersionEvenOffline() {
        fun local(r: Release) = LocalEngine(Path.of("Larp/bin/larp.exe"), requireNotNull(r.build), Path.of("Larp"), r.tag)
        val old = full("AMD", "v1.0.0")
        val installed = (current + old).map(::local)
        assertNull(LarpSelection().local(installed))
        assertNull(auto.local(listOf(installed[0], installed[1].copy(changed = true))))
        assertSame(installed[1], auto.local(installed))
        assertSame(installed.last(), auto.copy(manual = old).local(installed))
        assertSame(installed[2], auto.copy(manual = current[2]).local(installed))
        assertNull(auto.copy(manual = full("AMD", "v1.2.0")).local(installed))
        assertNull(auto.download(listOf(Release("v0.7.1", false, VODKA_ZIP, EngineBuild(VodkaAdapter, "windows")))))
    }
}
