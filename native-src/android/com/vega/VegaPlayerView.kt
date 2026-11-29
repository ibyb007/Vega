package com.vega

import android.content.Context
import android.graphics.Color
import android.media.MediaCodecList
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.View
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.DefaultDashChunkSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.drm.MediaDrmCallback
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.smoothstreaming.DefaultSsChunkSource
import androidx.media3.exoplayer.smoothstreaming.SsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.MappingTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleExtractor
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.LifecycleEventListener
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.bridge.WritableArray
import com.facebook.react.bridge.WritableMap
import com.facebook.react.modules.network.OkHttpClientProvider
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.UIManagerHelper
import com.facebook.react.uimanager.events.Event
import okhttp3.Call
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val PLAYER_TAG = "VegaPlayerView"

data class VegaDrmConfig(
    val type: String,
    val licenseServer: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val multiDrm: Boolean = false,
)

data class VegaSubtitleTrackConfig(
    val title: String,
    val language: String,
    val type: String,
    val uri: String,
)

data class VegaBufferConfig(
    val minBufferMs: Int = 8000,
    val maxBufferMs: Int = 20000,
    val bufferForPlaybackMs: Int = 1500,
    val bufferForPlaybackAfterRebufferMs: Int = 3000,
    val backBufferDurationMs: Int = 0,
)

data class VegaTrackSelection(
    val type: String,
    val value: String? = null,
)

/**
 * Native Media3 (ExoPlayer) video surface + custom subtitle canvas + audio boost
 * designed for Vega TV. Replaces react-native-video and eliminates the 2,000-line
 * patch-package diff and prebuild DRM script edits.
 */
@UnstableApi
class VegaPlayerView(private val reactContext: ThemedReactContext) :
    FrameLayout(reactContext), LifecycleEventListener {

    private val playerView: PlayerView = PlayerView(reactContext).apply {
        useController = false
        setShutterBackgroundColor(Color.BLACK)
        subtitleView?.visibility = View.GONE
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    }

    private val subtitleOverlay: CustomSubtitleOverlayView = CustomSubtitleOverlayView(reactContext).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioBoost = VegaAudioBoost()

    private var player: ExoPlayer? = null
    private var trackSelector: DefaultTrackSelector? = null

    // Props
    private var sourceUri: String = ""
    private var sourceType: String? = null
    private var sourceHeaders: Map<String, String> = emptyMap()
    private var drmConfig: VegaDrmConfig? = null
    private var sideLoadedTracks: List<VegaSubtitleTrackConfig> = emptyList()
    private var bufferConfig = VegaBufferConfig()
    private var isPaused: Boolean = false
    private var playInBackground: Boolean = false
    private var preventDisplaySleep: Boolean = true
    private var progressIntervalMs: Long = 250L
    private var volume: Float = 1.0f
    private var isMuted: Boolean = false
    private var playbackRate: Float = 1.0f

    private var selectedVideoTrack = VegaTrackSelection("auto", null)
    private var selectedAudioTrack = VegaTrackSelection("index", "0")
    private var selectedTextTrack = VegaTrackSelection("disabled", null)

    // Runtime state
    private var loadNotifiedForCurrentSource = false
    private var hasRetriedUnsupportedAudio = false
    private var isPrepared = false
    private var lastLoadedConfigKey: String? = null
    private var isReleased = false

    private val layoutRunnable = Runnable {
        if (width <= 0 || height <= 0) return@Runnable
        measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        layout(left, top, right, bottom)
    }

    private val prepareRunnable = Runnable {
        prepareCurrentSourceIfNeeded()
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (p.playbackState == Player.STATE_READY && p.isPlaying) {
                emitProgress(p)
            }
            mainHandler.postDelayed(this, progressIntervalMs.coerceAtLeast(100L))
        }
    }

    init {
        addView(playerView)
        addView(subtitleOverlay)
        reactContext.addLifecycleEventListener(this)
    }

    // ---- Props from ViewManager --------------------------------------------

    fun setSource(map: ReadableMap?) {
        val nextUri = map?.getString("uri")?.trim().orEmpty()
        val nextType = if (map?.hasKey("type") == true) map.getString("type") else null
        val nextHeaders = readableMapToStringMap(if (map?.hasKey("headers") == true) map.getMap("headers") else null)
        val nextDrm = parseDrm(if (map?.hasKey("drm") == true) map.getMap("drm") else null)

        sourceUri = nextUri
        sourceType = nextType
        sourceHeaders = nextHeaders
        drmConfig = nextDrm
        schedulePrepare()
    }

    fun setTextTracks(array: ReadableArray?) {
        val parsed = mutableListOf<VegaSubtitleTrackConfig>()
        if (array != null) {
            for (i in 0 until array.size()) {
                val item = array.getMap(i) ?: continue
                val uri = item.getString("uri")?.trim().orEmpty()
                if (uri.isEmpty()) continue
                parsed.add(
                    VegaSubtitleTrackConfig(
                        title = item.getString("title") ?: "Subtitle ${i + 1}",
                        language = item.getString("language") ?: "",
                        type = item.getString("type") ?: "",
                        uri = uri,
                    ),
                )
            }
        }
        if (parsed != sideLoadedTracks) {
            sideLoadedTracks = parsed
            schedulePrepare()
        }
    }

    fun setBufferConfig(map: ReadableMap?) {
        if (map == null) return
        val next = VegaBufferConfig(
            minBufferMs = if (map.hasKey("minBufferMs")) map.getInt("minBufferMs") else 8000,
            maxBufferMs = if (map.hasKey("maxBufferMs")) map.getInt("maxBufferMs") else 20000,
            bufferForPlaybackMs = if (map.hasKey("bufferForPlaybackMs")) map.getInt("bufferForPlaybackMs") else 1500,
            bufferForPlaybackAfterRebufferMs = if (map.hasKey("bufferForPlaybackAfterRebufferMs")) {
                map.getInt("bufferForPlaybackAfterRebufferMs")
            } else {
                3000
            },
            backBufferDurationMs = if (map.hasKey("backBufferDurationMs")) map.getInt("backBufferDurationMs") else 0,
        )
        if (next != bufferConfig) {
            bufferConfig = next
            // LoadControl is bound at player creation; rebuild only if no source has loaded yet.
            if (player != null && !isPrepared) {
                releasePlayer()
                schedulePrepare()
            }
        }
    }

    fun setResizeModeProp(mode: String?) {
        playerView.resizeMode = when (mode) {
            "cover" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            "stretch" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        post(layoutRunnable)
    }

    fun setPausedProp(paused: Boolean) {
        isPaused = paused
        player?.playWhenReady = !paused
        updateKeepScreenOn()
    }

    fun setPlayInBackgroundProp(enabled: Boolean) {
        playInBackground = enabled
    }

    fun setPreventsDisplaySleepProp(enabled: Boolean) {
        preventDisplaySleep = enabled
        updateKeepScreenOn()
    }

    fun setProgressUpdateIntervalProp(intervalMs: Float) {
        progressIntervalMs = intervalMs.toLong().coerceAtLeast(100L)
    }

    fun setVolumeProp(vol: Float) {
        volume = vol.coerceIn(0f, 1f)
        player?.volume = if (isMuted) 0f else volume
    }

    fun setMutedProp(muted: Boolean) {
        isMuted = muted
        player?.volume = if (isMuted) 0f else volume
    }

    fun setRateProp(rate: Float) {
        if (rate > 0f) {
            playbackRate = rate
            player?.setPlaybackSpeed(rate)
        }
    }

    fun setAudioBoostGainProp(gainDb: Float) {
        val sessionId = player?.audioSessionId ?: C.AUDIO_SESSION_ID_UNSET
        audioBoost.update(sessionId, gainDb, audioBoost.mode)
    }

    fun setAudioBoostModeProp(mode: String?) {
        val sessionId = player?.audioSessionId ?: C.AUDIO_SESSION_ID_UNSET
        audioBoost.update(sessionId, audioBoost.gainDb, mode)
    }

    fun setSubtitleStyleProp(map: ReadableMap?) {
        playerView.subtitleView?.visibility = View.GONE
        subtitleOverlay.setStyle(VegaSubtitleStyle.fromReadableMap(map))
    }

    fun setSelectedVideoTrackProp(map: ReadableMap?) {
        selectedVideoTrack = parseTrackSelection(map, defaultType = "auto")
        if (player != null && trackSelector != null) {
            applyTrackSelection(C.TRACK_TYPE_VIDEO, selectedVideoTrack)
        }
    }

    fun setSelectedAudioTrackProp(map: ReadableMap?) {
        selectedAudioTrack = parseTrackSelection(map, defaultType = "index")
        if (player != null && trackSelector != null) {
            applyTrackSelection(C.TRACK_TYPE_AUDIO, selectedAudioTrack)
        }
    }

    fun setSelectedTextTrackProp(map: ReadableMap?) {
        selectedTextTrack = parseTrackSelection(map, defaultType = "disabled")
        if (player != null && trackSelector != null) {
            applyTrackSelection(C.TRACK_TYPE_TEXT, selectedTextTrack)
        }
    }

    fun seekToSeconds(seconds: Double) {
        val p = player ?: return
        val targetMs = (seconds * 1000.0).toLong().coerceAtLeast(0L)
        p.seekTo(targetMs)
    }

    // ---- Player creation & source preparation ------------------------------

    private fun schedulePrepare() {
        if (isReleased) return
        mainHandler.removeCallbacks(prepareRunnable)
        mainHandler.post(prepareRunnable)
    }

    private fun buildSourceConfigKey(): String {
        val tracksKey = sideLoadedTracks.joinToString("|") { "${it.uri}#${it.type}#${it.title}" }
        val headersKey = sourceHeaders.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
        val drmKey = drmConfig?.let { "${it.type}:${it.licenseServer}:${it.multiDrm}" }.orEmpty()
        return "$sourceUri@@$sourceType@@$headersKey@@$drmKey@@$tracksKey"
    }

    private fun prepareCurrentSourceIfNeeded() {
        if (isReleased) return
        if (sourceUri.isBlank()) {
            lastLoadedConfigKey = null
            player?.stop()
            player?.clearMediaItems()
            subtitleOverlay.setCues(emptyList())
            return
        }

        val configKey = buildSourceConfigKey()
        if (configKey == lastLoadedConfigKey && player != null) {
            return
        }
        lastLoadedConfigKey = configKey

        ensurePlayerInitialized()
        val exo = player ?: return

        loadNotifiedForCurrentSource = false
        hasRetriedUnsupportedAudio = false
        isPrepared = true
        subtitleOverlay.setCues(emptyList())

        try {
            val mediaSource = buildMediaSource(sourceUri, sourceType, sourceHeaders, drmConfig, sideLoadedTracks)
            exo.setMediaSource(mediaSource)
            exo.prepare()
            exo.playWhenReady = !isPaused
            updateKeepScreenOn()
        } catch (e: Exception) {
            Log.e(PLAYER_TAG, "Failed to prepare source: ${e.message}", e)
            emitError("PREPARE_ERROR", e.message ?: "Failed to prepare media source")
        }
    }

    private fun ensurePlayerInitialized() {
        if (player != null) return

        val selector = DefaultTrackSelector(reactContext, AdaptiveTrackSelection.Factory())
        trackSelector = selector

        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
            .setBufferDurationsMs(
                bufferConfig.minBufferMs.coerceAtLeast(1000),
                bufferConfig.maxBufferMs.coerceAtLeast(bufferConfig.minBufferMs),
                bufferConfig.bufferForPlaybackMs.coerceAtLeast(250),
                bufferConfig.bufferForPlaybackAfterRebufferMs.coerceAtLeast(500),
            )
            .apply {
                if (bufferConfig.backBufferDurationMs > 0) {
                    setBackBuffer(bufferConfig.backBufferDurationMs, false)
                }
            }
            .build()

        val renderersFactory = DefaultRenderersFactory(reactContext)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)
            .forceEnableMediaCodecAsynchronousQueueing()

        val exo = ExoPlayer.Builder(reactContext, renderersFactory)
            .setTrackSelector(selector)
            .setLoadControl(loadControl)
            .build()

        exo.addListener(playerListener)
        exo.volume = if (isMuted) 0f else volume
        if (playbackRate > 0f && playbackRate != 1.0f) {
            exo.setPlaybackSpeed(playbackRate)
        }
        player = exo
        playerView.player = exo
        audioBoost.apply(exo.audioSessionId)
        startProgressTicker()
    }

    private fun buildHttpDataSourceFactory(headers: Map<String, String>): HttpDataSource.Factory {
        val client = OkHttpClientProvider.getOkHttpClient()
            .newBuilder()
            .readTimeout(60, TimeUnit.SECONDS)
            .connectTimeout(60, TimeUnit.SECONDS)
            .build()

        val factory = OkHttpDataSource.Factory(client as Call.Factory)
        val customUserAgent = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
        factory.setUserAgent(customUserAgent ?: Util.getUserAgent(reactContext, "VegaTV"))
        if (headers.isNotEmpty()) {
            factory.setDefaultRequestProperties(headers)
        }
        return factory
    }

    private fun buildMediaSource(
        uriString: String,
        explicitType: String?,
        headers: Map<String, String>,
        drm: VegaDrmConfig?,
        subtitles: List<VegaSubtitleTrackConfig>,
    ): MediaSource {
        val uri = Uri.parse(uriString)
        val httpFactory = buildHttpDataSourceFactory(headers)
        val dataSourceFactory = DefaultDataSource.Factory(reactContext, httpFactory)

        val inferredType = resolveStreamType(uri, explicitType)
        val factory: MediaSource.Factory = when (inferredType) {
            "m3u8" -> HlsMediaSource.Factory(dataSourceFactory).setAllowChunklessPreparation(true)
            "mpd" -> DashMediaSource.Factory(DefaultDashChunkSource.Factory(dataSourceFactory), dataSourceFactory)
            "ism" -> SsMediaSource.Factory(DefaultSsChunkSource.Factory(dataSourceFactory), dataSourceFactory)
            "rtsp" -> RtspMediaSource.Factory()
            "file", "progressive" -> ProgressiveMediaSource.Factory(ChainedMatroskaDataSource.Factory(dataSourceFactory))
            else -> DefaultMediaSourceFactory(dataSourceFactory)
        }

        buildDrmSessionManagerProvider(drm, httpFactory)?.let { drmProvider ->
            factory.setDrmSessionManagerProvider(drmProvider)
        }

        val mediaItem = MediaItem.Builder()
            .setUri(uri)
            .build()

        var mediaSource = factory.createMediaSource(mediaItem)

        if (subtitles.isNotEmpty()) {
            val subtitleDataSourceFactory = DataSource.Factory {
                SafeSubtitleDataSource(dataSourceFactory.createDataSource())
            }
            val parserFactory = DefaultSubtitleParserFactory()
            val noRetryPolicy = object : DefaultLoadErrorHandlingPolicy() {
                override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
                    C.TIME_UNSET

                override fun getMinimumLoadableRetryCount(dataType: Int): Int = 0
            }

            val merged = mutableListOf<MediaSource>(mediaSource)
            for (sub in subtitles) {
                val resolvedMime = resolveSubtitleMimeType(sub.type, sub.uri)
                val subFormat = Format.Builder()
                    .setSampleMimeType(resolvedMime)
                    .setLanguage(sub.language.ifEmpty { null })
                    .setLabel(sub.title)
                    .setRoleFlags(C.ROLE_FLAG_SUBTITLE)
                    .build()

                if (!parserFactory.supportsFormat(subFormat)) {
                    Log.w(PLAYER_TAG, "Skipping unsupported subtitle format: $resolvedMime (${sub.uri})")
                    continue
                }

                val extractorsFactory = ExtractorsFactory {
                    arrayOf<Extractor>(SubtitleExtractor(parserFactory.create(subFormat), subFormat))
                }
                val subMediaSource = ProgressiveMediaSource.Factory(subtitleDataSourceFactory, extractorsFactory)
                    .setLoadErrorHandlingPolicy(noRetryPolicy)
                    .createMediaSource(MediaItem.fromUri(sub.uri))
                merged.add(subMediaSource)
            }

            if (merged.size > 1) {
                mediaSource = MergingMediaSource(*merged.toTypedArray())
            }
        }

        return mediaSource
    }

    private fun buildDrmSessionManagerProvider(
        drm: VegaDrmConfig?,
        httpFactory: HttpDataSource.Factory,
    ): DrmSessionManagerProvider? {
        if (drm == null) return null

        val uuid: UUID = when (drm.type.lowercase(Locale.US)) {
            "clearkey" -> C.CLEARKEY_UUID
            "widevine" -> C.WIDEVINE_UUID
            "playready" -> C.PLAYREADY_UUID
            else -> return null
        }

        val licenseServer = drm.licenseServer ?: return null
        val callback: MediaDrmCallback = if (uuid == C.CLEARKEY_UUID && licenseServer.startsWith("data:")) {
            val comma = licenseServer.indexOf(',')
            val payload = if (comma >= 0) licenseServer.substring(comma + 1) else ""
            val isBase64 = comma > 0 && licenseServer.substring(0, comma).contains(";base64")
            val responseBytes = if (isBase64) {
                Base64.decode(payload, Base64.DEFAULT)
            } else {
                URLDecoder.decode(payload, "UTF-8").toByteArray(StandardCharsets.UTF_8)
            }
            LocalMediaDrmCallback(responseBytes)
        } else {
            HttpMediaDrmCallback(licenseServer, httpFactory).apply {
                for ((k, v) in drm.headers) {
                    setKeyRequestProperty(k, v)
                }
            }
        }

        val drmSessionManager = DefaultDrmSessionManager.Builder()
            .setUuidAndExoMediaDrmProvider(uuid, FrameworkMediaDrm.DEFAULT_PROVIDER)
            .setMultiSession(drm.multiDrm)
            .build(callback)

        return DrmSessionManagerProvider { drmSessionManager }
    }

    // ---- Player.Listener & Events ------------------------------------------

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val p = player ?: return
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    emitBuffer(true)
                }
                Player.STATE_READY -> {
                    emitBuffer(false)
                    if (!loadNotifiedForCurrentSource) {
                        loadNotifiedForCurrentSource = true
                        applyTrackSelection(C.TRACK_TYPE_VIDEO, selectedVideoTrack)
                        applyTrackSelection(C.TRACK_TYPE_AUDIO, selectedAudioTrack)
                        applyTrackSelection(C.TRACK_TYPE_TEXT, selectedTextTrack)
                        emitOnLoad(p)
                    }
                    updateKeepScreenOn()
                }
                Player.STATE_ENDED -> {
                    emitBuffer(false)
                    updateKeepScreenOn()
                    dispatchEvent("onVegaEnd", Arguments.createMap())
                }
                Player.STATE_IDLE -> {
                    emitBuffer(false)
                    updateKeepScreenOn()
                }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val p = player ?: return
            if (isPlaying) {
                audioBoost.ensureActiveIfNeeded(p.audioSessionId)
            }
            updateKeepScreenOn()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            post(layoutRunnable)
            emitVideoTracks()
        }

        override fun onTracksChanged(tracks: Tracks) {
            emitVideoTracks()
            emitAudioTracks()
            emitTextTracks()
        }

        override fun onCues(cueGroup: CueGroup) {
            subtitleOverlay.setCues(cueGroup.cues)
        }

        override fun onPlayerError(error: PlaybackException) {
            if (error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED &&
                !hasRetriedUnsupportedAudio &&
                recoverFromUnsupportedAudioTrack()
            ) {
                hasRetriedUnsupportedAudio = true
                return
            }

            val codeName = PlaybackException.getErrorCodeName(error.errorCode)
            val rootCause = generateSequence<Throwable>(error) { it.cause }
                .mapNotNull { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }
                .joinToString(" <- ")
            emitError("2${error.errorCode}", "ExoPlaybackException: $codeName ($rootCause)")
        }
    }

    private fun emitOnLoad(p: ExoPlayer) {
        val durationSec = if (p.duration != C.TIME_UNSET) p.duration / 1000.0 else 0.0
        val currentSec = p.currentPosition.coerceAtLeast(0L) / 1000.0
        val videoFormat = p.videoFormat
        val naturalSize = Arguments.createMap().apply {
            putInt("width", videoFormat?.width?.coerceAtLeast(0) ?: p.videoSize.width)
            putInt("height", videoFormat?.height?.coerceAtLeast(0) ?: p.videoSize.height)
        }
        val payload = Arguments.createMap().apply {
            putDouble("duration", durationSec)
            putDouble("currentTime", currentSec)
            putMap("naturalSize", naturalSize)
            putArray("videoTracks", buildVideoTracksArray())
            putArray("audioTracks", buildAudioTracksArray())
            putArray("textTracks", buildTextTracksArray())
        }
        dispatchEvent("onVegaLoad", payload)
    }

    private fun emitProgress(p: ExoPlayer) {
        val currentSec = p.currentPosition.coerceAtLeast(0L) / 1000.0
        val bufferedSec = p.bufferedPosition.coerceAtLeast(0L) / 1000.0
        val durationSec = if (p.duration != C.TIME_UNSET) p.duration / 1000.0 else 0.0
        val payload = Arguments.createMap().apply {
            putDouble("currentTime", currentSec)
            putDouble("playableDuration", bufferedSec)
            putDouble("seekableDuration", durationSec)
        }
        dispatchEvent("onVegaProgress", payload)
    }

    private fun emitBuffer(isBuffering: Boolean) {
        dispatchEvent(
            "onVegaBuffer",
            Arguments.createMap().apply { putBoolean("isBuffering", isBuffering) },
        )
    }

    private fun emitError(errorCode: String, errorString: String) {
        val errorObj = Arguments.createMap().apply {
            putString("errorCode", errorCode)
            putString("errorString", errorString)
        }
        dispatchEvent(
            "onVegaError",
            Arguments.createMap().apply { putMap("error", errorObj) },
        )
    }

    private fun emitVideoTracks() {
        dispatchEvent(
            "onVegaVideoTracks",
            Arguments.createMap().apply { putArray("videoTracks", buildVideoTracksArray()) },
        )
    }

    private fun emitAudioTracks() {
        dispatchEvent(
            "onVegaAudioTracks",
            Arguments.createMap().apply { putArray("audioTracks", buildAudioTracksArray()) },
        )
    }

    private fun emitTextTracks() {
        dispatchEvent(
            "onVegaTextTracks",
            Arguments.createMap().apply { putArray("textTracks", buildTextTracksArray()) },
        )
    }

    // ---- Track Enumeration & Selection -------------------------------------

    private fun buildVideoTracksArray(): WritableArray {
        val p = player ?: return Arguments.createArray()
        val activeFormat = p.videoFormat
        val supported = Arguments.createArray()
        val all = Arguments.createArray()

        for (group in p.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val active = isSameVideoFormat(fmt, activeFormat)
                val map = Arguments.createMap().apply {
                    putInt("index", i)
                    putInt("width", fmt.width.coerceAtLeast(0))
                    putInt("height", fmt.height.coerceAtLeast(0))
                    putInt("bitrate", fmt.bitrate.coerceAtLeast(0))
                    putBoolean("selected", active)
                }
                all.pushMap(map)
                if (group.isTrackSupported(i)) {
                    supported.pushMap(
                        Arguments.createMap().apply {
                            putInt("index", i)
                            putInt("width", fmt.width.coerceAtLeast(0))
                            putInt("height", fmt.height.coerceAtLeast(0))
                            putInt("bitrate", fmt.bitrate.coerceAtLeast(0))
                            putBoolean("selected", active)
                        },
                    )
                }
            }
        }
        return if (supported.size() > 0) supported else all
    }

    private fun buildAudioTracksArray(): WritableArray {
        val p = player ?: return Arguments.createArray()
        val out = Arguments.createArray()
        var flatIndex = 0
        for (group in p.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            val fmt = group.getTrackFormat(0)
            val isSelected = (0 until group.length).any { group.isTrackSelected(it) }
            out.pushMap(
                Arguments.createMap().apply {
                    putInt("index", flatIndex)
                    putString("title", fmt.label ?: fmt.language ?: "Track ${flatIndex + 1}")
                    putString("language", fmt.language ?: "")
                    putString("mimeType", fmt.sampleMimeType ?: "")
                    putInt("bitrate", fmt.bitrate.coerceAtLeast(0))
                    putBoolean("selected", isSelected)
                },
            )
            flatIndex++
        }
        return out
    }

    private fun buildTextTracksArray(): WritableArray {
        val p = player ?: return Arguments.createArray()
        val out = Arguments.createArray()
        var flatIndex = 0
        for (group in p.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                out.pushMap(
                    Arguments.createMap().apply {
                        putInt("index", flatIndex)
                        putString("title", fmt.label ?: fmt.language ?: "Subtitle ${flatIndex + 1}")
                        putString("language", fmt.language ?: "")
                        putString("mimeType", fmt.sampleMimeType ?: "")
                        putBoolean("selected", group.isTrackSelected(i))
                    },
                )
                flatIndex++
            }
        }
        return out
    }

    private fun applyTrackSelection(trackType: Int, selection: VegaTrackSelection) {
        val p = player ?: return
        val selector = trackSelector ?: return
        val rendererIndex = getTrackRendererIndex(trackType)
        if (rendererIndex == C.INDEX_UNSET) return

        if (selection.type == "disabled") {
            selector.parameters = selector.parameters.buildUpon()
                .setRendererDisabled(rendererIndex, true)
                .clearOverridesOfType(trackType)
                .build()
            if (trackType == C.TRACK_TYPE_TEXT) {
                subtitleOverlay.setCues(emptyList())
            }
            return
        }

        if (trackType == C.TRACK_TYPE_VIDEO) {
            applyVideoTrackSelection(p, selector, rendererIndex, selection)
            return
        }

        val info = selector.currentMappedTrackInfo ?: return
        val groups = info.getTrackGroups(rendererIndex)
        if (groups.length == 0) return

        val builder = selector.parameters.buildUpon()
            .setRendererDisabled(rendererIndex, false)
            .setExceedAudioConstraintsIfNecessary(true)
            .setExceedRendererCapabilitiesIfNecessary(trackType != C.TRACK_TYPE_AUDIO)
            .clearOverridesOfType(trackType)

        if (trackType == C.TRACK_TYPE_AUDIO) {
            val targetGroupIndex = getPreferredSupportedAudioGroupIndex(info, rendererIndex, groups, selection)
            if (targetGroupIndex != C.INDEX_UNSET) {
                builder.addOverride(TrackSelectionOverride(groups[targetGroupIndex], 0))
            }
            selector.parameters = builder.build()
            return
        }

        // Text tracks: flat index across groups (each sideloaded MergingMediaSource is its own group)
        var targetGroup: TrackGroup? = null
        var targetTrack = 0
        var flatIndex = 0
        val requestedIndex = selection.value?.toIntOrNull() ?: -1

        outer@ for (g in 0 until groups.length) {
            val group = groups[g]
            for (t in 0 until group.length) {
                val fmt = group.getFormat(t)
                val matches = when (selection.type) {
                    "index" -> flatIndex == requestedIndex
                    "language" -> fmt.language != null && fmt.language.equals(selection.value, ignoreCase = true)
                    "title" -> fmt.label != null && fmt.label == selection.value
                    else -> flatIndex == 0
                }
                if (matches) {
                    targetGroup = group
                    targetTrack = t
                    break@outer
                }
                flatIndex++
            }
        }

        if (targetGroup != null) {
            builder.addOverride(TrackSelectionOverride(targetGroup, targetTrack))
        }
        selector.parameters = builder.build()
    }

    private fun applyVideoTrackSelection(
        p: ExoPlayer,
        selector: DefaultTrackSelector,
        rendererIndex: Int,
        selection: VegaTrackSelection,
    ) {
        val builder = selector.parameters.buildUpon()
            .setRendererDisabled(rendererIndex, false)
            .setExceedRendererCapabilitiesIfNecessary(true)
            .setExceedVideoConstraintsIfNecessary(true)
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)

        if (selection.type == "auto") {
            builder.setMaxVideoBitrate(Int.MAX_VALUE)
            selector.parameters = builder.build()
            return
        }

        val requested = selection.value?.toIntOrNull() ?: return
        for (group in p.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            val mediaGroup = group.mediaTrackGroup
            val selectedIndices = mutableListOf<Int>()

            when (selection.type) {
                "index" -> if (requested in 0 until mediaGroup.length) selectedIndices.add(requested)
                "resolution" -> {
                    for (i in 0 until mediaGroup.length) {
                        if (mediaGroup.getFormat(i).height == requested) {
                            selectedIndices.add(i)
                            break
                        }
                    }
                }
            }

            if (selectedIndices.isNotEmpty()) {
                builder.setMaxVideoBitrate(Int.MAX_VALUE)
                builder.addOverride(TrackSelectionOverride(mediaGroup, selectedIndices))
                selector.parameters = builder.build()
                return
            }
        }
    }

    private fun getTrackRendererIndex(trackType: Int): Int {
        val info = trackSelector?.currentMappedTrackInfo ?: return C.INDEX_UNSET
        for (i in 0 until info.rendererCount) {
            if (info.getRendererType(i) == trackType) return i
        }
        return C.INDEX_UNSET
    }

    private fun isPassthroughOnlyMimeType(mimeType: String?): Boolean {
        if (mimeType == null || mimeType !in PASSTHROUGH_AUDIO_MIME_TYPES) return false
        if (FFMPEG_AUDIO_AVAILABLE) return false
        return try {
            val codecs = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            val hasSoftware = codecs.any { info ->
                !info.isEncoder && info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) } &&
                    (info.name.startsWith("OMX.google.") || info.name.startsWith("c2.android."))
            }
            !hasSoftware
        } catch (_: Exception) {
            true
        }
    }

    private fun isTrackGroupSupported(
        info: MappingTrackSelector.MappedTrackInfo,
        rendererIndex: Int,
        groups: androidx.media3.exoplayer.source.TrackGroupArray,
        groupIndex: Int,
    ): Boolean {
        if (groupIndex == C.INDEX_UNSET || groupIndex >= groups.length) return false
        val group = groups[groupIndex]
        for (t in 0 until group.length) {
            val support = RendererCapabilities.getFormatSupport(info.getTrackSupport(rendererIndex, groupIndex, t))
            if (support != C.FORMAT_HANDLED && support != C.FORMAT_EXCEEDS_CAPABILITIES) continue
            val fmt = group.getFormat(t)
            if (!isPassthroughOnlyMimeType(fmt.sampleMimeType)) return true
        }
        return false
    }

    private fun getPreferredSupportedAudioGroupIndex(
        info: MappingTrackSelector.MappedTrackInfo,
        rendererIndex: Int,
        groups: androidx.media3.exoplayer.source.TrackGroupArray,
        selection: VegaTrackSelection,
    ): Int {
        if (groups.length == 0) return C.INDEX_UNSET
        var preferred = C.INDEX_UNSET

        when (selection.type) {
            "language" -> {
                for (i in 0 until groups.length) {
                    val fmt = groups[i].getFormat(0)
                    if (fmt.language == selection.value && isTrackGroupSupported(info, rendererIndex, groups, i)) {
                        preferred = i
                        break
                    }
                }
            }
            "title" -> {
                for (i in 0 until groups.length) {
                    val fmt = groups[i].getFormat(0)
                    if (fmt.label == selection.value && isTrackGroupSupported(info, rendererIndex, groups, i)) {
                        preferred = i
                        break
                    }
                }
            }
            "index" -> {
                val idx = selection.value?.toIntOrNull() ?: C.INDEX_UNSET
                if (idx in 0 until groups.length && isTrackGroupSupported(info, rendererIndex, groups, idx)) {
                    preferred = idx
                }
            }
            else -> {
                val defaultLang = Locale.getDefault().isO3Language
                for (i in 0 until groups.length) {
                    val fmt = groups[i].getFormat(0)
                    if (fmt.language == defaultLang && isTrackGroupSupported(info, rendererIndex, groups, i)) {
                        preferred = i
                        break
                    }
                }
            }
        }

        if (preferred != C.INDEX_UNSET) return preferred

        for (i in 0 until groups.length) {
            if (isTrackGroupSupported(info, rendererIndex, groups, i)) return i
        }
        return C.INDEX_UNSET
    }

    private fun recoverFromUnsupportedAudioTrack(): Boolean {
        val p = player ?: return false
        val selector = trackSelector ?: return false
        val info = selector.currentMappedTrackInfo ?: return false
        val rendererIndex = getTrackRendererIndex(C.TRACK_TYPE_AUDIO)
        if (rendererIndex == C.INDEX_UNSET) return false
        val groups = info.getTrackGroups(rendererIndex)
        if (groups.length == 0) return false

        val currentGroup = p.currentTrackSelections.get(rendererIndex)?.trackGroup
        val currentGroupIndex = (0 until groups.length).firstOrNull { groups[it] === currentGroup } ?: C.INDEX_UNSET
        if (isTrackGroupSupported(info, rendererIndex, groups, currentGroupIndex)) return false

        val fallback = getPreferredSupportedAudioGroupIndex(info, rendererIndex, groups, selectedAudioTrack)
        if (fallback == C.INDEX_UNSET || fallback == currentGroupIndex) return false

        val pos = p.currentPosition.coerceAtLeast(0L)
        val play = p.playWhenReady
        selectedAudioTrack = VegaTrackSelection("index", fallback.toString())
        applyTrackSelection(C.TRACK_TYPE_AUDIO, selectedAudioTrack)
        p.prepare()
        if (pos > 0L) p.seekTo(pos)
        p.playWhenReady = play
        return true
    }

    // ---- Lifecycle & Helpers -----------------------------------------------

    private fun startProgressTicker() {
        mainHandler.removeCallbacks(progressRunnable)
        mainHandler.post(progressRunnable)
    }

    private fun updateKeepScreenOn() {
        val active = preventDisplaySleep && (player?.isPlaying == true || player?.playbackState == Player.STATE_BUFFERING)
        keepScreenOn = active
    }

    override fun onHostResume() {
        if (!playInBackground && !isPaused) {
            player?.playWhenReady = true
        }
    }

    override fun onHostPause() {
        if (!playInBackground) {
            player?.playWhenReady = false
        }
    }

    override fun onHostDestroy() {
        destroy()
    }

    fun destroy() {
        if (isReleased) return
        isReleased = true
        reactContext.removeLifecycleEventListener(this)
        mainHandler.removeCallbacks(prepareRunnable)
        mainHandler.removeCallbacks(progressRunnable)
        releasePlayer()
    }

    private fun releasePlayer() {
        audioBoost.release()
        playerView.player = null
        player?.let { exo ->
            exo.removeListener(playerListener)
            exo.release()
        }
        player = null
        trackSelector = null
        isPrepared = false
    }

    private fun dispatchEvent(eventName: String, payload: WritableMap) {
        val dispatcher = UIManagerHelper.getEventDispatcherForReactTag(reactContext, id) ?: return
        val surfaceId = UIManagerHelper.getSurfaceId(this)
        dispatcher.dispatchEvent(DirectEvent(surfaceId, id, eventName, payload))
    }

    private class DirectEvent(
        surfaceId: Int,
        viewTag: Int,
        private val name: String,
        private val data: WritableMap,
    ) : Event<DirectEvent>(surfaceId, viewTag) {
        override fun getEventName(): String = name
        override fun getEventData(): WritableMap = data
    }

    private class SafeSubtitleDataSource(
        private val upstream: DataSource,
    ) : DataSource {
        private var fallbackStream: ByteArrayInputStream? = null
        private var isFallback = false
        private var currentUri: Uri? = null

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            currentUri = dataSpec.uri
            isFallback = false
            fallbackStream = null
            return try {
                upstream.open(dataSpec)
            } catch (e: Exception) {
                Log.w(PLAYER_TAG, "Failed to load external subtitle ${dataSpec.uri}: ${e.message}")
                isFallback = true
                fallbackStream = ByteArrayInputStream(EMPTY_VTT)
                EMPTY_VTT.size.toLong()
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (isFallback) {
                val stream = fallbackStream ?: return C.RESULT_END_OF_INPUT
                val count = stream.read(buffer, offset, length)
                return if (count == -1) C.RESULT_END_OF_INPUT else count
            }
            return try {
                upstream.read(buffer, offset, length)
            } catch (e: Exception) {
                Log.w(PLAYER_TAG, "Failed reading subtitle stream: ${e.message}")
                C.RESULT_END_OF_INPUT
            }
        }

        override fun getUri(): Uri? = if (isFallback) currentUri else upstream.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            if (isFallback) emptyMap() else upstream.responseHeaders

        override fun close() {
            if (!isFallback) {
                try {
                    upstream.close()
                } catch (_: Exception) {
                }
            }
            fallbackStream = null
            isFallback = false
        }

        companion object {
            private val EMPTY_VTT = "WEBVTT\n\n".toByteArray(StandardCharsets.UTF_8)
        }
    }

    companion object {
        private val PASSTHROUGH_AUDIO_MIME_TYPES = setOf(
            "audio/eac3",
            "audio/eac3-joc",
            "audio/ac3",
            "audio/true-hd",
        )

        private val FFMPEG_AUDIO_AVAILABLE: Boolean = try {
            androidx.media3.decoder.ffmpeg.FfmpegLibrary.isAvailable()
        } catch (_: Throwable) {
            false
        }

        private fun readableMapToStringMap(map: ReadableMap?): Map<String, String> {
            if (map == null) return emptyMap()
            val out = mutableMapOf<String, String>()
            val it = map.keySetIterator()
            while (it.hasNextKey()) {
                val key = it.nextKey()
                val value = map.getString(key)
                if (value != null) out[key] = value
            }
            return out
        }

        private fun parseDrm(map: ReadableMap?): VegaDrmConfig? {
            if (map == null) return null
            val type = map.getString("type")?.trim().orEmpty()
            if (type.isEmpty()) return null
            return VegaDrmConfig(
                type = type,
                licenseServer = if (map.hasKey("licenseServer")) map.getString("licenseServer") else null,
                headers = readableMapToStringMap(if (map.hasKey("headers")) map.getMap("headers") else null),
                multiDrm = map.hasKey("multiDrm") && map.getBoolean("multiDrm"),
            )
        }

        private fun parseTrackSelection(map: ReadableMap?, defaultType: String): VegaTrackSelection {
            if (map == null) return VegaTrackSelection(defaultType, null)
            val type = map.getString("type") ?: defaultType
            val value = if (map.hasKey("value") && !map.isNull("value")) {
                when (map.getType("value")) {
                    com.facebook.react.bridge.ReadableType.Number -> map.getInt("value").toString()
                    com.facebook.react.bridge.ReadableType.String -> map.getString("value")
                    else -> null
                }
            } else {
                null
            }
            return VegaTrackSelection(type, value)
        }

        private fun resolveStreamType(uri: Uri, explicitType: String?): String {
            if (!explicitType.isNullOrBlank()) return explicitType.lowercase(Locale.US)
            val scheme = uri.scheme?.lowercase(Locale.US)
            if (scheme == "rtsp") return "rtsp"
            val path = uri.path?.lowercase(Locale.US).orEmpty()
            return when {
                path.endsWith(".m3u8") || path.contains(".m3u8") -> "m3u8"
                path.endsWith(".mpd") -> "mpd"
                path.endsWith(".ism") || path.endsWith(".isml") -> "ism"
                scheme == "file" || scheme == "content" -> "progressive"
                else -> "auto"
            }
        }

        private fun resolveSubtitleMimeType(rawMime: String, uri: String): String {
            val lowerMime = rawMime.lowercase(Locale.US)
            if (lowerMime.isNotEmpty() &&
                lowerMime != "application/octet-stream" &&
                lowerMime != "text/plain"
            ) {
                return if (lowerMime == "text/srt") MimeTypes.APPLICATION_SUBRIP else rawMime
            }
            val lowerUri = uri.lowercase(Locale.US)
            return when {
                lowerUri.contains(".vtt") -> MimeTypes.TEXT_VTT
                lowerUri.contains(".ttml") || lowerUri.contains(".xml") || lowerUri.contains(".dfxp") ->
                    MimeTypes.APPLICATION_TTML
                else -> MimeTypes.APPLICATION_SUBRIP
            }
        }

        private fun isSameVideoFormat(format: Format?, activeFormat: Format?): Boolean {
            if (format == null || activeFormat == null) return false
            if (format.width > 0 && format.height > 0 && activeFormat.width > 0 && activeFormat.height > 0) {
                if (format.width == activeFormat.width && format.height == activeFormat.height) {
                    return if (format.bitrate > 0 && activeFormat.bitrate > 0) {
                        format.bitrate == activeFormat.bitrate
                    } else {
                        true
                    }
                }
            }
            if (format.id != null && activeFormat.id != null && format.id == activeFormat.id) {
                return true
            }
            return format.height > 0 && format.height == activeFormat.height
        }
    }
}
