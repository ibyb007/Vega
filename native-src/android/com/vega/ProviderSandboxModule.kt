package com.vega

import android.annotation.SuppressLint
import android.content.MutableContextWrapper
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.facebook.react.ReactPackage
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.LifecycleEventListener
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.uimanager.ViewManager
import com.facebook.react.modules.core.DeviceEventManagerModule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Call
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/**
 * Native Kotlin headless WebView host for untrusted provider scripts, replacing
 * `<WebView>` in `ProviderSandboxHost.tsx`.
 *
 * Isolates each provider invoke in the bundled `SANDBOX_RUNTIME` Worker inside a
 * locked-down headless `android.webkit.WebView`, and handles `fetch`,
 * `getCookies`, and `crypto` RPCs directly inside Kotlin (`Dispatchers.IO`)
 * with zero React Native bridge hops per HTTP call or 32MB response payload.
 * Rare MMKV/UI RPCs (`kvGet`, `kvSet`, `kvDelete`, `kvKeys`, `kvClear`,
 * `getBaseUrl`, `openWebView`) cleanly relay to JS `handleProviderRpc`.
 */
class ProviderSandboxModule(private val reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext), LifecycleEventListener {

    private data class PendingInvoke(
        val providerValue: String,
        val promise: Promise,
        val timeoutRunnable: Runnable,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var contextWrapper: MutableContextWrapper? = null
    private var webView: WebView? = null
    private var runtimeSource: String = ""

    @Volatile
    private var isReady: Boolean = false

    @Volatile
    private var startFailed: Boolean = false

    private val queueLock = Any()
    private val queuedFrames = mutableListOf<String>()
    private val pending = ConcurrentHashMap<String, PendingInvoke>()
    private val activeHttpCalls = ConcurrentHashMap<String, Call>()

    private val readyTimeoutRunnable = Runnable {
        if (isReady) return@Runnable
        startFailed = true
        synchronized(queueLock) { queuedFrames.clear() }
        failAllPending("Provider sandbox failed to start")
    }

    init {
        reactContext.addLifecycleEventListener(this)
    }

    override fun getName(): String = "ProviderSandboxModule"

    override fun onHostResume() {
        mainHandler.post {
            val wv = webView
            if (wv != null) {
                attachToHostActivity(wv)
                if (startFailed && runtimeSource.isNotBlank()) {
                    loadRuntimeHtml(wv)
                }
            } else if (runtimeSource.isNotBlank()) {
                ensureWebViewCreated()
            }
        }
    }

    override fun onHostPause() = Unit

    override fun onHostDestroy() {
        mainHandler.post { detachFromWindow(webView) }
    }

    override fun invalidate() {
        reactContext.removeLifecycleEventListener(this)
        mainHandler.removeCallbacks(readyTimeoutRunnable)
        activeHttpCalls.values.forEach { it.cancel() }
        activeHttpCalls.clear()
        failAllPending("Provider sandbox was torn down")
        scope.cancel()
        mainHandler.post {
            detachFromWindow(webView)
            try {
                webView?.stopLoading()
                webView?.destroy()
            } catch (_: Throwable) {
            }
            webView = null
            contextWrapper = null
        }
        super.invalidate()
    }

    @ReactMethod
    fun addListener(@Suppress("UNUSED_PARAMETER") eventName: String?) = Unit

    @ReactMethod
    fun removeListeners(@Suppress("UNUSED_PARAMETER") count: Int) = Unit

    @ReactMethod
    fun initialize(runtimeJs: String) {
        if (runtimeJs.isBlank()) return
        runtimeSource = runtimeJs
        mainHandler.post {
            val existing = webView
            if (existing == null) {
                ensureWebViewCreated()
            } else {
                attachToHostActivity(existing)
                if (startFailed) {
                    loadRuntimeHtml(existing)
                }
            }
        }
    }

    @ReactMethod
    fun invoke(
        token: String,
        moduleCode: String,
        providerValue: String,
        exportName: String?,
        argsJson: String?,
        stateJson: String?,
        timeoutMs: Double,
        promise: Promise,
    ) {
        val invokeTimeout = timeoutMs.toLong().coerceAtLeast(5_000L)
        val watchdog = Runnable {
            settlePending(token, error = "Provider $providerValue timed out", rawResultJson = null)
            reloadSandbox()
        }
        pending[token] = PendingInvoke(providerValue, promise, watchdog)
        mainHandler.postDelayed(watchdog, invokeTimeout + 5_000L)

        try {
            val frame = JSONObject().apply {
                put("type", "invoke")
                put("token", token)
                put("moduleCode", moduleCode)
                if (!exportName.isNullOrEmpty()) put("exportName", exportName)
                put("args", parseJsonObjectOrEmpty(argsJson))
                put("state", parseJsonObjectOrEmpty(stateJson))
                put("timeoutMs", invokeTimeout)
            }
            if ((startFailed || webView == null) && runtimeSource.isNotBlank()) {
                startFailed = false
                reloadSandbox()
            }
            postFrameToSandbox(frame.toString())
        } catch (t: Throwable) {
            settlePending(token, error = t.message ?: "Failed to build provider frame", rawResultJson = null)
        }
    }

    @ReactMethod
    fun cancel(token: String) {
        cancelTokenCalls(token)
        val frame = JSONObject().apply {
            put("type", "cancel")
            put("token", token)
        }
        postFrameToSandbox(frame.toString())
        settlePending(token, error = "Provider request aborted", rawResultJson = null)
    }

    /** Called by JS after resolving host-only RPCs (`kv*`, `getBaseUrl`, `openWebView`). */
    @ReactMethod
    fun resolveHostRpc(token: String, id: Int, resultJson: String?, error: String?) {
        if (!pending.containsKey(token)) return
        val reply = JSONObject().apply {
            put("type", "rpc-result")
            put("token", token)
            put("id", id)
            if (error != null) {
                put("error", error)
            } else if (!resultJson.isNullOrEmpty() && resultJson != "undefined") {
                put("result", parseJsonValue(resultJson))
            }
        }
        postFrameToSandbox(reply.toString())
    }

    private fun parseJsonObjectOrEmpty(raw: String?): JSONObject {
        if (raw.isNullOrBlank()) return JSONObject()
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun parseJsonValue(raw: String): Any? =
        try {
            org.json.JSONTokener(raw).nextValue()
        } catch (_: Exception) {
            raw
        }

    // ---- Headless WebView Lifecycle & Hardening ----------------------------

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun ensureWebViewCreated() {
        if (webView != null || runtimeSource.isBlank()) return

        val initialContext = reactContext.currentActivity ?: reactContext.applicationContext
        val wrapper = MutableContextWrapper(initialContext)
        contextWrapper = wrapper

        val wv = WebView(wrapper).apply {
            visibility = View.VISIBLE
            alpha = 0f
            isClickable = false
            isLongClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = false
                allowFileAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                javaScriptCanOpenWindowsAutomatically = false
                mediaPlaybackRequiresUserGesture = true
                setSupportMultipleWindows(false)
                cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
            }
            addJavascriptInterface(SandboxJsInterface(), "ReactNativeWebView")
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    val msg = consoleMessage ?: return false
                    if (msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        Log.e(TAG, "Sandbox console error (${msg.lineNumber()}): ${msg.message()}")
                    }
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val url = request?.url?.toString().orEmpty()
                    return !(url == SANDBOX_ORIGIN || url == "about:blank")
                }

                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val url = request?.url?.toString().orEmpty()
                    val allowed = url == SANDBOX_ORIGIN ||
                        url.startsWith("blob:") ||
                        url.startsWith("data:") ||
                        url == "about:blank"
                    return if (allowed) {
                        null
                    } else {
                        WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    }
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    Log.w(TAG, "Sandbox WebView render process gone; recreating")
                    detachFromWindow(view)
                    try {
                        view?.destroy()
                    } catch (_: Throwable) {
                    }
                    webView = null
                    contextWrapper = null
                    isReady = false
                    startFailed = false
                    failAllPending("Provider sandbox render process restarted")
                    mainHandler.post { ensureWebViewCreated() }
                    return true
                }
            }
        }

        webView = wv
        attachToHostActivity(wv)
        loadRuntimeHtml(wv)
    }

    private fun attachToHostActivity(wv: WebView) {
        val activity = reactContext.currentActivity ?: return
        contextWrapper?.baseContext = activity
        val hostContainer = activity.findViewById<ViewGroup>(android.R.id.content)
            ?: (activity.window?.decorView as? ViewGroup)
            ?: return
        if (wv.parent === hostContainer) return
        (wv.parent as? ViewGroup)?.removeView(wv)
        hostContainer.addView(wv, 0, FrameLayout.LayoutParams(1, 1))
    }

    private fun detachFromWindow(wv: WebView?) {
        val view = wv ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        contextWrapper?.baseContext = reactContext.applicationContext
    }

    private fun loadRuntimeHtml(wv: WebView) {
        isReady = false
        startFailed = false
        startReadyTimer()
        val html = buildHtml(runtimeSource)
        wv.loadDataWithBaseURL(SANDBOX_ORIGIN, html, "text/html", "utf-8", SANDBOX_ORIGIN)
    }

    private fun reloadSandbox() {
        mainHandler.post {
            val wv = webView
            if (wv == null) {
                ensureWebViewCreated()
            } else {
                attachToHostActivity(wv)
                loadRuntimeHtml(wv)
            }
        }
    }

    private fun startReadyTimer() {
        mainHandler.removeCallbacks(readyTimeoutRunnable)
        mainHandler.postDelayed(readyTimeoutRunnable, 6_000L)
    }

    private fun postFrameToSandbox(jsonString: String) {
        synchronized(queueLock) {
            if (!isReady || webView == null) {
                queuedFrames.add(jsonString)
                return
            }
        }
        injectJsonFrame(jsonString)
    }

    private fun flushQueue() {
        val frames: List<String> = synchronized(queueLock) {
            if (!isReady || queuedFrames.isEmpty()) return
            val copy = queuedFrames.toList()
            queuedFrames.clear()
            copy
        }
        frames.forEach { injectJsonFrame(it) }
    }

    private fun injectJsonFrame(jsonString: String) {
        val encoded = Base64.encodeToString(jsonString.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        mainHandler.post {
            webView?.evaluateJavascript("window.__sandboxReceive(\"$encoded\");true;", null)
        }
    }

    // ---- Native Sandbox Message Handling -----------------------------------

    inner class SandboxJsInterface {
        @JavascriptInterface
        fun postMessage(raw: String?) {
            if (raw.isNullOrBlank()) return
            val msg = try {
                JSONObject(raw)
            } catch (_: Exception) {
                return
            }
            when (msg.optString("type")) {
                "ready" -> {
                    mainHandler.removeCallbacks(readyTimeoutRunnable)
                    startFailed = false
                    isReady = true
                    flushQueue()
                }
                "log" -> {
                    val level = msg.optString("level", "log")
                    val text = msg.optString("message", "")
                    if (level == "error") Log.e(TAG, text) else Log.d(TAG, text)
                }
                "result" -> {
                    val token = msg.optString("token", "")
                    cancelTokenCalls(token)
                    val err = msg.optString("error", "").takeIf { msg.has("error") && !msg.isNull("error") && it.isNotEmpty() }
                    settlePending(token, error = err, rawResultJson = raw)
                }
                "rpc" -> {
                    val token = msg.optString("token", "")
                    val entry = pending[token] ?: return
                    val id = msg.optInt("id", -1)
                    val op = msg.optString("operation", "")
                    val args = msg.optJSONObject("args")
                    dispatchRpc(token, entry.providerValue, id, op, args)
                }
            }
        }
    }

    private fun dispatchRpc(
        token: String,
        providerValue: String,
        id: Int,
        operation: String,
        args: JSONObject?,
    ) {
        when (operation) {
            "fetch" -> {
                val callKey = "$token:$id"
                scope.launch {
                    try {
                        val rawUrl = args?.optString("url", "")
                        val initObj = args?.optJSONObject("init")
                        val res = ProviderHttpExecutor.fetch(rawUrl, initObj, activeHttpCalls, callKey)
                        if (pending.containsKey(token)) {
                            sendRpcResult(token, id, res, null)
                        }
                    } catch (t: Throwable) {
                        if (pending.containsKey(token)) {
                            sendRpcResult(token, id, null, t.message ?: "Fetch failed")
                        }
                    }
                }
            }

            "getCookies" -> {
                scope.launch {
                    try {
                        val map = ProviderRpcCrypto.getCookiesMap(args?.optString("url", ""))
                        if (pending.containsKey(token)) {
                            sendRpcResult(token, id, map, null)
                        }
                    } catch (t: Throwable) {
                        if (pending.containsKey(token)) {
                            sendRpcResult(token, id, null, t.message ?: "Cookie read failed")
                        }
                    }
                }
            }

            "crypto" -> {
                scope.launch {
                    try {
                        val out = ProviderRpcCrypto.handleCrypto(args)
                        if (pending.containsKey(token)) {
                            sendRpcResult(token, id, out, null)
                        }
                    } catch (t: Throwable) {
                        if (pending.containsKey(token)) {
                            sendRpcResult(token, id, null, t.message ?: "Crypto failed")
                        }
                    }
                }
            }

            else -> {
                // Delegate MMKV/UI RPCs (`kv*`, `getBaseUrl`, `openWebView`) to JS handler.
                if (!reactContext.hasActiveReactInstance()) {
                    sendRpcResult(token, id, null, "React bridge inactive")
                    return
                }
                val payload = Arguments.createMap().apply {
                    putString("token", token)
                    putInt("id", id)
                    putString("providerValue", providerValue)
                    putString("operation", operation)
                    putString("argsJson", args?.toString() ?: "{}")
                }
                reactContext
                    .getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
                    .emit("onProviderSandboxRpc", payload)
            }
        }
    }

    private fun sendRpcResult(token: String, id: Int, result: Any?, error: String?) {
        val frame = JSONObject().apply {
            put("type", "rpc-result")
            put("token", token)
            put("id", id)
            if (error != null) {
                put("error", error)
            } else if (result != null) {
                put("result", result)
            }
        }
        postFrameToSandbox(frame.toString())
    }

    private fun cancelTokenCalls(token: String) {
        val prefix = "$token:"
        activeHttpCalls.entries.forEach { (k, call) ->
            if (k.startsWith(prefix)) {
                call.cancel()
                activeHttpCalls.remove(k)
            }
        }
    }

    private fun settlePending(token: String, error: String?, rawResultJson: String?) {
        val entry = pending.remove(token) ?: return
        mainHandler.removeCallbacks(entry.timeoutRunnable)
        if (error != null) {
            entry.promise.reject("SANDBOX_ERROR", error)
        } else {
            entry.promise.resolve(rawResultJson)
        }
    }

    private fun failAllPending(reason: String) {
        pending.keys.toList().forEach { token ->
            settlePending(token, error = reason, rawResultJson = null)
        }
    }

    companion object {
        private const val TAG = "ProviderSandboxModule"
        private const val SANDBOX_ORIGIN = "https://provider-sandbox.invalid/"

        private val CSP = listOf(
            "default-src 'none'",
            "script-src 'unsafe-inline' 'unsafe-eval' blob:",
            "worker-src blob:",
            "connect-src 'none'",
            "img-src 'none'",
            "style-src 'none'",
            "frame-src 'none'",
            "object-src 'none'",
            "base-uri 'none'",
            "form-action 'none'",
        ).joinToString("; ")

        private fun escapeInlineScript(runtime: String): String =
            runtime
                .replace("</script", "<\\/script", ignoreCase = true)
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029")

        private fun buildHtml(runtime: String): String =
            "<!DOCTYPE html>\n<html>\n<head>\n<meta charset=\"utf-8\">\n" +
                "<meta http-equiv=\"Content-Security-Policy\" content=\"$CSP\">\n" +
                "</head>\n<body>\n<script>${escapeInlineScript(runtime)}</script>\n</body>\n</html>"
    }
}

class ProviderSandboxPackage : ReactPackage {
    override fun createNativeModules(reactContext: ReactApplicationContext): List<NativeModule> =
        listOf(ProviderSandboxModule(reactContext))

    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> =
        emptyList()
}
