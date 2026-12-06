package com.voiceagent.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import com.voiceagent.config.PipelineConfig
import com.voiceagent.config.WakeSensitivity
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

data class LocalWakeMatch(
    val keyword: String,
    val latencyMs: Long
)

data class WakeDebugSnapshot(
    val gateState: String = "IDLE",
    val vadSpeech: Boolean = false,
    val rms: Float = 0f,
    val gain: Float = 1f,
    val heardText: String = "",
    val lastHeardText: String = "",
    val framesFed: Long = 0L,
    val updatedAtMs: Long = 0L
)

/**
 * 100% offline 16 kHz / 16-bit PCM wake-word engine powered by a custom-trained
 * openWakeWord ONNX pipeline (`melspectrogram.onnx` -> `embedding_model.onnx` -> `sarah.onnx`):
 *
 * - **Stage 1 (0% ONNX CPU while silent):** Maintains a 2.0 s pre-speech ring buffer while `IDLE`.
 * - **Stage 2 (Streaming OWW embeddings + classifier):** On speech onset, warms the 76-frame mel
 *   and 16-frame speech-embedding buffers using the 2.0 s pre-speech window, then scores every
 *   80 ms (`1280`-sample) step for `"Sarah"` (start, middle, end of sentence, or standalone).
 */
class LocalWakeWordEngine(context: Context) {
    companion object {
        private const val MODEL_DIR = "wakeword/oww"
        private const val MEL_ASSET = "$MODEL_DIR/melspectrogram.onnx"
        private const val EMB_ASSET = "$MODEL_DIR/embedding_model.onnx"
        private const val CLS_ASSET = "$MODEL_DIR/sarah.onnx"

        private const val SAMPLE_RATE_HZ = 16_000
        private const val FRAME_MS = 32L
        private const val PRE_SPEECH_SAMPLES = 32_000 // 2.0 s @ 16 kHz for OWW warm-up
        private const val HANGOVER_SILENCE_MS = 650L
        private const val COOLDOWN_MS = 1400L

        private const val OWW_STEP_SAMPLES = 1280 // 80 ms
        private const val OWW_TAIL_SAMPLES = 480  // 30 ms context overlap
        private const val OWW_MEL_WINDOW = OWW_TAIL_SAMPLES + OWW_STEP_SAMPLES // 1760
        private const val MEL_BUFFER_FRAMES = 76
        private const val MEL_BINS = 32
        private const val EMB_BUFFER_FRAMES = 16
        private const val EMB_DIM = 96

        private const val TARGET_QUIET_WAKE_RMS = 0.045f
        private const val MAX_LOW_VOICE_GAIN = 6.0f
        private const val MAX_STREAM_GAIN = 2.5f
        private const val MIN_GAIN_RMS_FLOOR = 0.0010f
        private const val QUIET_RMS_CEILING = 0.035f

        private val PRIMARY_WAKE_WORDS = setOf("sarah", "sara")
        private val RELAXED_WAKE_WORDS = setOf(
            "sarah", "sara", "sarrah", "sarra", "sahra",
            "sera", "serah", "saira", "sada", "isada", "saddo", "zada"
        )
        private val HEY_PREFIX_WORDS = setOf("hey", "he", "h")
        private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

        internal fun owwThresholdForSensitivity(sensitivity: WakeSensitivity): Float {
            return when (sensitivity) {
                WakeSensitivity.STRICT -> 0.94f
                WakeSensitivity.BALANCED -> 0.90f
                WakeSensitivity.HIGH_PICKUP -> 0.75f
            }
        }

        internal fun matchesKeywordText(raw: String): Boolean = raw.trim().isNotEmpty()

        internal fun normalizeDetectedKeyword(raw: String): String {
            val cleaned = raw.trim().removePrefix("@").replace('_', ' ').trim().lowercase()
            return if (cleaned.isEmpty()) "sarah" else cleaned
        }

        internal fun kwsParamsForSensitivity(sensitivity: WakeSensitivity): Pair<Float, Float> {
            return when (sensitivity) {
                WakeSensitivity.STRICT -> 1.6f to 0.28f
                WakeSensitivity.BALANCED -> 2.6f to 0.15f
                WakeSensitivity.HIGH_PICKUP -> 3.2f to 0.10f
            }
        }

        internal fun normalizeClipForMoonshine(
            samples: FloatArray,
            targetPeak: Float = 0.65f,
            maxGain: Float = 12.0f,
            minPeakFloor: Float = 0.0005f
        ): Pair<FloatArray, Float> {
            if (samples.isEmpty()) return samples to 1.0f
            var peak = 0f
            for (s in samples) {
                val a = abs(s)
                if (a > peak) peak = a
            }
            if (peak < minPeakFloor || peak >= targetPeak) {
                return samples to 1.0f
            }
            val gain = (targetPeak / peak).coerceIn(1.0f, maxGain)
            if (gain <= 1.02f) return samples to 1.0f
            val out = FloatArray(samples.size)
            for (i in samples.indices) {
                out[i] = (samples[i] * gain).coerceIn(-0.98f, 0.98f)
            }
            return out to gain
        }

        internal fun matchWakeTranscript(
            rawText: String,
            sensitivity: WakeSensitivity = WakeSensitivity.BALANCED
        ): String? {
            val normalized = rawText.lowercase().replace(NON_ALNUM_REGEX, " ").trim()
            if (normalized.isEmpty()) return null
            val words = normalized.split(' ').filter { it.isNotEmpty() }
            val allowed = if (sensitivity == WakeSensitivity.STRICT) PRIMARY_WAKE_WORDS else RELAXED_WAKE_WORDS

            for (i in 0 until words.size - 1) {
                val isHey = if (sensitivity == WakeSensitivity.STRICT) {
                    words[i] == "hey"
                } else {
                    words[i] in HEY_PREFIX_WORDS
                }
                if (isHey && words[i + 1] in allowed) {
                    return "hey sarah"
                }
            }
            for (w in words) {
                if (w in allowed) {
                    return "sarah"
                }
            }
            return null
        }

        internal fun softmaxWakeProb(nonWakeLogit: Float, wakeLogit: Float): Float {
            val m = max(nonWakeLogit, wakeLogit)
            val e0 = exp((nonWakeLogit - m).toDouble())
            val e1 = exp((wakeLogit - m).toDouble())
            return (e1 / (e0 + e1)).toFloat()
        }

        internal fun frameRms(samples: FloatArray): Float {
            if (samples.isEmpty()) return 0f
            var sum = 0.0
            for (s in samples) sum += (s * s).toDouble()
            return sqrt(sum / samples.size).toFloat()
        }

        internal fun computeAdaptiveGain(
            rms: Float,
            targetRms: Float = TARGET_QUIET_WAKE_RMS,
            maxGain: Float = MAX_LOW_VOICE_GAIN,
            minRmsThreshold: Float = MIN_GAIN_RMS_FLOOR
        ): Float {
            if (rms < minRmsThreshold || rms >= QUIET_RMS_CEILING) return 1.0f
            return (targetRms / rms).coerceIn(1.0f, maxGain)
        }

        internal fun applyGainClamped(samples: FloatArray, gain: Float): FloatArray {
            if (gain <= 1.02f) return samples
            val out = FloatArray(samples.size)
            for (i in samples.indices) {
                out[i] = (samples[i] * gain).coerceIn(-0.95f, 0.95f)
            }
            return out
        }
    }

    private val appContext = context.applicationContext
    private val engineLock = Any()

    private var ortEnv: OrtEnvironment? = null
    private var melSession: OrtSession? = null
    private var embSession: OrtSession? = null
    private var clsSession: OrtSession? = null

    private var melInputName: String = "input"
    private var embInputName: String = "input_1"
    private var clsInputName: String = "input"

    @Volatile
    var isAvailable: Boolean = false
        private set

    @Volatile
    var latestDebug: WakeDebugSnapshot = WakeDebugSnapshot()
        private set

    // Stage 1 pre-speech ring (2.0 s)
    private val preSpeechRing = FloatArray(PRE_SPEECH_SAMPLES)
    private var preSpeechWriteIdx = 0
    private var preSpeechFilled = 0

    // Stage 2 OWW streaming state
    private val rawTail480 = FloatArray(OWW_TAIL_SAMPLES)
    private val melBuf = FloatArray(MEL_BUFFER_FRAMES * MEL_BINS)
    private var melFramesCollected = 0
    private val embBuf = FloatArray(EMB_BUFFER_FRAMES * EMB_DIM)
    private var embFramesCollected = 0
    private val pendingChunk = FloatArray(OWW_STEP_SAMPLES)
    private var pendingChunkCount = 0

    // Reusable scratch buffers to minimize GC pressure in audio loop
    private val melWindowScratch = FloatArray(OWW_MEL_WINDOW)
    private val melInputShape = longArrayOf(1L, OWW_MEL_WINDOW.toLong())
    private val embInputShape = longArrayOf(1L, MEL_BUFFER_FRAMES.toLong(), MEL_BINS.toLong(), 1L)
    private val clsInputShape = longArrayOf(1L, EMB_BUFFER_FRAMES.toLong(), EMB_DIM.toLong())

    private var inSpeech = false
    private var silenceMs = 0L
    private var cooldownUntilMs = 0L
    private var framesFedCount = 0L
    private var lastNonEmptyHeard = ""
    private var smoothedGain = 1.0f
    private var currentSensitivity: WakeSensitivity = WakeSensitivity.BALANCED

    init {
        initEngine()
    }

    private fun initEngine() {
        synchronized(engineLock) {
            releaseInternal()
            runCatching {
                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(2)
                    setInterOpNumThreads(1)
                }

                val melBytes = appContext.assets.open(MEL_ASSET).use { it.readBytes() }
                val embBytes = appContext.assets.open(EMB_ASSET).use { it.readBytes() }
                val clsBytes = appContext.assets.open(CLS_ASSET).use { it.readBytes() }

                val mSess = env.createSession(melBytes, opts)
                val eSess = env.createSession(embBytes, opts)
                val cSess = env.createSession(clsBytes, opts)
                opts.close()

                ortEnv = env
                melSession = mSess
                embSession = eSess
                clsSession = cSess

                melInputName = mSess.inputNames.first()
                embInputName = eSess.inputNames.first()
                clsInputName = cSess.inputNames.first()

                isAvailable = true
                val th = owwThresholdForSensitivity(currentSensitivity)
                Log.i(
                    PipelineConfig.LOG_TAG,
                    "[LocalWake] openWakeWord sarah.onnx initialized (sensitivity=${currentSensitivity.name}, threshold=$th)"
                )
            }.onFailure { err ->
                releaseInternal()
                Log.e(
                    PipelineConfig.LOG_TAG,
                    "[LocalWake] Failed to initialize openWakeWord sarah.onnx: ${err.message}",
                    err
                )
            }
        }
    }

    fun reconfigure(sensitivity: WakeSensitivity) {
        synchronized(engineLock) {
            if (sensitivity == currentSensitivity) return
            currentSensitivity = sensitivity
            val th = owwThresholdForSensitivity(sensitivity)
            Log.i(
                PipelineConfig.LOG_TAG,
                "[LocalWake] Reconfigured sensitivity=${sensitivity.name} (threshold=$th)"
            )
        }
    }

    /**
     * Stage-1 buffers 2.0 s pre-speech while `IDLE`; Stage-2 warms the streaming OWW
     * buffers on speech onset and runs mel -> embedding -> classifier every 80 ms.
     */
    fun processFrame(
        pcm16: ShortArray,
        sampleCount: Int,
        vadSpeech: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): LocalWakeMatch? {
        if (!isAvailable || sampleCount <= 0) return null

        synchronized(engineLock) {
            if (melSession == null || embSession == null || clsSession == null) return null

            val count = sampleCount.coerceAtMost(pcm16.size)
            val rawFrame = FloatArray(count)
            for (i in 0 until count) {
                rawFrame[i] = pcm16[i] / 32768.0f
            }

            val rms = frameRms(rawFrame)
            if (nowMs < cooldownUntilMs) {
                latestDebug = WakeDebugSnapshot(
                    gateState = "COOLDOWN",
                    vadSpeech = vadSpeech,
                    rms = rms,
                    gain = smoothedGain,
                    heardText = "",
                    lastHeardText = lastNonEmptyHeard,
                    framesFed = framesFedCount,
                    updatedAtMs = nowMs
                )
                return null
            }

            if (!inSpeech) {
                smoothedGain = smoothedGain * 0.85f + 1.0f * 0.15f
                if (!vadSpeech) {
                    pushPreSpeech(rawFrame)
                    latestDebug = WakeDebugSnapshot(
                        gateState = "IDLE",
                        vadSpeech = false,
                        rms = rms,
                        gain = smoothedGain,
                        heardText = "",
                        lastHeardText = lastNonEmptyHeard,
                        framesFed = framesFedCount,
                        updatedAtMs = nowMs
                    )
                    return null
                }

                // Transition IDLE -> FEED: warm up OWW mel & embedding ring with 2.0 s pre-speech
                inSpeech = true
                silenceMs = 0L
                resetOwwStreamingState()
                warmUpWithPreSpeech(drainPreSpeech())
            }

            silenceMs = if (vadSpeech) 0L else silenceMs + FRAME_MS

            val targetGain = computeAdaptiveGain(
                rms = rms,
                targetRms = TARGET_QUIET_WAKE_RMS,
                maxGain = MAX_STREAM_GAIN
            )
            smoothedGain = smoothedGain * 0.85f + targetGain * 0.15f
            val fedFrame = applyGainClamped(rawFrame, smoothedGain)

            val t0 = System.currentTimeMillis()
            var maxProb = 0f
            var offset = 0
            while (offset < fedFrame.size) {
                val toCopy = minOf(OWW_STEP_SAMPLES - pendingChunkCount, fedFrame.size - offset)
                fedFrame.copyInto(
                    destination = pendingChunk,
                    destinationOffset = pendingChunkCount,
                    startIndex = offset,
                    endIndex = offset + toCopy
                )
                pendingChunkCount += toCopy
                offset += toCopy

                if (pendingChunkCount == OWW_STEP_SAMPLES) {
                    val prob = runCatching {
                        stepOww1280(pendingChunk, runClassifier = true)
                    }.onFailure { err ->
                        Log.w(PipelineConfig.LOG_TAG, "[LocalWakeDbg] OWW step error: ${err.message}")
                    }.getOrDefault(0f)
                    if (prob > maxProb) maxProb = prob
                    framesFedCount++
                    pendingChunkCount = 0
                }
            }
            val elapsed = System.currentTimeMillis() - t0
            val threshold = owwThresholdForSensitivity(currentSensitivity)

            if (maxProb >= threshold) {
                val scoreLabel = "sarah (${"%.2f".format(maxProb)})"
                resetCaptureState()
                cooldownUntilMs = nowMs + COOLDOWN_MS
                lastNonEmptyHeard = scoreLabel
                latestDebug = WakeDebugSnapshot(
                    gateState = "HIT:sarah",
                    vadSpeech = vadSpeech,
                    rms = rms,
                    gain = smoothedGain,
                    heardText = scoreLabel,
                    lastHeardText = scoreLabel,
                    framesFed = framesFedCount,
                    updatedAtMs = nowMs
                )
                Log.i(
                    PipelineConfig.LOG_TAG,
                    "[LocalWake] OWW hit 'sarah' (score=${"%.3f".format(maxProb)} >= $threshold, gain=${"%.2f".format(smoothedGain)}, ${elapsed}ms)"
                )
                return LocalWakeMatch(keyword = "sarah", latencyMs = elapsed)
            }

            if (silenceMs >= HANGOVER_SILENCE_MS) {
                resetCaptureState()
                latestDebug = WakeDebugSnapshot(
                    gateState = "IDLE",
                    vadSpeech = vadSpeech,
                    rms = rms,
                    gain = smoothedGain,
                    heardText = "",
                    lastHeardText = lastNonEmptyHeard,
                    framesFed = framesFedCount,
                    updatedAtMs = nowMs
                )
                return null
            }

            latestDebug = WakeDebugSnapshot(
                gateState = "FEED",
                vadSpeech = vadSpeech,
                rms = rms,
                gain = smoothedGain,
                heardText = if (maxProb > 0.05f) "p=${"%.2f".format(maxProb)}" else "",
                lastHeardText = lastNonEmptyHeard,
                framesFed = framesFedCount,
                updatedAtMs = nowMs
            )
        }
        return null
    }

    private fun warmUpWithPreSpeech(preSamples: FloatArray) {
        // Always feed exactly PRE_SPEECH_SAMPLES (32,000 = 25 * 1280) left-padded with zeros
        val aligned = FloatArray(PRE_SPEECH_SAMPLES)
        if (preSamples.isNotEmpty()) {
            val copyLen = minOf(preSamples.size, PRE_SPEECH_SAMPLES)
            val srcStart = preSamples.size - copyLen
            val dstStart = PRE_SPEECH_SAMPLES - copyLen
            preSamples.copyInto(aligned, destinationOffset = dstStart, startIndex = srcStart, endIndex = preSamples.size)
        }
        val chunk = FloatArray(OWW_STEP_SAMPLES)
        var pos = 0
        while (pos + OWW_STEP_SAMPLES <= aligned.size) {
            aligned.copyInto(chunk, destinationOffset = 0, startIndex = pos, endIndex = pos + OWW_STEP_SAMPLES)
            runCatching { stepOww1280(chunk, runClassifier = false) }
            pos += OWW_STEP_SAMPLES
        }
    }

    private fun stepOww1280(chunk1280: FloatArray, runClassifier: Boolean): Float {
        val env = ortEnv ?: return 0f
        val mSess = melSession ?: return 0f
        val eSess = embSession ?: return 0f
        val cSess = clsSession ?: return 0f

        // 1. Build [1, 1760] PCM16-scaled window: [rawTail480, chunk1280] * 32767
        for (i in 0 until OWW_TAIL_SAMPLES) {
            melWindowScratch[i] = rawTail480[i] * 32767.0f
        }
        for (i in 0 until OWW_STEP_SAMPLES) {
            melWindowScratch[OWW_TAIL_SAMPLES + i] = chunk1280[i] * 32767.0f
        }
        chunk1280.copyInto(
            destination = rawTail480,
            destinationOffset = 0,
            startIndex = OWW_STEP_SAMPLES - OWW_TAIL_SAMPLES,
            endIndex = OWW_STEP_SAMPLES
        )

        // 2. Melspectrogram ONNX -> (nNew, 32) transformed by x / 10 + 2
        OnnxTensor.createTensor(env, FloatBuffer.wrap(melWindowScratch), melInputShape).use { melTensor ->
            mSess.run(mapOf(melInputName to melTensor)).use { melRes ->
                val outTensor = melRes[0] as OnnxTensor
                val fb = outTensor.floatBuffer
                val totalFloats = fb.remaining()
                val nNew = totalFloats / MEL_BINS
                if (nNew <= 0) return 0f

                val newMel = FloatArray(totalFloats)
                fb.get(newMel)
                for (i in newMel.indices) {
                    newMel[i] = (newMel[i] / 10.0f) + 2.0f
                }

                if (nNew >= MEL_BUFFER_FRAMES) {
                    val srcOffset = (nNew - MEL_BUFFER_FRAMES) * MEL_BINS
                    newMel.copyInto(
                        destination = melBuf,
                        destinationOffset = 0,
                        startIndex = srcOffset,
                        endIndex = srcOffset + MEL_BUFFER_FRAMES * MEL_BINS
                    )
                    melFramesCollected = MEL_BUFFER_FRAMES
                } else {
                    val keepFrames = MEL_BUFFER_FRAMES - nNew
                    val shiftFloats = nNew * MEL_BINS
                    val keepFloats = keepFrames * MEL_BINS
                    melBuf.copyInto(
                        destination = melBuf,
                        destinationOffset = 0,
                        startIndex = shiftFloats,
                        endIndex = shiftFloats + keepFloats
                    )
                    newMel.copyInto(
                        destination = melBuf,
                        destinationOffset = keepFloats,
                        startIndex = 0,
                        endIndex = shiftFloats
                    )
                    melFramesCollected = minOf(MEL_BUFFER_FRAMES, melFramesCollected + nNew)
                }
            }
        }

        if (melFramesCollected < MEL_BUFFER_FRAMES) return 0f

        // 3. Speech embedding ONNX: [1, 76, 32, 1] -> 96-dim vector
        OnnxTensor.createTensor(env, FloatBuffer.wrap(melBuf), embInputShape).use { embTensor ->
            eSess.run(mapOf(embInputName to embTensor)).use { embRes ->
                val outTensor = embRes[0] as OnnxTensor
                val fb = outTensor.floatBuffer
                if (fb.remaining() < EMB_DIM) return 0f
                val vec = FloatArray(EMB_DIM)
                fb.get(vec, 0, EMB_DIM)

                val keepFloats = (EMB_BUFFER_FRAMES - 1) * EMB_DIM
                embBuf.copyInto(
                    destination = embBuf,
                    destinationOffset = 0,
                    startIndex = EMB_DIM,
                    endIndex = EMB_DIM + keepFloats
                )
                vec.copyInto(
                    destination = embBuf,
                    destinationOffset = keepFloats,
                    startIndex = 0,
                    endIndex = EMB_DIM
                )
                embFramesCollected = minOf(EMB_BUFFER_FRAMES, embFramesCollected + 1)
            }
        }

        if (!runClassifier || embFramesCollected < EMB_BUFFER_FRAMES) return 0f

        // 4. Sarah classifier ONNX: [1, 16, 96] -> [1, 1] probability
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(embBuf), clsInputShape).use { clsTensor ->
            cSess.run(mapOf(clsInputName to clsTensor)).use { clsRes ->
                val outTensor = clsRes[0] as OnnxTensor
                val fb = outTensor.floatBuffer
                if (fb.hasRemaining()) fb.get() else 0f
            }
        }
    }

    private fun pushPreSpeech(samples: FloatArray) {
        if (samples.size >= PRE_SPEECH_SAMPLES) {
            val offset = samples.size - PRE_SPEECH_SAMPLES
            samples.copyInto(preSpeechRing, destinationOffset = 0, startIndex = offset, endIndex = samples.size)
            preSpeechWriteIdx = 0
            preSpeechFilled = PRE_SPEECH_SAMPLES
            return
        }
        for (s in samples) {
            preSpeechRing[preSpeechWriteIdx] = s
            preSpeechWriteIdx = (preSpeechWriteIdx + 1) % PRE_SPEECH_SAMPLES
            if (preSpeechFilled < PRE_SPEECH_SAMPLES) {
                preSpeechFilled++
            }
        }
    }

    private fun drainPreSpeech(): FloatArray {
        val count = preSpeechFilled
        if (count <= 0) return FloatArray(0)
        val out = FloatArray(count)
        val startIdx = (preSpeechWriteIdx - count + PRE_SPEECH_SAMPLES) % PRE_SPEECH_SAMPLES
        if (startIdx + count <= PRE_SPEECH_SAMPLES) {
            preSpeechRing.copyInto(out, destinationOffset = 0, startIndex = startIdx, endIndex = startIdx + count)
        } else {
            val firstLen = PRE_SPEECH_SAMPLES - startIdx
            preSpeechRing.copyInto(out, destinationOffset = 0, startIndex = startIdx, endIndex = PRE_SPEECH_SAMPLES)
            preSpeechRing.copyInto(out, destinationOffset = firstLen, startIndex = 0, endIndex = count - firstLen)
        }
        clearPreSpeech()
        return out
    }

    private fun clearPreSpeech() {
        preSpeechRing.fill(0f)
        preSpeechWriteIdx = 0
        preSpeechFilled = 0
    }

    private fun resetOwwStreamingState() {
        rawTail480.fill(0f)
        melBuf.fill(0f)
        melFramesCollected = 0
        embBuf.fill(0f)
        embFramesCollected = 0
        pendingChunk.fill(0f)
        pendingChunkCount = 0
    }

    private fun resetCaptureState() {
        inSpeech = false
        silenceMs = 0L
        clearPreSpeech()
        resetOwwStreamingState()
    }

    fun resetStream() {
        synchronized(engineLock) {
            resetCaptureState()
        }
    }

    fun release() {
        synchronized(engineLock) {
            releaseInternal()
        }
    }

    private fun releaseInternal() {
        isAvailable = false
        resetCaptureState()
        runCatching { clsSession?.close() }
        clsSession = null
        runCatching { embSession?.close() }
        embSession = null
        runCatching { melSession?.close() }
        melSession = null
        ortEnv = null
    }
}
