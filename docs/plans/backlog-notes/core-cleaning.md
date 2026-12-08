# Core cleaning port: open items

This note covers the pure-Kotlin cleaning domain in `android/core`
(`core.cleaning` and `core.transcript`). JVM tests cover all of it, and
`:core:test` passes. No device checks were run.

## Decisions for you

1. **Audio revision in the cache keys.** Android interval keys add an
   `audio:<revision>` line that iOS does not have. The transcript record also
   stores the audio revision and model. With this change, a replaced enclosure
   can never reuse intervals or a transcript. iOS ties both to the episode ID
   and deletes them with the download. To keep the keys identical, drop the
   line from `IntervalCacheKey.material` and from
   `contracts/cleaning/cache-invalidation.v1.json`.
2. **Transcript after a model change.** When the speech model changes, the old
   transcript stays readable (`isDisplayableFor`) but is not reused for
   analysis (`isReusableFor`). The other choice is to hide it until the new
   run finishes.
3. **iOS consumption of the new contracts.** Swift tests do not read
   `contracts/cleaning/*.json` yet. Add XCTest cases that read them, as
   `IntervalBuilderTests` does for `phase0/core-loop.v1.json`. They were not
   added here because Xcode cannot run on this machine.
4. **Word-list maintenance.** The seed lists exist in three places: iOS,
   the contract file and the Kotlin source. A Kotlin test fails if they drift.
   Either keep that rule, or generate the Kotlin and Swift sources from the
   JSON file.

## Integration work for other modules

- `:analysis` still calls `MuteIntervals.build`, which now delegates to
  `IntervalBuilder`, so its behavior is unchanged. When the worker stores
  actions and sources, switch to `IntervalBuilder.buildIntervals` and
  `CleaningJson.encodeIntervalRecord`. Key the files with `IntervalCacheKey`.
  Its `sourceFingerprint` (`wav:<len>:<mtime>`) can serve as the audio revision.
- The data layer should persist `CleaningSettings`. Use the iOS raw values
  (`mute`/`skip`, `off`/`beep`/`quack`, `obvious`/`more`/`most`), call
  `sanitized()` on read, and pass `activeNormalizedTargetSet()` to analysis.
- The playback layer should call `IntervalBuilder.applyActions` to apply the
  current mute or skip choice to cached intervals. It should use
  `ActiveWordLocator` on transcript ticks, not the linear
  `activeWordIndex`.
- `:core` test inputs declare only `contracts/`. The tests also read
  `PodWash/PodWashTests/Fixtures/` and `PodWash/PodWash/WordCategories.swift`.
  So when only an iOS fixture changes, Gradle can treat the test task as up to
  date. Add those inputs to `android/core/build.gradle.kts`, or run with
  `--rerun-tasks`.

## On-device checks (later slices)

- Overlay modes: check that beep and quack align with mute boundaries after
  seek, pause and speed changes (`cleaning.overlay`). This port only models the
  setting.
- Transcript follow: on a long episode (about 20,000 words) on the OnePlus 9,
  confirm that the lookup at 4 Hz with `ActiveWordLocator` does not cause jank.
