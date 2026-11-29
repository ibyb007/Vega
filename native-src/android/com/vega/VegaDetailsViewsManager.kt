package com.vega

import com.facebook.react.ReactPackage
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.common.MapBuilder
import com.facebook.react.uimanager.SimpleViewManager
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.ViewManager
import com.facebook.react.uimanager.annotations.ReactProp

class VegaEpisodeListViewManager : SimpleViewManager<VegaEpisodeListView>() {

    override fun getName(): String = REACT_CLASS

    override fun createViewInstance(reactContext: ThemedReactContext): VegaEpisodeListView {
        return VegaEpisodeListView(reactContext)
    }

    @ReactProp(name = "rows")
    fun setRows(view: VegaEpisodeListView, rows: ReadableArray?) {
        view.setRowsProp(rows)
    }

    @ReactProp(name = "targetKey")
    fun setTargetKey(view: VegaEpisodeListView, targetKey: String?) {
        view.setTargetKeyProp(targetKey)
    }

    @ReactProp(name = "focusNonce", defaultInt = 0)
    fun setFocusNonce(view: VegaEpisodeListView, nonce: Int) {
        view.setFocusNonceProp(nonce)
    }

    @ReactProp(name = "hasTVPreferredFocus", defaultBoolean = false)
    fun setHasTVPreferredFocus(view: VegaEpisodeListView, preferred: Boolean) {
        view.setHasTVPreferredFocusProp(preferred)
    }

    @ReactProp(name = "paused", defaultBoolean = false)
    fun setPaused(view: VegaEpisodeListView, paused: Boolean) {
        view.setPausedProp(paused)
    }

    override fun getExportedCustomDirectEventTypeConstants(): Map<String, Any> {
        return MapBuilder.builder<String, Any>()
            .put("onVegaEpisodeFocused", MapBuilder.of("registrationName", "onVegaEpisodeFocused"))
            .put("onVegaEpisodePress", MapBuilder.of("registrationName", "onVegaEpisodePress"))
            .put("onVegaEpisodeFocusChange", MapBuilder.of("registrationName", "onVegaEpisodeFocusChange"))
            .build()
    }

    companion object {
        const val REACT_CLASS = "VegaEpisodeListView"
    }
}

class VegaCreditsRowViewManager : SimpleViewManager<VegaCreditsRowView>() {

    override fun getName(): String = REACT_CLASS

    override fun createViewInstance(reactContext: ThemedReactContext): VegaCreditsRowView {
        return VegaCreditsRowView(reactContext)
    }

    @ReactProp(name = "directors")
    fun setDirectors(view: VegaCreditsRowView, directors: ReadableArray?) {
        lastDirectors[view] = directors
        view.setCreditsProp(directors, lastCast[view])
    }

    @ReactProp(name = "cast")
    fun setCast(view: VegaCreditsRowView, cast: ReadableArray?) {
        lastCast[view] = cast
        view.setCreditsProp(lastDirectors[view], cast)
    }

    override fun onDropViewInstance(view: VegaCreditsRowView) {
        super.onDropViewInstance(view)
        lastDirectors.remove(view)
        lastCast.remove(view)
    }

    override fun getExportedCustomDirectEventTypeConstants(): Map<String, Any> {
        return MapBuilder.builder<String, Any>()
            .put("onVegaCreditsFocusChange", MapBuilder.of("registrationName", "onVegaCreditsFocusChange"))
            .build()
    }

    private val lastDirectors = java.util.WeakHashMap<VegaCreditsRowView, ReadableArray?>()
    private val lastCast = java.util.WeakHashMap<VegaCreditsRowView, ReadableArray?>()

    companion object {
        const val REACT_CLASS = "VegaCreditsRowView"
    }
}

class VegaDetailsPackage : ReactPackage {
    override fun createNativeModules(reactContext: ReactApplicationContext): List<NativeModule> = emptyList()

    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> {
        return listOf(
            VegaEpisodeListViewManager(),
            VegaCreditsRowViewManager(),
        )
    }
}
