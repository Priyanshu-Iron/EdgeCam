package com.edgecam.app

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.edgecam.app.camera.CameraViewModel
import com.edgecam.app.camera.CaptureMode
import com.edgecam.app.camera.ShutterState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the activity's actual TextureView, session handoff and persisted mode without saving a photo. */
@RunWith(AndroidJUnit4::class)
class CameraModeTest {
    @get:Rule val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    @Test fun switchesWithLivePreview() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(!context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            "Unlock the phone before testing the live preview"
        }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var vm: CameraViewModel
            activity.onActivity { vm = ViewModelProvider(it)[CameraViewModel::class.java] }
            val initial = vm.ui.value.mode
            suspend fun awaitReady(mode: CaptureMode) {
                val state = withTimeout(15000) {
                    vm.ui.first { it.mode == mode && it.shutter == ShutterState.Ready &&
                        (mode == CaptureMode.HDR || it.planLabel.startsWith(mode.label.uppercase() + " ")) }
                }
                if (mode != CaptureMode.HDR) assertNotNull(state.duration)
            }
            awaitReady(initial)
            try {
                for (other in CaptureMode.entries.filter { it != initial }) {
                    vm.switchMode(other)
                    awaitReady(other)
                }
            } finally {
                vm.switchMode(initial)
                awaitReady(initial)
            }
        }
    }
}
