package com.edgecam.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Switch and phase button of [ThermalLogService]; the notification has the phase button too, for use from another camera app. */
@Composable
fun ThermalLogScreen() {
    val context = LocalContext.current
    val running by ThermalLogService.running.collectAsStateWithLifecycle()
    Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingSwitch("Thermal log", "Records the phone's temperatures every 10 s, for up to 3 hours, also while another app is open.", running != null) { on ->
            if (on) context.startForegroundService(ThermalLogService.intent(context, ThermalLogService.ACTION_START))
            else context.stopService(ThermalLogService.intent(context, ThermalLogService.ACTION_STOP))
        }
        running?.let { r ->
            Text("Phase ${r.phase}" + (r.batteryC?.let { ", battery %.1f °C".format(it) } ?: ""))
            Text(r.file)
            OutlinedButton({ context.startService(ThermalLogService.intent(context, ThermalLogService.ACTION_NEXT_PHASE)) }) { Text("Next phase") }
        }
    }
}
