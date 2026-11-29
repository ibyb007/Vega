package com.vega

import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.media3.common.C

private const val BOOST_TAG = "VegaAudioBoost"

/**
 * Post-decode audio boost attached to ExoPlayer's audio session ID.
 * Supports flat LoudnessEnhancer gain and API 28+ multiband DynamicsProcessing
 * ("cinematic" mode) that lifts quiet dialogue/detail while keeping peaks under
 * full scale.
 */
class VegaAudioBoost {
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var dynamicsProcessing: DynamicsProcessing? = null
    private var dynamicsProcessingSessionId: Int = C.AUDIO_SESSION_ID_UNSET

    var gainDb: Float = 0f
        private set
    var mode: String = ""
        private set

    fun update(audioSessionId: Int, requestedGainDb: Float, requestedMode: String?) {
        gainDb = requestedGainDb
        mode = requestedMode ?: ""
        apply(audioSessionId)
    }

    fun apply(audioSessionId: Int) {
        if (audioSessionId == C.AUDIO_SESSION_ID_UNSET) return

        if (gainDb <= 0f) {
            disableLoudnessEnhancer()
            disableDynamicsProcessing()
            return
        }

        val wantCinematic = mode == "cinematic" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        if (wantCinematic && applyCinematicBoost(audioSessionId)) {
            disableLoudnessEnhancer()
            return
        }

        disableDynamicsProcessing()
        applyLoudnessEnhancer(audioSessionId)
    }

    fun ensureActiveIfNeeded(audioSessionId: Int) {
        if (gainDb > 0f && loudnessEnhancer == null && dynamicsProcessing == null) {
            apply(audioSessionId)
        }
    }

    fun release() {
        loudnessEnhancer?.let {
            try {
                it.release()
            } catch (e: Exception) {
                Log.w(BOOST_TAG, "Error releasing LoudnessEnhancer: ${e.message}")
            }
        }
        loudnessEnhancer = null

        dynamicsProcessing?.let {
            try {
                it.release()
            } catch (e: Exception) {
                Log.w(BOOST_TAG, "Error releasing DynamicsProcessing: ${e.message}")
            }
        }
        dynamicsProcessing = null
        dynamicsProcessingSessionId = C.AUDIO_SESSION_ID_UNSET
    }

    private fun applyLoudnessEnhancer(audioSessionId: Int) {
        if (loudnessEnhancer != null && loudnessEnhancer?.id != audioSessionId) {
            try {
                loudnessEnhancer?.release()
            } catch (e: Exception) {
                Log.w(BOOST_TAG, "Error releasing stale LoudnessEnhancer: ${e.message}")
            }
            loudnessEnhancer = null
        }

        try {
            if (loudnessEnhancer == null) {
                loudnessEnhancer = LoudnessEnhancer(audioSessionId)
            }
            val clampedDb = gainDb.coerceIn(0f, 30f)
            loudnessEnhancer?.setTargetGain((clampedDb * 100f).toInt())
            loudnessEnhancer?.enabled = true
        } catch (e: Exception) {
            Log.w(BOOST_TAG, "Failed to apply LoudnessEnhancer: ${e.message}")
        }
    }

    private fun disableLoudnessEnhancer() {
        try {
            loudnessEnhancer?.enabled = false
        } catch (e: Exception) {
            Log.w(BOOST_TAG, "Error disabling LoudnessEnhancer: ${e.message}")
        }
    }

    private fun disableDynamicsProcessing() {
        try {
            dynamicsProcessing?.enabled = false
        } catch (e: Exception) {
            Log.w(BOOST_TAG, "Error disabling DynamicsProcessing: ${e.message}")
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun applyCinematicBoost(audioSessionId: Int): Boolean {
        return try {
            if (dynamicsProcessing != null && dynamicsProcessingSessionId != audioSessionId) {
                try {
                    dynamicsProcessing?.release()
                } catch (e: Exception) {
                    Log.w(BOOST_TAG, "Error releasing stale DynamicsProcessing: ${e.message}")
                }
                dynamicsProcessing = null
            }

            val channels = 2
            val baseGainDb = gainDb.coerceIn(0f, 14f)

            val mbcCutoff = floatArrayOf(120f, 500f, 2000f, 6000f, 20000f)
            val mbcLift = floatArrayOf(3f, 9f, 12f, 7f, 2f)
            val mbcThresh = floatArrayOf(-42f, -40f, -40f, -40f, -44f)
            val mbcCeiling = floatArrayOf(-12f, -6f, -6f, -6f, -10f)
            val mbcAttack = floatArrayOf(8f, 4f, 3f, 2f, 1.5f)
            val mbcRelease = floatArrayOf(250f, 200f, 160f, 140f, 120f)
            val mbcGate = floatArrayOf(-72f, -70f, -68f, -66f, -64f)

            val eqCutoff = floatArrayOf(60f, 150f, 400f, 1000f, 3000f, 8000f, 20000f)
            val eqGain = floatArrayOf(-2f, -1f, 0f, 0f, 0.5f, 0.5f, 0f)

            if (dynamicsProcessing == null) {
                val config = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    channels,
                    true,
                    eqCutoff.size,
                    true,
                    mbcCutoff.size,
                    false,
                    0,
                    true,
                ).build()
                dynamicsProcessing = DynamicsProcessing(0, audioSessionId, config)
                dynamicsProcessingSessionId = audioSessionId
            }

            val dp = dynamicsProcessing ?: return false
            for (i in eqCutoff.indices) {
                dp.setPreEqBandAllChannelsTo(
                    i,
                    DynamicsProcessing.EqBand(true, eqCutoff[i], eqGain[i]),
                )
            }
            for (i in mbcCutoff.indices) {
                val makeupDb = baseGainDb + mbcLift[i]
                val headroomDb = mbcCeiling[i] - makeupDb - mbcThresh[i]
                val rawRatio = if (headroomDb > 1f) -mbcThresh[i] / headroomDb else 8f
                val ratio = rawRatio.coerceIn(1.5f, 8f)
                dp.setMbcBandAllChannelsTo(
                    i,
                    DynamicsProcessing.MbcBand(
                        true,
                        mbcCutoff[i],
                        mbcAttack[i],
                        mbcRelease[i],
                        ratio,
                        mbcThresh[i],
                        14f,
                        mbcGate[i],
                        1.3f,
                        0f,
                        makeupDb,
                    ),
                )
            }
            dp.setLimiterAllChannelsTo(
                DynamicsProcessing.Limiter(true, true, 0, 0.6f, 120f, 20f, -4f, 0f),
            )
            dp.enabled = true
            true
        } catch (t: Throwable) {
            Log.w(BOOST_TAG, "Cinematic boost unavailable, falling back to gain boost: ${t.message}")
            try {
                dynamicsProcessing?.release()
            } catch (_: Exception) {
            }
            dynamicsProcessing = null
            false
        }
    }
}
