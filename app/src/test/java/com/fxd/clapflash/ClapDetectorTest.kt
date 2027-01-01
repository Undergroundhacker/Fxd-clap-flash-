package com.fxd.clapflash

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

class ClapDetectorTest {

    private class Signal(val rate: Int, seconds: Double = 3.0) {
        private val random = Random(7)
        val data = FloatArray((rate * seconds).toInt()) { (random.nextFloat() - 0.5f) * 0.006f }

        fun clap(atMs: Int, amplitude: Float = 0.7f) = add(atMs, 120) { t ->
            (random.nextFloat() * 2 - 1) * amplitude * exp(-t / 0.012).toFloat()
        }

        fun thud(atMs: Int) = add(atMs, 120) { t ->
            (0.8 * sin(2 * PI * 120 * t) * exp(-t / 0.03)).toFloat()
        }

        fun noise(atMs: Int, lengthMs: Int) = add(atMs, lengthMs) { (random.nextFloat() * 2 - 1) * 0.5f }

        private fun add(atMs: Int, lengthMs: Int, wave: (Double) -> Float) = apply {
            val start = rate * atMs / 1000
            for (i in 0 until rate * lengthMs / 1000) {
                if (start + i < data.size) data[start + i] += wave(i.toDouble() / rate)
            }
        }

        fun doubles(sensitivity: Sensitivity = Sensitivity.MEDIUM): Int {
            var found = 0
            val detector = ClapDetector(rate, { sensitivity }) { found++ }
            val pcm = ShortArray(data.size) { (data[it].coerceIn(-1f, 1f) * 32767).toInt().toShort() }
            val chunk = 333 // deliberately not a multiple of the frame size
            var offset = 0
            while (offset < pcm.size) {
                val n = minOf(chunk, pcm.size - offset)
                detector.process(pcm.copyOfRange(offset, offset + n), n)
                offset += n
            }
            return found
        }
    }

    @Test fun doubleClapTriggersAtEveryRateAndSensitivity() {
        for (rate in listOf(16000, 44100, 48000)) {
            for (s in Sensitivity.entries) {
                assertEquals("$rate $s", 1, Signal(rate).clap(500).clap(850).doubles(s))
            }
        }
    }

    @Test fun gapLimitsAreRespected() {
        assertEquals(1, Signal(16000).clap(500).clap(700).doubles())
        assertEquals(1, Signal(16000).clap(500).clap(1100).doubles())
        assertEquals(0, Signal(16000).clap(500).clap(600).doubles())
        assertEquals(0, Signal(16000).clap(500).clap(1400).doubles())
    }

    @Test fun singleClapAndSilenceDoNothing() {
        assertEquals(0, Signal(16000).doubles(Sensitivity.HIGH))
        assertEquals(0, Signal(16000).clap(500).doubles(Sensitivity.HIGH))
    }

    @Test fun thudsAndSustainedNoiseAreRejected() {
        assertEquals(0, Signal(16000).thud(500).thud(850).doubles())
        assertEquals(0, Signal(16000).noise(500, 250).noise(900, 250).doubles())
    }

    @Test fun cooldownPreventsImmediateRetrigger() {
        assertEquals(1, Signal(16000).clap(500).clap(800).clap(1100).clap(1400).doubles())
        assertEquals(2, Signal(16000, 4.0).clap(500).clap(850).clap(2200).clap(2550).doubles())
    }
}
