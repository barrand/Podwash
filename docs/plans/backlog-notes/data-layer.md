# Android data layer: open items and on-device checks

The `:data` module (`android/data`) has JVM tests for everything below
(`android\gradlew.bat -p android :data:testDebugUnitTest`). These items still
need the app, a device, or a decision.

## Needs the app session

- Register `PodWashData.workerFactory` with WorkManager: implement
  `Configuration.Provider` in the `Application` and remove the default
  `WorkManagerInitializer` in the manifest. `:analysis` workers need the same
  factory (use a `DelegatingWorkerFactory` holding both). Without it, the
  download and refresh workers cannot be created.
- Call `FeedRefreshWorker.schedulePeriodic(workManager)` and
  `downloads.reconcile()` on launch.
- Provide `PodWashData.downloadForegroundInfo` (a notification channel, plus
  `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_DATA_SYNC` in the app manifest)
  so downloads over 10 minutes are not stopped.
- Build the :core rules on `PodWashData.listening` (a `core.repository.ListeningStores`
  backed by Room and DataStore).
- Set `PodWashData.newEpisodesHandler` to the "keep two episodes ready" rule
  from `:core` (`PreparationPlanner`). It should call `downloads.enqueue(key,
  automatic = true, requireUnmeteredForAutomatic = settings.autoDownloadRequiresWifi)`.

## On-device checks

1. Subscribe to three real feeds, including one whose guids contain `/` and
   `:`. Check that the episode lists appear, and that the downloaded file name
   for the `/` feed is `ep-<sha256>.<ext>`.
2. Start a download of an episode over 100 MB. Turn on airplane mode at about
   40%, then turn it off. The download must resume from the partial file:
   check the server or a proxy for `Range: bytes=N-`. The final SHA-256 must
   match a desktop download of the same file.
3. Mark an automatic download, put the phone on cellular only, and confirm it
   waits until Wi-Fi is back. Do the same with an explicit download and
   confirm it runs on cellular.
4. Force-stop the app during a download, reopen it, and confirm the download
   continues (`reconcile` plus WorkManager).
5. Leave the phone idle for more than an hour with the app in the background,
   then use `adb shell dumpsys jobscheduler` to confirm the periodic feed
   refresh ran, and check that new episodes appeared.
6. Fill the storage to under 50 MB free plus the episode size, and confirm the
   download fails with `insufficient_storage` and leaves no `.part` file.
7. Delete a download and confirm the episode keeps its position and played
   state.

## Decisions taken without the user

- Episode identity is `core.model.EpisodeKey` (feed URL plus the iOS episode id:
  guid, else link, else `title|epochSeconds`). Two shows may reuse a guid. iOS
  instead refuses such a refresh.
- Listener tables (state, queue, history, session, downloads, analysis) have no
  foreign key to episodes, because the :core ports store exactly what they are
  given. `FeedRepository.unsubscribe` deletes the show's state, queue entries,
  analysis records and download files, and keeps History.
  `core.PodcastRepository.removePodcast` removes only the show and its catalog.
- The parser is more lenient than iOS: an item with no parseable date is kept
  with a null date (sorted last), an item with no title is dropped, and
  duplicate guids keep the first item. iOS rejects the whole feed in these cases.
- iTunes uses OkHttp and kotlinx.serialization without Retrofit (four GET
  endpoints), matching the `:core` ad-spans client. Top charts come from Apple's
  marketing RSS endpoint plus an iTunes lookup. That endpoint is not used on iOS;
  its JSON fixture in the tests is synthetic.
- Schema v2 (`Migrations.MIGRATION_1_2`) adds `downloads.automatic` (who owns a transfer:
  only automatic ones are cancelled when they leave the readiness window; a listener
  enqueue or Retry takes one over) and `activity_dismissals` (Activity failures the
  listener dismissed, with the diagnostic code). `MigrationsTest` builds the v1 database
  from `schemas/.../1.json` and lets Room migrate and validate it; Room's
  `MigrationTestHelper` rejects the database path under Robolectric on Windows.
- Settings use their own DataStore keys. No migration from iOS is needed, since
  there is no sync.
