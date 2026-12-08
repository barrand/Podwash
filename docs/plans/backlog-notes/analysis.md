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

## Needs the phone

- Decode benchmark: packed versus unpacked decode time and PCM checksum (the
  `decode_bench` extra). Enable packing only if the checksums match.
- Kill during recognition, with deterministic chunks: the word count should
  equal an uninterrupted run's within Vosk's ±5-word run-to-run spread.
- Notification text and progress while running: "Cleaning episode" with the
  episode title passed to `enqueue`.
