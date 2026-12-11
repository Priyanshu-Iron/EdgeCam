package com.edgecam.camera.calibration

import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.core.BurstStore
import com.edgecam.core.TestResult
import com.edgecam.core.calibration.CalibrationPlan
import com.edgecam.core.calibration.CalibrationRunStore
import com.edgecam.core.calibration.ExposureRoute
import com.edgecam.core.calibration.PlannedSet
import com.edgecam.core.calibration.SetKind
import com.edgecam.core.probe.ProbeTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Spec 5.2 (D10): lens covered, dark check, then per ladder ISO and ladder exposure 6 frames, and 6 frames at ISO 1600
 * and the longest ladder exposure with HOT_PIXEL_MODE_HIGH_QUALITY. Above the standard maximum configuration E with 4
 * requests in flight; without that route those exposures are dropped and recorded "no long exposure route".
 * [isoOverride], [burstStore] and [darkCheck] as in [DarkNoiseStep].
 */
class DarkLadderStep(
    private val env: ProbeEnvironment,
    private val run: CalibrationRunStore,
    private val isoOverride: List<Int>? = null,
    private val burstStore: BurstStore = BurstStore(run.burstsDir),
    private val darkCheck: Boolean = true,
) : ProbeTest {
    override val name = CalibrationSteps.DARK_LADDER
    override val timeoutMs = STEP_FLOOR_TIMEOUT_MS

    private fun plan(facts: StepFacts): List<PlannedSet> = restrictIsos(
        CalibrationPlan.darkSession(facts.isoMin, facts.isoMax, facts.standardMaxNs, facts.longExposure.longestWorkingNs, facts.longExposure.vendorRouteE)
            .filter { it.kind == SetKind.LADDER || it.kind == SetKind.DARK_HQ },
        isoOverride,
    )

    override fun timeoutMs(cameraId: String): Long = plannedTimeoutMs(env, cameraId) { plan(it) }

    override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
        val facts = stepFacts(env, cameraId)
        val dropped = if (facts.longExposure.vendorRouteE) {
            emptyList()
        } else {
            CalibrationPlan.ladderExposures(facts.standardMaxNs, facts.longExposure.longestWorkingNs, vendorRouteE = true)
                .filter { it.second == ExposureRoute.VENDOR_E }.map { it.first }
        }
        val extra: Map<String, JsonElement> = if (dropped.isEmpty()) {
            emptyMap()
        } else {
            mapOf(
                "dropped" to JsonObject(
                    mapOf(
                        "exposuresNs" to JsonArray(dropped.map { JsonPrimitive(it) }),
                        "reason" to JsonPrimitive("no long exposure route"),
                    ),
                ),
            )
        }
        return runDarkSets(env, run, name, cameraId, facts, plan(facts), burstStore, darkCheck, awaitSetup, extra)
    }
}
