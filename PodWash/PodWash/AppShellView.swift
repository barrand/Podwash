//
//  AppShellView.swift
//  PodWash
//
//  Slice 23 — Production TabView + mini-player overlay (ADR-015 §2).
//

import AVFoundation
import SwiftUI
import UIKit

enum AppShellTab: Hashable {
    case library
    case queue
    case discover
    case settings
}

struct AppShellView: View {
    @Bindable var model: AppShellModel
    @Environment(\.scenePhase) private var scenePhase
    @State private var selectedTab: AppShellTab = .library
    @State private var libraryViewModel: LibraryViewModel
    @State private var discoverViewModel: DiscoverViewModel
    @State private var libraryNavigationPath = NavigationPath()
    @State private var unsubscribeConfirmation: PodcastSummary?
    @State private var tabBarFrame: CGRect = .zero
    @State private var shellFrame: CGRect = .zero
    @State private var miniPlayerHeight: CGFloat = MiniPlayerBar.shellOverlayClearance

    /// Both frames use window coordinates. TabView already excludes part of the
    /// bottom safe area, so reserving the UITabBar's full height counts it twice.
    private var tabBarClearance: CGFloat {
        guard tabBarFrame != .zero, shellFrame != .zero else { return 0 }
        return max(0, shellFrame.maxY - tabBarFrame.minY)
    }

    private var playerContentClearance: CGFloat { miniPlayerHeight + 8 }

    init(model: AppShellModel) {
        self.model = model
        _libraryViewModel = State(initialValue: LibraryViewModel(store: model.podcastStore))

        let useStubbedNetwork = FixtureLibrary.usesInMemoryPersistence
            || FixtureTranscript.usesInMemoryPersistence
            || FixtureMuteMarkers.isAnyEnabled
            || FixturePrerollAdBands.isAnyEnabled
        let searchClient = useStubbedNetwork
            ? FixtureDiscover.makeSearchClient()
            : ITunesSearchClient()
        let parser = useStubbedNetwork
            ? FixtureDiscover.makeParser()
            : RSSParser()
        _discoverViewModel = State(
            initialValue: DiscoverViewModel(
                searchClient: searchClient,
                parser: parser,
                store: model.podcastStore,
                feedRefreshCoordinator: model.feedRefreshService
            )
        )
    }

    private var tabContent: some View {
        TabView(selection: $selectedTab) {
            libraryTab
                .tabItem {
                    Label("Library", systemImage: "books.vertical")
                }
                .tag(AppShellTab.library)

            queueTab
                .tabItem {
                    Label("Queue", systemImage: "text.line.first.and.arrowtriangle.forward")
                }
                .tag(AppShellTab.queue)

            discoverTab
                .tabItem {
                    Label("Discover", systemImage: "magnifyingglass")
                }
                .tag(AppShellTab.discover)

            settingsTab
                .tabItem {
                    Label("Settings", systemImage: "gearshape")
                }
                .tag(AppShellTab.settings)
        }
        .toolbarBackground(BrandTheme.surface, for: .tabBar)
        .toolbarBackground(.visible, for: .tabBar)
    }

    private var shellChrome: some View {
        tabContent
        .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { shellFrame = $0 }
        .background(BrandTheme.surface)
        .onChange(of: model.settingsStore.autoDownloadEnabled) { _, _ in model.episodePreparationSettingsChanged() }
        .onChange(of: model.settingsStore.smartAutoplayEnabled) { _, _ in model.episodePreparationSettingsChanged() }
        .onChange(of: model.settingsStore.unrelatedContentEnabled) { _, _ in model.episodePreparationSettingsChanged() }
        .onChange(of: model.settingsStore.cloudTranscriptProcessingEnabled) { _, _ in model.episodePreparationSettingsChanged() }
        .onChange(of: model.settingsStore.activeNormalizedTargetSet()) { _, _ in model.episodePreparationSettingsChanged() }
        .overlay(alignment: .top) {
            if model.settingsStore.shouldShowAutomaticPreparationNotice {
                AutomaticPreparationNoticeBanner(
                    onLearnMore: {
                        selectedTab = .settings
                        model.settingsStore.dismissAutomaticPreparationNotice()
                    },
                    onDismiss: model.settingsStore.dismissAutomaticPreparationNotice
                )
                .padding(.horizontal, 16)
                .padding(.top, 8)
            }
        }
        .background {
            Color.clear
                .accessibilityElement(children: .ignore)
                .accessibilityIdentifier("themePrimarySurface")
                .accessibilityLabel("Brand surface")
                .accessibilityValue("1")
        }
        .onChange(of: selectedTab) { oldTab, newTab in
            // Settings is a peer destination: returning from it should reveal the
            // same Library screen (including a pushed podcast detail) the listener left.
            if newTab == .library, oldTab != .library, oldTab != .settings {
                libraryNavigationPath = NavigationPath()
            }
            if oldTab == .discover, newTab != .discover {
                UIApplication.shared.sendAction(
                    #selector(UIResponder.resignFirstResponder),
                    to: nil,
                    from: nil,
                    for: nil
                )
            }
        }
        // Keep the player above the UIKit-backed TabView rather than inserting it
        // into the tab view's safe area. A safe-area inset can be painted above a
        // UITabBar while remaining behind that controller's accessibility
        // hierarchy, causing VoiceOver touch exploration to select content below
        // the visible mini-player. The overlay is topmost for accessibility hit
        // testing; its tab-bar reservation still leaves native tabs exposed.
        .overlay(alignment: .bottom) {
            if showsMiniPlayerInShellInset, let engine = model.engine {
                shellMiniPlayerBar(engine: engine, reservesTabBarClearance: true)
                    .accessibilitySortPriority(1)
            } else if !model.isFullPlayerPresented, model.backgroundActivity != nil {
                activityMarquee
                    .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { miniPlayerHeight = $0 }
                    .padding(.bottom, tabBarClearance)
            }
        }
        .overlay(alignment: .bottom) {
            if let message = model.episodeUndoMessage {
                HStack {
                    Text(message)
                    Spacer()
                    Button("Undo") { model.undoEpisodeMutation() }
                        .accessibilityIdentifier("episodeUndo")
                }
                .padding().background(.ultraThinMaterial, in: Capsule())
                .padding(.horizontal)
                .padding(.bottom, (showsMiniPlayerInShellInset || model.backgroundActivity != nil ? miniPlayerHeight : 0) + tabBarClearance + 12)
            }
        }
    }

    var body: some View {
        shellChrome
        .sheet(isPresented: $model.isFullPlayerPresented) {
            if let engine = model.engine {
                NavigationStack {
                    PlaybackControlsView(
                        engine: engine,
                        readiness: model.playbackReadiness,
                        preparationStatusText: model.preparationStatusText,
                        preparationFailureStatusText: model.preparationFailureStatusText,
                        showsCompleteSeekBarPaint: model.isPlayerSeekBarAnalysisComplete,
                        episodeDuration: model.superSeekDuration,
                        muteIntervals: model.nowPlayingMuteIntervals,
                        showsTranscriptButton: model.nowPlayingTranscriptExists,
                        onViewTranscript: { model.presentTranscriptForNowPlaying() },
                        onTogglePlayPause: { model.toggleMiniPlayerPlayPause() },
                        onSeekTo: { model.seekReadyPlayback(to: $0) },
                        onSeekBy: { model.seek(by: $0) },
                        onViewPreparationIssue: model.canPresentNowPlayingPreparationIssue ? {
                            if let id = model.nowPlayingEpisodeID { model.presentPreparationIssue(episodeID: id) }
                        } : nil
                    )
                        .toolbar {
                            ToolbarItem(placement: .topBarTrailing) {
                                Button("Done") {
                                    model.isFullPlayerPresented = false
                                }
                            }
                        }
                }
                .sheet(item: nestedTranscriptSheetItem) { _ in
                    transcriptSheetContent
                }
                .sheet(item: nestedPreparationIssueSheetItem) { _ in
                    preparationIssueSheetContent
                }
            }
        }
        .sheet(item: rootTranscriptSheetItem) { _ in
            transcriptSheetContent
        }
        .sheet(item: rootPreparationIssueSheetItem) { _ in
            preparationIssueSheetContent
        }
        .sheet(isPresented: $model.isCloudTranscriptConsentPresented) {
            CloudAdDetectionConsentSheet(
                onEnable: { model.enableCloudTranscriptProcessing() },
                onNotNow: { model.declineCloudTranscriptProcessing() }
            )
        }
        .alert("Could not play episode", isPresented: Binding(
            get: { model.episodeActionError != nil },
            set: { if !$0 { model.episodeActionError = nil } }
        )) {
            Button("OK") { model.episodeActionError = nil }
        } message: {
            Text(model.episodeActionError ?? "Please try again.")
        }
        .alert(
            "Unsubscribe from \(unsubscribeConfirmation?.title ?? "this podcast")?",
            isPresented: Binding(
                get: { unsubscribeConfirmation != nil },
                set: { if !$0 { unsubscribeConfirmation = nil } }
            )
        ) {
            Button("Unsubscribe", role: .destructive) {
                guard let summary = unsubscribeConfirmation else { return }
                unsubscribeConfirmation = nil
                Task {
                    await model.unsubscribe(feedURL: summary.feedURL)
                    libraryViewModel.reload()
                    libraryNavigationPath = NavigationPath()
                }
            }
            Button("Cancel", role: .cancel) {
                unsubscribeConfirmation = nil
            }
        } message: {
            Text("This removes its episodes from Up Next, deletes downloads and offline analysis from this device, and clears playback progress. History keeps episode entries.")
        }
        .background(TabBarFrameReader(tabBarFrame: $tabBarFrame))
        .task {
            model.restoreNowPlayingSessionIfNeeded()
        }
        .onChange(of: scenePhase) { _, newPhase in
            if newPhase == .active {
                Task { await model.sceneDidBecomeActive() }
            }
            if newPhase == .inactive || newPhase == .background {
                model.flushPlaybackPosition()
            }
        }
    }

    /// Root transcript sheet covers the tab `safeAreaInset`; host the same bar inside the sheet (task-029).
    private var showsMiniPlayerInTranscriptInset: Bool {
        model.isMiniPlayerVisible
            && model.transcriptSheetEpisodeID != nil
            && !model.isFullPlayerPresented
    }

    private var showsMiniPlayerInShellInset: Bool {
        model.isMiniPlayerVisible && !showsMiniPlayerInTranscriptInset
    }

    @ViewBuilder
    private var activityMarquee: some View {
        if let activity = model.backgroundActivity {
            BackgroundActivityMarquee(
                presentation: activity,
                onOpenIssue: {
                    if let id = activity.episodeID { model.presentPreparationIssue(episodeID: id) }
                },
                onDismissIssue: { model.dismissBackgroundActivityIssue() }
            )
        }
    }

    @ViewBuilder
    private func shellMiniPlayerBar(engine: PlaybackEngine, reservesTabBarClearance: Bool) -> some View {
        VStack(spacing: 0) {
            VStack(spacing: 0) {
                activityMarquee
                MiniPlayerBar(
                    engine: engine,
                    readiness: model.playbackReadiness,
                    preparationStatusText: model.preparationStatusText,
                    preparationFailureStatusText: model.preparationFailureStatusText,
                    episodeTitle: model.nowPlayingEpisodeTitle,
                    podcastTitle: model.nowPlayingPodcastTitle,
                    showsCompleteSeekBarPaint: model.isPlayerSeekBarAnalysisComplete,
                    isPreparingNextEpisode: model.isPreparingNextEpisode,
                    preparingNextAnnouncement: model.preparingNextAnnouncement,
                    episodeDuration: model.superSeekDuration,
                    muteIntervals: model.nowPlayingMuteIntervals,
                    showsSuperSeekBar: true,
                    showsMarkAsPlayed: model.canMarkNowPlayingAsPlayed,
                    onExpand: { model.expandFullPlayer() },
                    onTogglePlayPause: { model.toggleMiniPlayerPlayPause() },
                    onMarkAsPlayed: { model.markNowPlayingAsPlayed() },
                    onSeekTo: { model.seekReadyPlayback(to: $0) },
                    onSkipToNext: { model.skipToNextUp() },
                    onViewPreparationIssue: model.canPresentNowPlayingPreparationIssue ? {
                        if let id = model.nowPlayingEpisodeID { model.presentPreparationIssue(episodeID: id) }
                    } : nil
                )
            }
            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { miniPlayerHeight = $0 }
            if reservesTabBarClearance {
                // Preserve the native tab bar's hit area without separating the
                // seek bar from the mini-player. The spacer is transparent and
                // does not participate in hit testing, so the tabs remain usable.
                Color.clear
                    .frame(height: tabBarClearance)
                    .allowsHitTesting(false)
            }
        }
    }

    private var queueTab: some View {
        QueueTabView(
            presentation: model.queuePresentation,
            // TabView's UIKit-backed List does not consistently inherit the shell's
            // bottom inset. Reserve the mini-player card inside Queue itself so the
            // last queued row can always scroll fully above it.
            bottomContentClearance: showsMiniPlayerInShellInset || model.backgroundActivity != nil
                ? playerContentClearance
                : 0,
            onMove: { offsets, destination in
                guard let source = offsets.first,
                      source < model.queuePresentation.upNext.count
                else { return }
                let target = destination > source ? destination - 1 : destination
                model.moveUpNext(
                    episodeID: model.queuePresentation.upNext[source].episodeID,
                    to: target
                )
            },
            rowSnapshot: model.queueRowSnapshot,
            rowBindings: model.queueRowBindings,
            onClearUpNext: {
                let ids = model.clearUpNext()
                if !ids.isEmpty {
                    model.offerEpisodeUndo("Cleared Up Next") { model.restoreUpNext(ids) }
                }
            }
        )
    }

    @ViewBuilder
    private var transcriptSheetContent: some View {
        if let viewModel = model.transcriptSheetViewModel {
            TranscriptView(
                viewModel: viewModel,
                playbackEngine: model.transcriptSheetPlaybackEngine,
                openPlaybackPosition: model.transcriptSheetOpenPlaybackPosition,
                bottomControlClearance: showsMiniPlayerInTranscriptInset
                    ? playerContentClearance
                    : 0
            ) {
                model.dismissTranscript()
            }
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if showsMiniPlayerInTranscriptInset, let engine = model.engine {
                    shellMiniPlayerBar(engine: engine, reservesTabBarClearance: false)
                }
            }
        }
    }

    /// Transcript sheet when full player is closed (episode-row entry).
    private var rootTranscriptSheetItem: Binding<TranscriptSheetToken?> {
        Binding(
            get: {
                guard !model.isFullPlayerPresented else { return nil }
                return model.transcriptSheetEpisodeID.map { TranscriptSheetToken(id: $0) }
            },
            set: { newValue in
                if newValue == nil {
                    model.dismissTranscript()
                }
            }
        )
    }

    /// Nested transcript sheet on top of the full-player sheet.
    private var nestedTranscriptSheetItem: Binding<TranscriptSheetToken?> {
        Binding(
            get: {
                guard model.isFullPlayerPresented else { return nil }
                return model.transcriptSheetEpisodeID.map { TranscriptSheetToken(id: $0) }
            },
            set: { newValue in
                if newValue == nil {
                    model.dismissTranscript()
                }
            }
        )
    }

    private var preparationIssueSheetContent: some View {
        Group {
            if let issue = model.presentedPreparationIssue {
                PreparationIssueSheet(
                    issue: issue,
                    onRetry: { model.retryEpisodePreparation(issue.episodeID) },
                    onPlayOriginal: { model.playOriginalAudioFromPreparationIssue() },
                    onDone: { model.dismissPreparationIssue() }
                )
            }
        }
    }

    private var rootPreparationIssueSheetItem: Binding<PreparationIssueSheetToken?> {
        Binding(
            get: {
                guard !model.isFullPlayerPresented else { return nil }
                return model.preparationIssueEpisodeID.map { PreparationIssueSheetToken(id: $0) }
            },
            set: { newValue in
                if newValue == nil { model.dismissPreparationIssue() }
            }
        )
    }

    private var nestedPreparationIssueSheetItem: Binding<PreparationIssueSheetToken?> {
        Binding(
            get: {
                guard model.isFullPlayerPresented else { return nil }
                return model.preparationIssueEpisodeID.map { PreparationIssueSheetToken(id: $0) }
            },
            set: { newValue in
                if newValue == nil { model.dismissPreparationIssue() }
            }
        )
    }

    private var libraryTab: some View {
        NavigationStack(path: $libraryNavigationPath) {
            LibraryView(
                viewModel: libraryViewModel,
                onDiscover: { selectedTab = .discover },
                onRequestUnsubscribe: { unsubscribeConfirmation = $0 },
                onRefresh: { await model.refreshAllFeeds() },
                refreshState: model.feedRefreshState,
                // TabView's UIKit-backed List does not inherit the shell overlay's
                // space. Match Queue and detail screens so the final show can
                // scroll entirely above the mini-player.
                bottomContentClearance: showsMiniPlayerInShellInset || model.backgroundActivity != nil
                    ? playerContentClearance
                    : 0
            )
                .navigationBarTitleDisplayMode(.inline)
                .navigationDestination(for: ListeningHistoryDestination.self) { _ in
                    ListeningHistoryView(model: model, bottomContentClearance: playerContentClearance)
                }
                .navigationDestination(for: PodcastSummary.self) { summary in
                    LibraryPodcastDetailView(model: model, summary: summary, bottomContentClearance: playerContentClearance)
                        .toolbar {
                            ToolbarItem(placement: .topBarTrailing) {
                                Menu {
                                    Button("Unsubscribe", systemImage: "minus.circle", role: .destructive) {
                                        unsubscribeConfirmation = summary
                                    }
                                    .accessibilityIdentifier("podcastUnsubscribe")
                                } label: {
                                    Image(systemName: "ellipsis.circle")
                                }
                                .accessibilityIdentifier("podcastActions")
                                .accessibilityLabel("Podcast actions")
                            }
                        }
                }
                // Brand wordmark replaces literal "Library" nav title (slice-21-ux.md).
                .toolbar {
                    ToolbarItem(placement: .principal) {
                        Text(BrandTheme.approvedDisplayName)
                            .font(.headline)
                            .foregroundStyle(BrandTheme.onSurface)
                            .accessibilityIdentifier("brandWordmark")
                            .accessibilityLabel(BrandTheme.approvedDisplayName)
                    }
                }
        }
    }

    private var discoverTab: some View {
        NavigationStack {
            DiscoverView(viewModel: discoverViewModel)
                .navigationBarTitleDisplayMode(.inline)
        }
    }

    private var settingsTab: some View {
        NavigationStack {
            SettingsView(store: model.settingsStore, deviceTransfer: DeviceTransferServices(
                makeExporter: {
                    TransferExporter(
                        context: model.persistence.viewContext,
                        settings: model.settingsStore,
                        preparation: EpisodePreparationPreferencesStore().preferences
                    )
                },
                makeImporter: { model.makeTransferImporter() },
                relay: .applicationDefault(),
                isAvailable: { FirebaseCloudBootstrap.isConfigured }
            ))
        }
    }
}

/// A lightweight migration notice. Automatic preparation is already enabled, so
/// this offers context without forcing the listener to make an ambiguous choice.
private struct AutomaticPreparationNoticeBanner: View {
    let onLearnMore: () -> Void
    let onDismiss: () -> Void

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: "arrow.down.circle.fill")
                .font(.title3)
                .foregroundStyle(.tint)
                .accessibilityHidden(true)

            VStack(alignment: .leading, spacing: 4) {
                Text("Episodes ready on Wi-Fi")
                    .font(.subheadline.weight(.semibold))
                Text("PodWash keeps up to 2 upcoming episodes ready to play.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Button("Learn more", action: onLearnMore)
                    .font(.caption.weight(.semibold))
                    .padding(.top, 2)
                    .accessibilityIdentifier("automaticPreparationNoticeLearnMore")
                    .accessibilityHint("Opens Settings for automatic episode preparation.")
            }

            Spacer(minLength: 0)

            Button(action: onDismiss) {
                Image(systemName: "xmark")
                    .font(.caption.weight(.bold))
                    .frame(width: 32, height: 32)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier("automaticPreparationNoticeDismiss")
            .accessibilityLabel("Dismiss automatic preparation notice")
        }
        .padding(12)
        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 14))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("automaticPreparationNotice")
        .accessibilityLabel("PodWash keeps up to 2 upcoming episodes ready on Wi-Fi.")
    }
}


/// Hosts existing PodcastDetailView for a library subscription (store-backed, no network).
private struct LibraryPodcastDetailView: View {
    @Bindable var model: AppShellModel
    let summary: PodcastSummary
    let bottomContentClearance: CGFloat

    @State private var feedViewModel: EpisodeListViewModel

    init(model: AppShellModel, summary: PodcastSummary, bottomContentClearance: CGFloat) {
        self.model = model
        self.summary = summary
        self.bottomContentClearance = bottomContentClearance
        let feedVM = EpisodeListViewModel(parser: RSSParser(), store: model.podcastStore)
        feedVM.loadFromStore(feedURL: summary.feedURL)
        _feedViewModel = State(initialValue: feedVM)

    }

    private var miniPlayerContentClearance: CGFloat {
        (model.isMiniPlayerVisible || model.backgroundActivity != nil)
            && !model.isFullPlayerPresented
            && model.transcriptSheetEpisodeID == nil
            ? bottomContentClearance
            : 0
    }

    var body: some View {
        VStack(spacing: 0) {
            Toggle(isOn: Binding(
                get: { model.isBinge(feedURL: summary.feedURL) },
                set: { model.setBinge($0, feedURL: summary.feedURL) }
            )) {
                Text("Binge")
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 8)
            .accessibilityIdentifier("bingeToggle")
            .accessibilityLabel("Binge")
            .accessibilityHint("Play oldest unplayed episodes first and stay in this show.")
            .accessibilityValue(model.isBinge(feedURL: summary.feedURL) ? "1" : "0")

            PodcastDetailView(
                viewModel: feedViewModel,
                rowSnapshot: { model.episodeRowSnapshot($0, context: .library) },
                rowBindings: { model.episodeRowBindings($0, context: .library) },
                episodeListRevision: model.episodeListRevision
            )
        }
        // This changes the UIKit table's actual viewport instead of asking the
        // table to account for SwiftUI chrome it cannot see.
        .padding(.bottom, miniPlayerContentClearance)
        .navigationTitle(summary.title)
        .navigationBarTitleDisplayMode(.inline)
        .refreshable {
            await model.refreshFeed(summary.feedURL, force: true)
            feedViewModel.loadFromStore(feedURL: summary.feedURL)
        }
    }
}

/// Identifiable token for transcript sheet presentation.
private struct TranscriptSheetToken: Identifiable {
    let id: String
}

private struct PreparationIssueSheetToken: Identifiable {
    let id: String
}

/// Reads the native bar's actual top edge after UIKit layout, including restored
/// sessions and rotations. SwiftUI positions the player relative to that edge.
private struct TabBarFrameReader: UIViewRepresentable {
    @Binding var tabBarFrame: CGRect

    func makeCoordinator() -> Coordinator {
        Coordinator(tabBarFrame: $tabBarFrame)
    }

    func makeUIView(context: Context) -> LayoutReaderView {
        let view = LayoutReaderView(frame: .zero)
        view.isUserInteractionEnabled = false
        view.onLayout = { [weak view, coordinator = context.coordinator] in
            guard let view else { return }
            DispatchQueue.main.async { Self.apply(from: view, coordinator: coordinator) }
        }
        view.onLayout?()
        return view
    }

    func updateUIView(_ uiView: LayoutReaderView, context: Context) {
        DispatchQueue.main.async {
            Self.apply(from: uiView, coordinator: context.coordinator)
        }
    }

    final class Coordinator {
        var tabBarFrame: Binding<CGRect>

        init(tabBarFrame: Binding<CGRect>) {
            self.tabBarFrame = tabBarFrame
        }
    }

    final class LayoutReaderView: UIView {
        var onLayout: (() -> Void)?

        override func layoutSubviews() {
            super.layoutSubviews()
            onLayout?()
        }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            onLayout?()
        }
    }

    private static func apply(from view: UIView, coordinator: Coordinator, attempt: Int = 0) {
        guard let tabBar = findTabBar(from: view) else {
            // The representable can be updated before SwiftUI has attached the TabView's
            // UIKit hierarchy, particularly during a cold restored mini-player session.
            // Retry briefly so the identifiers describe the actual controls, not a
            // transient view-tree state.
            guard attempt < 10 else { return }
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
                apply(from: view, coordinator: coordinator, attempt: attempt + 1)
            }
            return
        }
        guard let window = tabBar.window else { return }
        let frame = tabBar.convert(tabBar.bounds, to: window)
        if frame.height > 0, coordinator.tabBarFrame.wrappedValue != frame {
            coordinator.tabBarFrame.wrappedValue = frame
        }
        // SwiftUI already gives each tab a listener-facing name through `tabItem`.
        // Do not rewrite private UITabBar controls here: the shell has Library,
        // Queue, and Discover, while an old two-tab mapper mislabeled Queue as
        // Discover. XCTest now queries the native tab buttons by their labels.
    }

    private static func findTabBar(from view: UIView) -> UITabBar? {
        var current: UIView? = view
        while let c = current {
            if let tabBar = c as? UITabBar { return tabBar }
            for sub in c.subviews {
                if let tabBar = sub as? UITabBar { return tabBar }
                if let nested = findTabBar(in: sub) { return nested }
            }
            current = c.superview
        }
        // Walk up to window and search.
        if let window = view.window {
            return findTabBar(in: window)
        }
        return nil
    }

    private static func findTabBar(in root: UIView) -> UITabBar? {
        if let tabBar = root as? UITabBar { return tabBar }
        for sub in root.subviews {
            if let found = findTabBar(in: sub) { return found }
        }
        return nil
    }
}
