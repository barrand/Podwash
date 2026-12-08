package com.barrandfarm.podwash

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import com.barrandfarm.podwash.ui.data.UiSources
import com.barrandfarm.podwash.ui.shell.PodWashApp
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** Production launcher: the Compose shell on the real `:data`, `:playback` and `:analysis` graph. */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var sources: UiSources

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* the app works either way */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        setContent { PodWashApp(sources) }
        if (savedInstanceState == null) requestNotificationsIfNeeded()
    }

    /** Playback, download and analysis notifications need runtime consent on API 33+. */
    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
