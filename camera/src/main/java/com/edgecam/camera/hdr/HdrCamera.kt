package com.edgecam.camera.hdr

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.TotalCaptureResult
import android.view.Surface
import com.edgecam.core.BurstManifest
import com.edgecam.core.FrameEntry
import com.edgecam.core.color.DngColorInfo
import com.edgecam.core.hdr.DetachedFrame
import com.edgecam.core.hdr.HdrPlan
import com.edgecam.core.hdr.HdrSettings
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

sealed interface HdrCameraState {
    data object Closed : HdrCameraState

    data class Previewing(val plan: HdrPlan, val canShoot: Boolean, val ringFps: Double) : HdrCameraState

    data class NightPreview(val plan: com.edgecam.core.night.NightPlan) : HdrCameraState
    data class Capturing(val received: Int, val total: Int, val remainingNs: Long) : HdrCameraState

    data class Failed(val message: String) : HdrCameraState
}

/** What a ring frame carries besides its pixels: the manifest entry and the capture result (for DngCreator). */
class RingPayload(val entry: FrameEntry, val result: TotalCaptureResult)

/**
 * One HDR shot (spec 6.2 step 4). [frames] are strictly ascending by sensor timestamp, the long frame (if any) where
 * it falls among the base frames, matching [manifest].frames (final review I2). The frames' buffers are pooled: call [release] exactly when the pixels are no longer needed
 * (after the pipeline's prepare, or after [HdrBurstWriter.write]); it releases every frame once and is idempotent.
 * [longFrameNs] is when the long frame arrived (elapsedRealtimeNanos), null without one.
 */
class Shot(
    val cameraId: String,
    val shutterNs: Long,
    val longFrameNs: Long?,
    val framesReadyNs: Long,
    val frames: List<DetachedFrame<RingPayload>>,
    val manifest: BurstManifest,
    val color: DngColorInfo,
    val plan: com.edgecam.core.CapturePlan,
    val ringFps: Double,
    val rotationDegrees: Int,
    val warnings: List<String>,
    val characteristics: CameraCharacteristics,
    private val onReleased: () -> Unit = {},
) {
    private val released = AtomicBoolean(false)

    fun release() {
        if (!released.compareAndSet(false, true)) return
        frames.forEach { it.release() }
        onReleased()
    }
}

interface HdrCamera {
    val state: StateFlow<HdrCameraState>

    /**
     * The pool covers baseFrames + 1 buffers and the ring holds [ZslEngine.MIN_READY_FRAMES] frames (false right after
     * open), updated on every commit and release (D7).
     */
    val shutterReady: StateFlow<Boolean>

    /** Opens [cameraId] streaming to [preview] and the ZSL ring. On failure the state is Failed and the error is rethrown. */
    suspend fun open(cameraId: String, preview: Surface, settings: HdrSettings)

    /** Spec 6.2. Throws CameraFailure("no frames") when the selection ends empty. */
    suspend fun shoot(deviceOrientation: Int): Shot

    /** [xNorm], [yNorm] in 0..1 of the sensor's active array. */
    suspend fun focusAt(xNorm: Float, yNorm: Float)

    /**
     * Releases the camera and returns the ring's buffers to the pool. Blocking: it waits (up to about 5 s) for the
     * camera thread to close the session, so do not call it on the main thread; use [closeAsync] there.
     */
    fun close()

    /** [close] on Dispatchers.IO; the main-thread-safe way to close (e.g. from a ViewModel or lifecycle callback). */
    suspend fun closeAsync() = withContext(Dispatchers.IO) { close() }
}
