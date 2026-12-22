package com.edgecam.app

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

/** Unlock the phone first. Opens the system settings for 15 s; the camera is not used. */
@RunWith(AndroidJUnit4::class)
class ThermalLogServiceTest {
    @Test fun logsWhileAnotherAppIsInFront() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertNull(ThermalLogService.running.value, "a thermal log is already running")
        ActivityScenario.launch(MainActivity::class.java).use {
            context.startForegroundService(ThermalLogService.intent(context, ThermalLogService.ACTION_START))
            val name = withTimeout(5_000) { ThermalLogService.running.first { it != null } }!!.file
            val file = File(context.getExternalFilesDir(null), "thermal/$name")
            try {
                delay(25_000)
                context.startService(ThermalLogService.intent(context, ThermalLogService.ACTION_NEXT_PHASE))
                withTimeout(5_000) { ThermalLogService.running.first { it?.phase == 1 } }
                val before = file.readLines().size
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                delay(15_000)
                val lines = file.readLines()
                assertTrue(lines.size > before, "no row was written while Settings was in front")
                assertTrue(lines.size - 1 >= 4, "only ${lines.size - 1} rows")
                assertEquals(listOf("0", "1"), lines.drop(1).map { it.split(",")[1] }.distinct())
                assertNotNull(lines.last().split(",")[4].toFloatOrNull(), "no battery temperature")
            } finally {
                context.stopService(ThermalLogService.intent(context, ThermalLogService.ACTION_STOP))
                withTimeout(5_000) { ThermalLogService.running.first { it == null } }
                file.delete()
            }
        }
    }
}
