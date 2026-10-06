package com.edgecam.camera

import android.os.Build
import com.edgecam.core.CameraProfile
import com.edgecam.core.DeviceProfile
import java.time.Instant

object AdvertisedProfile {
    /** Builds a profile from a fresh dump. Keeps existing test results per camera when existing.buildFingerprint equals the current one; drops them otherwise. */
    fun build(
        dumper: CharacteristicsDumper,
        appVersion: String,
        existing: DeviceProfile?,
        thermalSources: Map<String, Boolean>,
    ): DeviceProfile {
        val keptTests = existing?.takeIf { it.buildFingerprint == Build.FINGERPRINT }?.cameras.orEmpty()
        return DeviceProfile(
            generatedAt = Instant.now().toString(),
            appVersion = appVersion,
            model = Build.MODEL,
            buildFingerprint = Build.FINGERPRINT,
            apiLevel = Build.VERSION.SDK_INT,
            cameras = dumper.cameraIds().associateWith { id ->
                CameraProfile(advertised = dumper.dump(id), tests = keptTests[id]?.tests.orEmpty())
            },
            thermalSources = thermalSources,
        )
    }
}
