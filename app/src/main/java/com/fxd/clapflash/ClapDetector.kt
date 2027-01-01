package com.fxd.clapflash

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * minPeak: absolute floor for a clap peak (0..1 of full scale).
 * floorRatio: how far the peak must rise above the adaptive noise floor.
 * minBrightness: share of high-frequency energy; rejects thumps and rumble.
 */
enum class Sensitivity(val minPeak: Float, val floorRatio: Float, val minBrightness: Float) {
    LOW(0.30f, 8f, 0.30f),
    MEDIUM(0.16f, 5f, 0.20f),
    HIGH(0.08f, 3.5f, 0.12f);

    companion object {
        fun fromIndex(index: Int): Sensitivity = entries.getOrElse(index) { MEDIUM }
    }
}

data class ClapConfig(
    val minGapMs: Long = 160,
    val maxGapMs: Long = 650,
    val cooldownMs: Long = 900,
    /** A clap must die away within this time, which rejects speech and music. */
    val decayWindowMs: Long = 150,
    val decayRatio: Float = 0.35f,
)

/**
 * Pure Kotlin double-clap detector for 16-bit mono PCM (no Android imports, so it is unit tested).
 * Time is counted from samples, not the wall clock. Call [process] from one thread only.
 */
class ClapDetector(
    sampleRate: Int,
    private val sensitivity: () -> Sensitivity,
    private val config: ClapConfig = ClapConfig(),
    private val onClap: () -> Unit = {},
    private val onLevel: (level: Float, noiseFloor: Float) -> Unit = { _, _ -> },
    private val onDoubleClap: () -> Unit,
) {
    private val frameSize = sampleRate / 100 // 10 ms
    private val history = FloatArray(max(1, (sampleRate + 8000) / 16000))
    private var historyIndex = 0

    private var count = 0
    private var peak = 0f
    private var energy = 0.0
    private var diffEnergy = 0.0

    private var nowMs = 0L
    private var noiseFloor = 0.01f
    private var previousRms = 0f
    private var olderRms = 0f

    private var candidateStartMs = -1L
    private var candidatePeakRms = 0f
    private var candidateFrames = 0

    private var firstClapMs = -1L
    private var cooldownUntilMs = 0L

    fun process(samples: ShortArray, length: Int) {
        for (i in 0 until length.coerceIn(0, samples.size)) {
            val x = samples[i] / 32768f
            // Differencing over a fixed time lag keeps "brightness" similar at every sample rate.
            val diff = x - history[historyIndex]
            history[historyIndex] = x
            historyIndex = (historyIndex + 1) % history.size
            peak = max(peak, abs(x))
            energy += (x * x).toDouble()
            diffEnergy += (diff * diff).toDouble()
            if (++count == frameSize) finishFrame()
        }
    }

    private fun finishFrame() {
        val rms = sqrt(energy / count).toFloat()
        val brightness = if (energy > 0) (diffEnergy / energy).toFloat() else 0f
        val framePeak = peak
        count = 0
        peak = 0f
        energy = 0.0
        diffEnergy = 0.0
        nowMs += 10

        if (candidateStartMs >= 0) trackCandidate(rms) else lookForOnset(rms, framePeak, brightness)

        if (firstClapMs >= 0 && candidateStartMs < 0 && nowMs - firstClapMs > config.maxGapMs) {
            firstClapMs = -1L
        }
        olderRms = previousRms
        previousRms = rms
        onLevel(framePeak, noiseFloor)
    }

    private fun lookForOnset(rms: Float, framePeak: Float, brightness: Float) {
        val s = sensitivity()
        val isOnset = framePeak >= s.minPeak &&
            framePeak >= noiseFloor * s.floorRatio &&
            rms >= noiseFloor * s.floorRatio * 0.5f &&
            rms >= minOf(previousRms, olderRms) * 2f &&
            framePeak >= rms * 1.8f &&
            brightness >= s.minBrightness
        if (isOnset) {
            candidateStartMs = nowMs
            candidatePeakRms = rms
            candidateFrames = 0
        } else {
            // Falls quickly, rises slowly, so claps barely lift the floor.
            val rate = if (rms < noiseFloor) 0.2f else 0.01f
            noiseFloor = (noiseFloor + (rms - noiseFloor) * rate).coerceIn(0.002f, 0.25f)
        }
    }

    private fun trackCandidate(rms: Float) {
        candidateFrames++
        if (candidateFrames <= 2) candidatePeakRms = max(candidatePeakRms, rms)
        val quiet = max(candidatePeakRms * config.decayRatio, noiseFloor * 1.5f)
        if (candidateFrames >= 2 && rms <= quiet) {
            val start = candidateStartMs
            candidateStartMs = -1L
            registerClap(start)
        } else if (candidateFrames * 10L >= config.decayWindowMs) {
            // Sustained sound: not a clap, and it breaks any pending pair.
            candidateStartMs = -1L
            firstClapMs = -1L
        }
    }

    private fun registerClap(atMs: Long) {
        if (atMs < cooldownUntilMs) return
        val gap = atMs - firstClapMs
        when {
            firstClapMs < 0 || gap > config.maxGapMs -> {
                firstClapMs = atMs
                onClap()
            }
            gap >= config.minGapMs -> {
                firstClapMs = -1L
                cooldownUntilMs = atMs + config.cooldownMs
                onClap()
                onDoubleClap()
            }
            // Shorter gaps are echoes of the first clap and are ignored.
        }
    }
}
