# Android Phase 0 prototype

This project exercises one controlled episode. It keeps the downloaded WAV,
analysis results, and playback position in the app's private files. The app
uses Vosk with a small English model for this prototype. Phase 1 still compares
production ASR candidates and qualifies precise playback on a physical phone.

## Build and install

Use JDK 17 or newer, the Android 17 SDK, and Platform Tools. From the repository
root in PowerShell:

```powershell
android\gradlew.bat -p android :core:test :app:assembleDebug
adb devices -l
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

Use `sh android/gradlew` in place of `android\gradlew.bat` on macOS or Linux.
Download the [small English Vosk model](https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip)
to a local folder, then import it into the debug app with Python 3.11 or newer.
The script checks the model checksum before opening the archive:

```text
python scripts/install-android-phase0-model.py /path/to/vosk-model-small-en-us-0.15.zip
adb reverse tcp:8765 tcp:8765
python scripts/serve-android-phase0.py
```

If subscribing times out, check `adb devices -l` and run `adb reverse tcp:8765
tcp:8765` again after reconnecting USB. Keep the feed server running until the
episode has downloaded.

## Verify the loop

1. On the OnePlus 9 5G, record the installed Android build, memory, and free
   storage. Open **PodWash Phase 0**, subscribe to the test feed, and download
   **The quick brown fox**.
2. Turn on airplane mode and disable Wi-Fi if it remains on. Choose **Transcribe
   offline**, then play. Listen for the muted `brown` between `quick` and `fox`.
3. Pause after the mute and record the saved position. For a repeatable restart
   check, scrub to about 2.5 seconds while paused. Run
   `adb shell am force-stop com.barrandfarm.podwash`, reopen the app, and confirm
   it shows the same episode and position without automatically playing.
4. Resume, then seek back to verify that `brown` is still muted. Capture the
   device model, OS build, ABI, APK, and observed results in the milestone report.

Use the [shared timed-word fixture](../contracts/phase0/core-loop.v1.json) to
check matching without ASR. The app plays directly from the original download
and mutes the matching PCM byte range as Media3 reads it. General podcast file
formats, fade and skip qualification, and background playback are later phases.

To repeat the PCM check on the installed debug app, build and install the test
APK, then run the specific instrumented test:

```powershell
android\gradlew.bat -p android :app:assembleDebugAndroidTest
adb install -t -r android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -e class com.barrandfarm.podwash.FixturePlaybackTest com.barrandfarm.podwash.test/androidx.test.runner.AndroidJUnitRunner
```

The test reads through the same data source the player uses and checks the
returned audio bytes, including a read started inside the mute after a seek.

## Benchmark device

The first USB connection identified the OnePlus 9 5G as model `LE2117` with
Android 14 (API 34), build `LE2117_14.0.0.900(EX01)`, and chipset `SM8350`.
It reported 7,439,808 kB total memory and 47 GB free on `/data`. The debug APK
installed and launched.

On December 8, 2026, the phone downloaded the pinned WAV over the USB tunnel
and matched its checksum. With airplane mode on, Wi-Fi off, and the feed tunnel
removed, the recognizer found all nine words. It placed `brown` at 0.990–1.440 s
and saved a mute interval of 0.910–1.560 s. Playback paused at 1.619 s. After a
force stop, the app restored that position and the same mute interval, then
advanced to 3.218 s on resume while still offline. The original WAV's checksum
was unchanged after playback. The phone's network settings were restored.
Against the annotated pangram, Vosk had zero token errors and a maximum
boundary drift of 82 ms, at the end of `dog`.

The instrumented PCM check also passed on this OnePlus. The delivered signal
was silent throughout the fixture mute window, and the speech before and after
it matched the original samples. Seeking into the window preserved that result.
The listener confirmed that the cleaned playback sounded right through the
handset speaker.
