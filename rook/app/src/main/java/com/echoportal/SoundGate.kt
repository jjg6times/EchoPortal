package com.echoportal

import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Tiny on-device "is this a steady background bed?" detector.
 *
 * It feeds both the wake word and the voice recorder. Music/TV is usually continuous, with a fairly
 * stable RMS and spectral shape; speech has attacks and pauses. When a bed is detected we do not
 * mute the mic — we raise the wake threshold and the VAD floor, so a real voice still wins but a
 * song cannot open a turn by itself.
 *
 * No model, account, key, or network call: just RMS / zero-crossing / brightness over a rolling
 * window of 16 kHz mono frames.
 */
internal class SoundGate(
    private val sampleRate: Int = 16_000,
    private val frameMs: Int = 20,
) {
    data class Frame(val rms: Float, val zcr: Float, val bright: Float)

    private data class Sample(
        val rms: Float,
        val zcr: Float,
        val bright: Float,
        val active: Boolean,
    )

    private val history = ArrayDeque<Sample>()
    private var historyMs = 0
    private var activeRunMs = 0
    private var speechRunMs = 0

    private var bedRms = 0f
    private var bedZcr = 0f
    private var bedBright = 0f
    private var music = false

    val musicBed: Boolean get() = music
    val backgroundRms: Float get() = bedRms

    fun reset() {
        history.clear()
        historyMs = 0
        activeRunMs = 0
        speechRunMs = 0
        bedRms = 0f
        bedZcr = 0f
        bedBright = 0f
        music = false
    }

    /** Consume one PCM16 mono frame and return its features. */
    fun note(pcm: ShortArray): Frame {
        val n = pcm.size
        if (n == 0) return Frame(0f, 0f, 0f)

        var sum = 0.0
        var absSum = 0.0
        var diff = 0.0
        var crossings = 0
        var prev = 0
        for (sample in pcm) {
            val v = sample.toInt()
            sum += v.toDouble() * v
            absSum += abs(v)
            diff += abs(v - prev)
            if ((v >= 0 && prev < 0) || (v < 0 && prev >= 0)) crossings++
            prev = v
        }

        val count = n.toDouble()
        val frame = Frame(
            rms = (sqrt(sum / count) / 32768.0).toFloat(),
            zcr = crossings.toFloat() / n,
            // |sample - previous| / |sample| is a cheap high-frequency proxy. Noise/percussion is
            // bright (~2); a smooth tonal bed is darker. A voice usually shifts this away from bed.
            bright = (diff / count).toFloat() / ((absSum / count).toFloat() + 1f),
        )

        val active = frame.rms > QUIET_RMS
        history.addLast(Sample(frame.rms, frame.zcr, frame.bright, active))
        historyMs += frameMs
        while (historyMs > HISTORY_MS && history.size > 1) {
            history.removeFirst()
            historyMs -= frameMs
        }
        activeRunMs = if (active) activeRunMs + frameMs else 0
        updateBed()
        return frame
    }

    /**
     * True when this frame looks like a voice rather than the detected bed. With no bed, this keeps
     * the original RMS VAD. With a bed, require the voice to be clearly above it for a short run so
     * percussion does not count as speech.
     */
    fun speechLikely(frame: Frame): Boolean {
        val threshold = if (music) max(BASE_SPEECH_RMS, bedRms * OVER_BED) else BASE_SPEECH_RMS
        if (frame.rms <= threshold) {
            speechRunMs = 0
            return false
        }
        if (!music) return true

        val louder = frame.rms >= bedRms * 2f
        val brighter = frame.bright >= bedBright * 1.12f
        val differentZcr = frame.zcr >= bedZcr * 1.12f || frame.zcr <= bedZcr * 0.88f
        speechRunMs = if (louder || brighter || differentZcr) speechRunMs + frameMs else 0
        return speechRunMs >= SPEECH_HOLD_MS
    }

    private fun updateBed() {
        val minFrames = max(1, MIN_BED_MS / frameMs)
        if (history.size < minFrames) {
            music = false
            return
        }

        var activeCount = 0
        var sum = 0.0
        var sumSq = 0.0
        var zcrSum = 0.0
        var brightSum = 0.0
        for (s in history) {
            if (!s.active) continue
            activeCount++
            sum += s.rms
            sumSq += s.rms.toDouble() * s.rms
            zcrSum += s.zcr
            brightSum += s.bright
        }
        if (activeCount == 0) {
            music = false
            bedRms = 0f
            bedZcr = 0f
            bedBright = 0f
            return
        }

        val mean = (sum / activeCount).toFloat()
        val variance = max(0.0, sumSq / activeCount - mean.toDouble() * mean)
        val cv = sqrt(variance).toFloat() / max(mean, 1e-6f)
        val activeFraction = activeCount.toFloat() / history.size
        music = activeRunMs >= MIN_BED_MS &&
            activeFraction >= 0.85f &&
            cv <= 0.65f &&
            mean >= 0.0012f

        if (music) {
            // A floor, not the mean, so quiet passages do not mask a normal speaking voice.
            bedRms = mean * 0.75f
            bedZcr = (zcrSum / activeCount).toFloat()
            bedBright = (brightSum / activeCount).toFloat()
        } else {
            bedRms = 0f
            bedZcr = 0f
            bedBright = 0f
        }
    }

    companion object {
        private const val QUIET_RMS = 0.0006f
        private const val BASE_SPEECH_RMS = 0.0025f
        private const val HISTORY_MS = 3_000
        private const val MIN_BED_MS = 1_200
        private const val OVER_BED = 1.55f
        private const val SPEECH_HOLD_MS = 200
    }
}
