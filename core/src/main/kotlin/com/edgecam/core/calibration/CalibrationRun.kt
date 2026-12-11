package com.edgecam.core.calibration

import com.edgecam.core.TestResult
import com.edgecam.core.probe.ResultStore
import com.edgecam.core.writeAtomically
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

@Serializable
data class CalibrationSetRecord(
    val kind: SetKind,
    val iso: Int,
    val exposureNs: Long,
    val route: ExposureRoute,
    val targetFraction: Double? = null,
    val measuredFraction: Double? = null,
    val hotPixelMode: Int = 0,
    val folder: String?,
    val framesRequested: Int,
    val framesSaved: Int,
    val status: SetStatus,
    val reason: String? = null,
)

@Serializable
data class CalibrationRunManifest(
    val schemaVersion: Int = 1,
    val runId: String,
    val cameraId: String,
    val appVersion: String,
    val model: String,
    val buildFingerprint: String,
    val createdAt: String,
    /** "dark" or "flat"; null in manifests written before sessions were recorded (never offered for Continue). */
    val session: String? = null,
    val steps: Map<String, TestResult> = emptyMap(),
)

object CalibrationRunJson {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    fun encode(m: CalibrationRunManifest): String = json.encodeToString(CalibrationRunManifest.serializer(), m)

    fun decode(text: String): CalibrationRunManifest = json.decodeFromString(CalibrationRunManifest.serializer(), text)

    /** `{"sets": [...]}` */
    fun setsEvidence(sets: List<CalibrationSetRecord>): JsonObject =
        JsonObject(mapOf("sets" to json.encodeToJsonElement(ListSerializer(CalibrationSetRecord.serializer()), sets)))

    fun sets(result: TestResult): List<CalibrationSetRecord> {
        val element = result.evidence["sets"] ?: return emptyList()
        return json.decodeFromJsonElement(ListSerializer(CalibrationSetRecord.serializer()), element)
    }
}

class CalibrationRunStore private constructor(val runDir: File) : ResultStore {
    val burstsDir: File get() = File(runDir, "bursts")

    @Synchronized
    fun manifest(): CalibrationRunManifest = CalibrationRunJson.decode(File(runDir, MANIFEST).readText())

    override fun requireCamera(cameraId: String) {
        val own = manifest().cameraId
        check(own == cameraId) { "Run ${runDir.name} is for camera $own, not $cameraId" }
    }

    @Synchronized
    override fun saveTest(cameraId: String, name: String, result: TestResult) {
        val m = manifest()
        check(m.cameraId == cameraId) { "Run ${m.runId} is for camera ${m.cameraId}, not $cameraId" }
        writeAtomically(File(runDir, MANIFEST), CalibrationRunJson.encode(m.copy(steps = m.steps + (name to result))))
    }

    @Synchronized
    override fun savedTests(cameraId: String): Set<String> {
        val m = manifest()
        return if (m.cameraId == cameraId) m.steps.keys.toSet() else emptySet()
    }

    companion object {
        private const val MANIFEST = "calibration_run.json"
        private val STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")

        /** runsRoot/yyyy-MM-dd_HH-mm-ss (then _2, _3 ...), with calibration_run.json written (temp file then rename). */
        fun create(
            runsRoot: File, now: LocalDateTime, cameraId: String, appVersion: String, model: String, buildFingerprint: String,
            session: String? = null,
        ): CalibrationRunStore {
            runsRoot.mkdirs()
            val base = now.format(STAMP)
            var name = base
            var n = 2
            while (!File(runsRoot, name).mkdir()) {
                check(!File(runsRoot, name).isFile) { "Cannot create run directory $name" }
                name = "${base}_$n"
                n++
            }
            val dir = File(runsRoot, name)
            File(dir, "bursts").mkdirs()
            val m = CalibrationRunManifest(
                runId = name, cameraId = cameraId, appVersion = appVersion, model = model,
                buildFingerprint = buildFingerprint, createdAt = now.toString(), session = session,
            )
            writeAtomically(File(dir, MANIFEST), CalibrationRunJson.encode(m))
            return CalibrationRunStore(dir)
        }

        fun open(runDir: File): CalibrationRunStore {
            check(File(runDir, MANIFEST).isFile) { "No $MANIFEST in $runDir" }
            return CalibrationRunStore(runDir)
        }

        /**
         * The newest run for cameraId whose recorded session is a key of [sessionFlows] and which lacks at least one of
         * that session's flows; null if none. Runs without a recorded session are never returned.
         */
        fun latestUnfinished(runsRoot: File, cameraId: String, sessionFlows: Map<String, Set<String>>): CalibrationRunStore? =
            runsRoot.listFiles { f -> f.isDirectory && File(f, MANIFEST).isFile }.orEmpty()
                .sortedByDescending { it.name }
                .mapNotNull { dir ->
                    try { open(dir) } catch (e: Exception) { null }
                }
                .firstOrNull { s ->
                    val m = try { s.manifest() } catch (e: Exception) { return@firstOrNull false }
                    val flows = m.session?.let { sessionFlows[it] }
                    m.cameraId == cameraId && flows != null && !m.steps.keys.containsAll(flows)
                }
    }
}
