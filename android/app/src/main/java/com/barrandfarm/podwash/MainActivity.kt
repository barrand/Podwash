package com.barrandfarm.podwash

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.navigation.compose.rememberNavController
import com.barrandfarm.podwash.ui.data.UiSources
import com.barrandfarm.podwash.ui.shell.PodWashApp
import com.barrandfarm.podwash.ui.shell.Routes
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Production launcher: the Compose shell on the real `:data`, `:playback` and `:analysis` graph.
 * The playback notification (and Auto's now-playing) opens it with [openPlayerIntent], which
 * shows the full player screen.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var sources: UiSources

    /** Bumped for each "open the player" intent; the composition navigates on each change. */
    private val openPlayerRequests = mutableIntStateOf(0)

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* the app works either way */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && opensPlayer(intent)) openPlayerRequests.intValue++
        setContent {
            val navController = rememberNavController()
            PodWashApp(sources, navController)
            val request = openPlayerRequests.intValue
            LaunchedEffect(request) {
                if (request > 0 && navController.currentDestination?.route != Routes.PLAYER) {
                    navController.navigate(Routes.PLAYER) { launchSingleTop = true }
                }
            }
        }
        if (savedInstanceState == null) requestNotificationsIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (opensPlayer(intent)) openPlayerRequests.intValue++
    }

    /** Playback, download and analysis notifications need runtime consent on API 33+. */
    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    companion object {
        const val ACTION_OPEN_PLAYER = "com.barrandfarm.podwash.action.OPEN_PLAYER"

        /** The playback session activity: this activity, brought forward, on the player screen. */
        fun openPlayerIntent(context: Context): Intent = Intent(context, MainActivity::class.java)
            .setAction(ACTION_OPEN_PLAYER)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)

        fun opensPlayer(intent: Intent?): Boolean = intent?.action == ACTION_OPEN_PLAYER
    }
}
