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

## Handoff

- Phase 0 is closed. The [plan](../../docs/plans/android-native-port.md#phase-1--feasibility-cruxes)
  and [parity matrix](../../docs/plans/android-parity-matrix.md) still govern
  production behavior. The recorded results cover one synthetic short clip.
- Start the next ASR work with **Vosk's long-episode baseline** on the OnePlus,
  since it's the only tested configuration to pass this clip. Use a pinned,
  representative 60-minute English recording. Measure model startup, decoding,
  and persistence of both transcript and intervals in the screen-off run. The
  short Vosk prototype uses a small WAV and does not implement this path yet.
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
