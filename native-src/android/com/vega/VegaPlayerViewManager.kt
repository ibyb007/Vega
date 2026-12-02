package com.vega

import androidx.media3.common.util.UnstableApi
import com.facebook.react.ReactPackage
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.common.MapBuilder
import com.facebook.react.uimanager.SimpleViewManager
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.ViewManager
import com.facebook.react.uimanager.annotations.ReactProp

@UnstableApi
class VegaPlayerViewManager : SimpleViewManager<VegaPlayerView>() {

    override fun getName(): String = REACT_CLASS

    override fun createViewInstance(reactContext: ThemedReactContext): VegaPlayerView {
        return VegaPlayerView(reactContext)
    }

    override fun onDropViewInstance(view: VegaPlayerView) {
        super.onDropViewInstance(view)
        view.destroy()
    }

    @ReactProp(name = "source")
    fun setSource(view: VegaPlayerView, source: ReadableMap?) {
        view.setSource(source)
    }

    @ReactProp(name = "textTracks")
    fun setTextTracks(view: VegaPlayerView, tracks: ReadableArray?) {
        view.setTextTracks(tracks)
    }

    @ReactProp(name = "bufferConfig")
    fun setBufferConfig(view: VegaPlayerView, config: ReadableMap?) {
        view.setBufferConfig(config)
    }

    @ReactProp(name = "resizeMode")
    fun setResizeMode(view: VegaPlayerView, resizeMode: String?) {
        view.setResizeModeProp(resizeMode)
    }

    @ReactProp(name = "paused", defaultBoolean = false)
    fun setPaused(view: VegaPlayerView, paused: Boolean) {
        view.setPausedProp(paused)
    }

    @ReactProp(name = "playInBackground", defaultBoolean = false)
    fun setPlayInBackground(view: VegaPlayerView, playInBackground: Boolean) {
        view.setPlayInBackgroundProp(playInBackground)
    }

    @ReactProp(name = "preventsDisplaySleepDuringVideoPlayback", defaultBoolean = true)
    fun setPreventsDisplaySleep(view: VegaPlayerView, prevent: Boolean) {
        view.setPreventsDisplaySleepProp(prevent)
    }

    @ReactProp(name = "progressUpdateInterval", defaultFloat = 250f)
    fun setProgressUpdateInterval(view: VegaPlayerView, intervalMs: Float) {
        view.setProgressUpdateIntervalProp(intervalMs)
    }

    @ReactProp(name = "volume", defaultFloat = 1f)
    fun setVolume(view: VegaPlayerView, volume: Float) {
        view.setVolumeProp(volume)
    }

    @ReactProp(name = "muted", defaultBoolean = false)
    fun setMuted(view: VegaPlayerView, muted: Boolean) {
        view.setMutedProp(muted)
    }

    @ReactProp(name = "rate", defaultFloat = 1f)
    fun setRate(view: VegaPlayerView, rate: Float) {
        view.setRateProp(rate)
    }

    @ReactProp(name = "audioBoostGain", defaultFloat = 0f)
    fun setAudioBoostGain(view: VegaPlayerView, gainDb: Float) {
        view.setAudioBoostGainProp(gainDb)
    }

    @ReactProp(name = "audioBoostMode")
    fun setAudioBoostMode(view: VegaPlayerView, mode: String?) {
        view.setAudioBoostModeProp(mode)
    }

    @ReactProp(name = "subtitleStyle")
    fun setSubtitleStyle(view: VegaPlayerView, style: ReadableMap?) {
        view.setSubtitleStyleProp(style)
    }

    @ReactProp(name = "selectedVideoTrack")
    fun setSelectedVideoTrack(view: VegaPlayerView, track: ReadableMap?) {
        view.setSelectedVideoTrackProp(track)
    }

    @ReactProp(name = "selectedAudioTrack")
    fun setSelectedAudioTrack(view: VegaPlayerView, track: ReadableMap?) {
        view.setSelectedAudioTrackProp(track)
    }

    @ReactProp(name = "selectedTextTrack")
    fun setSelectedTextTrack(view: VegaPlayerView, track: ReadableMap?) {
        view.setSelectedTextTrackProp(track)
    }

    @ReactProp(name = "nativeControls", defaultBoolean = false)
    fun setNativeControls(view: VegaPlayerView, enabled: Boolean) {
        view.setNativeControlsProp(enabled)
    }

    @ReactProp(name = "overlaySuppressed", defaultBoolean = false)
    fun setOverlaySuppressed(view: VegaPlayerView, suppressed: Boolean) {
        view.setOverlaySuppressedProp(suppressed)
    }

    @ReactProp(name = "mediaTitle")
    fun setMediaTitle(view: VegaPlayerView, title: String?) {
        view.setMediaTitleProp(title)
    }

    @ReactProp(name = "hasNextEpisode", defaultBoolean = false)
    fun setHasNextEpisode(view: VegaPlayerView, hasNext: Boolean) {
        view.setHasNextEpisodeProp(hasNext)
    }

    @ReactProp(name = "hasEpisodes", defaultBoolean = false)
    fun setHasEpisodes(view: VegaPlayerView, hasEpisodes: Boolean) {
        view.setHasEpisodesProp(hasEpisodes)
    }

    @ReactProp(name = "audioBoostProfile")
    fun setAudioBoostProfile(view: VegaPlayerView, profile: String?) {
        view.setAudioBoostProfileProp(profile)
    }

    @ReactProp(name = "selectedSourceQualityLabel")
    fun setSelectedSourceQualityLabel(view: VegaPlayerView, label: String?) {
        view.setSelectedSourceQualityLabelProp(label)
    }

    @ReactProp(name = "activeMediaUrl")
    fun setActiveMediaUrl(view: VegaPlayerView, url: String?) {
        view.setActiveMediaUrlProp(url)
    }

    @ReactProp(name = "serverOptions")
    fun setServerOptions(view: VegaPlayerView, options: ReadableArray?) {
        view.setServerOptionsProp(options)
    }

    @ReactProp(name = "qualityOptions")
    fun setQualityOptions(view: VegaPlayerView, options: ReadableArray?) {
        view.setQualityOptionsProp(options)
    }

    @ReactProp(name = "subtitleAddons")
    fun setSubtitleAddons(view: VegaPlayerView, addons: ReadableArray?) {
        view.setSubtitleAddonsProp(addons)
    }

    @ReactProp(name = "addonSubtitlesState")
    fun setAddonSubtitlesState(view: VegaPlayerView, state: ReadableMap?) {
        view.setAddonSubtitlesStateProp(state)
    }

    @ReactProp(name = "subtitleOffsetMs", defaultInt = 0)
    fun setSubtitleOffsetMs(view: VegaPlayerView, offsetMs: Int) {
        view.setSubtitleOffsetMsProp(offsetMs)
    }

    @ReactProp(name = "pauseMetadata")
    fun setPauseMetadata(view: VegaPlayerView, map: ReadableMap?) {
        view.setPauseMetadataProp(map)
    }

    override fun receiveCommand(root: VegaPlayerView, commandId: String, args: ReadableArray?) {
        when (commandId) {
            "seek" -> {
                if (args != null && args.size() > 0) {
                    root.seekToSeconds(args.getDouble(0))
                }
            }
            "showControls" -> root.showControlsCommand()
            "hideControls" -> root.hideControlsCommand()
            "focusPlayer" -> root.focusPlayerCommand()
        }
    }

    override fun getExportedCustomDirectEventTypeConstants(): Map<String, Any> {
        return MapBuilder.builder<String, Any>()
            .put("onVegaLoad", MapBuilder.of("registrationName", "onVegaLoad"))
            .put("onVegaProgress", MapBuilder.of("registrationName", "onVegaProgress"))
            .put("onVegaBuffer", MapBuilder.of("registrationName", "onVegaBuffer"))
            .put("onVegaEnd", MapBuilder.of("registrationName", "onVegaEnd"))
            .put("onVegaError", MapBuilder.of("registrationName", "onVegaError"))
            .put("onVegaVideoTracks", MapBuilder.of("registrationName", "onVegaVideoTracks"))
            .put("onVegaAudioTracks", MapBuilder.of("registrationName", "onVegaAudioTracks"))
            .put("onVegaTextTracks", MapBuilder.of("registrationName", "onVegaTextTracks"))
            .put("onVegaTogglePause", MapBuilder.of("registrationName", "onVegaTogglePause"))
            .put("onVegaUserSeek", MapBuilder.of("registrationName", "onVegaUserSeek"))
            .put("onVegaResizeMode", MapBuilder.of("registrationName", "onVegaResizeMode"))
            .put("onVegaSelectAudio", MapBuilder.of("registrationName", "onVegaSelectAudio"))
            .put("onVegaSelectText", MapBuilder.of("registrationName", "onVegaSelectText"))
            .put("onVegaSelectVideo", MapBuilder.of("registrationName", "onVegaSelectVideo"))
            .put("onVegaLoadSubtitleAddon", MapBuilder.of("registrationName", "onVegaLoadSubtitleAddon"))
            .put("onVegaSelectAddonSubtitle", MapBuilder.of("registrationName", "onVegaSelectAddonSubtitle"))
            .put("onVegaSubtitleOffset", MapBuilder.of("registrationName", "onVegaSubtitleOffset"))
            .put("onVegaSelectServer", MapBuilder.of("registrationName", "onVegaSelectServer"))
            .put("onVegaSelectQualitySource", MapBuilder.of("registrationName", "onVegaSelectQualitySource"))
            .put("onVegaPlayerAction", MapBuilder.of("registrationName", "onVegaPlayerAction"))
            .put("onVegaControlsVisibility", MapBuilder.of("registrationName", "onVegaControlsVisibility"))
            .build()
    }

    companion object {
        const val REACT_CLASS = "VegaPlayerView"
    }
}

@UnstableApi
class VegaPlayerPackage : ReactPackage {
    override fun createNativeModules(reactContext: ReactApplicationContext): List<NativeModule> = emptyList()

    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> {
        return listOf(VegaPlayerViewManager())
    }
}
