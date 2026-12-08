# PodWash behavior contracts

The rules here describe observable behavior shared by iOS and Android. Each
rule has a stable ID, starting state, event, expected result, and source or
test references. The initial parity baseline is `82f2da5`.

- [`phase0/core-loop.v1.json`](phase0/core-loop.v1.json) separates the known
  transcript from speech recognition. It defines the word and expected mute
  interval, then the persisted position for the pause and relaunch scenario.
  Kotlin and Swift matching tests consume the same fixture. The paused
  position and relaunch behavior were verified on the OnePlus 9 5G.
- [`phase0/history-replay.v1.json`](phase0/history-replay.v1.json) records the
  queue and persistence transitions for replay from Listening History. It is a
  parity specification for a later slice.
- [`phase0/ad-spans.v2.json`](phase0/ad-spans.v2.json) pins examples of the
  backend's FastAPI submit and poll contract. The backend tests run these
  examples with an in-memory cache and a fake provider.

The short test episode is the [existing synthetic pangram](../PodWash/PodWashTests/Fixtures/asr/asr-README.md).
`brown` is a test-only custom match word. The annotated transcript is the
independent timing reference. The [offline device run](../android/README.md#benchmark-device)
obtained the word and its timing directly from the on-device recognizer.
