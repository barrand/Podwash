# Android playback — on-device checks and user-needed items

Source: `android/playback` (branch `claude/laughing-snyder-df2401`). Everything below is
unverified on hardware; the JVM tests cover the scheduling logic and the PCM processor
with synthetic audio only. No adb or emulator was used.

## Wiring the app needs to do (UI / app session)

1. Make the `Application` implement `PlaybackDependencies.Provider` and return the
   `:data` library (`PlaybackLibrary`), the censor span source (`CensorSpanSource`), the
   position store (`PlaybackPositionStore`), the overlay setting flow and a
   `sessionActivity` `PendingIntent` that opens the player screen. Until then the service
   runs with empty defaults (nothing browsable, nothing censored).
2. Add `implementation(project(":playback"))` to `:app` and use `PlaybackController`
   (KDoc in `PlaybackController.kt`). Request `POST_NOTIFICATIONS` at runtime on API 33+.
3. When `:core` ships `CensorInterval`, add `CensorInterval.toCensorSpan()` next to
   `MuteInterval.toCensorSpan()` in `schedule/CensorSpan.kt`. Nothing else changes.

## On-device checks

1. **Mute alignment on compressed audio.** Play a known MP3 (44.1 kHz stereo) and an
   AAC/M4A episode with a mute span on a known word; record the device output (or tap
   the PCM after the processor with a debug sink) and measure where silence starts and
   ends relative to the word. Expected: within ±10 ms of the span edges plus the 20 ms
   outside ramps. Since `d14fa6d9`'s follow-up, `PodcastPcmDecoder` drops the
   container's declared encoder delay (`KEY_ENCODER_DELAY`; MP3 ~1105 samples ≈ 25 ms,
   AAC 2112 ≈ 48 ms) as ExoPlayer does, and `last-run.json` records
   `trimmed_priming_frames`. Check that it is non-zero for both files and that spans no
   longer land late. If a residual offset remains (for example a decoder that also drops
   its own delay), set `CensorPlan.alignmentOffsetUs` (engine `applyPlans`).
2. **Seek robustness.** With a mute span at 60–62 s: scrub into 61 s (must be silent
   immediately), scrub back to 55 s and play through (silent at 60 s), repeat at 0.8×,
   1.5× and 2×. Also VBR MP3 without a Xing TOC (index seeking is on, check it is exact).
3. **Skip.** A skip span reached by playback jumps to its end with no audible leak
   (the processor also silences enforced skips). Seek into the middle of a skip span:
   it plays. `replayLastSkip()` plays the skipped segment without re-skipping.
4. **Gapless playlist transition.** Queue two episodes where episode 2 has a mute in its
   first 3 s; let episode 1 finish. Episode 2's first seconds must be censored with
   episode 2's spans. (Relies on DefaultAudioSink reconfiguring per media period and
   passing timeline + period uid to the processor flush; read from 1.11.1 bytecode, not
   observed.)
5. **Progressive spans.** Start playback before analysis finishes; spans that arrive
   later must take effect (they apply to audio decoded after arrival; the AudioTrack
   buffer ahead of the playhead, ~0.5 s, keeps whatever plan it was processed with).
6. **Beep / quack.** Listen at normal volume: the beep is a 1 kHz tone at -12 dBFS, the
   quack a synthesized 200 ms grain every 280 ms. Check loudness against speech and
   that the 5 ms edges don't click. Adjust `OverlaySynth` amplitudes if needed.
7. **Audio focus & noisy.** Incoming call / navigation prompt pauses or ducks; unplugging
   wired headphones or a Bluetooth disconnect pauses (ExoPlayer `handleAudioBecomingNoisy`).
8. **Bluetooth / headset buttons.** Play/pause, next; with the app killed, pressing play
   on a headset resumes the last episode (`onPlaybackResumption` + `MediaButtonReceiver`).
9. **Notification.** Media notification shows title/podcast/artwork, ±15 s buttons, and
   survives the app being swiped away while playing; when paused and swiped, the service
   stops.
10. **Sleep timer.** 15 min duration pauses on time with the screen off (Doze); end of
    episode pauses at the end instead of advancing.
11. **Android Auto (DHU).** Run the Desktop Head Unit: the app appears as a media app;
    tabs Library / Up Next / Recent; browse a podcast's episodes; tap plays; ±15 s and
    play/pause work; now-playing metadata and artwork show. Requires a `:data` library to
    be wired to have anything to browse.
12. **Position persistence.** Saved every 10 s while playing, on pause, on episode change
    and on service destroy; resume rewinds 2 s; within 15 s of the end counts as finished
    and restarts from the top.

## Decisions to confirm (product)

- Seeking *into* a skip span plays it (until the playhead leaves it); playing *into* it
  skips. Matches iOS, which arms skips only at span starts.
- Playing a single episode that is in Up Next queues the rest of Up Next after it.
- Sleep timer counts wall-clock time while paused (iOS behaviour).
- Jump sizes 15 s back / 15 s forward (iOS). Configurable in `PlaybackDependencies`.

## Asset licensing

None: beep and quack are synthesized in code (`audio/OverlaySynth.kt`); no audio files
are bundled.
