package com.edgecam.core.night

import com.edgecam.core.writeAtomically
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class NightSettings(
    val maxFrames: Int = 15, val handheldBudgetMs: Int = 3000, val tripodBudgetMs: Int = 4000,
    val blurRescue: Boolean = true, val keepRaw: Boolean = false, val keepInputBurst: Boolean = false,
    val shadowColorSmoothing: Int = 2, val sharpeningPercent: Int = 20,
) {
    /** Values clamped to the supported ranges: frames 3..15, budgets 1000..6000 ms. */
    fun sanitized() = copy(
        shadowColorSmoothing = shadowColorSmoothing.coerceIn(0, 4),
        sharpeningPercent = sharpeningPercent.coerceIn(0, 60),
        maxFrames = maxFrames.coerceIn(3, 15),
        handheldBudgetMs = handheldBudgetMs.coerceIn(1000, 6000),
        tripodBudgetMs = tripodBudgetMs.coerceIn(1000, 6000),
    )
}

/** `night_settings.json` in [dir]. */
class NightSettingsStore(private val dir: File) {
    private val file get() = File(dir, "night_settings.json")
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true; prettyPrint = true }

    fun load(): NightSettings = try {
        json.decodeFromString(NightSettings.serializer(), file.readText()).sanitized()
    } catch (e: Exception) {
        NightSettings()
    }

    fun save(settings: NightSettings) {
        dir.mkdirs()
        writeAtomically(file, json.encodeToString(NightSettings.serializer(), settings))
    }
}
