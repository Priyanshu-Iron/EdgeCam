package com.edgecam.core.hdr

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class HotPath { MEMORY, FOLDER }

@Serializable
data class HdrSettings(
    val baseFrames: Int = 8,
    val bracket: Boolean = true,
    val keepRaw: Boolean = false,
    val keepInputBurst: Boolean = false,
    val hotPath: HotPath = DEFAULT_HOT_PATH,
    val maxBoost: Double = 4.0,
    /** Mains frequency for [antiBanding]: 50, 60, or 0 for off. */
    val lightingHz: Int = 50,
) {
    companion object {
        val DEFAULT_HOT_PATH = HotPath.MEMORY
    }
}

/** `hdr_settings.json` in [dir]. The 3..15 frame clamp here is authoritative. */
class HdrSettingsStore(private val dir: File) {
    private val file get() = File(dir, "hdr_settings.json")
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true; prettyPrint = true }

    fun load(): HdrSettings = try {
        val s = json.decodeFromString(HdrSettings.serializer(), file.readText())
        s.copy(baseFrames = s.baseFrames.coerceIn(3, 15), maxBoost = s.maxBoost.coerceIn(2.0, 8.0))
    } catch (e: Exception) {
        HdrSettings()
    }

    fun save(settings: HdrSettings) {
        dir.mkdirs()
        val tmp = File(dir, "hdr_settings.json.tmp")
        tmp.writeText(json.encodeToString(HdrSettings.serializer(), settings))
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
