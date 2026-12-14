package com.barrandfarm.podwash.ui.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.navigation
import androidx.navigation.compose.rememberNavController
import com.barrandfarm.podwash.ui.activity.ActivityCallbacks
import com.barrandfarm.podwash.ui.activity.ActivityScreen
import com.barrandfarm.podwash.ui.activity.ActivityStrip
import com.barrandfarm.podwash.ui.components.EpisodeRowCallbacks
import com.barrandfarm.podwash.ui.data.EpisodeKey
import com.barrandfarm.podwash.ui.data.UiSources
import com.barrandfarm.podwash.ui.discover.DiscoverScreen
import com.barrandfarm.podwash.ui.discover.DiscoverViewModel
import com.barrandfarm.podwash.ui.history.HistoryScreen
import com.barrandfarm.podwash.ui.history.HistoryViewModel
import com.barrandfarm.podwash.ui.library.LibraryScreen
import com.barrandfarm.podwash.ui.library.LibraryViewModel
import com.barrandfarm.podwash.ui.library.ShowScreen
import com.barrandfarm.podwash.ui.library.ShowViewModel
import com.barrandfarm.podwash.ui.library.UnsubscribeDialog
import com.barrandfarm.podwash.ui.player.MiniPlayer
import com.barrandfarm.podwash.ui.player.PlayerCallbacks
import com.barrandfarm.podwash.ui.player.PlayerScreen
import com.barrandfarm.podwash.ui.player.PlayerViewModel
import com.barrandfarm.podwash.ui.queue.QueueCallbacks
import com.barrandfarm.podwash.ui.queue.QueueScreen
import com.barrandfarm.podwash.ui.queue.QueueViewModel
import com.barrandfarm.podwash.ui.settings.CloudConsentDialog
import com.barrandfarm.podwash.ui.settings.SettingsScreen
import com.barrandfarm.podwash.ui.settings.SettingsViewModel
import com.barrandfarm.podwash.ui.theme.BrandColors
import com.barrandfarm.podwash.ui.theme.PodWashTheme
import com.barrandfarm.podwash.ui.transcript.TranscriptScreen
import com.barrandfarm.podwash.ui.transcript.TranscriptViewModel

@Composable
inline fun <reified VM : ViewModel> sourcesViewModel(key: String? = null, crossinline create: () -> VM): VM =
    viewModel(key = key, factory = viewModelFactory { initializer { create() } })

/** Width at which Library shows subscriptions and episodes side by side. */
val TwoPaneMinWidth = 840.dp

@Composable
fun PodWashApp(sources: UiSources, navController: NavHostController = rememberNavController()) {
    PodWashTheme {
        val shell = sourcesViewModel { ShellViewModel(sources) }
        val player = sourcesViewModel { PlayerViewModel(sources.player) }
        val nowPlaying by player.nowPlaying.collectAsStateWithLifecycle()
        val activity by shell.activity.collectAsStateWithLifecycle()
        val undo by shell.undo.collectAsStateWithLifecycle()
        val backStack by navController.currentBackStackEntryAsState()
        val destination = backStack?.destination
        val currentTab = Tab.entries.firstOrNull { tab ->
            destination?.hierarchy?.any { it.route == tab.graph } == true
        }
        val onPlayer = destination?.route == Routes.PLAYER
        val snackbar = remember { SnackbarHostState() }
        val focus = LocalFocusManager.current

        // First-use cloud disclosure before an explicit download (iOS
        // requestCloudConsentBeforeDownload); either answer lets the download go ahead.
        val cloudPrompt by sources.settings.cloudConsentPrompt.collectAsStateWithLifecycle()
        if (cloudPrompt) {
            CloudConsentDialog(
                onAccept = { sources.settings.setCloudAdDetection(true) },
                onDecline = sources.settings::declineCloudAdDetection
            )
        }

        LaunchedEffect(undo) {
            val message = undo ?: return@LaunchedEffect
            val result = snackbar.showSnackbar(
                message.text,
                actionLabel = "Undo",
                duration = SnackbarDuration.Indefinite
            )
            if (result == SnackbarResult.ActionPerformed) shell.undo()
        }

        // Only the playing episode's key, so position ticks don't recompose every row.
        val playingKey by remember { derivedStateOf { nowPlaying?.takeIf { it.isPlaying }?.key } }
        val rowCallbacks = remember(shell, navController) {
            EpisodeRowCallbacks(
                onPrimary = shell::onPrimary,
                onMenu = { episode, action ->
                    if (shell.onMenu(episode, action)) navController.navigate(Routes.transcript(episode.key))
                },
                playingEpisode = { playingKey }
            )
        }

        val layoutType = if (onPlayer) {
            NavigationSuiteType.None
        } else {
            NavigationSuiteScaffoldDefaults.calculateFromAdaptiveInfo(currentWindowAdaptiveInfo())
        }

        NavigationSuiteScaffold(
            layoutType = layoutType,
            navigationSuiteItems = {
                Tab.entries.forEach { tab ->
                    val selected = tab == currentTab
                    item(
                        selected = selected,
                        onClick = {
                            focus.clearFocus()
                            if (selected) {
                                navController.popBackStack(tab.start, inclusive = false)
                            } else {
                                navController.navigate(tab.graph) {
                                    popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        },
                        icon = { Icon(if (selected) tab.selectedIcon else tab.icon, contentDescription = null) },
                        label = { Text(tab.label) },
                        modifier = Modifier.testTag("tab${tab.name}")
                    )
                }
            }
        ) {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbar) },
                bottomBar = {
                    if (!onPlayer) {
                        Column {
                            if (destination?.route != Routes.ACTIVITY) {
                                ActivityStrip(activity, onOpen = {
                                    navController.navigate(Routes.ACTIVITY) {
                                        launchSingleTop =
                                            true
                                    }
                                })
                            }
                            nowPlaying?.let { np ->
                                val episodes by remember(np.key.feedUrl, sources.library) {
                                    sources.library.episodes(np.key.feedUrl)
                                }.collectAsStateWithLifecycle(initialValue = emptyList())
                                MiniPlayer(
                                    np,
                                    onOpen = { navController.navigate(Routes.PLAYER) { launchSingleTop = true } },
                                    onTogglePlayPause = player::togglePlayPause,
                                    onNext = player::next,
                                    onSeek = player::seekTo,
                                    onMarkPlayed = { shell.markPlayed(np.key) },
                                    showMarkPlayed = episodes.any { it.key == np.key && !it.isPlayed }
                                )
                            }
                        }
                    }
                }
            ) { padding ->
                NavHost(
                    navController = navController,
                    startDestination = Tab.Library.graph,
                    modifier = Modifier.padding(padding).fillMaxSize()
                ) {
                    navigation(startDestination = Routes.LIBRARY, route = Tab.Library.graph) {
                        composable(Routes.LIBRARY) {
                            LibraryRoute(sources, rowCallbacks, nowPlaying?.key, navController)
                        }
                        composable(Routes.SHOW) { entry ->
                            val feed = entry.arguments?.getString("feed").orEmpty()
                            val vm = sourcesViewModel(feed) { ShowViewModel(sources.library, feed) }
                            val state by vm.state.collectAsStateWithLifecycle()
                            var confirm by remember { mutableStateOf(false) }
                            RouteScaffold(
                                title = state.show?.title ?: "Podcast",
                                onBack = { navController.popBackStack() },
                                actions = { ShowMenu(onUnsubscribe = { confirm = true }) }
                            ) {
                                ShowScreen(state, rowCallbacks, onRefresh = vm::refresh, nowPlaying = nowPlaying?.key)
                            }
                            if (confirm) {
                                UnsubscribeDialog(
                                    state.show?.title,
                                    onConfirm = {
                                        confirm = false
                                        vm.unsubscribe()
                                        navController.popBackStack(Routes.LIBRARY, inclusive = false)
                                    },
                                    onDismiss = { confirm = false }
                                )
                            }
                        }
                        composable(Routes.HISTORY) {
                            val vm = sourcesViewModel { HistoryViewModel(sources.history) }
                            val state by vm.state.collectAsStateWithLifecycle()
                            RouteScaffold("History", onBack = { navController.popBackStack() }) {
                                HistoryScreen(state, rowCallbacks, nowPlaying = nowPlaying?.key)
                            }
                        }
                    }
                    navigation(startDestination = Routes.QUEUE, route = Tab.Queue.graph) {
                        composable(Routes.QUEUE) {
                            val vm = sourcesViewModel { QueueViewModel(sources.queue, sources.settings) }
                            val state by vm.state.collectAsStateWithLifecycle()
                            val callbacks = remember(vm, shell) {
                                QueueCallbacks(
                                    rowCallbacks,
                                    shell::removeFromUpNext,
                                    shell::clearUpNext,
                                    vm::move,
                                    vm::moveToTop
                                )
                            }
                            RouteScaffold(
                                "Queue",
                                actions = {
                                    if (state.canReorder) {
                                        TextButton(onClick = {
                                            vm.setReordering(!state.isReordering)
                                        }, modifier = Modifier.testTag("reorderButton")) {
                                            Text(if (state.isReordering) "Done" else "Reorder")
                                        }
                                    }
                                }
                            ) { QueueScreen(state, callbacks, nowPlaying = nowPlaying?.key) }
                        }
                    }
                    navigation(startDestination = Routes.DISCOVER, route = Tab.Discover.graph) {
                        composable(Routes.DISCOVER) {
                            val vm = sourcesViewModel { DiscoverViewModel(sources.discover) }
                            val state by vm.state.collectAsStateWithLifecycle()
                            RouteScaffold("Discover") {
                                DiscoverScreen(state, vm::onQueryChange, vm::retry, vm::subscribe)
                            }
                        }
                    }
                    navigation(startDestination = Routes.SETTINGS, route = Tab.Settings.graph) {
                        composable(Routes.SETTINGS) {
                            val vm = sourcesViewModel { SettingsViewModel(sources.settings) }
                            val state by vm.state.collectAsStateWithLifecycle()
                            RouteScaffold("Settings") { SettingsScreen(state, vm) }
                        }
                    }
                    composable(Routes.PLAYER) {
                        RouteScaffold(
                            "Now Playing",
                            onBack = { navController.popBackStack() },
                            backIcon = { Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Close player") }
                        ) {
                            PlayerScreen(
                                nowPlaying,
                                PlayerCallbacks(
                                    onTogglePlayPause = player::togglePlayPause,
                                    onSkipBack = player::skipBack,
                                    onSkipForward = player::skipForward,
                                    onSeek = player::seekTo,
                                    onNext = player::next,
                                    onCycleSpeed = player::cycleSpeed,
                                    onSleepTimer = player::setSleepTimer,
                                    onOpenTranscript = {
                                        nowPlaying?.let { navController.navigate(Routes.transcript(it.key)) }
                                    },
                                    onReplaySkippedAd = player::replaySkippedAd
                                )
                            )
                        }
                    }
                    composable(Routes.TRANSCRIPT) { entry ->
                        val key =
                            EpisodeKey(
                                entry.arguments?.getString("feed").orEmpty(),
                                entry.arguments?.getString("episode").orEmpty()
                            )
                        val vm =
                            sourcesViewModel("${key.feedUrl}|${key.episodeId}") {
                                TranscriptViewModel(key, sources.transcripts, sources.player)
                            }
                        val state by vm.state.collectAsStateWithLifecycle()
                        RouteScaffold("Transcript", onBack = { navController.popBackStack() }) {
                            TranscriptScreen(state, onUserScroll = vm::onUserScroll, onFollow = vm::followAgain)
                        }
                    }
                    composable(Routes.ACTIVITY) {
                        RouteScaffold("Activity", onBack = { navController.popBackStack() }) {
                            ActivityScreen(
                                activity,
                                ActivityCallbacks(shell::retryFailure, shell::dismissFailure, shell::playOriginal)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryRoute(
    sources: UiSources,
    rowCallbacks: EpisodeRowCallbacks,
    nowPlaying: EpisodeKey?,
    navController: NavHostController
) {
    val vm = sourcesViewModel { LibraryViewModel(sources.library) }
    val state by vm.state.collectAsStateWithLifecycle()
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val twoPane = maxWidth >= TwoPaneMinWidth
        RouteScaffold(title = null) {
            val openDiscover = {
                navController.navigate(Tab.Discover.graph) {
                    popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                    launchSingleTop = true
                    restoreState = true
                }
            }
            if (twoPane) {
                val current =
                    selected?.takeIf { feed -> state.shows.any { it.feedUrl == feed } }
                        ?: state.shows.firstOrNull()?.feedUrl
                Row(Modifier.fillMaxSize()) {
                    LibraryScreen(
                        state,
                        onOpenShow = { selected = it.feedUrl },
                        onOpenHistory = { navController.navigate(Routes.HISTORY) },
                        onDiscover = openDiscover,
                        onRefresh = vm::refresh,
                        onUnsubscribe = { vm.unsubscribe(it.feedUrl) },
                        selectedFeedUrl = current,
                        modifier = Modifier.weight(0.4f).fillMaxHeight()
                    )
                    VerticalDivider()
                    Box(Modifier.weight(0.6f).fillMaxHeight().testTag("libraryDetailPane")) {
                        if (current != null) {
                            val showVm = sourcesViewModel(current) { ShowViewModel(sources.library, current) }
                            val showState by showVm.state.collectAsStateWithLifecycle()
                            ShowScreen(showState, rowCallbacks, onRefresh = showVm::refresh, nowPlaying = nowPlaying)
                        }
                    }
                }
            } else {
                LibraryScreen(
                    state,
                    onOpenShow = { navController.navigate(Routes.show(it.feedUrl)) },
                    onOpenHistory = { navController.navigate(Routes.HISTORY) },
                    onDiscover = openDiscover,
                    onRefresh = vm::refresh,
                    onUnsubscribe = { vm.unsubscribe(it.feedUrl) }
                )
            }
        }
    }
}

@Composable
private fun ShowMenu(onUnsubscribe: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { open = true },
            modifier = Modifier.size(48.dp).semantics {
                contentDescription =
                    "Podcast actions"
            }
        ) {
            Icon(Icons.Outlined.MoreVert, contentDescription = null)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Unsubscribe", color = MaterialTheme.colorScheme.error) }, onClick = {
                open =
                    false
                onUnsubscribe()
            })
        }
    }
}

/** Per-destination top app bar. A null [title] shows the PodWash wordmark. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RouteScaffold(
    title: String?,
    onBack: (() -> Unit)? = null,
    backIcon: @Composable () -> Unit = { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") },
    actions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {},
    content: @Composable () -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                if (title == null) {
                    Text(
                        BrandColors.DISPLAY_NAME,
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.testTag("brandWordmark").semantics { heading() }
                    )
                } else {
                    Text(title, maxLines = 1, modifier = Modifier.semantics { heading() })
                }
            },
            navigationIcon = { if (onBack != null) IconButton(onClick = onBack) { backIcon() } },
            actions = actions
        )
        Box(Modifier.weight(1f)) { content() }
    }
}
