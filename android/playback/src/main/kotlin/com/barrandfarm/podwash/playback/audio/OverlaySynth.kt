package com.barrandfarm.podwash.playback.audio

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/** What the listener hears inside a mute span (iOS `MuteOverlayMode`, ADR-017). */
enum class OverlayMode {
    /** Silence (default). */
    OFF,

    /** A 1 kHz tone at -12 dBFS. */
    BEEP,

    /** A synthesized duck-like "quack" repeated through the span. */
    QUACK
    ;

    /** Stable id shared with iOS settings / telemetry ("off", "beep", "quack"). */
    val id: String get() = name.lowercase()

    companion object {
        fun fromId(id: String?): OverlayMode = entries.firstOrNull { it.id == id } ?: OFF
    }
}

/**
 * Overlay sounds computed from time-since-span-start alone, so a seek into the middle
 * of a span lands at the right phase with no state to rebuild. Everything is
 * synthesized: there is no bundled audio asset and therefore no asset licence to track.
 *
 * Output is in [-1, 1]. A short attack/release ([EDGE_US]) at the span edges prevents
 * clicks; the episode audio is already at gain 0 there (ramps sit outside the span).
 */
object OverlaySynth {
    const val EDGE_US: Long = 5_000
    const val BEEP_HZ = 1_000.0
    const val BEEP_AMPLITUDE = 0.25 // -12 dBFS

    const val QUACK_AMPLITUDE = 0.3
    const val QUACK_PERIOD_US: Long = 280_000
    const val QUACK_GRAIN_US: Long = 200_000
    private const val QUACK_F_START = 520.0
    private const val QUACK_F_END = 340.0
    private const val QUACK_HARMONICS = 10

    /** Sample of [mode] at [sinceStartUs] into a span lasting [spanUs]. */
    fun sample(mode: OverlayMode, sinceStartUs: Long, spanUs: Long): Double {
        if (mode == OverlayMode.OFF || sinceStartUs < 0 || sinceStartUs >= spanUs) return 0.0
        val edge = minOf(1.0, sinceStartUs.toDouble() / EDGE_US, (spanUs - sinceStartUs).toDouble() / EDGE_US)
        val t = sinceStartUs / 1_000_000.0
        return edge * when (mode) {
            OverlayMode.BEEP -> BEEP_AMPLITUDE * sin(2 * PI * BEEP_HZ * t)
            OverlayMode.QUACK -> QUACK_AMPLITUDE * quack(sinceStartUs % QUACK_PERIOD_US)
            OverlayMode.OFF -> 0.0
        }
    }

    /** One quack grain: a nasal, downward-gliding buzz with a fast attack. */
    private fun quack(inGrainUs: Long): Double {
        if (inGrainUs >= QUACK_GRAIN_US) return 0.0
        val d = QUACK_GRAIN_US / 1_000_000.0
        val tau = inGrainUs / 1_000_000.0
        val f = QUACK_F_START + (QUACK_F_END - QUACK_F_START) * tau / d
        // Phase of a linear glide: integral of f(tau).
        val phase = 2 * PI * (QUACK_F_START * tau + (QUACK_F_END - QUACK_F_START) * tau * tau / (2 * d))
        var sum = 0.0
        var norm = 0.0
        for (k in 1..QUACK_HARMONICS) {
            val partial = k * f
            val formant =
                1.0 + 2.5 * exp(-sq((partial - 1_100.0) / 450.0)) + 1.2 * exp(-sq((partial - 2_600.0) / 600.0))
            val w = formant / k
            sum += w * sin(k * phase)
            norm += w
        }
        val attack = minOf(1.0, tau / 0.008)
        val decay = sqrt(maxOf(0.0, 1.0 - tau / d))
        return attack * decay * sum / norm * 1.6
    }

    private fun sq(x: Double) = x * x
}
