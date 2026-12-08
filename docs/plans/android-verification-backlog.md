# Android verification backlog

Checks that are deferred until a device, a decision, or other work is ready.
The work behind each item can continue first. When an item is verified, move
the evidence to the [benchmark record](../../android/benchmarks/README.md) or
the [port plan](android-native-port.md), then delete the item here.

Unless an item says otherwise, the phone is the OnePlus 9 5G (`LE2117`,
Android 14).

## Needs the phone

- [ ] **Vosk long run, simulated unplugged.** With the battery above about 50%,
  run `adb shell dumpsys battery unplug` and repeat one screen-off cold run.
  Run `dumpsys battery reset` afterward. The December 8 runs were on USB power,
  so Android never entered Doze (`device_idle` stayed false), and the OEM's
  on-battery power management was not exercised. Record whether `device_idle`
  becomes true and whether the elapsed time changes.
- [ ] **Interval persistence on a real list.** The *A Doll's House* fixture
  contains no default-profile words, so every run saved 0 intervals. Rerun with
  a word list that matches the fixture, for example common words, or with a
  fixture that contains profanity. Check the interval count and how long saving
  takes.
- [ ] **Second engine on the long fixture, as an app service.** On
  December 8, one whisper.cpp `tiny.en-q5_1` run took 9.7 minutes as an `adb`
  shell process. If a Whisper or Sherpa configuration passes the short-clip
  drift gate, run three cold runs inside the app's foreground service, with
  intervals, as Vosk did.
- [ ] **Compressed audio in the timed path.** The timed window starts at a
  16 kHz WAV. Production opens MP3 or AAC. On-device MP3 decoding and
  resampling took 6.6 minutes during fixture preparation, using the unoptimized
  debug resampler. Measure the production decoder as part of the timed window.
  The production path is on branch `claude/focused-grothendieck-216fbb`
  (`3f2e733`): `decode/PodcastPcmDecoder` (app) feeding
  `core.audio.StreamingResampler` (Kaiser sinc, flat to 7 kHz, at least 70 dB
  down from 9 kHz; about 1,600x realtime for 44.1 kHz stereo on the desktop
  JVM, so roughly 2 s per hour).
  1. Run `:app:connectedDebugAndroidTest` with
     `-Pandroid.testInstrumentationRunnerArguments.class=com.barrandfarm.podwash.decode.PodcastPcmDecoderTest`.
     It generates its own AAC fixture and has never run on a device.
  2. Time a 60-minute MP3 (44.1 kHz stereo, the usual podcast format) through
     `PodcastPcmDecoder` on the phone, screen off. Record `totalNanos` and
     `resampleNanos` separately. Then fold the decode into the ASR timed window
     and compare it with the 15-minute budget.
- [ ] **Notification permission.** `pm grant ... POST_NOTIFICATIONS` was
  refused on this OnePlus. The foreground service ran, but its notification was
  hidden. Verify that the production worker's notification and its permission
  prompt appear.
- [ ] **Cancellation, retry, low storage, and process recreation** during a
  long analysis. These are Phase 1 pass criteria. Verify that no artifact is
  corrupted. The `android/analysis` worker (`EpisodeAnalysisWorker`) and its
  JVM tests cover the logic; the items below are the on-device half. Each
  needs a small debug entry point that calls `EpisodeAnalysisWorker.enqueue`
  with the pinned 60-minute WAV, which does not exist yet. Artifacts are under
  `files/analysis/<sha256(episodeId)[:32]>/`; a committed episode has
  `commit.json` and one `gen-N/` directory.
- [ ] **Analysis worker under Doze.** Unplugged (`dumpsys battery unplug`),
  screen off, then `dumpsys deviceidle force-idle` a minute into the decode.
  The worker should finish, and the run should take about as long as the
  benchmark service (about 6.4 minutes). Check that `device_idle` became true,
  that the partial wake lock `PodWash:episode-analysis` was held
  (`dumpsys power`), and that the foreground notification was shown.
- [ ] **Process kill during decode.** At about 50% (`progress_percent` in
  `dumpsys jobscheduler` or the notification), run `am kill` and, separately,
  `kill -9` on the app process. WorkManager should reschedule the work. The
  next run should resume from `partial/checkpoint.json` rather than offset 0,
  and its total time should be about one interrupted run's remainder. The
  committed transcript should match an uninterrupted run's word count.
- [ ] **User cancellation during decode.** Call `EpisodeAnalysisWorker.cancel`
  at about 50%. The notification should go away, and the episode directory
  should hold no `partial/` and no new `gen-N/`. Repeat with an earlier
  committed result and check that it is still readable.
- [ ] **Low storage during analysis.** Fill the data partition until free
  space is below 64 MB before a run, and separately just below the commit
  headroom (8 MB plus the artifacts) while it decodes. Both should end with
  `failure = low_storage`, keep any earlier `commit.json` and its generation
  intact, and, in the second case, keep the finished checkpoint so the next
  run commits without decoding again. Also check that the storage-not-low
  constraint holds the work back while Android reports low storage.
- [ ] **Foreground time limit.** On an Android 15+ device or emulator, check
  what happens when `dataSync` time runs out mid-decode (6 hours in 24 hours).
  WorkManager should stop the worker without cancelling it, the checkpoint
  should be kept, and the retry should resume. `setForeground` failing with
  `ForegroundServiceStartNotAllowedException` should return `retry`.
- [ ] **Merged ad-spans client.** After `claude/intelligent-rosalind-d9221b`
  (`4d621e1`) is merged, run `:core:test` on `main`. Later, exercise the client
  against the staging backend.

## Needs another device or tool

- [ ] **Android 17 background playback and analysis.** Use an emulator or
  device. Do not attach it while a OnePlus benchmark is running, because the
  benchmark script calls `adb` without `-s`.
- [ ] **Fades and skip landing** (Phase 1).
- [ ] **Android Auto through the Desktop Head Unit** (Phase 1).

## Needs a decision

- [ ] **Screen-off gate wording.** Proposed: the screen turns off within 15 s
  of the start and stays off until the transcript and intervals are saved. On
  December 8, all three Vosk runs had the screen on for the first 5 of about
  380 samples, and it never woke after that. They pass this wording but not a
  strict "screen off for the whole window" reading.
- [ ] **ASR engine choice.** Deferred until the long-run results and
  representative speech results are both in. Expand the annotated short clips
  to include natural, multi-speaker speech first.
- [ ] **Foreground service type for analysis.** The worker uses `dataSync`,
  as the benchmark did. On API 35+, `mediaProcessing` describes transcription
  better and has its own 6-hour budget. Decide whether to declare both types
  and choose at runtime. Android 16+ also counts long-running workers against
  the job quota, so recheck WorkManager's long-running guidance at that point.
- [ ] **Model distribution.** The Vosk small English model is 70.9 MB
  unpacked. Decide whether to bundle it or download it on first use, under the
  plan's 100 MB compressed and 150 MB base-app limits.
