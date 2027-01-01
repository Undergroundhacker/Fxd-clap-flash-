package com.fxd.clapflash

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.util.Log

/** Owns the microphone on a background thread and recovers from OEM and concurrency failures. */
class AudioEngine(
    private val createDetector: (sampleRate: Int) -> ClapDetector,
    private val onState: (State) -> Unit,
) {
    sealed class State {
        object Listening : State()
        object Silenced : State()
        object NoPermission : State()
        data class Retrying(val seconds: Int) : State()
    }

    @Volatile private var running = false
    @Volatile private var record: AudioRecord? = null
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "clap-audio").also { it.start() }
    }

    fun stop() {
        running = false
        runCatching { record?.stop() } // unblocks read()
        thread?.interrupt()
        runCatching { thread?.join(1000) }
        thread = null
    }

    private fun loop() {
        var backoffSeconds = 1
        while (running) {
            try {
                val opened = openRecorder()
                if (opened != null) {
                    val (recorder, rate) = opened
                    record = recorder
                    try {
                        recorder.startRecording()
                        if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            if (readUntilFailure(recorder, rate)) backoffSeconds = 1
                        }
                    } finally {
                        record = null
                        runCatching { recorder.stop() }
                        runCatching { recorder.release() }
                    }
                }
            } catch (e: SecurityException) {
                Log.e(TAG, "Microphone permission lost", e)
                onState(State.NoPermission)
                running = false
            } catch (e: Exception) {
                Log.w(TAG, "Audio capture failed", e)
            }

            if (!running) break
            onState(State.Retrying(backoffSeconds))
            try {
                Thread.sleep(backoffSeconds * 1000L)
            } catch (e: InterruptedException) {
                break
            }
            backoffSeconds = (backoffSeconds * 2).coerceAtMost(30)
        }
    }

    /** Returns true if any audio was read, so the retry delay can reset. */
    private fun readUntilFailure(recorder: AudioRecord, rate: Int): Boolean {
        val detector = createDetector(rate)
        val buffer = ShortArray(rate / 50) // 20 ms
        var readAny = false
        var zeroReads = 0
        var reads = 0
        var silenced = false
        onState(State.Listening)

        while (running) {
            val n = recorder.read(buffer, 0, buffer.size)
            if (n <= 0) {
                Log.w(TAG, "AudioRecord.read returned $n")
                break
            }
            readAny = true
            zeroReads = if ((0 until n).all { buffer[it].toInt() == 0 }) zeroReads + 1 else 0

            if (++reads % 25 == 0) { // every 500 ms
                val systemSilenced = Build.VERSION.SDK_INT >= 29 &&
                    recorder.activeRecordingConfiguration?.isClientSilenced == true
                val nowSilenced = systemSilenced || zeroReads > 250
                if (nowSilenced != silenced) {
                    silenced = nowSilenced
                    onState(if (silenced) State.Silenced else State.Listening)
                }
            }
            if (zeroReads > 1500) break // 30 s of pure zeros: reopen the mic
            detector.process(buffer, n)
        }
        return readAny
    }

    @SuppressLint("MissingPermission") // The service checks it; SecurityException is handled.
    private fun openRecorder(): Pair<AudioRecord, Int>? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        for (rate in intArrayOf(16000, 44100, 48000)) {
            val minSize = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minSize <= 0) continue
            for (source in sources) {
                var candidate: AudioRecord? = null
                try {
                    candidate = AudioRecord(
                        source, rate, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, maxOf(minSize * 2, rate / 5),
                    )
                    if (candidate.state == AudioRecord.STATE_INITIALIZED) return candidate to rate
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Rejected rate=$rate source=$source", e)
                } catch (e: UnsupportedOperationException) {
                    Log.w(TAG, "Unsupported rate=$rate source=$source", e)
                }
                candidate?.release()
            }
        }
        return null
    }

    private companion object {
        const val TAG = "FxdAudio"
    }
}
