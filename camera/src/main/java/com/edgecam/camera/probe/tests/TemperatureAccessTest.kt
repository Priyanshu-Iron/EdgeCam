package com.edgecam.camera.probe.tests

import android.os.SystemClock
import com.edgecam.camera.CaptureSettings
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import com.edgecam.core.probe.ProbeTest
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Which temperature sources the app can read, each with a sample or the reason it cannot. */
class TemperatureAccessTest(private val env: ProbeEnvironment) : ProbeTest {
    override val name = ProbeTestNames.TEMPERATURE_ACCESS
    override val timeoutMs = 30_000L

    override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
        val available = env.thermal.probeSources()
        val errors = env.thermal.probeErrors()
        env.thermal.start()
        delay(SAMPLE_WAIT_MS)
        val latest = env.thermal.samples(SystemClock.elapsedRealtimeNanos() - SAMPLE_WINDOW_NS, Long.MAX_VALUE)
            .groupBy { it.source }.mapValues { (_, samples) -> samples.last().value }
        val sources = available.mapValues { (source, ok) ->
            JsonObject(
                mapOf(
                    "available" to JsonPrimitive(ok),
                    "sample" to (latest[source]?.let { JsonPrimitive(it) } ?: JsonNull),
                    "error" to (errors[source]?.let { JsonPrimitive(it) } ?: JsonNull),
                ),
            ) as JsonElement
        }
        val vendorNames = vendorTemperatureTags(cameraId)
        val evidence = JsonObject(
            sources + mapOf(
                "vendorResultTag" to JsonObject(
                    mapOf(
                        "available" to JsonPrimitive(vendorNames.isNotEmpty()),
                        "sample" to JsonNull,
                        "error" to if (vendorNames.isEmpty()) {
                            JsonPrimitive("no vendor result tag name contains \"temp\"")
                        } else {
                            JsonNull
                        },
                        "names" to JsonArray(vendorNames.map { JsonPrimitive(it) }),
                    ),
                ),
                "sysfsZone" to (env.thermal.sysfsZone()?.let { JsonPrimitive(it) } ?: JsonNull),
            ),
        )
        return if (available["thermalHeadroom"] == true || available["battery"] == true) {
            TestResult(Verdict.WORKS, evidence = evidence)
        } else {
            TestResult(Verdict.DOES_NOT_WORK, reason = "neither thermalHeadroom nor battery is readable", evidence = evidence)
        }
    }

    /** Names of vendor result tags in one frame whose name contains "temp". */
    private suspend fun vendorTemperatureTags(cameraId: String): List<String> {
        val burst = env.capturer.capture(
            CaptureSettings(cameraId, 1, rawFormat(env, cameraId), withPreview = false, persist = false),
        )
        return burst.manifest.frames.first().vendorTags.keys.filter { it.contains("temp", ignoreCase = true) }.sorted()
    }

    private companion object {
        const val SAMPLE_WAIT_MS = 1_500L
        const val SAMPLE_WINDOW_NS = 5_000_000_000L
    }
}
