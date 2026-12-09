# Android UI — items that need a person

The production Compose shell lives in `android/app/src/main/java/com/barrandfarm/podwash/ui`.
It runs on in-memory sample data (`ui.data.fake.FakePodWash`) until the `:data`
and `:playback` adapters implement the `ui.data` source interfaces.

## Brand assets

- **App icon:** Android needs an adaptive icon (foreground, background and
  monochrome layers) made from the iOS Option A art (a soap bubble with
  headphones). The launcher uses the default icon for now.
- **Show artwork:** rows show a microphone placeholder. Choose an image loader
  (Coil is the usual pick) and approve the placeholder style.
- **Wordmark:** the top bar shows "PodWash" as text in brand blue. Confirm
  whether to keep text or use an image wordmark.

## Copy to confirm

- The new Android strings below have no iOS source. Please approve or edit them.

  | Screen | Strings |
  | --- | --- |
  | Transcript, empty | "No transcript yet" / "A transcript appears after PodWash prepares this episode." |
  | Activity | "All caught up" / "No downloads or preparation are running.", plus the section titles "Needs attention" and "In progress" |
  | Player | "Cleaning · N% analyzed" |
  | Show screen, empty | "Pull down to check for new episodes." |
  | Discover, empty | "Try a different search." and "Try searching for a show." |

- **Sleep timer:** Android shows a menu with Off, 15, 30 and 60 minutes, and
  End of episode. iOS cycles through 15, 30 and 60 minutes and has no End of
  episode option. Confirm that the extra option is wanted.
- **Mute overlay:** the options are Off, Beep and Quack, as on iOS. The Phase 0
  docs called the first option "Silence". Confirm "Off".
- **Not ported:** the iOS "Episodes ready on Wi-Fi" notice banner, the Binge
  toggle on the show screen, and the Playback diagnostics section in Settings.
  Decide whether Android v1 needs them.

## Design sign-off

- **Undo:** a change applies immediately and Undo reverts it, with a 5 second
  window. iOS commits the change when the window ends. The data layer must
  still wait for the Undo window to pass before removing audio after Mark as
  Played.
- **Reorder:** Queue reorder mode uses Move to top, Move up and Move down
  buttons, which also work with TalkBack. There is no drag handle yet. Confirm,
  or ask for drag-to-reorder.
- **Full player:** opens as a full-screen destination that hides the
  navigation bar. It is not a bottom sheet. Confirm.
- **Tablets:** at widths of 840dp and up, Library shows subscriptions and
  episodes side by side, and the navigation bar becomes a rail. Review on a
  real tablet and in a foldable posture.
- **Seek bar colors:** content is green, ads are orange and mute markers are red
  (`TimelineColors`). Confirm the colors against the dark surface.

## On-device checks

These cannot be run on the JVM, so check them on a device:

- Walk every tab and flow with TalkBack: row actions, the custom actions
  Unsubscribe and Remove from Up Next, seek bar adjustments (set progress), and
  the transcript Follow button.
- Set the font size to the maximum and Display size to the largest setting.
  Check portrait and landscape on a phone and on a tablet.
- Check swipe-to-remove in Queue and pull-to-refresh in Library.
- Check that edge-to-edge insets are correct with gesture navigation and with
  3-button navigation.
- **Phase 0 prototype:** `Phase0Activity` is no longer a launcher entry. Start
  it with
  `adb shell am start -n com.barrandfarm.podwash/.Phase0Activity`.
  If a launcher icon is needed, add an `<activity-alias>` to the debug
  manifest. That file belongs to the benchmark harness, so this session did
  not edit it.
