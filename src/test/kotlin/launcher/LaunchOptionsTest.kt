// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Check the v0.1.31 play contract with simulated adapters; no binaries or GPU queries run here. */
class LaunchOptionsTest {
    private val game = Path.of("game with spaces").resolve(GAME)
    private val command = listOf("play", game.toString())
    private val inherit = FrameGeneration.FOLLOW

    private fun args(frame: FrameGeneration = inherit, vararg overrides: Pair<Option, String>) =
        playArguments(game, frame) { option ->
            val value = overrides.toMap()[option]
            if (value == null) option.choices.first() else option.choices.single { it.value == value }
        }

    @Test fun allInheritedPassOnlyTheGamePath() {
        assertEquals(command, args())
        assertEquals(command + listOf("--console", "series-x"), args(inherit, console to "series-x"))
        assertEquals(command + listOf("--set", "VICTORY_BVH_BUILDER=1"), args(inherit, bvh to "1"))
        assertEquals(command + listOf("--set", "VICTORY_BVH_BUILDER=0"), args(inherit, bvh to "0"))
        assertEquals(command + listOf("--set", "VICTORY_F1_LANGUAGE=en"), args(inherit, language to "en"))
    }

    @Test fun explicitMouseCaptureUsesTheVerifiedTranslatorOverride() {
        assertEquals(command + listOf("--set", "VICTORY_MOUSE_CAPTURE=1"), args(inherit, mouseCapture to "1"))
        assertEquals(command + listOf("--set", "VICTORY_MOUSE_CAPTURE=0"), args(inherit, mouseCapture to "0"))
        assertEquals(command, args(inherit, mouseCapture to "default"))
    }

    @Test fun changingQualityDoesNotSelectASuperResolutionBackend() {
        assertEquals(command + listOf("--set", "VICTORY_DLSS_MODE=performance"), args(inherit, quality to "performance"))
        assertEquals(command + listOf("--upscaler", "auto"), args(inherit, sr to "auto"))
        assertEquals(command + listOf("--upscaler", "fsr", "--dlss", "balanced"), args(inherit, sr to "fsr", quality to "balanced"))
        assertEquals(command + listOf("--upscaler", "off", "--framegen", "2", "--fg-type", "fsr"),
            args(FrameGeneration.FSR, sr to "off", quality to "performance"))
    }

    @Test fun frameGenerationDoesNotOverrideSuperResolutionAndPreservesOldExplicitValues() {
        for (frame in FrameGeneration.entries.filter { it.backend == "dlss" }) {
            assertEquals(command + listOf("--framegen", frame.multiplier.toString(), "--fg-type", "dlss"), args(frame))
        }
        assertEquals(FrameGeneration.DLSS_2, FrameGeneration.from(fg.choices.single { it.value == "dlss" }))
        assertEquals(command + listOf("--set", "VICTORY_MENU_FRAMEGEN=0"), args(FrameGeneration.LEGACY_OFF))
        assertEquals(command + listOf("--framegen", "2", "--fg-type", "auto"), args(FrameGeneration.LEGACY_AUTO))
    }

    private fun report(name: String, vendor: String = "10DE", hags: String = "on", sm: Int? = 0x66, flags: Int = 0): GpuReport {
        val gpu = RenderGpu(name, "0000000000000001", "PCI\\VEN_${vendor}&DEV_1234&SUBSYS_00000000&REV_00", flags, sm, hags)
        return GpuReport(gpu, null)
    }

    @Test fun defaultGraphicsDoNotBlockLaunchOnShaderModelOrProbeFailure() {
        val low = report("GeForce RTX 5090", sm = 0x65)
        val unknown = report("unknown", sm = null)
        val failed = GpuReport(null, "probe failed")
        for (r in listOf(null, low, unknown, failed, report("software", flags = 2))) {
            assertNull(Graphics.review(r, "default", "default"))
            assertNull(Graphics.review(r, "off", "auto"))
        }
        // A hand-selected feature still checks its own requirements, not the OS gate.
        assertNull(Graphics.review(low, "dlss", "default"))
        assertNull(Graphics.review(unknown, "fsr", "default"))
        assertTrue(assertNotNull(Graphics.review(report("AMD Radeon", "1002"), "dlss", "default")).contains("DLSS"))
        assertEquals("6.5", low.gpu?.smText)
        assertEquals("≥6.6", report("GeForce RTX 5090").gpu?.smText)
    }

    private fun dlssMultipliers(report: GpuReport?) = FrameGeneration.entries
        .filter { it.backend == "dlss" && it.available(report, inherit) }.map { it.multiplier }

    @Test fun insertOptionsFollowTheDetectedRenderingDevice() {
        fun fsrOnly(r: GpuReport) {
            assertEquals(listOf(inherit, FrameGeneration.FSR), FrameGeneration.entries.filter { it.available(r, inherit) })
        }
        fsrOnly(report("AMD Radeon RX 9070", "1002"))
        fsrOnly(report("NVIDIA GeForce RTX 3060 Laptop GPU"))
        fsrOnly(report("Quadro RTX 5000"))
        fsrOnly(report("NVIDIA GeForce RTX 5080", hags = "off"))
        assertEquals(listOf(2), dlssMultipliers(report("NVIDIA GeForce RTX(TM) 4070 Laptop GPU")))
        assertEquals(listOf(2), dlssMultipliers(report("NVIDIA RTX 2000 Ada Generation")))
        assertEquals((2..6).toList(), dlssMultipliers(report("NVIDIA GeForce RTX5060")))
        assertEquals((2..6).toList(), dlssMultipliers(report("NVIDIA RTX PRO 6000 Blackwell")))
        for (r in listOf(null, report("GeForce RTX 5090", flags = 2), report("GeForce RTX 5090", sm = 0x65), report("GeForce RTX 5090", sm = null))) {
            assertFalse(FrameGeneration.FSR.available(r, inherit))
            assertEquals(emptyList(), dlssMultipliers(r))
        }
    }

    @Test fun capabilityQueryDoesNotInheritOverridesThatPlayDiscards() {
        val paths = mapOf("victory_streamline_dir" to "selected SDK location", "VICTORY_FIDELITYFX_DIR" to "selected FSR location", "PATH" to "system")
        val inherited = paths + mapOf(
            "VICTORY_DLSS_MODE" to "obsolete",
            "VICTORY_DLSS_PRESET" to "obsolete",
            "victory_streamline_present" to "1",
            "VICTORY_STREAMLINE_LOG" to "debug output"
        )
        for (fg in listOf(true, false)) {
            val environment = inherited.toMutableMap()
            configureUpscalerCheck(environment, fg)
            assertEquals(if (fg) paths else paths + ("VICTORY_STREAMLINE_PRESENT" to "1"), environment)
        }
    }

    @Test fun shaderScanRetainsThePlayCacheLocationButNotDiagnosisModes() {
        val paths = mapOf("VICTORY_CONFIG" to "my game cache.toml", "victory_cache_dir" to "cache folder", "PATH" to "system")
        val env = (paths + mapOf("VICTORY_AUDIO_CAPTURE" to "1", "VICTORY_HOST_WAVE" to "32")).toMutableMap()
        keepPlayEnvironment(env)
        assertEquals(paths, env)
    }

    @Test fun unsupportedSavedChoiceDoesNotSendFrameGenerationArguments() {
        val saved = FrameGeneration.DLSS_6
        assertEquals(command, args(saved.effective(report("NVIDIA GeForce RTX 4070"))))
        assertEquals(saved, saved.effective(report("NVIDIA GeForce RTX 5070")))
        assertEquals(FrameGeneration.LEGACY_OFF, FrameGeneration.LEGACY_OFF.effective(null))
    }
}
