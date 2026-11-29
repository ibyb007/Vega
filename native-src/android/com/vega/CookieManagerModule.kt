package com.vega

import android.webkit.CookieManager
import com.facebook.react.ReactPackage
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.uimanager.ViewManager
import java.net.URI

/**
 * Native Kotlin wrapper over android.webkit.CookieManager, replacing
 * `@preeternal/react-native-cookie-manager`.
 */
class CookieManagerModule(reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    override fun getName(): String = "VegaCookieManagerModule"

    private fun manager(): CookieManager? = try {
        CookieManager.getInstance().apply { setAcceptCookie(true) }
    } catch (_: Throwable) {
        null
    }

    @ReactMethod
    fun flush(promise: Promise) {
        try {
            manager()?.flush()
            promise.resolve(null)
        } catch (e: Exception) {
            promise.reject("COOKIE_FLUSH_FAILED", e.message, e)
        }
    }

    @ReactMethod
    fun get(url: String, @Suppress("UNUSED_PARAMETER") useWebKit: Boolean, promise: Promise) {
        try {
            val result = Arguments.createMap()
            val raw = manager()?.getCookie(url)
            if (!raw.isNullOrBlank()) {
                for (pair in raw.split(";")) {
                    val trimmed = pair.trim()
                    val eqIdx = trimmed.indexOf('=')
                    if (eqIdx > 0) {
                        val name = trimmed.substring(0, eqIdx).trim()
                        val value = trimmed.substring(eqIdx + 1).trim()
                        if (name.isNotEmpty()) {
                            result.putMap(
                                name,
                                Arguments.createMap().apply {
                                    putString("name", name)
                                    putString("value", value)
                                },
                            )
                        }
                    }
                }
            }
            promise.resolve(result)
        } catch (e: Exception) {
            promise.reject("COOKIE_GET_FAILED", e.message, e)
        }
    }

    @ReactMethod
    fun set(url: String, cookie: ReadableMap, promise: Promise) {
        try {
            val cm = manager()
            if (cm == null) {
                promise.resolve(false)
                return
            }

            val name = cookie.getString("name").orEmpty().trim()
            if (name.isEmpty()) {
                promise.reject("COOKIE_INVALID", "Cookie name is required")
                return
            }
            val value = if (cookie.hasKey("value") && !cookie.isNull("value")) {
                cookie.getString("value").orEmpty()
            } else {
                ""
            }

            val sb = StringBuilder("$name=$value")
            val path = if (cookie.hasKey("path")) cookie.getString("path") else "/"
            if (!path.isNullOrBlank()) {
                sb.append("; Path=").append(path)
            }
            val domain = if (cookie.hasKey("domain")) cookie.getString("domain") else null
            if (!domain.isNullOrBlank()) {
                sb.append("; Domain=").append(domain)
            }
            val expires = if (cookie.hasKey("expires")) cookie.getString("expires") else null
            if (!expires.isNullOrBlank()) {
                sb.append("; Expires=").append(expires)
            }
            if (cookie.hasKey("secure") && cookie.getBoolean("secure")) {
                sb.append("; Secure")
            }
            if (cookie.hasKey("httpOnly") && cookie.getBoolean("httpOnly")) {
                sb.append("; HttpOnly")
            }

            cm.setCookie(url, sb.toString())
            cm.flush()
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("COOKIE_SET_FAILED", e.message, e)
        }
    }

    @ReactMethod
    fun clearByName(url: String, name: String, promise: Promise) {
        try {
            val cm = manager()
            if (cm == null || name.isBlank()) {
                promise.resolve(false)
                return
            }

            val expired = "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/"
            cm.setCookie(url, expired)

            val host = try {
                URI(url).host
            } catch (_: Exception) {
                null
            }
            if (!host.isNullOrBlank()) {
                cm.setCookie(url, "$expired; Domain=$host")
                cm.setCookie(url, "$expired; Domain=.$host")
            }

            cm.flush()
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("COOKIE_CLEAR_BY_NAME_FAILED", e.message, e)
        }
    }

    @ReactMethod
    fun clearAll(promise: Promise) {
        try {
            val cm = manager()
            if (cm == null) {
                promise.resolve(false)
                return
            }
            cm.removeAllCookies { removed ->
                try {
                    cm.flush()
                } catch (_: Exception) {
                }
                promise.resolve(removed)
            }
        } catch (e: Exception) {
            promise.reject("COOKIE_CLEAR_ALL_FAILED", e.message, e)
        }
    }
}

class CookieManagerPackage : ReactPackage {
    override fun createNativeModules(reactContext: ReactApplicationContext): List<NativeModule> {
        return listOf(CookieManagerModule(reactContext))
    }

    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> {
        return emptyList()
    }
}
