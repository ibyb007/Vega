package com.vega

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.util.Base64
import android.util.LruCache
import androidx.palette.graphics.Palette
import com.facebook.react.ReactPackage
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.bridge.WritableMap
import com.facebook.react.modules.network.OkHttpClientProvider
import com.facebook.react.uimanager.ViewManager
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.Executors

/**
 * Native replacement for `react-native-image-colors` backed by AndroidX Palette
 * and Vega's DoH-enabled OkHttpClient. Eliminates the node_modules Gradle
 * patch while keeping bitmap decoding off the JS thread.
 */
class ImageAccentModule(private val reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    private data class ColorResult(
        val vibrant: String,
        val dominant: String,
        val darkVibrant: String,
        val lightVibrant: String,
        val muted: String,
        val darkMuted: String,
        val lightMuted: String,
        val average: String,
    ) {
        fun toWritableMap(): WritableMap = Arguments.createMap().apply {
            putString("platform", "android")
            putString("vibrant", vibrant)
            putString("dominant", dominant)
            putString("darkVibrant", darkVibrant)
            putString("lightVibrant", lightVibrant)
            putString("muted", muted)
            putString("darkMuted", darkMuted)
            putString("lightMuted", lightMuted)
            putString("average", average)
        }
    }

    private val executor = Executors.newFixedThreadPool(2)
    private val cache = object : LruCache<String, ColorResult>(256) {}

    override fun getName(): String = "ImageAccentModule"

    @ReactMethod
    fun getColors(uriString: String, config: ReadableMap?, promise: Promise) {
        if (uriString.isBlank()) {
            promise.reject("IMAGE_ACCENT_INVALID_URI", "Image URI cannot be empty")
            return
        }

        val fallbackHex = parseFallbackHex(config)
        val useCache = if (config?.hasKey("cache") == true) config.getBoolean("cache") else true
        val cacheKey = if (config?.hasKey("key") == true) {
            config.getString("key")?.takeIf { it.isNotBlank() } ?: uriString
        } else {
            uriString
        }
        val pixelSpacing = if (config?.hasKey("pixelSpacing") == true) {
            config.getInt("pixelSpacing").coerceAtLeast(1)
        } else {
            8
        }

        if (useCache) {
            synchronized(cache) {
                cache.get(cacheKey)?.let { cached ->
                    promise.resolve(cached.toWritableMap())
                    return
                }
            }
        }

        executor.execute {
            var bitmap: Bitmap? = null
            try {
                val fallbackColor = Color.parseColor(fallbackHex)
                bitmap = loadDownsampledBitmap(uriString)
                    ?: throw IllegalStateException("Failed to decode image from $uriString")

                val palette = Palette.from(bitmap).maximumColorCount(16).generate()
                val avgHex = computeAverageHex(bitmap, pixelSpacing, fallbackHex)

                val result = ColorResult(
                    vibrant = toHex(palette.getVibrantColor(fallbackColor)),
                    dominant = toHex(palette.getDominantColor(fallbackColor)),
                    darkVibrant = toHex(palette.getDarkVibrantColor(fallbackColor)),
                    lightVibrant = toHex(palette.getLightVibrantColor(fallbackColor)),
                    muted = toHex(palette.getMutedColor(fallbackColor)),
                    darkMuted = toHex(palette.getDarkMutedColor(fallbackColor)),
                    lightMuted = toHex(palette.getLightMutedColor(fallbackColor)),
                    average = avgHex,
                )

                if (useCache) {
                    synchronized(cache) {
                        cache.put(cacheKey, result)
                    }
                }
                promise.resolve(result.toWritableMap())
            } catch (e: Exception) {
                promise.reject("IMAGE_ACCENT_FAILED", e.message, e)
            } finally {
                bitmap?.recycle()
            }
        }
    }

    @ReactMethod
    fun removeCacheItem(key: String) {
        synchronized(cache) {
            cache.remove(key)
        }
    }

    @ReactMethod
    fun clearCache() {
        synchronized(cache) {
            cache.evictAll()
        }
    }

    private fun loadDownsampledBitmap(uriString: String): Bitmap? {
        val bytes = fetchBytes(uriString) ?: return null
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)

        val maxDim = maxOf(boundsOpts.outWidth, boundsOpts.outHeight)
        var sampleSize = 1
        while (maxDim / sampleSize > TARGET_MAX_DIMENSION) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
    }

    private fun fetchBytes(uriString: String): ByteArray? {
        if (uriString.startsWith("data:")) {
            val comma = uriString.indexOf(',')
            if (comma < 0) return null
            val header = uriString.substring(0, comma)
            val payload = uriString.substring(comma + 1)
            return if (header.contains(";base64")) {
                Base64.decode(payload, Base64.DEFAULT)
            } else {
                null
            }
        }

        if (uriString.startsWith("http://") || uriString.startsWith("https://")) {
            val client = OkHttpClientProvider.getOkHttpClient()
            val request = Request.Builder().url(uriString).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("HTTP ${response.code} fetching $uriString")
                }
                return response.body?.bytes()
            }
        }

        val uri = Uri.parse(uriString)
        val stream: InputStream? = if (uri.scheme == "content") {
            reactContext.contentResolver.openInputStream(uri)
        } else if (uri.scheme == "file" || uri.scheme == null) {
            val path = uri.path ?: uriString
            java.io.FileInputStream(path)
        } else {
            reactContext.contentResolver.openInputStream(uri)
        }
        return stream?.use { it.readBytes() }
    }

    private fun computeAverageHex(bitmap: Bitmap, pixelSpacing: Int, fallbackHex: String): String {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return fallbackHex

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        var count = 0L

        var y = 0
        while (y < h) {
            val rowOffset = y * w
            var x = 0
            while (x < w) {
                val px = pixels[rowOffset + x]
                if (Color.alpha(px) > 128) {
                    rSum += Color.red(px)
                    gSum += Color.green(px)
                    bSum += Color.blue(px)
                    count++
                }
                x += pixelSpacing
            }
            y += pixelSpacing
        }

        if (count == 0L) return fallbackHex
        val r = (rSum / count).toInt().coerceIn(0, 255)
        val g = (gSum / count).toInt().coerceIn(0, 255)
        val b = (bSum / count).toInt().coerceIn(0, 255)
        return String.format("#%02X%02X%02X", r, g, b)
    }

    private fun parseFallbackHex(config: ReadableMap?): String {
        val raw = if (config?.hasKey("fallback") == true) config.getString("fallback") else null
        return if (!raw.isNullOrBlank() && raw.startsWith("#")) raw else "#FFFFFF"
    }

    private fun toHex(color: Int): String {
        return String.format("#%06X", 0xFFFFFF and color)
    }

    companion object {
        private const val TARGET_MAX_DIMENSION = 128
    }
}

class ImageAccentPackage : ReactPackage {
    override fun createNativeModules(reactContext: ReactApplicationContext): List<NativeModule> {
        return listOf(ImageAccentModule(reactContext))
    }

    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> {
        return emptyList()
    }
}
