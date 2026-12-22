package com.edgecam.app

import android.content.Context
import com.edgecam.core.jobs.JobRecord
import com.edgecam.core.night.BurstStyle
import com.edgecam.core.night.NightSettings
import com.edgecam.core.tuning.TunedParams
import com.edgecam.core.tuning.TunedParamsError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.IOException

/**
 * Puts the tuned parameters into a job and records their version (M7 spec 5.2). [read] runs once, at first use. A missing or
 * refused file means untuned parameters and a warning, never a guess.
 */
class TunedOverlay(read: () -> String) {
    private val loaded: Result<TunedParams> by lazy {
        try {
            Result.success(TunedParams.parse(read()))
        } catch (e: TunedParamsError) {
            Result.failure(e)
        } catch (e: IOException) {
            Result.failure(TunedParamsError("cannot read $FILE"))
        }
    }

    val label: String get() = loaded.fold({ "Tuned params v${it.version}" }, { "Untuned: ${it.message}" })

    fun apply(job: JobRecord, night: NightSettings): JobRecord {
        val tuned = loaded.getOrElse { return job.copy(warnings = job.warnings + "tuned params refused: ${it.message}") }
        val params = tuned.overlay(job.mode, job.paramsJson)
        // A sharpening the user chose wins over the tuned one; the photo is then not a photo of this tuned version.
        val handSet = job.mode == BurstStyle.NIGHT.jobMode && night.sharpeningPercent != NightSettings().sharpeningPercent &&
            (tuned.modes[job.mode]?.get("finish") as? JsonObject)?.containsKey(SHARPEN) == true
        if (!handSet) return job.copy(paramsJson = params, tunedParamsVersion = tuned.version)
        return job.copy(
            paramsJson = withSharpeningOf(job.paramsJson, params),
            warnings = job.warnings + "tuned params v${tuned.version} used, but with your Night sharpening",
        )
    }

    private fun withSharpeningOf(own: String, tuned: String): String {
        val out = Json.parseToJsonElement(tuned).jsonObject
        val chosen = Json.parseToJsonElement(own).jsonObject.getValue("finish").jsonObject.getValue(SHARPEN)
        return JsonObject(out + ("finish" to JsonObject(out.getValue("finish").jsonObject + (SHARPEN to chosen)))).toString()
    }

    companion object {
        private const val FILE = "tuned_params.json"
        private const val SHARPEN = "sharpenAmount"
        @Volatile private var instance: TunedOverlay? = null

        /** One per process. */
        fun get(context: Context): TunedOverlay = instance ?: synchronized(this) {
            val assets = context.applicationContext.assets
            instance ?: TunedOverlay { assets.open(FILE).bufferedReader().use { it.readText() } }.also { instance = it }
        }
    }
}
