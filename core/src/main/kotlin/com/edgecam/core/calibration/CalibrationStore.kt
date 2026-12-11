package com.edgecam.core.calibration

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

sealed interface CalibrationLoad {
    data class Loaded(val calibration: CalibrationFile) : CalibrationLoad
    data object Missing : CalibrationLoad
    data class UnsupportedSchema(val found: Int) : CalibrationLoad
    /** [storeUnchanged] is false only when an import failed and the previous store could not be restored. */
    data class Invalid(val problems: List<String>, val storeUnchanged: Boolean = true) : CalibrationLoad
}

/** Reads, validates and imports calibration stores (schema 1; layout in the M1 spec section 6). */
class CalibrationStore(
    private val storeRoot: File,
    private val incomingRoot: File,
    /** File.renameTo; injectable so tests can make a rename fail. */
    private val rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
) {

    fun load(cameraId: String): CalibrationLoad {
        val dir = File(storeRoot, cameraId)
        return if (dir.isDirectory) validate(dir) else CalibrationLoad.Missing
    }

    fun validate(cameraDir: File): CalibrationLoad {
        val file = File(cameraDir, JSON_FILE)
        if (!file.isFile) return CalibrationLoad.Invalid(listOf("$JSON_FILE does not exist in $cameraDir"))
        val root = try {
            JSON.parseToJsonElement(file.readText())
        } catch (e: Exception) {
            return CalibrationLoad.Invalid(listOf("$JSON_FILE does not parse: ${e.message}"))
        }
        if (root !is JsonObject) return CalibrationLoad.Invalid(listOf("$JSON_FILE must contain a JSON object"))
        val version = (root["schemaVersion"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            ?: return CalibrationLoad.Invalid(listOf("schemaVersion is missing or not an int"))
        if (version != SCHEMA_VERSION) return CalibrationLoad.UnsupportedSchema(version)

        val probs = Validator(root).also { it.run() }.probs
        if (probs.isNotEmpty()) return CalibrationLoad.Invalid(probs)
        val cal = try {
            JSON.decodeFromJsonElement(CalibrationFile.serializer(), root)
        } catch (e: Exception) {
            return CalibrationLoad.Invalid(listOf("$JSON_FILE does not decode: ${e.message}"))
        }
        val binProbs = mutableListOf<String>()
        if (cal.hotPixels.status == "measured") validateHotPixels(cameraDir, cal, binProbs)
        if (cal.shading.status == "measured") validateShading(cameraDir, cal, binProbs)
        return if (binProbs.isEmpty()) CalibrationLoad.Loaded(cal) else CalibrationLoad.Invalid(binProbs)
    }

    /**
     * Each incomingRoot/<id> is validated; a Loaded result with cameraId == id replaces storeRoot/<id>
     * (copy to storeRoot/.<id>.new, rename the old folder to storeRoot/.<id>.old, rename the new one into place, delete
     * the old one; a failed rename puts the old folder back) and the incoming folder is deleted. Anything else is left
     * in place.
     */
    fun importIncoming(): Map<String, CalibrationLoad> {
        val dirs = incomingRoot.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: return emptyMap()
        val out = linkedMapOf<String, CalibrationLoad>()
        for (dir in dirs) {
            val id = dir.name
            var result = validate(dir)
            if (result is CalibrationLoad.Loaded) {
                if (result.calibration.cameraId != id) {
                    result = CalibrationLoad.Invalid(
                        listOf("cameraId ${result.calibration.cameraId} does not match folder $id"),
                    )
                } else {
                    try {
                        replaceStore(id, dir)
                    } catch (e: StoreSwapException) {
                        result = CalibrationLoad.Invalid(listOf("import of $id failed: ${e.message}"), storeUnchanged = e.storeUnchanged)
                    } catch (e: java.io.IOException) {
                        result = CalibrationLoad.Invalid(listOf("import of $id failed: ${e.message}"))
                    }
                }
            }
            out[id] = result
        }
        return out
    }

    private class StoreSwapException(message: String, val storeUnchanged: Boolean) : java.io.IOException(message)

    private fun replaceStore(id: String, from: File) {
        storeRoot.mkdirs()
        val staging = File(storeRoot, ".$id.new")
        val backup = File(storeRoot, ".$id.old")
        staging.deleteRecursively()
        try {
            from.copyRecursively(staging, overwrite = true)
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw StoreSwapException("cannot copy $from: ${e.message}", storeUnchanged = true)
        }
        val target = File(storeRoot, id)
        val hadOld = target.exists()
        if (hadOld) {
            backup.deleteRecursively()
            if (!rename(target, backup)) {
                staging.deleteRecursively()
                throw StoreSwapException("cannot move $target aside", storeUnchanged = true)
            }
        }
        if (!rename(staging, target)) {
            staging.deleteRecursively()
            val restored = !hadOld || rename(backup, target)
            throw StoreSwapException(
                "cannot rename $staging to $target" + if (restored) "" else "; the previous calibration is left in $backup",
                storeUnchanged = restored,
            )
        }
        backup.deleteRecursively()
        from.deleteRecursively()
    }

    private fun validateHotPixels(dir: File, cal: CalibrationFile, probs: MutableList<String>) {
        val hp = cal.hotPixels
        val name = hp.file ?: return probs.add("hotPixels.file is null but hotPixels.status is measured").let {}
        if (!isBareFileName(name)) return
        val f = File(dir, name)
        if (!f.isFile) return probs.add("$name is missing (hotPixels.status is measured)").let {}
        val data = f.readBytes()
        if (data.size < 12) return probs.add("$name is shorter than its 12 byte header").let {}
        if (String(data, 0, 4, Charsets.ISO_8859_1) != "ECHP") {
            return probs.add("$name has wrong magic (expected ECHP)").let {}
        }
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val version = bb.getInt(4)
        val count = bb.getInt(8)
        if (version != 1) return probs.add("$name has format version $version (expected 1)").let {}
        if (count < 0 || data.size.toLong() != 12L + 12L * count) {
            return probs.add("$name size ${data.size} does not match 12 + 12 * count").let {}
        }
        if (count != hp.count) probs.add("hotPixels.count ${hp.count} does not match the $count records in $name")
        var prev = -1L
        var outside = false
        var dup = false
        var unsorted = false
        var nonFinite = false
        for (i in 0 until count) {
            val o = 12 + 12 * i
            val x = bb.getShort(o).toInt() and 0xFFFF
            val y = bb.getShort(o + 2).toInt() and 0xFFFF
            if (x >= cal.sensor.width || y >= cal.sensor.height) outside = true
            val key = y.toLong() * 65536 + x
            if (i > 0) {
                if (key == prev) dup = true
                if (key < prev) unsorted = true
            }
            prev = key
            if (!bb.getFloat(o + 4).isFinite() || !bb.getFloat(o + 8).isFinite()) nonFinite = true
        }
        if (outside) probs.add("$name has a record outside the ${cal.sensor.width}x${cal.sensor.height} sensor")
        if (dup) probs.add("$name has duplicate records")
        if (unsorted) probs.add("$name records are not sorted by (y, x)")
        if (nonFinite) probs.add("$name has a non-finite offset or rate")
    }

    private fun validateShading(dir: File, cal: CalibrationFile, probs: MutableList<String>) {
        val sh = cal.shading
        val name = sh.file ?: return probs.add("shading.file is null but shading.status is measured").let {}
        if (!isBareFileName(name)) return
        val f = File(dir, name)
        if (!f.isFile) return probs.add("$name is missing (shading.status is measured)").let {}
        val data = f.readBytes()
        if (data.size < 16) return probs.add("$name is shorter than its 16 byte header").let {}
        if (String(data, 0, 4, Charsets.ISO_8859_1) != "ECSG") {
            return probs.add("$name has wrong magic (expected ECSG)").let {}
        }
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val version = bb.getInt(4)
        val gw = bb.getInt(8)
        val gh = bb.getInt(12)
        if (version != 1) return probs.add("$name has format version $version (expected 1)").let {}
        if (gw != sh.gridWidth || gh != sh.gridHeight) {
            return probs.add(
                "$name grid ${gw}x$gh does not match shading.gridWidth x gridHeight ${sh.gridWidth}x${sh.gridHeight}",
            ).let {}
        }
        if (gw < 2 || gh < 2) return probs.add("shading grid ${gw}x$gh must be at least 2x2").let {}
        if (data.size.toLong() != 16L + 16L * gw * gh) {
            return probs.add("$name size ${data.size} does not match 16 + 16 * w * h").let {}
        }
        for (i in 0 until 4 * gw * gh) {
            val g = bb.getFloat(16 + 4 * i)
            if (!g.isFinite() || g <= 0f) {
                probs.add("$name has a gain that is not finite and > 0")
                return
            }
        }
    }

    /** Mirrors calib_store.validate's JSON checks. Absent nullable keys count as null. */
    private class Validator(private val doc: JsonObject) {
        val probs = mutableListOf<String>()

        private fun isInt(v: JsonElement?) = v is JsonPrimitive && !v.isString && v.longOrNull != null
        private fun isNum(v: JsonElement?) = v is JsonPrimitive && !v.isString && v.doubleOrNull?.isFinite() == true
        private fun isStr(v: JsonElement?) = v is JsonPrimitive && v.isString
        private fun isBool(v: JsonElement?) = v is JsonPrimitive && !v.isString && v.booleanOrNull != null
        private fun numArray(v: JsonElement?, n: Int) = v is JsonArray && v.size == n && v.all { isNum(it) }
        private fun nullable(v: JsonElement?, check: (JsonElement?) -> Boolean) = v == null || v is JsonNull || check(v)

        private fun at(path: String): JsonElement? {
            var cur: JsonElement = doc
            for (part in path.split(".")) cur = (cur as? JsonObject)?.get(part) ?: return null
            return cur
        }

        private fun required(path: String, what: String, check: (JsonElement?) -> Boolean): JsonElement? {
            val v = at(path)
            if (v == null) {
                probs.add("$path is missing")
                return null
            }
            if (!check(v)) {
                probs.add("$path must be $what")
                return null
            }
            return v
        }

        private fun optional(path: String, what: String, check: (JsonElement?) -> Boolean) {
            val v = at(path)
            if (!nullable(v, check)) probs.add("$path must be $what")
        }

        fun run() {
            for (k in listOf(
                "cameraId", "createdAt", "toolVersion", "source", "device.model", "device.buildFingerprint",
                "channelOrder", "noise.model",
            )) required(k, "a string", ::isStr)
            required("runIds", "a list of strings") { it is JsonArray && it.all(::isStr) }
            for (k in listOf("sensor.width", "sensor.height", "sensor.whiteLevel")) required(k, "an int", ::isInt)
            val cfa = required("sensor.cfa", "a string", ::isStr)
            if (cfa != null && (cfa as JsonPrimitive).content !in CFA_PATTERNS) {
                probs.add("sensor.cfa '${cfa.content}' is not one of ${CFA_PATTERNS.joinToString(", ")}")
            }
            required("sensor.blackLevel", "an array of 4 numbers") { numArray(it, 4) }

            validateNoise()

            for (key in listOf("hotPixels", "shading")) {
                val st = required("$key.status", "a string", ::isStr)
                if (st != null && (st as JsonPrimitive).content !in STATUSES) {
                    probs.add("$key.status '${st.content}' is not one of ${STATUSES.joinToString(", ")}")
                }
                optional("$key.reason", "a string or null", ::isStr)
                optional("$key.file", "a string or null", ::isStr)
                val file = at("$key.file")
                if (isStr(file) && !isBareFileName((file as JsonPrimitive).content)) {
                    probs.add("$key.file '${file.content}' must be a bare file name (no path separator, not absolute, not . or ..)")
                }
            }
            required("hotPixels.count", "an int", ::isInt)
            required("hotPixels.detectionSigma", "a number", ::isNum)
            required("hotPixels.isos", "a list of ints") { it is JsonArray && it.all(::isInt) }
            required("hotPixels.maxExposureNs", "an int", ::isInt)
            optional("shading.rawShadingApplied", "a bool or null", ::isBool)
            optional("shading.rawCornerToCentre", "null or an array of 4 numbers") { numArray(it, 4) }
            optional("shading.halMapCornerToCentre", "null or an array of 4 numbers") { numArray(it, 4) }
            optional("shading.iso", "an int or null", ::isInt)
            required("shading.gridWidth", "an int", ::isInt)
            required("shading.gridHeight", "an int", ::isInt)

            val vd = required("halHotPixelCorrection.verdict", "a string", ::isStr)
            if (vd != null && (vd as JsonPrimitive).content !in VERDICTS) {
                probs.add("halHotPixelCorrection.verdict '${vd.content}' is not one of ${VERDICTS.joinToString(", ")}")
            }
            optional("halHotPixelCorrection.reason", "a string or null", ::isStr)
            required("halHotPixelCorrection.offCount", "an int", ::isInt)
            required("halHotPixelCorrection.onCount", "an int", ::isInt)
            required("colour.status", "a string", ::isStr)
            required("colour.reason", "a string", ::isStr)
            required("skipped", "a list of {item, reason} objects") { v ->
                v is JsonArray && v.all { it is JsonObject && isStr(it["item"]) && isStr(it["reason"]) }
            }
        }

        private fun validateNoise() {
            val isos = required("noise.isos", "a list") { it is JsonArray } as? JsonArray
            if (isos != null) {
                if (isos.isEmpty()) probs.add("noise.isos must not be empty")
                var last: Long? = null
                isos.forEachIndexed { i, e ->
                    val p = "noise.isos[$i]"
                    if (e !is JsonObject) {
                        probs.add("$p must be an object")
                        return@forEachIndexed
                    }
                    if (!isInt(e["iso"])) {
                        probs.add("$p.iso is missing or not an int")
                    } else {
                        val iso = (e["iso"] as JsonPrimitive).long
                        if (last != null && iso <= last!!) {
                            probs.add("noise.isos must be ascending and unique ($p.iso $iso follows $last)")
                        }
                        last = iso
                    }
                    for (k in listOf("a", "b")) {
                        val v = e[k]
                        if (!numArray(v, 4)) {
                            probs.add("$p.$k must be an array of 4 numbers")
                        } else if ((v as JsonArray).any { (it as JsonPrimitive).double < 0 }) {
                            probs.add("$p.$k must be >= 0")
                        }
                    }
                    if (!isInt(e["exposureNs"])) probs.add("$p.exposureNs must be an int")
                    if (!numArray(e["signalRangeDn"], 2)) probs.add("$p.signalRangeDn must be an array of 2 numbers")
                    if (!isInt(e["points"])) probs.add("$p.points must be an int")
                    if (!isNum(e["fitRmsRelative"])) probs.add("$p.fitRmsRelative must be a number")
                    if (!(isStr(e["fitQuality"]) && (e["fitQuality"] as JsonPrimitive).content in FIT_QUALITIES)) {
                        probs.add("$p.fitQuality must be one of ${FIT_QUALITIES.joinToString(", ")}")
                    }
                    if (!isNum(e["spatialCorrelationFactor"])) probs.add("$p.spatialCorrelationFactor must be a number")
                    if (!numArray(e["noiseShape"], 8)) probs.add("$p.noiseShape must be an array of 8 numbers")
                    if (!nullable(e["halRatio"], ::isNum)) probs.add("$p.halRatio must be a number or null")
                }
            }
            val dc = required("noise.darkCurrent", "a list") { it is JsonArray } as? JsonArray ?: return
            var last: Long? = null
            dc.forEachIndexed { i, e ->
                val p = "noise.darkCurrent[$i]"
                if (e !is JsonObject) {
                    probs.add("$p must be an object")
                    return@forEachIndexed
                }
                if (!isInt(e["iso"])) {
                    probs.add("$p.iso must be an int")
                } else {
                    val iso = (e["iso"] as JsonPrimitive).long
                    if (last != null && iso < last!!) probs.add("noise.darkCurrent must be sorted by iso ($p)")
                    last = iso
                }
                val ex = e["exposuresNs"]
                var n: Int? = null
                if (!(ex is JsonArray && ex.all(::isInt))) {
                    probs.add("$p.exposuresNs must be a list of ints")
                } else if (ex.size < 2) {
                    probs.add("$p.exposuresNs needs at least 2 entries")
                } else {
                    val longs = ex.map { (it as JsonPrimitive).long }
                    if (longs.zipWithNext().any { (a, b) -> b <= a }) {
                        probs.add("$p.exposuresNs must be ascending")
                    } else {
                        n = ex.size
                    }
                }
                for (k in listOf("varianceDn2", "meanOffsetDn")) {
                    val v = e[k]
                    if (!(v is JsonArray && v.all { numArray(it, 4) })) {
                        probs.add("$p.$k must be a list of arrays of 4 numbers")
                    } else if (n != null && v.size != n) {
                        probs.add("$p.$k length ${v.size} does not match exposuresNs length $n")
                    }
                }
            }
        }
    }

    companion object {
        const val SCHEMA_VERSION = 1
        private const val JSON_FILE = "calibration.json"
        private val CFA_PATTERNS = listOf("RGGB", "GRBG", "GBRG", "BGGR")
        private val STATUSES = listOf("measured", "skipped", "inconclusive")
        private val FIT_QUALITIES = listOf("good", "fair", "poor")
        private val VERDICTS = listOf("works", "does_not_work", "inconclusive")
        private val JSON = Json { ignoreUnknownKeys = true }

        /** Spec 6.2: a `file` value names a file in the camera folder: no separator, not absolute, not . or .. */
        fun isBareFileName(name: String): Boolean =
            name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\\' !in name && !File(name).isAbsolute

        /**
         * Label and text rows for [load]. [incoming] is true for an import outcome (the summary then says whether the
         * stored calibration was left unchanged), false for the stored calibration itself.
         */
        fun summary(cameraId: String, load: CalibrationLoad, incoming: Boolean = false): List<Pair<String, String>> = when (load) {
            CalibrationLoad.Missing -> listOf("Calibration" to "No calibration for camera $cameraId")
            is CalibrationLoad.UnsupportedSchema ->
                listOf("Calibration" to "Calibration schema ${load.found} is not supported (this app reads schema $SCHEMA_VERSION)")
            is CalibrationLoad.Invalid -> load.problems.map { "Problem" to it } + when {
                !incoming -> "Calibration" to "The stored calibration cannot be used."
                load.storeUnchanged -> "Calibration" to "Nothing was imported; the stored calibration is unchanged."
                else -> "Calibration" to "Nothing was imported, and the stored calibration could not be restored."
            }
            is CalibrationLoad.Loaded -> {
                val c = load.calibration
                val shading = when {
                    c.shading.status == "measured" && c.shading.rawShadingApplied == false -> "RAW not shaded: gain map applied"
                    c.shading.status == "measured" && c.shading.rawShadingApplied == true -> "RAW already shaded: no gain map needed"
                    c.shading.status == "measured" ->
                        "inconclusive: ${c.shading.reason ?: "RAW shading could not be decided"}; gain map written but not applied"
                    c.shading.status == "inconclusive" -> "inconclusive: ${c.shading.reason ?: "no reason given"}"
                    else -> "skipped: ${c.shading.reason ?: "no reason given"}"
                }
                val hal = c.halHotPixelCorrection
                listOf(
                    "Schema" to c.schemaVersion.toString(),
                    "Created" to c.createdAt,
                    "Source" to c.source,
                    "ISOs" to c.noise.isos.joinToString(", ") { it.iso.toString() },
                    "Hot pixels" to c.hotPixels.count.toString(),
                    "Lens shading" to shading,
                    "HAL hot pixel correction" to (hal.verdict + (hal.reason?.let { ": $it" } ?: "")),
                    "Skipped" to c.skipped.joinToString(", ") { it.item },
                )
            }
        }
    }
}
