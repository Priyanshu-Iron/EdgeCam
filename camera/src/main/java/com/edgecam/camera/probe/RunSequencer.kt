package com.edgecam.camera.probe

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Sequences runs one at a time. A run started while another is active or unwinding waits until the earlier one has
 * fully finished (its [start] cleanup included) before its body begins. [running] is true from the [start] call until
 * the newest run's cleanup has completed. [H] is a per-run handle; [handle] is the newest run's handle, and a finished
 * run clears it only if it is still the newest.
 */
class RunSequencer<H : Any>(private val scope: CoroutineScope) {
    private val lock = Any()
    private var job: Job? = null
    private var current: H? = null
    private var generation = 0
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** The newest run's handle, or null once that run has finished. */
    val handle: H? get() = synchronized(lock) { current }

    /** Cancels the newest run, if any. [running] stays true until its cleanup has finished. */
    fun cancel() {
        synchronized(lock) { job }?.cancel()
    }

    /** Starts a run: waits for the previous run to finish, then [body]; [cleanup] always runs after [body], uncancellable. */
    fun start(handle: H, cleanup: suspend (H) -> Unit = {}, body: suspend (H) -> Unit) {
        synchronized(lock) {
            val previous = job
            val mine = ++generation
            current = handle
            _running.value = true
            job = scope.launch {
                var started = false
                try {
                    previous?.cancelAndJoin()
                    started = true
                    body(handle)
                } finally {
                    withContext(NonCancellable) {
                        try {
                            if (started) cleanup(handle)
                        } finally {
                            synchronized(lock) {
                                if (generation == mine) {
                                    current = null
                                    job = null
                                    _running.value = false
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
