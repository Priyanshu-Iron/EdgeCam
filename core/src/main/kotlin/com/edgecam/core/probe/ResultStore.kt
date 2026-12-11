package com.edgecam.core.probe

import com.edgecam.core.TestResult

/** Where [ProbeRunner] saves per-test results. */
interface ResultStore {
    /** Throws [IllegalStateException] if results cannot be saved for [cameraId]. */
    fun requireCamera(cameraId: String)
    fun saveTest(cameraId: String, name: String, result: TestResult)
    fun savedTests(cameraId: String): Set<String>
}
