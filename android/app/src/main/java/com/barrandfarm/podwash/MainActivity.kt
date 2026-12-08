package com.barrandfarm.podwash

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.barrandfarm.podwash.ui.data.UiSources
import com.barrandfarm.podwash.ui.data.fake.FakePodWash
import com.barrandfarm.podwash.ui.shell.PodWashApp

/**
 * Production launcher. Until the `:data` and `:playback` adapters exist, the
 * shell runs on in-memory sample sources; swap [sources] for the mapping layer.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        setContent { PodWashApp(sources) }
    }

    companion object {
        /** Process-wide so state survives configuration changes. */
        val sources: UiSources by lazy {
            FakePodWash(
                settings = com.barrandfarm.podwash.ui.data.fake.PreviewData.settings.copy(
                    buildId = BuildConfigInfo.buildId
                )
            ).asUiSources()
        }
    }
}

internal object BuildConfigInfo {
    val buildId: String = "0.1 (debug sample data)"
}
