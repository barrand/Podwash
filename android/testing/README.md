# Deterministic fixture injection (`:testing`)

Android counterpart of iOS `FixtureRuntime`. A test launch names a **scenario**
and a **run id**; the app then keeps everything it persists for that launch
under a per-run namespace, and fixtures (seeded subscriptions, queue, clock)
come from code in this module instead of the network or the listener's data.

## Pieces

| Where | What |
| --- | --- |
| `android/testing` (pure Kotlin JVM) | `FixtureLaunch` (scenario, run id, `persistenceNamespace`, `databaseName`, `dataDirectory`), `FixtureClock`. JVM tests in `src/test`. |
| `android/app/src/debug/.../fixtures/DebugFixtureLaunch.kt` | Reads a `FixtureLaunch` from an `Intent` or instrumentation `Bundle`. |
| `:app` `verifyNoTestFixturesInRelease` | Fails `preReleaseBuild`, `preInternalBuild`, and `check` if `:testing` is on the release or internal runtime classpath, or if `src/main` imports `com.barrandfarm.podwash.testing`. |

`:testing` is wired only as `debugImplementation`, `testImplementation`, and
`androidTestImplementation`, so production code cannot compile against it and
release/internal APKs never contain it.

## Launching with a fixture

```text
am start -n com.barrandfarm.podwash/.Phase0Activity \
  --es podwash.fixture.scenario library-seeded --es podwash.fixture.runId run-42
am instrument -w -e podwash.fixture.scenario library-seeded -e podwash.fixture.runId run-42 …
```

Robolectric/Compose JVM tests build the intent with `putFixtureLaunch(...)`.
Scenario and run id must match `[A-Za-z0-9._-]{1,64}`; a missing run id gets a
fresh UUID, so an unconfigured fixture launch still cannot reach listener data.

## Wiring rule for app code

`src/main` never asks "is this a test?". When dependency injection lands
(Hilt, Phase 2/3), a debug-only module in `src/debug` reads the launch's
`FixtureLaunch` and binds repositories, the database name, file roots, and the
clock to fixture-backed instances. Release has no such module, so the
production bindings are the only ones that exist there.
