# App integration notes

How `:app` puts `:data`, `:playback` and `:analysis` together, the decisions made along
the way, and what still needs a device or a decision from you.

## How it fits together

- **Hilt.** `PodWashApplication` is `@HiltAndroidApp`. `di/AppModule.kt` builds one
  `PodWashData`, one `PlaybackController` and one `AppGraph`; `MainActivity` is
  `@AndroidEntryPoint` and injects `UiSources`. `FakePodWash` stays for previews and
  UI tests.
- **AppGraph** (`app/AppGraph.kt`) is plain Kotlin over small ports (`AnalysisGateway`,
  `PlaybackPort`, `FeedOps`, `Catalog`, `NetworkMonitor`), so JVM tests build it with fakes.
  Production adapters are in `app/Production.kt`.
- **WorkManager.** The default initializer is removed in the manifest. The Application is
  the `Configuration.Provider`, with a `DelegatingWorkerFactory` holding
  `PodWashData.workerFactory` and WorkManager's reflective fallback for `:analysis`'s worker. On launch (main
  process only; the ASR benchmark runs in `:asrbench`) the app creates the `downloads`
  notification channel, sets `downloadForegroundInfo` and `newEpisodesHandler`, schedules
  the periodic feed refresh, calls `downloads.reconcile()`, restores the session paused,
  and starts the preparation and playback observers.
- **Playback.** The Application is the `PlaybackDependencies.Provider`: the library is
  Up Next plus the episode tables (local file when downloaded, otherwise the enclosure),
  censor spans are the committed analysis intervals run through
  `IntervalBuilder.applyActions` with the current settings, positions are `EpisodeState`,
  and the overlay setting comes from settings.
- **Episode IDs.** A playback media ID is `EpisodeIds.encode(key)`: feed URL, newline,
  episode ID. That is the same string as `EpisodeAnalysis.analysisId`.
- **Preparation.** `PreparationCoordinator` runs `PreparationPlanner` whenever Up Next,
  states, episodes, the session or settings change. Automatic downloads use
  `downloads.enqueue(automatic = true, requireUnmeteredForAutomatic = !cellular setting)`.
  When a download finishes it enqueues analysis with `activeNormalizedTargetSet()` and the
  episode title, and mirrors `AnalysisStatus` into `PreparationState` (progress comes from
  WorkInfo). A word-list change re-analyzes downloaded episodes (only the intervals are
  rebuilt). Removing a download deletes its analysis and suppresses automatic re-download.
- **Advancing.** `PlaybackCoordinator` owns handoffs. The player holds one episode at a
  time. A natural end (`PlaybackState.ended`, added for this) goes through
  `QueueAdvancer.onPlaybackEnded`; Play loads the next episode, Wait pauses, Stop clears.
  A session that ended while awaiting the next episode resumes on launch without
  re-dating History and without autoplay. An End of Episode sleep timer stops without
  advancing.
- **Fixture launches** (debug only). `fixtures/FixtureEnvironmentModule.kt` in
  `src/debug` contributes an `AppEnvironmentOverride` (database name, files root, fixed
  clock) when `files/fixture-launch.properties` exists. Release never compiles it, and
  `verifyNoTestFixturesInRelease` still passes.

## Tests

- `app/src/test/.../app/`: adapter and coordinator tests over in-memory repositories,
  `AppGraphHiltTest` (Robolectric + `HiltAndroidRule`: graph, worker factory, playback
  dependencies, fixture override), `PodWashApplicationTest` (the real Application's
  launch work), and `EndToEndTest`: the iOS fixture feed and a WAV on MockWebServer,
  subscribe, download through WorkManager, analysis by `AnalysisJob` with a scripted
  recognizer, and a MUTE span reaching a player through `PlaybackDependencies`.
- Robolectric's default application is now `android.app.Application`
  (`app/src/test/resources/robolectric.properties`); tests that need the real one say so
  with `@Config(application = ...)`.

## For the analysis session

- `EpisodeAnalysisWorker` hardcodes the Vosk engine, so an end-to-end test cannot give it
  a fake recognizer. The e2e test runs `AnalysisJob` directly behind the app's
  `AnalysisGateway`. An injectable engine factory (for example a `WorkerFactory`
  parameter) would let the test cover the worker too.

## Known gaps

- **Next from the notification, Bluetooth or Auto** cannot skip: the player holds one item
  and the app drives handoffs, so there is no next media item. Gapless playback between
  episodes is lost for the same reason. Either the service asks the app for the next
  episode, or the app hands it a planned item.
- **Tapping the notification** opens MainActivity but not the player screen.
- **Analysis files** are not namespaced per fixture run (downloads, the database and
  settings are).

## Library and storage housekeeping

Closed after the integration pass (iOS behavior unless noted):

- **Mark Played** keeps the audio through the Undo window, then deletes the download and its
  analysis files (`StoresEpisodeActions` → `PreparationCoordinator.discardPlayed`). As on iOS
  (`commitQueueMutation`) nothing is deleted if Undo ran, the episode is no longer played, it is
  the current or replaying episode, or it has an explicit preparation request. The adapter
  waits the shell's snackbar time plus one second, so a late Undo still finds the audio. No
  automatic suppression is set: a played episode is not an automatic pick anyway.
  *Difference:* if the process dies inside the window the audio stays (iOS behaves the same).
- **Unsubscribe** cancels analysis work and deletes the analysis files of every episode of the
  show (catalog and listener state), then `FeedRepository.unsubscribe` deletes the downloads,
  state, queue entries and analysis records. History is kept. Analysis goes first so a late
  status cannot recreate state rows for the removed show.
- **Automatic downloads** still in flight when their episode leaves the "keep two ready"
  window (or Keep Episodes Ready is turned off) are cancelled and their partial files removed.
  Never cancelled: downloads the listener started, explicit requests, the current episode,
  and finished downloads. Ownership is the new `downloads.automatic` column. A listener
  Download/Prepare of an episode the window is already fetching takes the transfer over (no
  longer automatic, no Wi-Fi wait; WorkManager re-enqueues and the worker resumes from the
  partial file). A Retry also makes the download the listener's. Downloads that existed
  before the schema change count as the listener's.
- **Activity dismissals** persist in Room (`activity_dismissals`, schema v2, `Migrations.MIGRATION_1_2`,
  `MigrationsTest`). *Difference from the in-memory version:* a dismissal hides one failure
  (its diagnostic code). When the episode recovers or fails differently it is forgotten, so a
  later failure shows again. Retry clears it too.
- **Rows** show the cleaning summary (ADR-025) for Ready episodes: committed intervals from
  `EpisodeAnalysis.readResult` through `:core`'s `CleaningSummaryModel`. `CleaningSummaries`
  reads each result once (off the main thread) when the episode becomes Ready and caches it in
  memory; leaving Ready (re-analysis, removed download, unsubscribe) evicts it. The cache is
  per process, so the first list after launch reads one file per prepared episode.
- **Discover** rows carry the iTunes `collectionId`, and subscribing passes it (with the
  directory's title, artwork and author) to `FeedRepository.subscribe`, as iOS does. A show
  without one (none today) subscribes from the feed alone.

## Check on a device

None of this has run on a phone (the phone was busy with benchmarks).

1. First launch on API 33+ asks for notifications; refusing still lets downloads run.
2. Subscribe from Discover, download an episode: the Downloads notification shows
   progress, then the row goes Preparing → Ready.
3. Play it: a configured word is muted at the right time; Play Original has no muting.
4. Let an episode end with two in Up Next: the next one starts (Smart Autoplay) and the
   first is in History.
5. Kill the app mid-episode and relaunch: the mini player shows the episode paused at the
   saved position; play resumes there.
6. With "Keep episodes ready" on and cellular downloads off, the next two Up Next
   episodes download only on Wi-Fi.
7. Change the word list: downloaded episodes re-prepare without re-downloading.
8. The ASR benchmark (`:asrbench`) still runs and does not schedule feed refresh.
9. Mark a downloaded, prepared episode as played: it stays downloaded for about 6 seconds,
   then the row shows Not Downloaded and the file is gone from `files/downloads`. Repeat and
   tap Undo: the audio stays.
10. Unsubscribe from a show with a prepared episode: its files under `files/downloads` and
    its analysis directory are gone, and History still lists its episodes.
11. With Keep Episodes Ready on and Wi-Fi off, let two automatic downloads wait, then queue
    two other episodes: the waiting downloads disappear from Activity and leave no `.part`
    file. Tap Download on an episode the window is fetching, then push it out of the window:
    it keeps downloading (and now runs on cellular).
12. Dismiss a failure in Activity, force-stop and reopen: it stays dismissed.
13. A prepared episode's row shows "N profanity · N ads · X min ads"; change the word list and
    the summary disappears while it re-prepares, then returns.
14. Upgrade over a build with database v1 holding a download in progress: the app opens and
    the download continues (migration 1→2).

## Needs you

- Whether Next from the notification should advance through the app's queue rules
  (recommended) or play Up Next in order.
