package com.voiceagent.audio

import android.content.Context
import android.util.Log
import com.voiceagent.config.PipelineConfig
import com.voiceagent.config.SecretsProvider
import kotlin.math.sqrt

/**
 * Pure-Kotlin, zero-extra-dependency offline speaker voiceprint verifier.
 * Extracts an 80-dimensional spectral profile (40 Mel-band means + 40 Mel-band stds)
 * via [LogMelExtractor] and compares against the enrolled user embedding using cosine similarity.
 */
class SpeakerVerifier(private val context: Context? = null) {
    companion object {
        const val MIN_SAMPLES = 8_000 // 0.5s @ 16kHz
        const val EMBEDDING_DIM = LogMelExtractor.N_MELS * 2 // 80
        const val DEFAULT_SIMILARITY_THRESHOLD = 0.72f

        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            if (a.size != b.size || a.isEmpty()) return 0f
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            for (i in a.indices) {
                val va = a[i].toDouble()
                val vb = b[i].toDouble()
                dot += va * vb
                na += va * va
                nb += vb * vb
            }
            val denom = sqrt(na) * sqrt(nb)
            return if (denom <= 1e-9) 0f else (dot / denom).toFloat()
        }
    }

    private val melExtractor = LogMelExtractor()
    private val lock = Any()

    @Volatile
    private var enrolledEmbedding: FloatArray? = context?.let { SecretsProvider.getVoiceprintVector(it) }

    fun isEnrolled(): Boolean = enrolledEmbedding != null

    fun extractEmbedding(samples: ShortArray): FloatArray? {
        if (samples.size < MIN_SAMPLES) return null
        val floats = FloatArray(samples.size) { i -> samples[i] / 32768.0f }
        val mel = synchronized(lock) { melExtractor.computeLogMel(floats) }
        val frames = LogMelExtractor.EXPECTED_FRAMES
        val nMels = LogMelExtractor.N_MELS
        val emb = FloatArray(EMBEDDING_DIM)

        for (m in 0 until nMels) {
            val rowOffset = m * frames
            var sum = 0.0
            for (t in 0 until frames) {
                sum += mel[rowOffset + t]
            }
            val mean = (sum / frames).toFloat()
            var varSum = 0.0
            for (t in 0 until frames) {
                val d = mel[rowOffset + t] - mean
                varSum += (d * d).toDouble()
            }
            val std = sqrt(varSum / frames).toFloat()
            emb[m] = mean
            emb[nMels + m] = std
        }

        var normSq = 0.0
        for (v in emb) normSq += (v * v).toDouble()
        val norm = sqrt(normSq).toFloat()
        if (norm <= 1e-6f) return null
        for (i in emb.indices) emb[i] /= norm
        return emb
    }

    fun enroll(samples: ShortArray): Boolean {
        val emb = extractEmbedding(samples) ?: return false
        enrolledEmbedding = emb
        context?.let {
            SecretsProvider.setVoiceprintVector(it, emb)
            SecretsProvider.setVoiceprintEnabled(it, true)
        }
        runCatching {
            Log.i(PipelineConfig.LOG_TAG, "[Voiceprint] Enrolled 80-dim speaker profile (${samples.size} samples)")
        }
        return true
    }

    fun verify(
        samples: ShortArray,
        threshold: Float = DEFAULT_SIMILARITY_THRESHOLD
    ): Pair<Boolean, Float> {
        val target = enrolledEmbedding ?: return true to 1.0f
        val live = extractEmbedding(samples) ?: return true to 1.0f
        val sim = cosineSimilarity(live, target)
        return (sim >= threshold) to sim
    }

    fun clear() {
        enrolledEmbedding = null
        context?.let {
            SecretsProvider.setVoiceprintVector(it, null)
            SecretsProvider.setVoiceprintEnabled(it, false)
        }
    }
}
