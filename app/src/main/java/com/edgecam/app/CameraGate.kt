package com.edgecam.app

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

/**
 * The one camera, shared by the Probe, Capture and Calibrate tabs. [mutex] is held by whoever has the camera open, so
 * two tabs never use it at once. Each run owner reports whether it is running ([setRunning]) and registers how to
 * cancel its run ([registerCancel]); [cancelAll] is what the activity calls when the app is backgrounded.
 */
object CameraGate {
    val mutex = Mutex()

    private val cancels = ConcurrentHashMap<String, () -> Unit>()
    private val running = ConcurrentHashMap<String, Boolean>()
    private val _busy = MutableStateFlow(false)

    /** True while any tab's run is started and not yet cleaned up. */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    fun registerCancel(owner: String, cancel: () -> Unit) {
        cancels[owner] = cancel
    }

    fun unregister(owner: String) {
        cancels.remove(owner)
        setRunning(owner, false)
    }

    fun setRunning(owner: String, value: Boolean) {
        if (value) running[owner] = true else running.remove(owner)
        _busy.value = running.isNotEmpty()
    }

    fun cancelAll() {
        cancels.values.forEach { it() }
    }
}
