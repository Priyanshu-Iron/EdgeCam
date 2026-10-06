package com.edgecam.camera

import com.edgecam.core.probe.ProbeFailure

/** A camera that failed to open, configure or capture. [code] is the Camera2 error or failure-reason code when there is one. */
class CameraFailure(code: Int?, message: String) : ProbeFailure(code, message)
