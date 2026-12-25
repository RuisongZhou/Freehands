package dev.freehands

import dev.freehands.live.Ear
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.sin

class EarTest {
    private val heard = StringBuilder()
    private val ear = Ear({ heard.append("[") }, { heard.append("]") })
    private fun play(ms: Int, level: Int, echo: Boolean = false) = repeat(ms / 10) { block ->
        ear.hear(ShortArray(160) { (level * sin((block * 160 + it) * 0.2)).toInt().toShort() }, 16_000, echo)
    }

    @Test fun oneSentenceIsOneTurnEvenWithPauses() {
        play(500, 40); play(600, 5000); play(400, 40); play(600, 5000); play(900, 40)
        assertEquals("[]", heard.toString())
    }

    @Test fun aClickOrAQuietRoomIsNothing() {
        play(2000, 200); play(60, 9000); play(1000, 200)
        assertEquals("", heard.toString())
    }

    @Test fun thePhonesOwnVoiceDoesNotInterruptIt() {
        play(500, 40); play(1000, 1500, echo = true)
        assertEquals("", heard.toString())
        play(500, 12000, echo = true)
        assertEquals("[", heard.toString())
    }
}
