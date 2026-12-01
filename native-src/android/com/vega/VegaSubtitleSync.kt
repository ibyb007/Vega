package com.vega

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import java.lang.reflect.Method
import java.util.IdentityHashMap

private const val SYNC_TAG = "VegaSubtitleSync"

/**
 * Payload sent via ExoPlayer PlayerMessage to [VegaSyncTextRenderer] whenever
 * the user adjusts subtitle delay/advance (+/-) so active cues update in place
 * without seeking video or audio.
 */
data class VegaSubtitleOffsetPayload(
    val offsetUs: Long,
    val rawMediaPositionUs: Long,
)

/**
 * Wraps ExoPlayer's [TextRenderer] to shift rendered subtitle lookup timestamps by
 * `-subtitleOffsetUs` (`+offset` delays subtitles; `-offset` advances them) and
 * rewinds/re-renders cached text packets immediately when the offset changes.
 */
@UnstableApi
class VegaSyncTextRenderer(
    private val delegate: Renderer,
    initialOffsetUs: Long = 0L,
) : ForwardingRenderer(delegate) {

    @Volatile
    private var subtitleOffsetUs: Long = initialOffsetUs
    private var lastExoPositionUs: Long = C.TIME_UNSET
    private var lastElapsedRealtimeUs: Long = 0L

    private var resetTwoArgMethod: Method? = null
    private var resetOneArgMethod: Method? = null
    private var resetResolved: Boolean = false

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        lastExoPositionUs = positionUs
        lastElapsedRealtimeUs = elapsedRealtimeUs
        val adjustedPosUs = (positionUs - subtitleOffsetUs).coerceAtLeast(0L)
        super.render(adjustedPosUs, elapsedRealtimeUs)
    }

    override fun handleMessage(messageType: Int, message: Any?) {
        if (messageType == MSG_SET_SUBTITLE_OFFSET_US && message is VegaSubtitleOffsetPayload) {
            val nextOffsetUs = message.offsetUs
            subtitleOffsetUs = nextOffsetUs

            val replayFromStreamUs = (message.rawMediaPositionUs - nextOffsetUs - REPLAY_LOOKBACK_US)
                .coerceAtLeast(0L)
            (stream as? VegaCachingTextSampleStream)?.rewindTo(replayFromStreamUs)

            val curExoPos = lastExoPositionUs
            val curState = state
            if (curExoPos != C.TIME_UNSET &&
                (curState == Renderer.STATE_ENABLED || curState == Renderer.STATE_STARTED)
            ) {
                val targetExoPosUs = (curExoPos - nextOffsetUs).coerceAtLeast(0L)
                resetDelegatePosition(targetExoPosUs)
                super.render(targetExoPosUs, lastElapsedRealtimeUs)
            }
            return
        }
        super.handleMessage(messageType, message)
    }

    private fun resetDelegatePosition(positionUs: Long) {
        if (!resetResolved) {
            resetResolved = true
            resetTwoArgMethod = runCatching {
                Renderer::class.java.getMethod(
                    "resetPosition",
                    java.lang.Long.TYPE,
                    java.lang.Boolean.TYPE,
                )
            }.getOrNull()
            resetOneArgMethod = runCatching {
                Renderer::class.java.getMethod("resetPosition", java.lang.Long.TYPE)
            }.getOrNull()
        }
        try {
            when {
                resetTwoArgMethod != null -> resetTwoArgMethod!!.invoke(delegate, positionUs, false)
                resetOneArgMethod != null -> resetOneArgMethod!!.invoke(delegate, positionUs)
            }
        } catch (e: Exception) {
            Log.w(SYNC_TAG, "Failed to reset text renderer position: ${e.message}")
        }
    }

    companion object {
        const val MSG_SET_SUBTITLE_OFFSET_US = 0x56475301
        private const val REPLAY_LOOKBACK_US = 30_000_000L
    }
}

/**
 * Wraps the active [MediaSource] (including merged external / OpenSubtitles sources)
 * so text track [SampleStream]s keep a lightweight rolling packet cache for instant
 * backwards/forwards subtitle resync without touching audio/video playback.
 */
@UnstableApi
class VegaSyncMediaSource(mediaSource: MediaSource) : WrappingMediaSource(mediaSource) {

    override fun createPeriod(
        id: MediaSource.MediaPeriodId,
        allocator: Allocator,
        startPositionUs: Long,
    ): MediaPeriod {
        return VegaSyncMediaPeriod(super.createPeriod(id, allocator, startPositionUs))
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        val inner = (mediaPeriod as? VegaSyncMediaPeriod)?.delegate ?: mediaPeriod
        super.releasePeriod(inner)
    }
}

@UnstableApi
private class VegaSyncMediaPeriod(
    val delegate: MediaPeriod,
) : MediaPeriod by delegate {

    private val textWrappers = IdentityHashMap<SampleStream, VegaCachingTextSampleStream>()

    override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
        delegate.prepare(
            object : MediaPeriod.Callback {
                override fun onPrepared(mediaPeriod: MediaPeriod) {
                    callback.onPrepared(this@VegaSyncMediaPeriod)
                }

                override fun onContinueLoadingRequested(source: MediaPeriod) {
                    callback.onContinueLoadingRequested(this@VegaSyncMediaPeriod)
                }
            },
            positionUs,
        )
    }

    override fun selectTracks(
        selections: Array<out ExoTrackSelection?>,
        mayRetainStreamFlags: BooleanArray,
        streams: Array<SampleStream?>,
        streamResetFlags: BooleanArray,
        positionUs: Long,
    ): Long {
        val rawStreams = Array<SampleStream?>(streams.size) { idx ->
            val existing = streams[idx]
            if (existing is VegaCachingTextSampleStream) existing.upstream else existing
        }

        val selectedPosUs = delegate.selectTracks(
            selections,
            mayRetainStreamFlags,
            rawStreams,
            streamResetFlags,
            positionUs,
        )

        for (i in streams.indices) {
            val raw = rawStreams[i]
            val isText = selections.getOrNull(i)?.trackGroup?.type == C.TRACK_TYPE_TEXT
            if (raw == null) {
                streams[i] = null
            } else if (isText) {
                val retained = if (!streamResetFlags[i]) textWrappers[raw] else null
                streams[i] = retained ?: VegaCachingTextSampleStream(raw).also { textWrappers[raw] = it }
            } else {
                streams[i] = raw
            }
        }
        return selectedPosUs
    }

    override fun seekToUs(positionUs: Long): Long {
        textWrappers.values.forEach { it.resetCache() }
        return delegate.seekToUs(positionUs)
    }
}

@UnstableApi
private class VegaCachingTextSampleStream(
    val upstream: SampleStream,
) : SampleStream {

    private class CachedPacket(
        val timeUs: Long,
        val flags: Int,
        val data: ByteArray,
    )

    private val packets = ArrayList<CachedPacket>(256)
    private var replayIndex: Int = -1
    private var cachedFormat: Format? = null

    fun resetCache() {
        packets.clear()
        replayIndex = -1
    }

    fun rewindTo(targetTimeUs: Long) {
        if (packets.isEmpty()) {
            replayIndex = -1
            return
        }
        var lo = 0
        var hi = packets.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (packets[mid].timeUs < targetTimeUs) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        replayIndex = if (lo < packets.size) lo else -1
    }

    override fun isReady(): Boolean {
        if (replayIndex in 0 until packets.size) return true
        return upstream.isReady
    }

    override fun maybeThrowError() {
        if (replayIndex !in 0 until packets.size) {
            upstream.maybeThrowError()
        }
    }

    override fun readData(
        formatHolder: FormatHolder,
        buffer: DecoderInputBuffer,
        readFlags: Int,
    ): Int {
        if (replayIndex in 0 until packets.size) {
            if ((readFlags and SampleStream.FLAG_REQUIRE_FORMAT) != 0 && cachedFormat != null) {
                formatHolder.format = cachedFormat
                return C.RESULT_FORMAT_READ
            }
            val pkt = packets[replayIndex]
            if ((readFlags and SampleStream.FLAG_PEEK) == 0) {
                replayIndex++
                if (replayIndex >= packets.size) {
                    replayIndex = -1
                }
            }
            buffer.clear()
            buffer.timeUs = pkt.timeUs
            buffer.setFlags(pkt.flags)
            if ((readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA) == 0 && pkt.data.isNotEmpty()) {
                buffer.ensureSpaceForWrite(pkt.data.size)
                buffer.data?.put(pkt.data)
            }
            return C.RESULT_BUFFER_READ
        }

        val res = upstream.readData(formatHolder, buffer, readFlags)
        when (res) {
            C.RESULT_FORMAT_READ -> {
                cachedFormat = formatHolder.format
            }
            C.RESULT_BUFFER_READ -> {
                if (!buffer.isEndOfStream &&
                    (readFlags and (SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA)) == 0
                ) {
                    appendPacket(CachedPacket(buffer.timeUs, extractPacketFlags(buffer), extractPacketBytes(buffer)))
                }
            }
        }
        return res
    }

    override fun skipData(positionUs: Long): Int {
        if (replayIndex in 0 until packets.size) {
            var skipped = 0
            while (replayIndex < packets.size && packets[replayIndex].timeUs < positionUs) {
                replayIndex++
                skipped++
            }
            if (replayIndex >= packets.size) {
                replayIndex = -1
                return skipped + upstream.skipData(positionUs)
            }
            return skipped
        }
        return upstream.skipData(positionUs)
    }

    private fun appendPacket(pkt: CachedPacket) {
        if (packets.isNotEmpty() && pkt.timeUs < packets.last().timeUs - 1_000_000L) {
            // Upstream jumped backwards outside seekToUs; trim stale tail cleanly.
            while (packets.isNotEmpty() && packets.last().timeUs >= pkt.timeUs) {
                packets.removeAt(packets.size - 1)
            }
        }
        if (packets.size >= MAX_CACHED_PACKETS) {
            packets.subList(0, TRIM_BATCH).clear()
        }
        packets.add(pkt)
    }

    companion object {
        private const val MAX_CACHED_PACKETS = 12_000
        private const val TRIM_BATCH = 500
        private val EMPTY_BYTES = ByteArray(0)

        private fun extractPacketFlags(buffer: DecoderInputBuffer): Int {
            var f = 0
            if (buffer.isKeyFrame()) f = f or C.BUFFER_FLAG_KEY_FRAME
            if (buffer.isLastSample()) f = f or C.BUFFER_FLAG_LAST_SAMPLE
            if (buffer.hasSupplementalData()) f = f or C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA
            return f
        }

        private fun extractPacketBytes(buffer: DecoderInputBuffer): ByteArray {
            val data = buffer.data ?: return EMPTY_BYTES
            val pos = data.position()
            if (pos > 0) {
                val dup = data.duplicate()
                dup.position(0)
                dup.limit(pos)
                return ByteArray(pos).also { dup.get(it) }
            }
            val lim = data.limit()
            val cap = data.capacity()
            if (lim in 1 until cap) {
                val dup = data.duplicate()
                return ByteArray(lim).also { dup.get(it) }
            }
            return EMPTY_BYTES
        }
    }
}
