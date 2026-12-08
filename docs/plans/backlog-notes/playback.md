# Android playback — on-device checks and user-needed items

Source: `android/playback` (branch `claude/laughing-snyder-df2401`). Everything below is
unverified on hardware; the JVM tests cover the scheduling logic and the PCM processor
with synthetic audio only. No adb or emulator was used.

## Next episode and handoffs

The engine keeps the playlist as `[current, planned next]`. `PlaybackDependencies.queue`
(`queue/PlaybackQueue.kt`) answers what follows the current episode; the app's
`CoordinatorPlaybackQueue` applies the queue rules, the default `UpNextOrderQueue` uses Up
Next order. The planned episode's first span list is loaded before it is added (retried
every 15 s if it takes over 2 s), so its own censor plan is in force from its first frame;
the live span subscription follows the current and the planned item. A move onto the
planned item (natural end, or Next from any controller) is reported through
`PlaybackQueue.onAdvanced` before the new state is published. Nothing is planned while an
End of Episode sleep timer runs or after the player ended. `PlaylistEdit` (pure,
unit-tested) turns any playlist into `[current, next]`; items before the current one are
dropped, so Previous restarts the episode. `PlaybackController.playAll` and `enqueue` were
removed: the queue rules own what follows.

## Android Auto browse tree

`library/BrowseTree.kt`, unit-tested with a fake library:

- Root tabs: Library (shows as a grid → each show's episodes as a list, newest first),
  Up Next (list, play order), Recent (started, unfinished episodes and the current one).
- A system "recent" root request (`LibraryParams.isRecent`, resumption cards) gets
  `podwash:recent-root`, whose only child is the last played episode at its saved position.
- Episode items: title, show (artist, album, subtitle), artwork, duration, media type
  podcast episode, and Auto's completion extras (not played / partially played with
  percentage / played). Browsable items carry content-style extras; the root defaults to
  lists.
- Up Next and Recent send `notifyChildrenChanged` when the queue changes (1 s debounce).
- Controls: play/pause, ±15 s (media button preferences), Next (planned item), seek bar.
  No search and no custom actions (speed, sleep timer) yet.

## Wiring the app needs to do (UI / app session)

Done (see `integration.md`): items 1 and 2, the `CensorInterval` adapter, the queue, and
the session activity opening the player screen.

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
   outside ramps. Since `99d50b3d`, `PodcastPcmDecoder` drops the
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
4. **Gapless playlist transition.** Queue two ready episodes where episode 2 has a mute in
   its first 3 s; let episode 1 finish. There is no gap, and episode 2's first seconds are
   censored with episode 2's spans. Repeat with Next from the notification. (Relies on
   DefaultAudioSink reconfiguring per media period and passing timeline + period uid to
   the processor flush; read from 1.11.1 bytecode, not observed.) Also: episode 2 part
   played earlier → after the transition it jumps to its saved position (a short burst of
   its opening may be heard first; censored either way).
5. **Progressive spans.** Start playback before analysis finishes; spans that arrive
   later must take effect (they apply to audio decoded after arrival; the AudioTrack
   buffer ahead of the playhead, ~0.5 s, keeps whatever plan it was processed with).
6. **Beep / quack.** Listen at normal volume: the beep is a 1 kHz tone at -12 dBFS, the
   quack a synthesized 200 ms grain every 280 ms. Check loudness against speech and
   that the 5 ms edges don't click. Adjust `OverlaySynth` amplitudes if needed.
7. **Audio focus & noisy.** Incoming call / navigation prompt pauses or ducks; unplugging
   wired headphones or a Bluetooth disconnect pauses (ExoPlayer `handleAudioBecomingNoisy`).
8. **Bluetooth / headset buttons.** Play/pause; Next moves to the planned episode (greyed
   out / no-op when nothing ready is planned); with the app killed, pressing play on a
   headset resumes the last episode (`onPlaybackResumption` + `MediaButtonReceiver`).
9. **Notification.** Media notification shows title/podcast/artwork, ±15 s buttons and
   Next when something is planned, and survives the app being swiped away while playing;
   when paused and swiped, the service stops. Tapping it opens the Now Playing screen.
10. **Sleep timer.** 15 min duration pauses on time with the screen off (Doze); end of
    episode pauses at the end instead of advancing.
11. **Android Auto (DHU).** See the Desktop Head Unit checklist below.
12. **Position persistence.** Saved every 10 s while playing, on pause, on episode change
    and on service destroy; resume rewinds 2 s; within 15 s of the end counts as finished
    and restarts from the top.

## Desktop Head Unit checklist (needs a person)

Setup: Android Auto app on the phone, developer mode on (tap the version 10 times), "Start
head unit server" from its menu, `adb forward tcp:5277 tcp:5277`, then run
`desktop-head-unit` from the SDK's `extras/google/auto`. Install a debug build with two
subscribed shows, three downloaded and prepared episodes in Up Next (one replay entry),
and one episode played halfway. Repeat the list in day and night mode, and once with the
phone app force-stopped before connecting.

1. PodWash appears in the DHU's media app list with its icon and name.
2. Opening it shows three tabs: Library, Up Next, Recent.
3. Library shows the subscribed shows as a grid with artwork; opening one lists its
   episodes newest first, each with title, show name and artwork.
4. The half-played episode shows a progress bar; a played one shows the played badge.
5. Up Next lists the queue in the app's order; reordering it on the phone updates the
   open list within a few seconds.
6. Recent lists the current episode first, then started unfinished ones.
7. Tapping an episode starts it at its saved position (rewound 2 s); now-playing shows
   title, show and artwork, a seek bar with the right duration.
8. Play/pause, back 15 s and forward 15 s work from the DHU and from the steering-wheel
   keys (DHU keyboard: `n` next, `p` previous, space play/pause).
9. Next moves to the episode the phone's Next would pick (the first ready Up Next entry);
   the phone's Up Next drops it and the previous episode keeps its position.
10. Let an episode end in the car: the next starts with no gap, its mutes are in force from
    its first second, and the finished episode is in History on the phone.
11. A configured word is muted (or beeped) in the car exactly as on the phone; a skip span
    jumps.
12. Disconnect and reconnect: the resumption card offers the last episode; tapping it
    resumes where it stopped.
13. With nothing downloaded in Up Next, the Up Next tab shows an empty list (no error),
    and Next is unavailable.
14. Voice: "Play PodWash" resumes the last episode. (Search is not implemented; "Play
    <show> on PodWash" is expected to fall back to resuming.)

## Decisions to confirm (product)

- Seeking *into* a skip span plays it (until the playhead leaves it); playing *into* it
  skips. Matches iOS, which arms skips only at span starts.
- What follows an episode is always the app's queue rules (Up Next first, then Smart
  Autoplay), planned one episode ahead; only ready (downloaded and prepared) episodes are
  planned, so Next from the notification, Bluetooth or Auto is unavailable while the next
  one is still preparing.
- Previous restarts the current episode; it never returns to the previous episode.
- Sleep timer counts wall-clock time while paused (iOS behaviour).
- Jump sizes 15 s back / 15 s forward (iOS). Configurable in `PlaybackDependencies`.

## Asset licensing

None: beep and quack are synthesized in code (`audio/OverlaySynth.kt`); no audio files
are bundled.
