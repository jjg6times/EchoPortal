package com.echoportal

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.nio.FloatBuffer
import kotlin.math.min

private const val TAG = "EchoPortal.Wake"

/**
 * "Jarvis" wake word, detected entirely on the Spot with the Apache-2.0 openWakeWord models.
 *
 * There is no account, key, or network validation. The three ONNX models ship in the APK assets.
 * This class owns the microphone only while it is listening; VoiceFace calls [suspendForVoice]
 * before it opens its own AudioRecord and [resumeAfterVoice] after it releases it.
 */
class WakeWord(
    private val ctx: Context,
    private val onWake: () -> Unit,
    private val onError: (String) -> Unit = {},
    /** True while Android reports media playback; tightens detection without muting the mic. */
    private val mediaActive: () -> Boolean = { false },
) {
    private val main = Handler(Looper.getMainLooper())
    private var engine: OpenWake? = null
    private var recorder: AudioRecord? = null
    private var readThread: Thread? = null
    @Volatile private var reading = false

    private var enabled = false
    private var listening = false
    private var visible = false      // activity resumed
    // A voice recording and spoken reply playback both need the mic to themselves. Track them
    // separately so one ending cannot resume listening while the other is still using it.
    private val busyReasons = mutableSetOf<String>()
    private var building = false
    private var errorReported = false
    private var gen = 0

    val isListening: Boolean get() = listening
    /** True when the offline engine is enabled (it may still be loading its models). */
    val isEnabled: Boolean get() = enabled
    private val canListen get() = enabled && visible && busyReasons.isEmpty()

    /** Apply the saved on/off setting. The access-key argument is kept for API compatibility only. */
    @Suppress("UNUSED_PARAMETER")
    fun apply(_accessKey: String, on: Boolean, force: Boolean = false) {
        visible = true
        enabled = on
        if (force) errorReported = false
        ensure()
    }

    /** The activity is no longer visible. Faces release the mic here, so clear stale busy flags too. */
    fun pause() { visible = false; busyReasons.clear(); stop() }

    /** A voice session needs the microphone. This must release it before returning. */
    fun suspendForVoice() { busyReasons += "voice"; stop() }

    /** The voice session finished; listen for "Jarvis" again. */
    fun resumeAfterVoice() { busyReasons -= "voice"; ensure() }

    /** Jarvis is speaking. Ignore its own audio until playback finishes. */
    fun suspendForSpeech() { busyReasons += "speech"; stop() }

    /** Playback finished. A delay in the caller also covers speaker/VOIP echo. */
    fun resumeAfterSpeech() { busyReasons -= "speech"; ensure() }

    fun release() {
        stop()
        gen++
        val old = engine
        engine = null
        if (old != null) Thread({ old.close() }, "oww-close").start()
    }

    private fun ensure() {
        if (!enabled) { stop(); return }
        if (engine == null) { build(); return }
        if (canListen) start() else stop()
    }

    private fun build() {
        if (building) return
        building = true
        val myGen = ++gen
        Thread({
            var built: OpenWake? = null
            var failure: String? = null
            try {
                built = OpenWake(ctx.applicationContext)
            } catch (e: Exception) {
                failure = e.message ?: "offline wake models failed to load"
                Log.w(TAG, "unavailable: $failure")
            }
            main.post {
                building = false
                if (myGen != gen) {
                    built?.let { old -> Thread({ old.close() }, "oww-close-stale").start() }
                    return@post
                }
                if (built != null) {
                    engine = built
                    Log.i(TAG, "Jarvis ready (offline openWakeWord)")
                    ensure()
                } else {
                    enabled = false
                    if (!errorReported) {
                        errorReported = true
                        onError(failure ?: "wake word failed")
                    }
                }
            }
        }, "oww-build").start()
    }

    private fun start() {
        val e = engine ?: return
        if (listening) return
        if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            reportError("microphone permission missing")
            return
        }
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, ENCODING)
        if (min <= 0) { reportError("microphone unavailable"); return }
        val r = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE, CHANNEL_CONFIG, ENCODING,
                maxOf(min, CHUNK_BYTES * 2),
            )
        } catch (ex: Exception) {
            reportError("mic: ${ex.message}")
            return
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            try { r.release() } catch (_: Exception) {}
            reportError("mic init failed")
            return
        }

        e.reset()
        recorder = r
        reading = true
        val myGen = gen
        try {
            r.startRecording()
        } catch (ex: Exception) {
            reading = false
            try { r.release() } catch (_: Exception) {}
            recorder = null
            reportError("mic start: ${ex.message}")
            return
        }
        listening = true
        readThread = Thread({
            val chunk = ByteArray(CHUNK_BYTES)
            var filled = 0
            while (reading) {
                val n = try {
                    r.read(chunk, filled, chunk.size - filled)
                } catch (ex: Exception) {
                    Log.w(TAG, "mic read failed: ${ex.message}")
                    reportError("mic read failed")
                    break
                }
                if (n > 0) {
                    filled += n
                    if (filled == chunk.size) {
                        filled = 0
                        if (e.process(decodePcm(chunk), deviceMediaActive())) {
                            main.post {
                                if (myGen == gen && listening && canListen) onWake()
                            }
                        }
                    }
                } else if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_BAD_VALUE) {
                    reportError("mic read error $n")
                    break
                }
            }
        }, "oww-listen").also { it.start() }
        Log.i(TAG, "listening for Jarvis")
    }

    private fun stop() {
        reading = false
        listening = false
        val t = readThread
        readThread = null
        val r = recorder
        recorder = null
        if (r != null) {
            try { r.stop() } catch (e: Exception) { Log.w(TAG, "mic stop: ${e.message}") }
        }
        if (t != null) {
            try { t.join(300) } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
        }
        if (r != null) {
            try { r.release() } catch (e: Exception) { Log.w(TAG, "mic release: ${e.message}") }
        }
    }

    private fun reportError(msg: String) {
        main.post {
            if (!errorReported) {
                errorReported = true
                onError(msg)
            }
        }
    }

    private fun deviceMediaActive(): Boolean = try {
        mediaActive()
    } catch (_: Exception) {
        false
    }

    private fun decodePcm(bytes: ByteArray): ShortArray = ShortArray(CHUNK_SAMPLES) { i ->
        ((bytes[2 * i + 1].toInt() shl 8) or (bytes[2 * i].toInt() and 0xff)).toShort()
    }

    /** One 16 kHz mono PCM16 AudioRecord at a time; whole feature pipeline is single-threaded. */
    private class OpenWake(ctx: Context) {
        private val env = OrtEnvironment.getEnvironment()
        private val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
        }
        private val melSession: OrtSession
        private val embeddingSession: OrtSession
        private val classifierSession: OrtSession
        private val seedEmbedding: FloatArray

        private val raw = ShortArray(RAW_MAX)
        private var rawPos = 0
        private var rawCount = 0

        private val melRows = Array(MEL_MAX) { FloatArray(MEL_BINS) }
        private var melPos = 0
        private var melCount = 0

        private val features = Array(FEATURE_MAX) { FloatArray(EMBED_DIM) }
        private var featurePos = 0
        private var featureCount = 0

        private var frames = 0
        private var above = 0
        private var lastDetect = 0L
        private val soundGate = SoundGate(frameMs = FRAME_MS)

        init {
            val assets = ctx.assets
            melSession = env.createSession(assets.open("melspectrogram.onnx").use { it.readBytes() }, options)
            embeddingSession = env.createSession(assets.open("embedding_model.onnx").use { it.readBytes() }, options)
            classifierSession = env.createSession(assets.open("hey_jarvis_v0.1.onnx").use { it.readBytes() }, options)
            seedEmbedding = run(
                embeddingSession, "input_1",
                FloatArray(MEL_WINDOW * MEL_BINS) { 1f },
                longArrayOf(1, MEL_WINDOW.toLong(), MEL_BINS.toLong(), 1),
            )
            reset()
        }

        /** Clear streaming state. Cheap: the seed embedding was computed while models were loaded. */
        fun reset() {
            rawPos = 0; rawCount = 0
            melPos = 0; melCount = 0
            for (i in 0 until MEL_WINDOW) {
                java.util.Arrays.fill(melRows[melPos], 1f)
                melPos = (melPos + 1) % MEL_MAX
                melCount++
            }
            featurePos = 0
            featureCount = FEATURE_MAX
            for (row in features) System.arraycopy(seedEmbedding, 0, row, 0, EMBED_DIM)
            frames = 0; above = 0; lastDetect = 0L
            soundGate.reset()
        }

        /** Feed exactly 1280 samples (80 ms). Returns true only on a debounced detection. */
        fun process(pcm: ShortArray, mediaActive: Boolean): Boolean {
            val frame = soundGate.note(pcm)
            appendRaw(pcm)

            // openWakeWord recomputes the mel from the last 80 ms plus 30 ms of lookahead.
            val melInput = rawTail(CHUNK_SAMPLES + 480)
            val melOut = run(
                melSession, "input", melInput,
                longArrayOf(1, melInput.size.toLong()),
            )
            appendMel(melOut, melOut.size / MEL_BINS)

            // One new speech embedding per 80 ms frame, from the last 76 mel frames.
            val embedding = run(
                embeddingSession, "input_1", melWindow(MEL_WINDOW),
                longArrayOf(1, MEL_WINDOW.toLong(), MEL_BINS.toLong(), 1),
            )
            appendFeature(embedding)

            val score = run(
                classifierSession, "x.1", featureWindow(CLASSIFIER_FRAMES),
                longArrayOf(1, CLASSIFIER_FRAMES.toLong(), EMBED_DIM.toLong()),
            )[0]

            frames++
            if (frames <= 5) return false          // model initialization frames, per openWakeWord

            // Music/TV from the speaker or the room is not a command. Keep listening, but require a
            // louder score and a voice-like rise above the bed before opening the mic.
            val background = soundGate.musicBed || mediaActive
            val scoreNeeded = if (background) MUSIC_THRESHOLD else THRESHOLD
            val patienceNeeded = if (background) MUSIC_PATIENCE else PATIENCE
            val speechOk = soundGate.speechLikely(frame)
            val voiceOk = !background || speechOk
            above = if (score >= scoreNeeded && voiceOk) above + 1 else 0
            if (background && score >= THRESHOLD && !voiceOk && frames % 12 == 0)
                Log.i(TAG, "Jarvis ignored (background audio)")
            val now = SystemClock.elapsedRealtime()
            if (above >= patienceNeeded && now - lastDetect >= DEBOUNCE_MS) {
                lastDetect = now
                above = 0
                Log.i(TAG, "Jarvis detected (score=$score)")
                return true
            }
            return false
        }

        fun close() {
            for (s in arrayOf(melSession, embeddingSession, classifierSession)) {
                try { s.close() } catch (e: Exception) { Log.w(TAG, "session close: ${e.message}") }
            }
            try { options.close() } catch (e: Exception) { Log.w(TAG, "options close: ${e.message}") }
        }

        private fun appendRaw(pcm: ShortArray) {
            for (s in pcm) {
                raw[rawPos] = s
                rawPos = (rawPos + 1) % RAW_MAX
                if (rawCount < RAW_MAX) rawCount++
            }
        }

        /** Last [count] samples, newest last; zero-padded if the stream just started. */
        private fun rawTail(count: Int): FloatArray {
            val n = min(count, rawCount)
            val out = FloatArray(count)
            var idx = (rawPos - n + RAW_MAX) % RAW_MAX
            for (i in count - n until count) {
                out[i] = raw[idx] * GAIN
                idx = (idx + 1) % RAW_MAX
            }
            return out
        }

        private fun appendMel(spec: FloatArray, frameCount: Int) {
            for (f in 0 until frameCount) {
                val row = melRows[melPos]
                val base = f * MEL_BINS
                for (b in 0 until MEL_BINS) row[b] = spec[base + b] / 10f + 2f
                melPos = (melPos + 1) % MEL_MAX
                melCount++
            }
        }

        private fun melWindow(rows: Int): FloatArray {
            val out = FloatArray(rows * MEL_BINS)
            var idx = (melPos - rows + MEL_MAX) % MEL_MAX
            for (r in 0 until rows) {
                System.arraycopy(melRows[idx], 0, out, r * MEL_BINS, MEL_BINS)
                idx = (idx + 1) % MEL_MAX
            }
            return out
        }

        private fun appendFeature(vec: FloatArray) {
            System.arraycopy(vec, 0, features[featurePos], 0, EMBED_DIM)
            featurePos = (featurePos + 1) % FEATURE_MAX
            if (featureCount < FEATURE_MAX) featureCount++
        }

        private fun featureWindow(rows: Int): FloatArray {
            val out = FloatArray(rows * EMBED_DIM)
            var idx = (featurePos - rows + FEATURE_MAX) % FEATURE_MAX
            for (r in 0 until rows) {
                System.arraycopy(features[idx], 0, out, r * EMBED_DIM, EMBED_DIM)
                idx = (idx + 1) % FEATURE_MAX
            }
            return out
        }

        private fun run(
            session: OrtSession,
            inputName: String,
            input: FloatArray,
            shape: LongArray,
        ): FloatArray {
            val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), shape)
            val result = session.run(mapOf(inputName to tensor))
            try {
                val out = result[0] as OnnxTensor
                val count = out.info.shape.fold(1L) { a, b -> a * b }.toInt()
                val buffer = out.floatBuffer
                return FloatArray(count) { buffer.get() }
            } finally {
                result.close()
                tensor.close()
            }
        }

        companion object {
            private const val CHUNK_SAMPLES = 1280
            private const val FRAME_MS = 80
            private const val RAW_MAX = 16000           // 10 s of raw audio, like openWakeWord
            private const val MEL_BINS = 32
            private const val MEL_MAX = 970             // 10 s of mel frames
            private const val MEL_WINDOW = 76
            private const val EMBED_DIM = 96
            private const val FEATURE_MAX = 120         // ~10 s of embeddings
            private const val CLASSIFIER_FRAMES = 16
            private const val THRESHOLD = 0.55f         // bare "Jarvis" scores ~0.99; 0.35 caused false wakes
            private const val PATIENCE = 3              // three consecutive 80 ms frames
            private const val MUSIC_THRESHOLD = 0.72f   // stricter while a music/TV bed is present
            private const val MUSIC_PATIENCE = 4        // ~320 ms of voice-like, high-score frames
            private const val DEBOUNCE_MS = 1500L
            private const val GAIN = 1f                 // Spot mic array is quiet; tune here if needed
        }
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val CHUNK_SAMPLES = 1280
        private const val CHUNK_BYTES = CHUNK_SAMPLES * 2
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    }
}
