# Core queue, session and history rules: backlog notes

These notes cover the pure Kotlin port in `android/core`
(`core.model`, `core.repository`, `core.queue`, `core.history`, `core.session`).
`:core:test` runs 102 JVM tests, all passing. Nothing here has run on a device.

## Decisions that differ from iOS (please review)

1. **Compound identity everywhere.** Android keys queue entries, episode state, the
   session and History by `EpisodeKey(feedUrl, episodeId)`. iOS used the bare episode
   ID everywhere except History. A `<guid>` repeated across two feeds can therefore no
   longer share progress or queue intent. Feed-URL changes (redirects) need a migration
   rule in the data layer.
2. **Terminal failures are never waited on.** iOS skips only queued replays that need
   attention. Android skips every Up Next entry in `NeedsAttention` when it decides
   whether to wait at a handoff. The entry stays in Up Next for Retry or removal. On
   iOS, a regular entry that failed terminally could hold the handoff in "Preparing"
   indefinitely.
3. **Handoffs are staged, then committed.** `QueueAdvancer` returns an
   `AdvanceDecision`. It consumes the Up Next entry, resets a replay and moves the
   session only in `accept`. iOS removes a regular entry before it calls `play`. The
   listening-history plan already asks for the staged order for replays, and Android
   applies it to every handoff.
4. **Undoing Mark as Played after a finished replay.** If a later run (for example a
   finished replay) re-dated the History row during the Undo window, Undo leaves both
   the row and the played flag alone. iOS restores the flag regardless.
5. **Automatic window refill with suppression.** A suppressed episode is skipped, and the
   next prediction fills its slot. iOS left the slot empty. Suppression ends once the
   episode would no longer be an automatic pick.

## Open product questions

- Explicit downloads while offline: the planner reports `WAIT_FOR_WIFI` because there is
  no separate "waiting for network" state. The UI may want different copy.
- Smart Autoplay keeps parity with iOS: a non-binge show offers only its newest eligible
  episode. If that episode is current or queued, the show contributes nothing to the
  forecast.

## Integration items for other sessions

- Data layer: implement the ports in `core/repository/Repositories.kt`, including a
  Room-backed `TransactionRunner` where nested calls join the outer transaction.
  `QueueAdvancer.accept` and `MarkPlayedAction` rely on that atomicity.
- Playback: call `QueueAdvancer.onPlaybackEnded(key, duration, runId)` with the run ID
  stored in `NowPlayingSession`. Call `onSkipToNext` for Next. Call
  `accept`/`reject` after staging, and `startImmediately` for direct Play.
  `resumePendingAdvance` re-checks a waiting handoff when preparation state changes.
- On launch, `SessionRestore.restore(stores)` must show the player paused. When
  `endedAwaitingAdvance` is set, call `onPlaybackEnded` again with the same run ID to
  resume the handoff. It will not re-date History.
- `QueueAdvancer.activeBingeFeedUrl` lives only in memory, as on iOS. After a relaunch,
  binge mode comes back only through the current episode's show.

## On-device checks (not run)

- Kill the app while a handoff is waiting for preparation and relaunch. The mini player
  should restore paused on the finished episode. Once the next episode is ready it
  should advance, and History should show a single date.
- On Wi-Fi with Data Saver on, and on cellular, automatic downloads should wait for Wi-Fi.
  Explicit Download should proceed.
- Queue a History replay, reorder, Clear, Undo and relaunch. Replay intent should survive,
  and the accepted replay should start at 0:00.
