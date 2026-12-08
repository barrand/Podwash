package com.barrandfarm.podwash.ui.components

import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver

/** Machine-readable seek-bar markers for tests (ADR-030 grammar). Not spoken. */
val SeekBarMarkersKey = SemanticsPropertyKey<String>("SeekBarMarkers")
var SemanticsPropertyReceiver.seekBarMarkers by SeekBarMarkersKey

/** Machine-readable follow state for transcript tests: "on" or "off". */
val FollowModeKey = SemanticsPropertyKey<String>("FollowMode")
var SemanticsPropertyReceiver.followMode by FollowModeKey
