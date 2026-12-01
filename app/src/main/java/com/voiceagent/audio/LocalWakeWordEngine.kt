package com.voiceagent.audio

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.voiceagent.config.PipelineConfig
import com.voiceagent.config.WakeSensitivity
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
 * 100% offline 16 kHz / 16-bit PCM wake-word engine powered by `sherpa-onnx` open-vocabulary KWS
 * (`sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20`, FP32 `chunk-16-left-64`):
 *
 * - **Stage 1 (0% KWS CPU while silent):** Maintains a 400 ms pre-speech ring buffer while `IDLE`.
 * - **Stage 2 (Streaming transducer KWS):** Feeds pre-speech + speech frames with gentle
 *   EMA-smoothed gain (`<= 3x`) and a 650 ms trailing silence hangover so `chunk-16` can emit
 *   custom phoneme spellings of `"Sarah"` / `"Hey Sarah"`.
 */
class LocalWakeWordEngine(context: Context) {
    companion object {
        private const val MODEL_DIR = "wakeword/sherpa-kws"
        private const val ENCODER_ASSET = "$MODEL_DIR/encoder-epoch-13-avg-2-chunk-16-left-64.onnx"
        private const val DECODER_ASSET = "$MODEL_DIR/decoder-epoch-13-avg-2-chunk-16-left-64.onnx"
        private const val JOINER_ASSET = "$MODEL_DIR/joiner-epoch-13-avg-2-chunk-16-left-64.onnx"
        private const val TOKENS_ASSET = "$MODEL_DIR/tokens.txt"
        private const val KEYWORDS_ASSET = "$MODEL_DIR/keywords.txt"

        private const val SAMPLE_RATE_HZ = 16_000
        private const val FEATURE_DIM = 80
        private const val FRAME_MS = 32L
        private const val PRE_SPEECH_SAMPLES = 6_400 // 400 ms @ 16 kHz
        private const val HANGOVER_SILENCE_MS = 650L
        private const val MAX_FEED_RESET_MS = 12_000L
        private const val COOLDOWN_MS = 1400L

        private const val TARGET_QUIET_WAKE_RMS = 0.045f
        private const val MAX_LOW_VOICE_GAIN = 6.0f
        private const val MAX_STREAM_GAIN = 3.0f
        private const val MIN_GAIN_RMS_FLOOR = 0.0010f
        private const val QUIET_RMS_CEILING = 0.035f

        private val PRIMARY_WAKE_WORDS = setOf("sarah", "sara")
        private val RELAXED_WAKE_WORDS = setOf(
            "sarah", "sara", "sarrah", "sarra", "sahra",
            "sera", "serah", "saira", "sada", "isada", "saddo", "zada"
        )
        private val HEY_PREFIX_WORDS = setOf("hey", "he", "h")
        private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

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

    private var spotter: KeywordSpotter? = null
    private var stream: OnlineStream? = null

    @Volatile
    var isAvailable: Boolean = false
        private set

    @Volatile
    var latestDebug: WakeDebugSnapshot = WakeDebugSnapshot()
        private set

    private val preSpeechRing = FloatArray(PRE_SPEECH_SAMPLES)
    private var preSpeechWriteIdx = 0
    private var preSpeechFilled = 0

    private var inSpeech = false
    private var silenceMs = 0L
    private var feedDurationMs = 0L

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
                val (score, threshold) = kwsParamsForSensitivity(currentSensitivity)
                val config = KeywordSpotterConfig(
                    featConfig = FeatureConfig(
                        sampleRate = SAMPLE_RATE_HZ,
                        featureDim = FEATURE_DIM
                    ),
                    modelConfig = OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(
                            encoder = ENCODER_ASSET,
                            decoder = DECODER_ASSET,
                            joiner = JOINER_ASSET
                        ),
                        tokens = TOKENS_ASSET,
                        numThreads = 2,
                        provider = "cpu"
                    ),
                    maxActivePaths = 4,
                    keywordsFile = KEYWORDS_ASSET,
                    keywordsScore = score,
                    keywordsThreshold = threshold,
                    numTrailingBlanks = 1
                )
                val createdSpotter = KeywordSpotter(
                    assetManager = appContext.assets,
                    config = config
                )
                spotter = createdSpotter
                stream = createdSpotter.createStream("")
                isAvailable = true
                Log.i(
                    PipelineConfig.LOG_TAG,
                    "[LocalWake] sherpa-onnx KWS zh-en-3M initialized (sensitivity=${currentSensitivity.name}, score=$score, threshold=$threshold)"
                )
            }.onFailure { err ->
                releaseInternal()
                Log.e(
                    PipelineConfig.LOG_TAG,
                    "[LocalWake] Failed to initialize sherpa-onnx KWS zh-en-3M: ${err.message}",
                    err
                )
            }
        }
    }

    fun reconfigure(sensitivity: WakeSensitivity) {
        synchronized(engineLock) {
            if (sensitivity == currentSensitivity) return
            currentSensitivity = sensitivity
            initEngine()
        }
    }

    /**
     * Stage-1 buffers 400 ms pre-speech while `IDLE`; Stage-2 feeds active voice + 650 ms
     * hangover into the streaming `KeywordSpotter` transducer.
     */
    fun processFrame(
        pcm16: ShortArray,
        sampleCount: Int,
        vadSpeech: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): LocalWakeMatch? {
        if (!isAvailable || sampleCount <= 0) return null

        synchronized(engineLock) {
            val activeSpotter = spotter ?: return null
            val activeStream = stream ?: return null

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

                // Transition IDLE -> FEED on speech start: flush 400 ms pre-speech ring first
                inSpeech = true
                silenceMs = 0L
                feedDurationMs = 0L
                val preSamples = drainPreSpeech()
                if (preSamples.isNotEmpty()) {
                    activeStream.acceptWaveform(preSamples, SAMPLE_RATE_HZ)
                }
            }

            // Inside active streaming KWS feed (speech + up to 650 ms trailing silence hangover)
            feedDurationMs += FRAME_MS
            silenceMs = if (vadSpeech) 0L else silenceMs + FRAME_MS

            val targetGain = computeAdaptiveGain(
                rms = rms,
                targetRms = TARGET_QUIET_WAKE_RMS,
                maxGain = MAX_STREAM_GAIN
            )
            smoothedGain = smoothedGain * 0.85f + targetGain * 0.15f
            val fedFrame = applyGainClamped(rawFrame, smoothedGain)

            activeStream.acceptWaveform(fedFrame, SAMPLE_RATE_HZ)
            framesFedCount++

            val t0 = System.currentTimeMillis()
            var rawKeyword = ""
            runCatching {
                while (activeSpotter.isReady(activeStream)) {
                    activeSpotter.decode(activeStream)
                }
                rawKeyword = activeSpotter.getResult(activeStream).keyword.trim()
            }.onFailure { err ->
                Log.w(PipelineConfig.LOG_TAG, "[LocalWakeDbg] KWS decode error: ${err.message}")
            }
            val elapsed = System.currentTimeMillis() - t0

            if (matchesKeywordText(rawKeyword)) {
                val normalized = normalizeDetectedKeyword(rawKeyword)
                runCatching { activeSpotter.reset(activeStream) }
                resetCaptureState()
                cooldownUntilMs = nowMs + COOLDOWN_MS
                lastNonEmptyHeard = normalized
                latestDebug = WakeDebugSnapshot(
                    gateState = "HIT:$normalized",
                    vadSpeech = vadSpeech,
                    rms = rms,
                    gain = smoothedGain,
                    heardText = normalized,
                    lastHeardText = normalized,
                    framesFed = framesFedCount,
                    updatedAtMs = nowMs
                )
                Log.i(
                    PipelineConfig.LOG_TAG,
                    "[LocalWake] sherpa-onnx KWS hit '$normalized' (raw='$rawKeyword', gain=${"%.2f".format(smoothedGain)}, ${elapsed}ms)"
                )
                return LocalWakeMatch(keyword = normalized, latencyMs = elapsed)
            }

            if (silenceMs >= HANGOVER_SILENCE_MS) {
                runCatching { activeSpotter.reset(activeStream) }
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

            if (feedDurationMs >= MAX_FEED_RESET_MS) {
                runCatching { activeSpotter.reset(activeStream) }
                feedDurationMs = 0L
            }

            latestDebug = WakeDebugSnapshot(
                gateState = "FEED",
                vadSpeech = vadSpeech,
                rms = rms,
                gain = smoothedGain,
                heardText = "",
                lastHeardText = lastNonEmptyHeard,
                framesFed = framesFedCount,
                updatedAtMs = nowMs
            )
        }
        return null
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

    private fun resetCaptureState() {
        inSpeech = false
        silenceMs = 0L
        feedDurationMs = 0L
        clearPreSpeech()
    }

    fun resetStream() {
        synchronized(engineLock) {
            val activeSpotter = spotter
            val activeStream = stream
            if (activeSpotter != null && activeStream != null) {
                runCatching { activeSpotter.reset(activeStream) }
            }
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
        runCatching { stream?.release() }
        stream = null
        runCatching { spotter?.release() }
        spotter = null
    }
}
