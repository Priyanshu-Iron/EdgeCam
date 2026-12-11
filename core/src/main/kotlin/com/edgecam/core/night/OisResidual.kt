package com.edgecam.core.night

import com.edgecam.core.DeviceProfile
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.Verdict
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

object OisResidual {
    private const val UNVERIFIED = "OIS not verified: gyro speed used unscaled"

    fun fromProfile(profile: DeviceProfile?, cameraId: String): Pair<Double, String> {
        val test = profile?.cameras?.get(cameraId)?.tests?.get(ProbeTestNames.OIS)
        if (test != null && test.verdict == Verdict.WORKS) {
            val def = test.evidence["default"] as? JsonObject
            val p = def?.get("rmsRatio") as? JsonPrimitive
            val ratio = if (p != null && !p.isString) p.doubleOrNull else null
            if (ratio != null && ratio > 0.0 && ratio <= 1.5) return ratio to "profile"
        }
        return 1.0 to UNVERIFIED
    }
}
