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
- **Rows** have no cleaning summary (`cleaningSummary = null`).
- **Subscribing** from Discover passes no iTunes `collectionId`.
- **Mark Played** does not delete the audio after the undo window.
- **Unsubscribe** does not delete the show's analysis files.
- **Automatic downloads** that leave the "keep two ready" window are not cancelled.
- **Activity dismissals** are kept in memory only.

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
  1. The full player doesn't fit a 1080×2400 screen. The play button is cut
     off at the bottom, and every control below it (speed, skip, transcript)
     is unreachable, because the screen doesn't scroll.
  2. Show and episode artwork never loads; a placeholder icon shows
     everywhere, including the mini player and Now Playing.
  3. On the episode row, the Play button doesn't switch to Pause while that
     episode is playing.
  4. Dragging the mini player's position bar doesn't seek. It may be
     display-only by design, in which case it shouldn't look draggable.
  5. In Settings, the Custom word field is hidden behind the keyboard and
     isn't scrolled into view. With keyboard autocorrect, a previously typed
     word was added as part of the phrase "memphis trump".
  6. Each custom-word edit commits a new analysis generation (`gen-4` after
     three edits). That's harmless, but it is several rewrites in a row.
  7. (Fixed.) `last-run.json` reported `decode_streamed: true` for an intervals-only
     re-preparation that decoded nothing.
  8. `trimmed_priming_frames` is 0 for NPR's MP3s. Either the files declare
     no encoder delay or the extractor doesn't report it. The mute-alignment
     listening check still applies.
  9. (Fixed.) An empty `decoded/` folder was left in each job directory after commit.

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

## Needs you

- Whether Next from the notification should advance through the app's queue rules
  (recommended) or play Up Next in order.
