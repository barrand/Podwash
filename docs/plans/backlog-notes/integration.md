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
- **Cloud ad detection.** One `CloudAdDetection` per process (`di/AppModule`), created
  first in `Application.onCreate`. `AppGraph` reaches it through the `CloudAds` port: consent
  from Settings and the first-use disclosure, upload after local analysis, `CheckingAds` /
  `AdCheckDelayed` / cloud `NeedsAttention`, and ad intervals merged into playback. See
  `cloud.md` §5.
- **Advancing.** `PlaybackCoordinator` owns handoffs and the service plans ahead.
  `PlaybackDependencies.queue` is `CoordinatorPlaybackQueue`: the service asks it for the
  next episode (`PlaybackCoordinator.peekNext`, the same order as `QueueAdvancer`: first
  ready Up Next entry, then the first ready Smart Autoplay pick, nothing committed) and
  keeps the player's playlist as `[current, planned next]`, with the next episode's censor
  spans loaded before it is added. A natural end or Next from the notification, Bluetooth,
  Auto or the app then moves gaplessly onto it, and the service reports the move
  (`onServiceAdvanced`), which commits it with `onPlaybackEnded` / `onSkipToNext` +
  `accept` (falling back to `startImmediately` when the rules changed their pick in
  between). The plan is refreshed when Up Next, readiness, settings, shows or the session
  change. When nothing is ready (the next is still preparing, or there is none) nothing is
  planned: the episode ends (`PlaybackState.ended`) and the old path runs: Wait pauses
  until preparation changes, Stop clears. A session that ended while awaiting the next
  episode resumes on launch without re-dating History and without autoplay. An End of
  Episode sleep timer drops the plan, so it stops without advancing.
- **Notification tap.** The session activity is `MainActivity.openPlayerIntent`
  (action `OPEN_PLAYER`, single top); `MainActivity` navigates to the player route on
  launch or `onNewIntent`.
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

Closed: Next from the notification, Bluetooth or Auto, gapless transitions between
episodes, and the notification tap opening the player (see Advancing and Notification tap
above). Still open:

- **Next while the next episode is preparing** does nothing from the notification,
  Bluetooth or Auto (the Next button is greyed out), because nothing ready is planned; the
  app's own Next still pauses and waits as before. Only ready episodes are planned so audio
  never plays uncensored.
- **Resuming a part-played next episode** is not gapless: the planned item starts at 0 and
  the service seeks to the saved position on the transition, so up to the audio buffer
  (~0.5 s) of the episode's opening can be heard first.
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

### First on-device run (December 8, OnePlus 9, debug build of `d190c5c3`)

Ran with the real NPR *Up First* feed over Wi-Fi, on USB power.

- **Passed.**
  - Launch shows the empty Library.
  - Discover loads popular shows (in about 15 s).
  - Subscribing downloads and cleans the newest episode automatically: 13
    minutes of MP3 in 62 s, with a 6 s decode and 2,499 words.
  - The custom word "trump" re-prepared the downloaded episode in 144 ms
    (intervals only) and produced 6 mute spans.
  - Playback starts, and Bluetooth (AVRCP) receives the metadata.
  - The mini and full players draw the 6 spans on the timeline.
  - Force-stop and relaunch restores the episode paused at 0:24.
  - Play Next downloads and cleans the episode (57 s, 11 spans), and it
    shows "Ready to play offline" in Up Next.
  - Seeking to the last 4 s and letting the episode end hands off to the Up
    Next episode, and the finished one appears in History (Today) marked
    Played.
- **Not checked.**
  - The notification permission prompt: it was already granted on this
    phone.
  - Wi-Fi-only automatic downloads.
  - The benchmark entry point.
  - An M4A episode.
  - Whether the mute is audible: the phone volume was at zero. That is part
    of the listening sign-off.
- **Bugs found.**
  1. (Fixed.) The full player doesn't fit a 1080×2400 screen. The play button is cut
     off at the bottom, and every control below it (speed, skip, transcript)
     is unreachable, because the screen doesn't scroll.
     *Fix:* the column already scrolled, so the likely cause was that the swipe
     never reached it; the artwork now sizes itself to what is left after the
     controls (`artworkSize` in `PlayerScreen.kt`: up to 320dp, smaller at large
     fonts, hidden below 96dp) and the speed/sleep/next row wraps. The column
     still scrolls. `PlayerFitsPhoneTest` (411×914dp, and a 411×780dp box for the
     system bars and app bar) asserts every control is on screen with no
     scrolling at 1.0× and reachable at 2.0×; `PlayerFitsShortWindowTest`
     (480dp tall) scrolls each one into view.
  2. (Fixed.) Show and episode artwork never loads; a placeholder icon shows
     everywhere, including the mini player and Now Playing.
     *Cause:* no image loader was in the build, and every screen drew a fixed
     placeholder icon; the URLs were already stored (iTunes 600px artwork on
     subscribe, then the feed's `itunes:image`) and mapped to the UI models. The
     INTERNET permission was there. *Fix:* Coil 3 (`coil-compose` +
     `coil-network-okhttp`), an `Artwork` component that draws the placeholder
     under the image, used in the Library rows, Discover, the show header, the
     mini player and Now Playing. `PodWashApplication` supplies the loader:
     100 MB disk cache in `cache/artwork`. The notification and Media3 metadata
     already carried `artworkUri` (episode image, else the show's) and Media3
     loads http(s) artwork itself, so they are unchanged. Cleartext `http://`
     artwork still fails (the network config allows only `127.0.0.1`), so those
     shows keep the placeholder.
  3. (Fixed.) On the episode row, the Play button doesn't switch to Pause while that
     episode is playing.
     *Fix:* `EpisodeRowCallbacks.playingEpisode` (the playing key, derived so
     position ticks don't recompose rows) turns the row's Play into Pause
     (`PrimaryAction.Pause`, which pauses only if playing).
  4. (Fixed.) Dragging the mini player's position bar doesn't seek. It may be
     display-only by design, in which case it shouldn't look draggable.
     *Fix:* iOS seeks from the mini bar (`MiniPlayerSeekBar`, interactive once
     ready), so Android does too. `SuperSeekBar` had separate tap and drag
     detectors keyed on the duration, so a recomposition mid-drag could restart
     them; it now uses one gesture keyed on `Unit` with updated state: the
     playhead follows the finger from touch-down across the whole 48dp-tall
     box, and the seek lands on release.
  5. (Fixed.) In Settings, the Custom word field is hidden behind the keyboard and
     isn't scrolled into view. With keyboard autocorrect, a previously typed
     word was added as part of the phrase "memphis trump".
     *Fix:* the Settings list takes `imePadding()` (edge-to-edge, so
     `adjustResize` doesn't shrink the window), and focusing the field brings
     the field and Add button into view once the keyboard has settled.
     `NoSuggestionsTextInput` rewrites the field's `EditorInfo` with
     `TYPE_TEXT_FLAG_NO_SUGGESTIONS`, no auto-correct or auto-complete, and
     `IME_FLAG_NO_PERSONALIZED_LEARNING` (`KeyboardOptions` can only drop
     auto-correct, which Gboard ignored).
  6. (Fixed.) Each custom-word edit commits a new analysis generation (`gen-4` after
     three edits). That's harmless, but it is several rewrites in a row.
     *Fix:* `PreparationCoordinator` re-prepares 2 s
     (`WORD_LIST_DEBOUNCE_MS`) after the last word-list edit, and not at all
     if the list ends where it started.
  7. (Fixed.) `last-run.json` reported `decode_streamed: true` for an intervals-only
     re-preparation that decoded nothing.
  8. `trimmed_priming_frames` is 0 for NPR's MP3s. Either the files declare
     no encoder delay or the extractor doesn't report it. The mute-alignment
     listening check still applies.
  9. (Fixed.) An empty `decoded/` folder was left in each job directory after commit.

- **Re-check on the phone** (after the fixes for bugs 1–6, on a build with the cloud,
  Android Auto and housekeeping merges):
  1. Open Now Playing at the default font: artwork, the play button, speed, sleep timer,
     Next and View transcript are all on screen without scrolling, with the ad and mute
     bands on the bar. Set Display size and Font size to the largest: everything is
     reachable by scrolling.
  2. Artwork shows in Library, Discover, the show page, the mini player, Now Playing, the
     media notification and the Bluetooth/lock-screen metadata. Relaunch in airplane mode:
     artwork seen before still shows (disk cache).
  3. Play an episode from its row: the row's button becomes Pause; tap it to pause, and it
     goes back to Play.
  4. Drag the mini player's bar: the playhead follows the finger and playback jumps there on
     release. A tap seeks too.
  5. Settings → Custom word: tapping the field scrolls it and Add above the keyboard; the
     keyboard shows no suggestion strip; typing two words in a row adds each on its own.
  6. Add three words quickly: `last-run.json` shows one new generation about 2 s after the
     last edit, not three.

Original checklist:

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

15. Two ready episodes in Up Next: let the first end. The second starts with no gap, its
    censoring is in force from its first word, the first is in History, and Up Next drops
    the second.
10. Press Next on the notification, a Bluetooth headset and in Auto: each moves to the
    same episode the app's Next would pick; the outgoing episode keeps its position and
    stays unplayed.
11. Reorder Up Next while playing, then let the episode end: the new first ready entry
    plays (the plan follows the reorder within about a second).
12. Tap the playback notification with the app in the background, and after it was
    swiped away: the Now Playing screen opens.

## Assumptions made (no one to ask)

- Next from the notification, Bluetooth and Auto follows the app's queue rules (Up Next,
  then Smart Autoplay), not plain Up Next order. `UpNextOrderQueue` (Up Next order) is
  only the default before the app provides its rules.
- Previous restarts the current episode; the service drops episodes the player already
  left, so it never goes back to one.
