# PodWash Android

## Build from a clean clone

Requirements:

- JDK 17 or newer (CI uses Temurin 17; 21 is tested locally). Gradle runs on
  whatever `JAVA_HOME` points to. `gradle/gradle-daemon-jvm.properties` is
  deliberately not committed: `updateDaemonJvm` pins the daemon to a
  downloaded JDK 25, which a JDK 17 machine does not need.
- Android SDK with platform 37 (Android 17) and Platform Tools. Point Gradle at
  it with `ANDROID_HOME` or `android/local.properties` (`sdk.dir=...`,
  gitignored). AGP downloads missing build tools when licenses are accepted.
- Git on `PATH` (the build reads the commit for the version code and stamp).
  A source archive without `.git` still builds, with `versionCode` 1 and
  `GIT_SHA` `unknown`.

From the repository root in PowerShell (`sh android/gradlew` on macOS/Linux):

```powershell
android\gradlew.bat -p android assembleDebug assembleRelease unitTests
```

### Build types

| Type | Use | Debuggable | R8 | Signing | App Check provider |
| --- | --- | --- | --- | --- | --- |
| `debug` | development, tests, Phase 1 benchmark (`src/debug`) | yes | no | debug key | debug |
| `internal` | Play Internal Testing (`versionName` suffix `-internal`) | no | yes | release key* | debug |
| `release` | production | no | yes | release key* | Play Integrity |

All three use application ID `com.barrandfarm.podwash`, so an internal build
replaces a debug build on the phone (uninstall first; the keys differ).
R8 rules for Vosk/JNA, kotlinx.serialization, Room, and OkHttp are in
`app/proguard-rules.pro`.

\*Release signing reads `android/keystore.properties` (gitignored):

```properties
storeFile=keystore/podwash-upload.jks
storePassword=...
keyAlias=upload
keyPassword=...
```

or the environment variables `PODWASH_KEYSTORE_FILE`, `PODWASH_KEYSTORE_PASSWORD`,
`PODWASH_KEY_ALIAS`, and `PODWASH_KEY_PASSWORD`. Without them, `internal` and
`release` fall back to the debug key (`BuildConfig.RELEASE_SIGNED` is false)
and cannot be uploaded to Play. `PODWASH_REQUIRE_RELEASE_SIGNING=1` turns the
fallback into a build failure.

### Versions and build stamp

- `versionName` is `podwash.versionName` in `gradle.properties`.
- `versionCode` is `git rev-list --count HEAD`, which increases with every
  commit on main. Override it with `-Ppodwash.versionCode=N` or
  `PODWASH_VERSION_CODE`. CI checks out full history for this.
- `BuildConfig.GIT_SHA` is the 12-character commit. `BuildConfig.BUILD_STAMP`
  uses the iOS `BuildStamp` format (`YY.M.D.H.MM.SS`, America/Denver) but
  takes the HEAD commit time, not the wall clock, so the same commit always
  builds the same BuildConfig. Override with `PODWASH_GIT_SHA` or
  `PODWASH_BUILD_STAMP`.

### Firebase

The Google Services plugin is applied only when `app/google-services.json`
exists (gitignored, like iOS `GoogleService-Info.plist`), and
`BuildConfig.FIREBASE_CONFIGURED` reports whether it was. Without the file
the app builds and runs with Firebase features off. CI writes the file from
the `ANDROID_GOOGLE_SERVICES_JSON` secret.

## Verify

`scripts/verify-android.sh` (PowerShell: `scriptserify-android.ps1`) is the
Android counterpart of `scripts/verify.sh`:

| Tier | Runs |
| --- | --- |
| `focused` | only the Gradle tasks you pass, e.g. `focused :core:test --tests '*AdSpan*'` (Implemented, not Done) |
| `unit` (default) | every module's JVM tests (`unitTests`: `testDebugUnitTest` for Android modules, including Robolectric/Compose JVM tests; `test` for JVM modules) |
| `ui` | `:app` JVM UI tests; with `--device SERIAL` (or `ANDROID_SERIAL`) also `connectedDebugAndroidTest` |
| `release` | fixture-leak guard, `assembleRelease`, `assembleInternal`, `bundleRelease`, `lintRelease`, `ktlintCheck` |

Each run writes `build/test-results/android-verify-*/` (Gradle log, JUnit XML,
report) and `build/test-results/android-latest.json`, and prints a
`VERIFY RESULT:` line. Skipped tests fail the run unless `VERIFY_ALLOW_SKIPS=1`.

`scripts/check-test-isolation.sh` treats `android/*/src/{main,debug,internal,release}`
as app sources and `android/*/src/{test,androidTest}*` as tests: one commit may
not change both. Write the tests commit first, then the implementation.

Deterministic fixtures for tests live in the `:testing` module; see
[testing/README.md](testing/README.md). Release and internal classpaths never
contain it.

### Style and lint

- `ktlintCheck` / `ktlintFormat` (android_studio style, `android/.editorconfig`).
  Findings that predate ktlint are in `config/ktlint/baseline.xml`. To format
  only the files you touched:
  `gradlew -p android ktlintFormatPaths -PktlintPaths=core/src/main/kotlin/.../Foo.kt`.
  After merging a branch written before the baseline, run `ktlintFormatPaths`
  on its files or regenerate with `ktlintBaseline`.
- Android lint runs in the release tier with `app/lint-baseline.xml`
  (`:app:updateLintBaseline` rewrites it). New errors fail the build.

## Phase 0 prototype

This project exercises one controlled episode. It keeps the downloaded WAV,
analysis results, and playback position in the app's private files. The app
uses Vosk with a small English model for this prototype. Phase 1 still compares
production ASR candidates and qualifies precise playback on a physical phone.

### Build and install

From the repository root in PowerShell:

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

### Verify the loop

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

### Benchmark device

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
