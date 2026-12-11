package com.edgecam.core.night

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Motion meter against shifts measured on real bursts (tools/make_m4_motion_fixture.py). Skipped without the fixture:
 * `$EDGECAM_DATA/m4/motion-fixture` (asserted bursts) and optionally `$EDGECAM_DATA/m4/motion-fixture-all` (logged only).
 */
class MotionMeterRealDataTest {
    private class PairResult(
        val burst: String, val from: Int, val to: Int, val flow: FlowEstimate?, val sigma: Double,
        val measured: Double?, val gyro: Double?,
    )

    private fun fixtureDir(name: String): File? {
        val data = System.getenv("EDGECAM_DATA") ?: return null
        return File(data, "m4/$name").takeIf { File(it, "fixture.json").exists() }
    }

    private fun num(e: kotlinx.serialization.json.JsonElement?): Double? =
        if (e == null || e is JsonNull) null else (e as JsonPrimitive).doubleOrNull

    private fun run(dir: File, only: Set<String>?): List<PairResult> {
        val root = Json.parseToJsonElement(File(dir, "fixture.json").readText()).jsonObject
        val out = ArrayList<PairResult>()
        for (b in root["bursts"]!!.jsonArray) {
            val bo = b.jsonObject
            val name = bo["name"]!!.jsonPrimitive.content
            if (only != null && name !in only) continue
            val w = bo["width"]!!.jsonPrimitive.int
            val h = bo["height"]!!.jsonPrimitive.int
            val black = FloatArray(4) { bo["black"]!!.jsonArray[it].jsonPrimitive.double.toFloat() }
            val thumbs = HashMap<Int, Thumbnail>()
            for (f in bo["frames"]!!.jsonArray) {
                val fo = f.jsonObject
                val bytes = File(File(dir, name), fo["file"]!!.jsonPrimitive.content).readBytes()
                thumbs[fo["index"]!!.jsonPrimitive.int] = MotionThumbnail.fromRaw16(
                    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), w, h, black, fo["timestampNs"]!!.jsonPrimitive.long)
            }
            val meter = MotionMeter()
            for (p in bo["pairs"]!!.jsonArray) {
                val po = p.jsonObject
                val from = po["from"]!!.jsonPrimitive.int
                val to = po["to"]!!.jsonPrimitive.int
                val a = thumbs[from]!!
                val c = thumbs[to]!!
                out.add(PairResult(name, from, to, meter.flow(a, c), meter.noiseSigma(c), num(po["measuredPxPerS"]), num(po["gyroPxPerS"])))
            }
        }
        return out
    }

    private fun median(v: List<Double>): Double =
        if (v.isEmpty()) Double.NaN else v.sorted().let { if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2 }

    private fun log(pairs: List<PairResult>) {
        val floor = MotionTuning().sigmaFloor
        for ((name, ps) in pairs.groupBy { it.burst }) {
            val flows = ps.mapNotNull { it.flow }
            println(
                "MOTION burst=$name pairs=${ps.size} valid=${flows.size} " +
                    "medGlobal=%.2f medSubject=%.2f medMeasured=%.2f medGyro=%.2f medSigma=%.2f medValidFraction=%.3f".format(
                        median(flows.map { it.globalSpeedPxPerS }), median(flows.map { it.subjectSpeedPxPerS }),
                        median(ps.mapNotNull { it.measured }.filter { it.isFinite() }), median(ps.mapNotNull { it.gyro }),
                        median(ps.map { it.sigma }), median(ps.map { it.flow?.validFraction ?: 0.0 })),
            )
            for (p in ps) println(
                "MOTIONPAIR burst=$name ${p.from}-${p.to} sigma=%.3f aboveFloor=${p.sigma >= floor} validFraction=%.3f flow=${p.flow != null}".format(
                    p.sigma, p.flow?.validFraction ?: 0.0),
            )
        }
    }

    @Test
    fun matchesMeasuredShiftsOnRealBursts() {
        val dir = fixtureDir("motion-fixture")
        assumeTrue("no motion fixture", dir != null)
        val pairs = run(dir!!, null)
        log(pairs)
        val asserted = pairs.filter { it.burst in setOf("2026-12-11_21-54-46", "2026-12-11_21-54-49", "2026-12-11_21-54-52") }
        assertTrue(asserted.isNotEmpty(), "fixture has none of the asserted bursts")
        val global = median(asserted.mapNotNull { it.flow?.globalSpeedPxPerS })
        val measured = median(asserted.mapNotNull { it.measured }.filter { it.isFinite() })
        println("MOTION asserted medianGlobal=$global medianMeasured=$measured")
        assertTrue(global / measured in (1 / 1.5)..1.5, "median global $global vs median measured $measured")
        val subject = median(asserted.mapNotNull { it.flow?.subjectSpeedPxPerS })
        println("MOTION asserted medianSubject=$subject medianMeasured=$measured ratio=${subject / measured}")
        assertTrue(subject <= 2.0 * measured, "median subject $subject vs median measured $measured (limit 2x)")
        val validShare = asserted.count { it.flow != null }.toDouble() / asserted.size
        assertTrue(validShare >= 0.8, "non-null flow share $validShare")
    }

    @Test
    fun logsAllBursts() {
        val dir = fixtureDir("motion-fixture-all")
        assumeTrue("no all-bursts fixture", dir != null)
        val pairs = run(dir!!, null)
        log(pairs)
        val below = pairs.count { it.sigma < MotionTuning().sigmaFloor }
        println("MOTION all pairs=${pairs.size} sigmaBelowFloor=$below nullFlow=${pairs.count { it.flow == null }}")
    }
}
