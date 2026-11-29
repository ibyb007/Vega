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

class VegaBrowseViewManager : SimpleViewManager<VegaBrowseView>() {

    override fun getName(): String = REACT_CLASS

    override fun createViewInstance(reactContext: ThemedReactContext): VegaBrowseView {
        return VegaBrowseView(reactContext)
    }

    @ReactProp(name = "rows")
    fun setRows(view: VegaBrowseView, rows: ReadableArray?) {
        view.setRowsProp(rows)
    }

    @ReactProp(name = "selectedRowKey")
    fun setSelectedRowKey(view: VegaBrowseView, rowKey: String?) {
        view.setSelectedPositionProp(rowKey ?: "", null)
    }

    @ReactProp(name = "selectedCol", defaultInt = 0)
    fun setSelectedCol(view: VegaBrowseView, col: Int) {
        view.setSelectedPositionProp(null, col)
    }

    @ReactProp(name = "allowExitUp", defaultBoolean = false)
    fun setAllowExitUp(view: VegaBrowseView, allow: Boolean) {
        view.setAllowExitUpProp(allow)
    }

    @ReactProp(name = "nextFocusUpTag", defaultInt = -1)
    fun setNextFocusUpTag(view: VegaBrowseView, tag: Int) {
        view.setNextFocusUpTagProp(if (tag > 0) tag else null)
    }

    @ReactProp(name = "hasTVPreferredFocus", defaultBoolean = false)
    fun setHasTVPreferredFocus(view: VegaBrowseView, preferred: Boolean) {
        view.setHasTVPreferredFocusProp(preferred)
    }

    override fun receiveCommand(root: VegaBrowseView, commandId: String, args: ReadableArray?) {
        when (commandId) {
            "focus" -> root.focusBrowse()
            "select" -> {
                if (args != null && args.size() >= 2) {
                    val rowKey = args.getString(0).orEmpty()
                    val col = args.getInt(1)
                    root.selectPosition(rowKey, col)
                }
            }
        }
    }

    override fun getExportedCustomDirectEventTypeConstants(): Map<String, Any> {
        return MapBuilder.builder<String, Any>()
            .put("onVegaItemFocused", MapBuilder.of("registrationName", "onVegaItemFocused"))
            .put("onVegaItemPress", MapBuilder.of("registrationName", "onVegaItemPress"))
            .put("onVegaItemLongPress", MapBuilder.of("registrationName", "onVegaItemLongPress"))
            .put("onVegaNeedMore", MapBuilder.of("registrationName", "onVegaNeedMore"))
            .put("onVegaBrowseFocusChange", MapBuilder.of("registrationName", "onVegaBrowseFocusChange"))
            .build()
    }

    companion object {
        const val REACT_CLASS = "VegaBrowseView"
    }
}

class VegaBrowsePackage : ReactPackage {
    override fun createNativeModules(reactContext: ReactApplicationContext): List<NativeModule> = emptyList()

    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> {
        return listOf(VegaBrowseViewManager())
    }
}
