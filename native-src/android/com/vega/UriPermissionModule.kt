package com.vega

import android.content.Intent
import android.net.Uri
import com.facebook.react.ReactPackage
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.uimanager.ViewManager

/**
 * Persists Storage Access Framework (ACTION_OPEN_DOCUMENT) read permissions
 * across app restarts without copying the underlying file to app cache.
 */
class UriPermissionModule(private val reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    override fun getName(): String = "UriPermissionModule"

    @ReactMethod
    fun takePersistableUriPermission(uriString: String, promise: Promise) {
        try {
            val uri = Uri.parse(uriString)
            reactContext.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
            promise.resolve(true)
        } catch (error: Exception) {
            promise.reject("TAKE_PERSISTABLE_URI_PERMISSION_FAILED", error.message, error)
        }
    }

    @ReactMethod
    fun releasePersistableUriPermission(uriString: String, promise: Promise) {
        try {
            val uri = Uri.parse(uriString)
            reactContext.contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
            promise.resolve(true)
        } catch (_: Exception) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun getPersistedUriPermissions(promise: Promise) {
        try {
            val uris = reactContext.contentResolver.persistedUriPermissions.map { it.uri.toString() }
            promise.resolve(Arguments.fromList(uris))
        } catch (error: Exception) {
            promise.reject("GET_PERSISTED_URI_PERMISSIONS_FAILED", error.message, error)
        }
    }
}

class UriPermissionPackage : ReactPackage {
    override fun createNativeModules(reactContext: ReactApplicationContext): List<NativeModule> {
        return listOf(UriPermissionModule(reactContext))
    }

    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> {
        return emptyList()
    }
}
