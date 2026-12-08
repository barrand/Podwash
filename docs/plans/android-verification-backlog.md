# Android verification backlog

Checks that are deferred until a device, a decision, or other work is ready.
The work behind each item can continue first. When an item is verified, move
the evidence to the [benchmark record](../../android/benchmarks/README.md) or
the [port plan](android-native-port.md), then delete the item here.

Unless an item says otherwise, the phone is the OnePlus 9 5G (`LE2117`,
Android 14).

Build work runs without stopping for questions: where a choice was needed,
the assumption is written into the item below or into the session hand-over
notes merged from `docs/plans/backlog-notes/`.

## Needs you

These items can't be done without you: credentials, accounts, physical
actions, or product decisions. Everything else in this file can be run by an
agent once its prerequisite lands.

- [ ] **Charge the phone, then allow the unplugged runs.** The battery was at
  10–12% on December 8. The Doze and unplugged checks below need it above about
  50%.
- [ ] **Firebase project files.** Register the Android app
  (`com.barrandfarm.podwash`) in the existing Firebase project, then provide
  `android/app/google-services.json`. Turn on Play Integrity for App Check.
  The build is meant to work without the file until then.
- [ ] **Signing and Play Console.** Provide an upload keystore, as
  `keystore.properties` or CI secrets (never committed), and create the Play
  Console app and Internal Testing track.
- [ ] **Decisions (assumed defaults in parentheses).**
  - Screen-off gate wording (the screen turns off within 15 s and stays off).
  - Model distribution (download on first use, checksum-verified, because
    bundling the 70.9 MB model leaves little room under the 150 MB app limit).
  - Engine choice (Vosk for now, behind the recognizer interface).
  - Cloud consent source. `:data` settings and `:cloud`'s `CloudConsentStore`
    both store consent and can disagree. The default is to make the UI use only
    `CloudAdDetection` and retire the `:data` flags.
  - Next from the notification, Bluetooth, or Android Auto. It can't skip yet.
    The default is to advance by the app's queue rules rather than Up Next
    order.
- [ ] **Annotated natural-speech clips.** The engine choice needs short
  multi-speaker clips with word boundaries marked by a person, not by a
  recognizer. Either annotate a few minutes or approve a rights-cleared corpus
  that already has word timings.
- [ ] **Listening sign-off.** Listen to the mute, skip, beep, and quack overlays
  through the handset and Bluetooth once playback lands. Automated PCM checks
  cover alignment; only a person can judge how they sound.
- [ ] **Brand and store assets.** Provide or approve the launcher icon,
  adaptive icon, Play screenshots, privacy policy updates, and Data Safety
  answers.
- [ ] **GitHub Actions secrets and the first push.** The keystore and
  `google-services.json` secrets are listed in
  [foundation notes §4](backlog-notes/foundation.md). The new `android.yml`
  and `contracts.yml` workflows have not run on GitHub yet.
- [ ] **iOS contract tests on a Mac.** The Swift tests don't yet read the new
  `contracts/cleaning/*.json` fixtures. Xcode isn't available on this
  Windows machine.
- [ ] **Behavior choices made without you.** Each has a default in place. To
  review them:
  - Episodes are keyed by feed URL plus episode ID everywhere. iOS uses the
    bare ID in most places.
  - Terminally failed Up Next entries never block a handoff.
  - Handoffs are staged, then committed.
  - Interval cache keys include an audio revision. iOS doesn't have this.
  - A transcript stays readable after a model change but is not reused for
    analysis.
  - The RSS parser is more lenient than iOS's: items with no date are kept,
    items with no title are dropped.
  - Unsubscribing keeps History.
  - Seeking into a skip span plays it.
  - The sleep timer has an "End of episode" option.
  - Undo applies a change immediately and reverts it within 5 s.
  - The queue is reordered with buttons rather than drag handles.
  - The full player is a screen, not a bottom sheet.
  - Several new strings have no iOS source.

  Details are in the area notes linked below.

## Area notes

Each workstream keeps its detailed list of decisions, integration steps, and
on-device checks in one of these files:

- [Analysis](backlog-notes/analysis.md): worker API for the app, artifact
  identity, decoder experiments.
- [Integration](backlog-notes/integration.md): how `:app` wires the modules,
  known gaps, and 8 on-device checks.
- [Cloud](backlog-notes/cloud.md): Firebase, Anonymous Auth, App Check,
  staging test, and wiring `:cloud` into `:app`, which isn't done yet.
- [Core cleaning](backlog-notes/core-cleaning.md): word matching, intervals,
  cache keys, transcript.
- [Core queue](backlog-notes/core-queue.md): queue, Smart Autoplay,
  preparation, history, session restore.
- [Data layer](backlog-notes/data-layer.md): Room, DataStore, RSS, iTunes,
  downloads. Includes 7 on-device checks.
- [Playback](backlog-notes/playback.md): Media3 service, mute, skip, overlay,
  Android Auto. Includes 12 on-device checks.
- [UI](backlog-notes/ui.md): brand assets, copy, design sign-off, TalkBack,
  and large-font checks.
- [Foundation](backlog-notes/foundation.md): keystore, Play Console, Firebase,
  CI secrets, and deferred Gradle work.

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
- [ ] **Decoder instrumentation test.** Run `:analysis:connectedDebugAndroidTest`
  for `PodcastPcmDecoderTest`, which generates its own AAC fixture and has never
  run on a device. The timed MP3 path itself is verified: see
  [production worker on compressed audio](../../android/benchmarks/README.md#production-worker-on-compressed-audio),
  407 s for 55 minutes with decoding overlapped.
- [ ] **Decoder speed on AAC and other phones.** MP3 frame packing took the
  decode from 451 s to 67 s on the OnePlus 9, with identical PCM. Check that
  an M4A/AAC episode, which isn't packed, isn't IPC-bound in the same way. Also
  check that packing gives identical PCM on a second device (an emulator
  counts), because a codec that decodes only the first frame of a buffer would
  silently drop audio. Time the resampler on a release or `profileable` build.
- [ ] **Encoder priming trim on device.** `last-run.json` should show a
  non-zero `trimmed_priming_frames` for an MP3 and an M4A episode. The
  mute-alignment check in [playback notes](backlog-notes/playback.md) then
  confirms that spans no longer land late.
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
- [x] **Process kill during recognition** passed on December 8. `kill -9` at
  256 s resumed from a checkpoint at 61.5 MB and committed one `gen-1` with
  7,589 words, against 7,593 uninterrupted. Still to try: `am kill`. Also
  unexplained: the completing attempt was number 2, and attempt 1 left no
  diagnostics, so WorkManager probably counted the reschedule after the kill
  as an attempt. Five attempts are allowed, so each kill uses up two of them.
- [x] **User cancellation during decode** passed on December 8: cancelling at
  120 s left no `partial/` and no `gen-N/`. Still to check: the notification
  goes away, and an earlier committed result stays readable after a cancelled
  re-analysis.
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
