package com.edgecam.core.night

import com.edgecam.core.DeviceProfileJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OisResidualTest {
    private fun profile(verdict: String, ratio: String) = DeviceProfileJson.decode(
        """{"schemaVersion":1,"generatedAt":"t","appVersion":"1","model":"m","buildFingerprint":"f","apiLevel":37,
        "cameras":{"0":{"advertised":{},"tests":{"ois":{"verdict":"$verdict","evidence":{"default":{"rmsRatio":$ratio}}}}}}}""",
    )

    @Test fun works() = assertEquals(0.30249 to "profile", OisResidual.fromProfile(profile("works", "0.30249"), "0"))

    @Test fun inconclusive() = assertEquals(1.0, OisResidual.fromProfile(profile("inconclusive", "0.3"), "0").first)

    @Test fun ratioTooBig() = assertEquals(1.0, OisResidual.fromProfile(profile("works", "2.0"), "0").first)

    @Test fun nullProfile() {
        val r = OisResidual.fromProfile(null, "0")
        assertEquals(1.0, r.first); assertTrue(r.second.startsWith("OIS not verified"))
    }

    @Test fun absentCamera() = assertEquals(1.0, OisResidual.fromProfile(profile("works", "0.3"), "2").first)
}
