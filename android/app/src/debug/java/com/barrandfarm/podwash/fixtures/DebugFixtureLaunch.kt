package com.barrandfarm.podwash.fixtures

import android.content.Intent
import android.os.Bundle
import com.barrandfarm.podwash.testing.FixtureLaunch

// Debug-only adapters between Android launch inputs and the :testing fixture
// contract. Release and internal builds do not compile this source set, and
// src/main may not import com.barrandfarm.podwash.testing (enforced by
// :app:verifyNoTestFixturesInRelease). See android/testing/README.md.

/** The fixture launch encoded in a launch intent's extras, or null for a normal launch. */
fun Intent.fixtureLaunch(): FixtureLaunch? = FixtureLaunch.from({ getStringExtra(it) })

/** Instrumentation arguments (`am instrument -e podwash.fixture.scenario …`). */
fun Bundle.fixtureLaunch(): FixtureLaunch? = FixtureLaunch.from({ getString(it) })

fun Intent.putFixtureLaunch(launch: FixtureLaunch): Intent =
    apply { launch.toArguments().forEach { (key, value) -> putExtra(key, value) } }
