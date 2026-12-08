# Analysis notes

On-device recognition (`android/analysis`): decode, recognize, build intervals,
commit. Measurements are in the
[benchmark record](../../../android/benchmarks/README.md#production-worker-on-compressed-audio).

## How the app uses it

`EpisodeAnalysis` is the entry point, keyed by `EpisodeKey`:

- `enqueue(context, key, audio, words)` writes `words.json` and enqueues unique
  work. Call it off the main thread. Re-enqueueing a queued episode keeps the
  queued run, which picks up the new word list.
- `observe(context, key)` gives a `Flow<AnalysisStatus>`: None, Queued,
  Running(percent), Completed, Failed(reason), or Cancelled. `:data`'s
  `AnalysisJobRepository` can mirror it for durable bookkeeping.
- `playbackIntervals(context, key, profanityAction, unrelatedEnabled,
  unrelatedAction)` returns committed intervals with the current actions
  applied. Changing an action never needs re-analysis.
- `delete(context, key)` cancels the work and removes all of the episode's
  analysis files. Call it when the download is deleted.

### Speech model (download on first use)

The Vosk model is not bundled. `SpeechModelDelivery`
(`analysis/model/SpeechModelDelivery.kt`) installs it:

- `SpeechModelDelivery.observe(context)` gives a `Flow<ModelInstallState>`:
  NotInstalled, Downloading(bytes, total), Verifying, Installed, or
  Failed(reason, message, requiredBytes). The UI shows this wherever it shows
  analysis status, for example "Downloading speech model, 12 of 40 MB".
- `SpeechModelDelivery.ensureInstalled(context)` enqueues the download (unique
  work `speech-model-install`, KEEP). The analysis worker already calls it
  when the model is missing and then returns retry, so episodes queued before
  the model arrives wait instead of failing. The UI can call it earlier, for
  example when the first episode is downloaded or from onboarding, so the
  model is ready before the first analysis. Safe to call repeatedly.
- Failed(InsufficientStorage) carries `requiredBytes`; show "Free up N MB"
  and call `ensureInstalled` again after the user has. Failed(CorruptArchive)
  should not happen with the pinned checksum; show a generic error with retry.
- `SpeechModelDelivery.downloadUrl` selects a mirror. Set it in
  `Application.onCreate`, before any work runs.

## Decisions made without you

- **Artifact identity.** The commit marker records the recognizer model
  (`vosk:<model dir>`) and the normalized word-list fingerprint. A transcript
  is reused only for the same audio and model, and a matching word list
  returns the committed result without writing. Format 2 replaced format 1;
  nothing had shipped, so format 1 results are simply re-analyzed.
- **Analysis ID** is the feed URL and episode ID joined by a newline. Files
  live under `files/analysis/<sha256(id)[:32]>/`.
- **Encoder priming** declared by the container is dropped, as ExoPlayer drops
  it.
- **MP3 frame packing** (`mp3FramesPerInput`) stays off until the decode
  benchmark shows identical PCM checksums.
- **Speech model download: any network, not only Wi-Fi.** The zip is about
  40 MB, and nothing can be cleaned until it is installed, so waiting for
  Wi-Fi would stall the core feature for users on mobile data. To change it,
  use `NetworkType.UNMETERED` in `SpeechModelDelivery.ensureInstalled`, or add
  a setting.
- **Model URL.** Today it is Alpha Cephei's official URL
  (`SpeechModels.OFFICIAL_URL`). It is assumed the app will host its own
  mirror later. `SpeechModelDelivery.downloadUrl` overrides the URL; the pinned
  SHA-256 applies to any host. No mirror URL is set yet: none exists.
- **Pinned checksum** in `SpeechModels.VoskSmallEnUs`, computed from a
  download of the official zip on 2026-12-08, with the exact zip and unpacked
  sizes. URL, checksum and sizes change together, there only.
- **Where it lives.** The model unpacks to `filesDir/vosk-model-small-en-us-0.15`,
  the path the benchmarks used, so the recognizer's model ID and committed
  transcripts are unchanged. The partial zip lives under
  `noBackupFilesDir/model-downloads/`. A model directory without the
  `.podwash-model.json` stamp (pushed with adb) counts as installed. One whose
  stamp names another checksum is replaced.
- **Free space.** The download refuses to start unless the remaining download,
  the unpacked model, and 50 MB of headroom fit: about 162 MB on a fresh
  install (41.2 MB zip, 70.9 MB unpacked). The zip is deleted once installed.
- **Retries.** Network and storage errors retry with exponential backoff, from
  30 s, and resume with HTTP Range and If-Range. A checksum mismatch deletes
  the download and retries up to 3 attempts. A corrupt archive or too little
  space fails; the next `ensureInstalled` starts over.
- **Download worker is not foreground.** It runs within WorkManager's
  10-minute window and resumes if stopped, so it shows no notification.
- **Analysis waiting for the model** returns `Result.retry()`, so it waits on
  the analysis worker's backoff, which starts at 30 s and grows. An episode
  can start up to a few minutes after the model lands. The waits count
  toward `runAttemptCount`, so the retry budget for later recognition
  failures is smaller. A model that never installs keeps the episode Queued,
  retrying at most every 5 hours.

## Needs the phone

- First-use model download on the device: with the model directory removed
  (after the benchmarks finish), enqueue an episode. Check that
  `speech-model-install` runs, that the model lands with its stamp, and that
  the episode then analyzes. Also airplane mode mid-download, then resume.

- Decode benchmark: packed versus unpacked decode time and PCM checksum (the
  `decode_bench` extra). Enable packing only if the checksums match.
- Kill during recognition, with deterministic chunks: the word count should
  equal an uninterrupted run's within Vosk's ±5-word run-to-run spread.
- Notification text and progress while running: "Cleaning episode" with the
  episode title passed to `enqueue`.
