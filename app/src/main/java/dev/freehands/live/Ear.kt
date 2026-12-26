package dev.freehands.live

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Hears when someone starts and stops talking. The phone decides this itself:
 * the model looks at the screen only when the phone tells it a turn is over.
 */
class Ear(private val started: () -> Unit, private val ended: () -> Unit, private val paused: () -> Unit = {}) {
    private var floor = 150.0
    private var loudMs = 0.0
    private var quietMs = 0.0
    private var talking = false
    private var resting = false

    /** One block of samples. `echo`: the phone itself is speaking, so only a clearly louder voice counts. */
    fun hear(samples: ShortArray, rate: Int, echo: Boolean = false) {
        if (samples.isEmpty()) return
        val ms = samples.size * 1000.0 / rate
        val level = sqrt(samples.sumOf { it.toDouble() * it } / samples.size)
        val loud = level > max(MIN_LEVEL, floor * 3) * if (echo) 4 else 1
        if (!talking && !loud && !echo) floor = (floor * 0.98 + level * 0.02).coerceIn(20.0, 2000.0)
        if (loud) { loudMs += ms; quietMs = 0.0; resting = false } else { quietMs += ms; if (quietMs > GAP_MS) loudMs = 0.0 }
        if (!talking && loudMs >= START_MS) { talking = true; started() }
        if (talking && !resting && quietMs >= PAUSE_MS) { resting = true; paused() }
        if (talking && quietMs >= END_MS) { talking = false; loudMs = 0.0; ended() }
    }

    fun reset() {
        talking = false
        loudMs = 0.0
        quietMs = 0.0
    }

    private companion object {
        const val MIN_LEVEL = 450.0
        const val START_MS = 120.0
        const val GAP_MS = 80.0
        const val END_MS = 700.0

        /** Perhaps the end: early enough to get a new picture across before it is sure. */
        const val PAUSE_MS = 200.0
    }
}
