package com.edgecam.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Creates the app-specific external files directory so adb can reach it.
        getExternalFilesDir(null)
        setContent { MaterialTheme { PermissionGate { ProbeScreen() } } }
    }
}
