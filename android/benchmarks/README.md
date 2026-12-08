# Phase 1 Android speech recognition

## Short-clip screen

The [December 8, 2026 handset results](results/oneplus9-pangram-2026-12-08.json)
were measured on the OnePlus 9 5G (`LE2117`, Android 14/API 34). The Whisper and
Sherpa probes used four CPU threads and the
[pinned synthetic pangram](../../PodWash/PodWashTests/Fixtures/asr/asr-README.md).
The phone's fixture checksum matched the repository copy. Only configurations
that produce word ranges and pass the short-clip gate move into the 60-minute
comparison.

| Candidate | Word errors | Maximum word-boundary drift | Result |
| --- | ---: | ---: | --- |
| Vosk small English, Phase 0 baseline | 0 | 82 ms | Passed the short clip |
| whisper.cpp `v1.9.6`, `tiny.en-q5_1`, one beam | 1 | 235 ms | Missed the 200 ms gate. The largest drift was the end of `jumps`. |
| whisper.cpp `v1.9.6`, `tiny.en-q5_1`, five beams | 1 | 322 ms | Missed the gate at the end of `dog`. |
| whisper.cpp `v1.9.6`, `base.en-q5_1`, one beam | 1 | 582 ms | Missed the gate at the end of `dog`. |
| sherpa-onnx `v2.0.3`, published `tiny.en` INT8 decoder | 1 (text only) | Unavailable | The runtime reported that the decoder lacks cross-attention outputs. It returned text but no token timestamps. |
| sherpa-onnx `v2.0.3`, locally exported `tiny.en` INT8 with attention | 1 | 457 ms | Returned timestamps on the OnePlus and missed the gate at the start of `dog`. The Windows smoke test had the same maximum drift. |

The reconnect allowed the five-beam, `base.en`, and Sherpa attention trials to
finish on the same phone. The official Sherpa
[attention exporter](https://github.com/k2-fsa/sherpa-onnx/blob/v2.0.3/scripts/whisper/export-onnx-with-attention.py)
produced an INT8 decoder with a `cross_attention_weights` output. Its encoder,
decoder, and vocabulary total 103,752,044 bytes. The phone's decoder SHA-256 was
`4d50c2393945cc34de13b02c197110c0b29f97979335720304ba9c945591cb9a`.

## Long-episode run

The [December 8, 2026 long-episode results](results/oneplus9-vosk-long-2026-12-08.json)
were measured on the same OnePlus 9 5G. Vosk processed a 60-minute fixture in
3 cold runs with the screen off, with a median elapsed time of **6.39 minutes**
against the 15-minute limit. All audio processing stayed on the phone.

The fixture is LibriVox's public-domain, multi-reader dramatic reading of
[*A Doll's House*](https://archive.org/details/dollshouse_2610_librivox). Acts 2
and 3 were joined and cut at exactly 3,600 s. The phone decoded the two MP3s and
resampled the result to 16 kHz mono outside the timed window. The pinned WAV is
115,200,044 bytes with SHA-256
`31393f0902492ba8708b324a6e644f773c896a23b44e1fe3e4c36c0505842ff3`. The results
file records the source checksums. Keep the audio outside the repository.

| Run | Elapsed | Model load | Decode | Intervals + persist | Words | Peak RSS (VmHWM) | Thermal status (max) | Battery temperature (max) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Cold 1 | 382.6 s | 0.44 s | 381.3 s | 0.77 s | 8,293 | 556 MiB | 0 | 31.3 °C |
| Cold 2 | 384.3 s | 0.70 s | 382.8 s | 0.78 s | 8,290 | 554 MiB | 0 | 29.7 °C |
| Cold 3 | 383.1 s | 0.70 s | 381.6 s | 0.78 s | 8,295 | 552 MiB | 0 | 29.1 °C |

- **Measured window:** from opening the WAV until the atomic, fsynced rename of
  both `transcript.json` and `intervals.json`. The window includes model load.
  The model is `vosk-model-small-en-us-0.15`, 70.9 MB unpacked.
- **Conditions:** each run used a debug-only `dataSync` foreground service in
  its own process, holding a partial wake lock. The app was force-stopped
  before each run.
- **Memory:** sampled PSS peaked at 435–439 MiB.
- **Thermal:** thermal status stayed `0`, and thermal headroom never dropped
  below 0.48.
- **Screen:** the screen was on for the first ~5 s of each run, the delay
  before the host turned it off. It stayed off, and the phone dozed, for the
  rest of the run.
- **Limitations:** the phone was on USB power at 10% battery, so Doze never
  engaged. No default-profile word appears in the fixture, so every run saved
  0 intervals. Word counts differed by up to 5 between runs. The
  [verification backlog](../../docs/plans/android-verification-backlog.md)
  tracks the unplugged rerun, a non-empty interval run, and compressed-audio
  decoding inside the timed window.

**Second engine.** On the same WAV, whisper.cpp `v1.9.6` with `tiny.en-q5_1`,
4 threads and one beam took **580.5 s (9.7 minutes)** in a single screen-off
run. That covers model load through the JSON output. Encoding took 287 s,
decoding 142 s, and prompt processing 117 s. Peak RSS was 739 MiB, thermal
status stayed `0`, and the battery peaked at 29.1 °C. The run used an `adb`
shell process rather than an app foreground service and did not build
intervals, so it is a throughput comparison only. It fits the 15-minute
budget at about 1.5× Vosk's time. The configuration still fails the 200 ms
drift gate on the short clip (235 ms). The engine choice stays open until
representative speech clips are scored.

To reproduce, install the debug APK and the Vosk model as described in the
[prototype runbook](../README.md). Then run:

```text
python scripts/run-android-asr-long-benchmark.py --adb <adb> prepare dollshouse_2_ibsen_64kb.mp3 dollshouse_3_ibsen_64kb.mp3 --max-seconds 3600 --pull <host.wav>
python scripts/run-android-asr-long-benchmark.py --adb <adb> run --fixture-sha256 31393f0902492ba8708b324a6e644f773c896a23b44e1fe3e4c36c0505842ff3 --out <results.json> --pull-dir <dir> --runs 3
```

### Production worker on compressed audio

The production path, `EpisodeAnalysisWorker` in `android/analysis`, was run on
the original LibriVox MP3 of Act 2. The file is `dollshouse_2_ibsen_64kb.mp3`,
about 55.3 minutes at 64 kbps, 26,533,445 bytes, SHA-256
`bf159162f12cdf7ccc125787b5de4ef65a70cf10e6b56ca506a6d0185d4b708f`. The timed
window runs from the worker opening the MP3 to the committed transcript and
intervals. It covers the platform MP3 decode, the 16 kHz resample, Vosk, and
the commit. Each run was a cold start with the screen off, on USB power, with
the 176-word default profile (0 matches in this fixture).

| Run | Pipeline | Elapsed | Decode | Of which resample | Recognition | Words |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | decode, then recognize | 604.4 s | 220.7 s | n/a | 383.7 s | 7,599 |
| 2 | decode, then recognize (input queue kept full) | 812.0 s | 445.5 s | 85.0 s | 366.6 s | 7,599 |
| 3 | decode while recognizing (`StreamingDecodedSource`) | **407.2 s** | 405.6 s | 83.1 s | overlapped | 7,599 |
| 4 | as 3, with 8 MP3 frames per codec buffer | **371.6 s** | 67.2 s | 32.1 s | overlapped | 7,595 |

- **Decoding is IPC-bound, not CPU-bound.** The MP3 decode varied from 221 s to
  445 s across runs. During it, the `media.swcodec` decoder thread used about
  23% of a core, and the CPU was 66% idle. Both processes were in the
  foreground cpuset. The phone was also under memory pressure: 277 MB free,
  1.4 GB of swap in use, and f2fs garbage collection running. Each codec buffer
  is a Binder round trip, so decode time follows system load rather than
  codec work. Overlapping the decode with recognition (run 3) brought the
  total to 6.8 minutes, within 2 s of the decode alone. The decode is now the
  critical path: the recognizer waits on it.
- **MP3 frame packing fixes the decoder.** Each codec input buffer costs one
  Binder round trip, and the extractor hands out one MP3 frame at a time.
  Packing 8 frames into each input buffer decoded the 55 minutes in **67.0 s
  instead of 450.6 s**, decode only. The 16 kHz output was bit-identical: the
  same 53,009,370 samples and PCM CRC32 `1446223079`, with 576 priming frames
  trimmed in both. Packing is now the default (`DEFAULT_MP3_FRAMES_PER_INPUT
  = 8`). With it, the full worker run (run 4) took **6.2 minutes** for 55
  minutes of MP3, and recognition is now the only bottleneck. Decoding at 16
  or 32 frames per buffer took 49 s and 44 s, also bit-identical, but that
  would no longer shorten the total.
- **Deterministic chunks.** Runs 3 to 5 used a streaming reader that returned
  partial buffers, so Vosk saw different chunk boundaries each run, and
  transcripts of the same MP3 differed by up to about 25 words. With full
  buffers, an uninterrupted run gave 7,593 words. A run killed at 256 s gave
  7,589 words: it resumed from a checkpoint at 61.5 MB (about 32 minutes in),
  which is within Vosk's ±5-word spread.
- **Resampling:** 85 s for 55 minutes in the debuggable build, about 40x
  realtime. That is far slower than the roughly 1,600x the desktop JVM
  manages. Measure it again on a release or `profileable` build before
  optimizing.
- **Process kill:** `kill -9` at 304 s, during decoding. WorkManager
  rescheduled the work within about 10 s. Attempt 1 decoded again from the
  start, because only a finished decode is reused, and completed in 798 s
  with the same 7,599 words. There was a single committed `gen-1`. The
  checkpoint resume during recognition still needs a kill timed after
  decoding (see the backlog).
- **User cancellation:** `EpisodeAnalysisWorker.cancel` at 120 s. No
  `partial/` and no `gen-N/` remained; the job directory held only an empty
  `decoded/`.

## Handoff

- Phase 0 is closed. The [plan](../../docs/plans/android-native-port.md#phase-1--feasibility-cruxes)
  and [parity matrix](../../docs/plans/android-parity-matrix.md) still govern
  production behavior. The recorded results cover one synthetic short clip.
- Vosk's [long-episode baseline](#long-episode-run) is recorded, with a median
  of 6.39 minutes for 60 minutes of audio. Open follow-ups, including an
  unplugged run and compressed audio in the timed window, are in the
  [verification backlog](../../docs/plans/android-verification-backlog.md).
- Keep a second recognizer in the short-fixture comparison. The three measured
  whisper.cpp configurations and two Sherpa exports are documented above.
  Expand the annotated clips to include natural speech before choosing an
  engine. The separate Phase 1 checks for fades, skip landing, background
  playback on Android 17, and Android Auto are still open.
- On the tested phone the temporary probes and models were staged under
  `/data/local/tmp/podwash-phase1`. Use `adb devices -l` to confirm an authorized
  connection before running again. The checked-in results can be rescored
  without the device or temporary binaries.

## Reproduce the short probes

Use Android NDK `28.2.13676358` and Platform Tools. Build arm64 for API 31.
Keep the models, output JSON, and native binaries outside the repository.

- For [whisper.cpp `v1.9.6`](https://github.com/ggml-org/whisper.cpp/releases/tag/v1.9.6),
  use the NDK CMake toolchain with `ANDROID_ABI=arm64-v8a`,
  `ANDROID_PLATFORM=android-31`, `ANDROID_STL=c++_static`,
  `CMAKE_BUILD_TYPE=Release`, `BUILD_SHARED_LIBS=OFF`, `GGML_NATIVE=OFF`,
  `GGML_OPENMP=OFF`, `WHISPER_BUILD_TESTS=OFF`, and `WHISPER_BUILD_SERVER=OFF`.
  Build the `whisper-cli` target. The quantized models are pinned to
  [checkpoint revision `fb5ed93`](https://huggingface.co/ggerganov/whisper.cpp/tree/fb5ed9369c26eaf08392504d8446da431e0fffb9).
  The `tiny.en-q5_1` SHA-256 is
  `c77c5766f1cef09b6b7d47f21b546cbddd4157886b3b5d6d4f709e91e66c7c2b`.
  The `base.en-q5_1` SHA-256 is
  `4baf70dd0d7c4247ba2b81fafd9c01005ac77c2f9ef064e00dcf195d0e2fdd2f`.
- For [sherpa-onnx `v2.0.3`](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.3),
  compile [the C probe](sherpa-whisper.c) with the release C header and link
  `libsherpa-onnx-c-api.so` and `libonnxruntime.so` from the release's
  `jniLibs/arm64-v8a/` directory. The published INT8 export tested here is
  [revision `d026532`](https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny.en/tree/d026532c022fa99fd789d6b32446a1df7b6bfc43).

Push the binary, model files, and `speech-pangram.wav` to a dedicated temporary
directory on the phone. Run the applicable command from that directory:

```sh
./whisper-cli -m ggml-tiny.en-q5_1.bin -f speech-pangram.wav -t 4 -l en -ng -bs 1 -bo 1 -ojf -of whisper
./whisper-cli -m ggml-tiny.en-q5_1.bin -f speech-pangram.wav -t 4 -l en -ng -bs 5 -bo 5 -ojf -of whisper-tiny-beam5
./whisper-cli -m ggml-base.en-q5_1.bin -f speech-pangram.wav -t 4 -l en -ng -bs 1 -bo 1 -ojf -of whisper-base-beam1
LD_LIBRARY_PATH=. ./sherpa-whisper tiny.en-encoder.int8.onnx tiny.en-decoder.int8.onnx tiny.en-tokens.txt speech-pangram.wav > sherpa.json
```

To reproduce the Sherpa attention trial, use the `v2.0.3` exporter with
`--model tiny.en` and PyTorch `2.6.0+cpu`, ONNX `1.19.1`, ONNX Runtime `1.23.2`,
and OpenAI Whisper `20250625`. Keep the sibling `export-onnx.py` available as
`export_onnx.py` for the exporter import. Use the exported INT8 encoder and
decoder, plus the exported vocabulary, in the Sherpa command above.

Pull the result JSON back to the host. Score Whisper's raw JSON, or a candidate
exported as PodWash's `{word, start, end}` array in seconds:

```sh
python scripts/score-android-asr.py whisper.json --format whisper
python scripts/score-android-asr.py sherpa.json --format sherpa
python scripts/score-android-asr.py timed-words.json
python scripts/score-android-asr.py android/benchmarks/results/oneplus9-pangram-2026-12-08.json --run vosk-phase0
```

The scorer aligns recognized words before comparing boundaries. It reports
the number of word errors, the maximum drift among matched words, and whether
the clip passed the 2-error and 200 ms limits.
