package com.edgecam.core

import com.edgecam.core.probe.ResultStore
import java.io.File

class ProfileStore(private val dir: File) : ResultStore {
    private val profileFile get() = File(dir, PROFILE_FILE)
    private val overridesFile get() = File(dir, OVERRIDES_FILE)

    /** The saved profile merged with `profile_overrides.json` when present; null if no profile exists. */
    @Synchronized
    fun load(): DeviceProfile? {
        val profile = loadUnmerged() ?: return null
        if (!overridesFile.isFile) return profile
        val overrides = try {
            DeviceProfileJson.decodeOverrides(overridesFile.readText())
        } catch (e: java.io.IOException) {
            return profile
        } catch (e: kotlinx.serialization.SerializationException) {
            return profile
        } catch (e: IllegalArgumentException) {
            return profile
        }
        return DeviceProfileJson.merge(profile, overrides)
    }

    @Synchronized
    fun save(profile: DeviceProfile) {
        dir.mkdirs()
        writeAtomically(profileFile, DeviceProfileJson.encode(profile))
    }

    /** Throws [IllegalStateException] if there is no saved profile or the camera is unknown. */
    @Synchronized
    override fun requireCamera(cameraId: String) {
        val profile = checkNotNull(load()) { "No device profile saved yet" }
        checkNotNull(profile.cameras[cameraId]) { "Unknown camera $cameraId" }
    }

    @Synchronized
    override fun saveTest(cameraId: String, name: String, result: TestResult) {
        val profile = checkNotNull(loadUnmerged()) { "No device profile saved yet" }
        val camera = checkNotNull(profile.cameras[cameraId]) { "Unknown camera $cameraId" }
        val updated = profile.copy(
            cameras = profile.cameras + (cameraId to camera.copy(tests = camera.tests + (name to result))),
        )
        writeAtomically(profileFile, DeviceProfileJson.encode(updated))
    }

    /** Names of tests saved for [cameraId], from the unmerged profile. */
    @Synchronized
    override fun savedTests(cameraId: String): Set<String> =
        loadUnmerged()?.cameras?.get(cameraId)?.tests?.keys?.toSet() ?: emptySet()

    private fun loadUnmerged(): DeviceProfile? =
        if (profileFile.isFile) DeviceProfileJson.decode(profileFile.readText()) else null

    private companion object {
        const val PROFILE_FILE = "device_profile.json"
        const val OVERRIDES_FILE = "profile_overrides.json"
    }
}
