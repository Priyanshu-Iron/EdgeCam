package com.edgecam.camera.probe.tests

import com.edgecam.core.Verdict
import com.edgecam.core.stats.Plane
import com.edgecam.core.stats.RawFrame
import com.edgecam.core.stats.RawStats
import com.edgecam.core.verdicts.HotPixelFinding
import com.edgecam.core.verdicts.IspVerdict
import java.nio.ShortBuffer
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class DarkFlatMeasurementsTest {
    private val blacks = listOf(64.0, 64.0, 64.0, 64.0)

    /** Four w x h planes of independent noise around [mean] with the given [sigma] (uniform, so bounded). */
    private fun noisyFrame(random: Random, mean: Int, spread: Int, size: Int = 64): List<Plane> =
        (0 until 4).map { Plane(size, size, IntArray(size * size) { mean + random.nextInt(-spread, spread + 1) }) }

    private fun darkSet(random: Random, frames: Int = 8, mean: Int = 64, spread: Int = 6) =
        DarkPlanes((0 until frames).map { noisyFrame(random, mean, spread) }, blacks)

    @Test
    fun isos_areFilteredToTheAdvertisedRange() {
        assertEquals(listOf(100, 400, 1600, 6400), ispIsos(50, 10000))
        assertEquals(listOf(400, 1600), ispIsos(400, 1600))
        assertEquals(listOf(100, 400, 1600, 6400, 12800, 25600), ispIsos(50, 102400))
        assertEquals(emptyList(), ispIsos(30000, 40000))
    }

    @Test
    fun measureIso_producesOneEntryPerPlaneWithTheIso() {
        val out = measureIso(400, darkSet(Random(1)), null)
        assertEquals(4, out.size)
        assertEquals(listOf(0, 1, 2, 3), out.map { it.plane })
        assertTrue(out.all { it.iso == 400 })
        assertTrue(out.all { it.varianceRatio == null })
    }

    @Test
    fun measureIso_darkSignalIsMeanAboveBlack() {
        val out = measureIso(100, darkSet(Random(2), mean = 70), null)
        out.forEach { assertEquals(6.0, it.darkSignalDn, 0.3) }
    }

    @Test
    fun measureIso_independentNoiseHasNoCorrelation_andIsNotClipped() {
        val out = measureIso(100, darkSet(Random(3)), null)
        out.forEach {
            assertTrue(kotlin.math.abs(it.corrH) < 0.1, "corrH ${it.corrH}")
            assertTrue(kotlin.math.abs(it.corrV) < 0.1, "corrV ${it.corrV}")
            assertFalse(it.clippedBelowBlack)
            assertEquals(0.0, it.emptyBinShare, 1e-9)
        }
    }

    @Test
    fun measureIso_noSampleBelowBlack_isClipped() {
        val random = Random(4)
        val clipped = DarkPlanes(
            (0 until 8).map { (0 until 4).map { Plane(8, 8, IntArray(64) { 64 + random.nextInt(0, 6) }) } },
            blacks,
        )
        assertTrue(measureIso(100, clipped, null).all { it.clippedBelowBlack })
    }

    @Test
    fun measureIso_oneSampleBelowBlack_isNotClipped() {
        val frames = (0 until 8).map { k ->
            (0 until 4).map { p -> Plane(2, 2, IntArray(4) { i -> if (k == 7 && p == 2 && i == 3) 63 else 66 + i }) }
        }
        val out = measureIso(100, DarkPlanes(frames, blacks), null)
        assertEquals(listOf(true, true, false, true), out.map { it.clippedBelowBlack })
    }

    @Test
    fun measureIso_digitalGainLeavesEmptyBins() {
        val random = Random(5)
        // Every value a multiple of 4: three of four histogram bins are empty.
        val frames = (0 until 8).map { (0 until 4).map { Plane(32, 32, IntArray(1024) { 4 * random.nextInt(14, 20) }) } }
        val out = measureIso(6400, DarkPlanes(frames, blacks), null)
        out.forEach { assertTrue(it.emptyBinShare > 0.5, "emptyBinShare ${it.emptyBinShare}") }
    }

    @Test
    fun measureIso_varianceRatioIsMeasuredOverPredicted() {
        val random = Random(6)
        // Flat signal 1000 above black 64; white 1023 + 64 -> range 1023.
        val range = 1023.0
        val signal = 1000.0
        val profile = List(4) { 1e-4 to 4e-6 }
        val predicted = RawStats.predictedVarianceDn(1e-4, 4e-6, signal, range)
        val sigma = kotlin.math.sqrt(predicted)
        // Gaussian-ish noise with the predicted variance: a sum of uniform draws, scaled.
        fun noise(): Double = (0 until 12).sumOf { random.nextDouble() } - 6.0
        val frames = (0 until 8).map { (0 until 4).map { Plane(64, 64, IntArray(4096) { (1064 + sigma * noise()).toInt() }) } }
        val flat = FlatPlanes(frames, blacks, whiteLevel = 1087, noiseProfile = profile)
        val out = measureIso(100, darkSet(random), flat)
        out.forEach {
            val ratio = assertNotNull(it.varianceRatio)
            assertEquals(1.0, ratio, 0.25, "ratio $ratio")
        }
        // A denoised flat set (a quarter of the variance) gives a ratio near 0.25.
        val smooth = (0 until 8).map { (0 until 4).map { Plane(64, 64, IntArray(4096) { (1064 + 0.5 * sigma * noise()).toInt() }) } }
        val ratios = measureIso(100, darkSet(random), FlatPlanes(smooth, blacks, 1087, profile)).map { it.varianceRatio!! }
        ratios.forEach { assertEquals(0.25, it, 0.1) }
    }

    @Test
    fun measureIso_missingNoiseProfile_leavesVarianceRatioNull() {
        val random = Random(7)
        val flat = FlatPlanes((0 until 8).map { noisyFrame(random, 500, 4) }, blacks, 1023, noiseProfile = emptyList())
        assertTrue(measureIso(100, darkSet(random), flat).all { it.varianceRatio == null })
    }

    @Test
    fun measureIso_needsAtLeastTwoDarkFrames() {
        assertFailsWith<IllegalArgumentException> { measureIso(100, darkSet(Random(8), frames = 1), null) }
    }

    private fun frameOf(width: Int, height: Int, value: (x: Int, y: Int) -> Int): RawFrame {
        val buffer = ShortBuffer.allocate(width * height)
        for (y in 0 until height) for (x in 0 until width) buffer.put(y * width + x, value(x, y).toShort())
        return RawFrame(width, height, buffer)
    }

    @Test
    fun cornerToCentre_flatFrameIsOne() {
        val ratios = cornerToCentreRatios(frameOf(1200, 1000) { _, _ -> 564 }, blacks)
        assertEquals(4, ratios.size)
        ratios.forEach { assertEquals(1.0, it, 1e-9) }
    }

    @Test
    fun cornerToCentre_vignettedFrameIsBelowTheShadingLimit() {
        // Corners (the outer 512 pixel blocks) at half the signal of the centre.
        val width = 1600
        val height = 1400
        val frame = frameOf(width, height) { x, y ->
            val corner = (x < 512 || x >= width - 512) && (y < 512 || y >= height - 512)
            if (corner) 64 + 250 else 64 + 500
        }
        val ratios = cornerToCentreRatios(frame, blacks)
        ratios.forEach { assertEquals(0.5, it, 1e-9) }
        assertFalse(IspVerdict.shadingApplied(ratios.min()))
    }

    @Test
    fun cornerToCentre_subtractsBlackLevel() {
        val frame = frameOf(2000, 1600) { x, y -> if (x < 512 && y < 512) 164 else 264 }
        // Only one corner is darker: corners mean (100 + 3 x 200) / 4 = 175 over centre 200.
        cornerToCentreRatios(frame, blacks).forEach { assertEquals(0.875, it, 1e-9) }
    }

    @Test
    fun nextFlatExposure_scalesLinearlyAndClamps() {
        assertEquals(20_000_000L, nextFlatExposureNs(10_000_000L, signal = 200.0, targetSignal = 400.0, lowerNs = 1_000L, upperNs = 1_000_000_000L))
        assertEquals(5_000L, nextFlatExposureNs(10_000_000L, 4000.0, 1.0, 5_000L, 1_000_000_000L))
        assertEquals(1_000_000_000L, nextFlatExposureNs(10_000_000L, 0.0, 400.0, 1_000L, 1_000_000_000L))
        assertEquals(1_000_000_000L, nextFlatExposureNs(10_000_000L, -5.0, 400.0, 1_000L, 1_000_000_000L))
    }

    @Test
    fun flatRange_isThirtyToFiftyPercent() {
        assertTrue(flatInRange(0.30))
        assertTrue(flatInRange(0.40))
        assertTrue(flatInRange(0.50))
        assertFalse(flatInRange(0.29))
        assertFalse(flatInRange(0.51))
        assertFalse(flatInRange(Double.NaN))
    }

    private fun measurement(iso: Int, plane: Int, ratio: Double? = 1.0, corr: Double = 0.0) =
        com.edgecam.core.verdicts.IsoPlaneMeasurement(iso, plane, 1.0, ratio, corr, corr, 0.0, false)

    @Test
    fun ispEvidence_hasEveryKey() {
        val measurements = listOf(100, 400).flatMap { iso -> (0 until 4).map { measurement(iso, it) } }
        val outcome = IspVerdict.evaluate(measurements)
        val evidence = ispEvidence(
            measurements, outcome, listOf(0.95, 0.96, 0.94, 0.97), mapOf(100 to 0.5, 400 to 0.7),
            darkBursts = listOf("d1", "d2"), flatBursts = listOf("f1", "f2"),
        )
        listOf(
            "measurements", "denoisedIsos", "sharpenedIsos", "clippedIsos", "digitalGainFromIso", "cornerToCentreRatio",
            "shadingApplied", "blackLevelOffsetDn", "darkBursts", "flatBursts", "unmeasuredIsos",
        ).forEach { assertTrue(it in evidence, "missing $it") }
        val entries = evidence.getValue("measurements").jsonArray
        assertEquals(8, entries.size)
        listOf("iso", "plane", "darkSignalDn", "varianceRatio", "corrH", "corrV", "emptyBinShare", "clippedBelowBlack").forEach { key ->
            entries.forEach { assertTrue(key in it.jsonObject, "entry lacks $key") }
        }
        assertEquals(JsonPrimitive(true), evidence["shadingApplied"])
        assertEquals(JsonNull, evidence["digitalGainFromIso"])
        assertEquals(JsonPrimitive(0.7), evidence.getValue("blackLevelOffsetDn").jsonObject["400"])
        assertEquals(listOf("d1", "d2"), evidence.getValue("darkBursts").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun ispEvidence_nullVarianceRatioAndNonFiniteValuesAreJsonNull() {
        val measurements = (0 until 4).map { measurement(100, it, ratio = null, corr = Double.NaN) }
        val evidence = ispEvidence(
            measurements, IspVerdict.evaluate(measurements), listOf(Double.NaN, 1.0, 1.0, 1.0), mapOf(100 to Double.NaN),
            listOf("d"), listOf("f"),
        )
        val entry = evidence.getValue("measurements").jsonArray.first().jsonObject
        assertEquals(JsonNull, entry["varianceRatio"])
        assertEquals(listOf(100), evidence.getValue("unmeasuredIsos").jsonArray.map { it.jsonPrimitive.content.toInt() })
        assertEquals(JsonNull, entry["corrH"])
        assertEquals(JsonNull, evidence.getValue("cornerToCentreRatio").jsonArray.first())
        assertEquals(JsonPrimitive(false), evidence["shadingApplied"])
    }

    @Test
    fun ispOutcomeFor_litDarkFrames_isInconclusive() {
        val measurements = (0 until 4).map { com.edgecam.core.verdicts.IsoPlaneMeasurement(100, it, 150.0, 1.0, 0.0, 0.0, 0.0, false) }
        val outcome = IspVerdict.evaluate(measurements)
        assertEquals(Verdict.INCONCLUSIVE, outcome.verdict)
        assertEquals("dark frames are not dark", outcome.reason)
    }

    private fun longExposure(max: Long?, best: String?) = JsonObject(
        buildMap {
            if (max != null) put("maxWorkingExposureNs", JsonPrimitive(max))
            if (best != null) put("bestConfiguration", JsonPrimitive(best))
        },
    )

    @Test
    fun hotPixelPlan_usesSavedLongExposure() {
        val plan = hotPixelPlan(longExposure(4_000_000_000L, "E"), advertisedMaxNs = 250_000_000L, isoLower = 50, isoUpper = 10_000)
        assertEquals(HotPixelPlan(4_000_000_000L, 1600, "E"), plan)
    }

    @Test
    fun hotPixelPlan_withoutSavedResult_usesAdvertisedMaximumAndNoConfiguration() {
        assertEquals(HotPixelPlan(250_000_000L, 1600, null), hotPixelPlan(null, 250_000_000L, 50, 10_000))
        assertEquals(HotPixelPlan(250_000_000L, 1600, null), hotPixelPlan(longExposure(null, null), 250_000_000L, 50, 10_000))
    }

    @Test
    fun hotPixelPlan_ignoresUnusableSavedValues() {
        assertEquals(HotPixelPlan(250_000_000L, 1600, null), hotPixelPlan(longExposure(0L, "Z"), 250_000_000L, 50, 10_000))
    }

    @Test
    fun hotPixelTimeout_coversSixteenFramesOfTheStandardExposurePlusOverheadAndMargin() {
        // 32 s: 16 x (32 s + 3 s per-frame overhead) + 120 s margin = 680 s.
        assertEquals(680_000L, hotPixelTimeoutMs(HotPixelPlan(32_000_000_000L, 1600, "A")))
        assertEquals(680_000L, hotPixelTimeoutMs(HotPixelPlan(32_000_000_000L, 1600, null)))
    }

    @Test
    fun hotPixelTimeout_usesTheStockProFrameTime() {
        // Configuration E: frame time 2 x 32 s + 1 s = 65 s; 16 x (65 + 3) + 120 = 1208 s.
        assertEquals(1_208_000L, hotPixelTimeoutMs(HotPixelPlan(32_000_000_000L, 1600, "E")))
    }

    @Test
    fun hotPixelTimeout_isNeverBelowTenMinutes() {
        assertEquals(600_000L, hotPixelTimeoutMs(HotPixelPlan(250_000_000L, 1600, null)))
    }

    @Test
    fun hotPixelFramesFit_needsEightFramesOfTwoBytesWithTwentyPercentHeadroom() {
        // 4096 x 3072 x 2 bytes x 8 frames x 1.2 = 241,591,910.4 bytes.
        assertTrue(hotPixelFramesFit(4096, 3072, 8, availableBytes = 241_591_911L))
        assertFalse(hotPixelFramesFit(4096, 3072, 8, availableBytes = 241_591_910L))
        assertFalse(hotPixelFramesFit(8192, 6144, 8, availableBytes = 256L * 1024 * 1024))
    }

    @Test
    fun hotPixelPlan_limitsIsoToTheRange() {
        assertEquals(800, hotPixelPlan(null, 1L, 100, 800).iso)
        assertEquals(3200, hotPixelPlan(null, 1L, 3200, 6400).iso)
    }

    @Test
    fun temporalMedianPlane_picksTheLowerMedianPerPixelOfOnePlane() {
        // 4 x 2 frame, planes are 2 x 1. Eight frames with values 1..8 at plane 3's pixel 0 (x = 1, y = 1) and constants elsewhere.
        val frames = (1..8).map { k -> ShortArray(8) { i -> if (i == 5) k.toShort() else 7 } }
        val plane = temporalMedianPlane(frames, width = 4, height = 2, plane = 3)
        assertEquals(2, plane.width)
        assertEquals(1, plane.height)
        assertEquals(4, plane.values[0]) // lower median of 1..8
        assertEquals(7, plane.values[1])
    }

    @Test
    fun hotPixelCountOfFrames_matchesRawStatsOverFullPlanes() {
        val random = Random(9)
        val width = 64
        val height = 48
        val frames = (0 until 8).map { ShortArray(width * height) { (100 + random.nextInt(-2, 3)).toShort() } }
        // Hot pixels: three pixels well above the rest in every frame, in different planes.
        for (frame in frames) for (i in listOf(0, 1 + width, 10 + 5 * width)) frame[i] = 400
        val expected = (0 until 4).sumOf { p ->
            RawStats.hotPixelCount(
                frames.map { f -> RawStats.patchPlanes(RawFrame(width, height, ShortBuffer.wrap(f)), 0, 0, width, height)[p] },
            )
        }
        assertEquals(expected, hotPixelCountOfFrames(frames, width, height))
        assertEquals(3, expected)
    }

    @Test
    fun hotPixelEvidence_hasAllSevenKeys() {
        val evidence = hotPixelEvidence(
            offCount = 30, onCount = 2, darkSignalDn = 1.5, exposureNs = 1_000_000_000L, iso = 1600,
            finding = HotPixelFinding.HAL_CORRECTS_WHEN_ASKED, bursts = listOf("off", "on"),
        )
        assertEquals(setOf("offCount", "onCount", "darkSignalDn", "exposureNs", "iso", "finding", "bursts"), evidence.keys)
        assertEquals(JsonPrimitive(30), evidence["offCount"])
        assertEquals("HAL_CORRECTS_WHEN_ASKED", evidence["finding"]!!.jsonPrimitive.content)
        assertEquals(2, evidence["bursts"]!!.jsonArray.size)
        assertNull(hotPixelEvidence(0, 0, Double.NaN, 1L, 1, HotPixelFinding.UNDETERMINED, emptyList())["darkSignalDn"]!!.jsonPrimitive.doubleOrNull)
    }

    @Test
    fun hotPixelBurstShortfall_namesMissingFramesBeforeMissingMetadata() {
        assertNull(hotPixelBurstShortfall(captured = 8, withMetadata = 8, expected = 8))
        // The HAL failed five of eight 2 s stock Pro requests: the frames are missing, not only their metadata.
        assertEquals("3 of 8 frames captured", hotPixelBurstShortfall(captured = 3, withMetadata = 3, expected = 8))
        assertEquals("frame metadata missing", hotPixelBurstShortfall(captured = 8, withMetadata = 7, expected = 8))
    }

    @Test
    fun hotPixelRequestsInFlight_staysBelowTheBurstTheHalFailed() {
        // On the Edge 70 a stock Pro burst of 7 or more 1.5-2 s requests lost five of them; 6 or fewer did not.
        assertTrue(HOT_PIXEL_REQUESTS_IN_FLIGHT in 1..6)
        assertTrue(HOT_PIXEL_REQUESTS_IN_FLIGHT < HOT_PIXEL_BURST_FRAMES)
    }
}
