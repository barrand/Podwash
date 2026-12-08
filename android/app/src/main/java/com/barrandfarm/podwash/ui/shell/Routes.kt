package com.barrandfarm.podwash.ui.shell

import android.net.Uri
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.ui.graphics.vector.ImageVector
import com.barrandfarm.podwash.ui.data.EpisodeKey

enum class Tab(
    val graph: String,
    val start: String,
    val label: String,
    val selectedIcon: ImageVector,
    val icon: ImageVector
) {
    Library("libraryTab", Routes.LIBRARY, "Library", Icons.Filled.LibraryMusic, Icons.Outlined.LibraryMusic),
    Queue(
        "queueTab",
        Routes.QUEUE,
        "Queue",
        Icons.AutoMirrored.Filled.QueueMusic,
        Icons.AutoMirrored.Outlined.QueueMusic
    ),
    Discover("discoverTab", Routes.DISCOVER, "Discover", Icons.Filled.Explore, Icons.Outlined.Explore),
    Settings("settingsTab", Routes.SETTINGS, "Settings", Icons.Filled.Settings, Icons.Outlined.Settings)
}

object Routes {
    const val LIBRARY = "library"
    const val SHOW = "library/show/{feed}"
    const val HISTORY = "library/history"
    const val QUEUE = "queue"
    const val DISCOVER = "discover"
    const val SETTINGS = "settings"
    const val PLAYER = "player"
    const val TRANSCRIPT = "transcript/{feed}/{episode}"
    const val ACTIVITY = "activity"

    fun show(feedUrl: String) = "library/show/${Uri.encode(feedUrl)}"
    fun transcript(key: EpisodeKey) = "transcript/${Uri.encode(key.feedUrl)}/${Uri.encode(key.episodeId)}"
}
