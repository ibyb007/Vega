package com.vega

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.facebook.react.ReactPackage
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.LifecycleEventListener
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.bridge.UiThreadUtil
import com.facebook.react.uimanager.ViewManager
import org.json.JSONArray
import java.util.ArrayDeque

/**
 * Native Kotlin WAF / CAPTCHA WebView resolver dialog, replacing
 * `WafWebViewDialog.tsx` (RN Modal + react-native-webview).
 *
 * Uses Android's WebView and CookieManager directly on the UI thread for atomic
 * HTML + HttpOnly cookie extraction, TV D-pad button focus, and zero JS bridge
 * polling overhead.
 */
class WafResolverModule(private val reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext), LifecycleEventListener {

    private data class RequestPayload(
        val url: String,
        val title: String,
        val description: String,
        val userAgent: String,
        val headers: Map<String, String>,
        val waitForCookie: String?,
        val timeoutMs: Long,
        val promise: Promise,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<RequestPayload>()
    private var activeSession: ActiveDialogSession? = null

    init {
        reactContext.addLifecycleEventListener(this)
    }

    override fun getName(): String = "WafResolverModule"

    @ReactMethod
    fun open(url: String, options: ReadableMap?, promise: Promise) {
        if (url.isBlank()) {
            promise.reject("WAF_INVALID_URL", "openWebView: a url is required")
            return
        }

        val headersMap = mutableMapOf<String, String>()
        if (options?.hasKey("headers") == true) {
            val h = options.getMap("headers")
            val it = h?.keySetIterator()
            while (it != null && it.hasNextKey()) {
                val k = it.nextKey()
                val v = h.getString(k)
                if (v != null) headersMap[k] = v
            }
        }

        val explicitUa = if (options?.hasKey("userAgent") == true) options.getString("userAgent") else null
        val headerUa = headersMap.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
        val userAgent = explicitUa?.takeIf { it.isNotBlank() }
            ?: headerUa?.takeIf { it.isNotBlank() }
            ?: DEFAULT_USER_AGENT

        val title = if (options?.hasKey("title") == true) {
            options.getString("title")?.takeIf { it.isNotBlank() } ?: "Verify you are human"
        } else {
            "Verify you are human"
        }
        val description = if (options?.hasKey("description") == true) {
            options.getString("description")?.takeIf { it.isNotBlank() }
                ?: "Complete the challenge below, then tap Done."
        } else {
            "Complete the challenge below, then tap Done."
        }
        val waitForCookie = if (options?.hasKey("waitForCookie") == true) {
            options.getString("waitForCookie")?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val timeoutMs = if (options?.hasKey("timeoutMs") == true) {
            options.getDouble("timeoutMs").toLong().coerceAtLeast(0L)
        } else {
            0L
        }

        val req = RequestPayload(
            url = url,
            title = title,
            description = description,
            userAgent = userAgent,
            headers = headersMap,
            waitForCookie = waitForCookie,
            timeoutMs = timeoutMs,
            promise = promise,
        )

        UiThreadUtil.runOnUiThread {
            queue.addLast(req)
            if (activeSession == null) {
                showNext()
            }
        }
    }

    private fun showNext() {
        if (activeSession != null) return
        val next = queue.pollFirst() ?: return
        val activity = reactApplicationContext.currentActivity
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            next.promise.reject("WAF_NO_ACTIVITY", "No active Activity for WAF WebView")
            showNext()
            return
        }

        val session = ActiveDialogSession(activity, next)
        activeSession = session
        session.show()
    }

    override fun onHostResume() {}

    override fun onHostPause() {}

    override fun onHostDestroy() {
        UiThreadUtil.runOnUiThread {
            activeSession?.cancel()
            while (queue.isNotEmpty()) {
                queue.pollFirst()?.promise?.reject("WAF_DIALOG_CANCELLED", "WAF_DIALOG_CANCELLED")
            }
        }
    }

    private inner class ActiveDialogSession(
        private val activity: Activity,
        private val req: RequestPayload,
    ) {
        private val density = activity.resources.displayMetrics.density
        private fun dp(v: Float): Int = (v * density).toInt()
        private fun dpF(v: Float): Float = v * density

        private var settled = false
        private var latestHtml = ""
        private var webViewReady = false
        private var initialCookies: Set<String> = emptySet()

        private var dialog: Dialog? = null
        private var webView: WebView? = null
        private var spinnerOverlay: View? = null

        private val pollRunnable = object : Runnable {
            override fun run() {
                if (settled) return
                checkAutoResolveCookie()
                if (!settled) {
                    mainHandler.postDelayed(this, 1000L)
                }
            }
        }

        private val timeoutRunnable = Runnable {
            cancel()
        }

        private val fallbackResolveRunnable = Runnable {
            if (!settled) {
                finalizeResolve(latestHtml)
            }
        }

        fun show() {
            val cm = try {
                CookieManager.getInstance().apply { setAcceptCookie(true) }
            } catch (_: Throwable) {
                null
            }

            initialCookies = parseCookieMap(cm?.getCookie(req.url))
                .filterValues { it.isNotEmpty() }
                .keys
                .toSet()
            webViewReady = true

            val dlg = Dialog(activity)
            dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dlg.setCancelable(true)
            dlg.setCanceledOnTouchOutside(false)
            dlg.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setDimAmount(0.65f)
            }

            val dm = activity.resources.displayMetrics
            val cardWidth = minOf(dm.widthPixels - dp(32f), dp(560f))
            val cardHeight = (dm.heightPixels * 0.80f).toInt().coerceAtLeast(dp(360f))

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#16161E"))
                    cornerRadius = dpF(16f)
                }
                clipToOutline = true
                layoutParams = ViewGroup.LayoutParams(cardWidth, cardHeight)
            }

            // Header
            val header = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16f), dp(12f), dp(12f), dp(12f))
            }
            val titleCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8f)
                }
            }
            val titleView = TextView(activity).apply {
                text = req.title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTypeface(null, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val descView = TextView(activity).apply {
                text = req.description
                setTextColor(Color.argb(153, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            titleCol.addView(titleView)
            titleCol.addView(descView)

            val closeBtn = Button(activity).apply {
                text = "\u2715"
                setTextColor(Color.parseColor("#C1C4C9"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                isFocusable = true
                background = createButtonDrawable(Color.TRANSPARENT, Color.argb(40, 255, 255, 255), 8f)
                setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
                minWidth = dp(36f)
                minHeight = dp(36f)
                setOnClickListener { cancel() }
            }
            header.addView(titleCol)
            header.addView(closeBtn)

            // WebView container
            val webContainer = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f,
                )
            }

            val wv = WebView(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                )
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    userAgentString = req.userAgent
                }
                cm?.setAcceptThirdPartyCookies(this, true)
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean = false

                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                        spinnerOverlay?.visibility = View.VISIBLE
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        spinnerOverlay?.visibility = View.GONE
                        try {
                            cm?.flush()
                        } catch (_: Throwable) {
                        }
                        if (!settled) {
                            view?.evaluateJavascript(HTML_SCRIPT) { raw ->
                                decodeJsString(raw)?.let { latestHtml = it }
                                checkAutoResolveCookie()
                            }
                        }
                    }
                }
            }

            val spinner = FrameLayout(activity).apply {
                setBackgroundColor(Color.argb(77, 0, 0, 0))
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                )
                addView(
                    ProgressBar(activity).apply {
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            Gravity.CENTER,
                        )
                    },
                )
            }

            webContainer.addView(wv)
            webContainer.addView(spinner)

            // Footer
            val footer = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
            }
            val reloadBtn = Button(activity).apply {
                text = "Reload"
                isAllCaps = false
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                isFocusable = true
                background = createButtonDrawable(
                    Color.argb(26, 255, 255, 255),
                    Color.argb(80, 255, 255, 255),
                    6f,
                )
                setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
                setOnClickListener { wv.reload() }
            }
            val doneBtn = Button(activity).apply {
                text = "Done"
                isAllCaps = false
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(null, android.graphics.Typeface.BOLD)
                isFocusable = true
                background = createButtonDrawable(
                    Color.parseColor("#8A5CF6"),
                    Color.parseColor("#A78BFA"),
                    6f,
                )
                setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
                setOnClickListener { resolveWithPage() }
            }

            footer.addView(
                reloadBtn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(12f) },
            )
            footer.addView(
                doneBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )

            card.addView(header)
            card.addView(webContainer)
            card.addView(footer)

            dlg.setContentView(card)
            dlg.window?.setLayout(cardWidth, cardHeight)
            dlg.setOnCancelListener { cancel() }

            dialog = dlg
            webView = wv
            spinnerOverlay = spinner

            dlg.show()
            wv.loadUrl(req.url, req.headers)

            if (req.waitForCookie != null) {
                mainHandler.postDelayed(pollRunnable, 1000L)
            }
            if (req.timeoutMs > 0L) {
                mainHandler.postDelayed(timeoutRunnable, req.timeoutMs)
            }
        }

        private fun checkAutoResolveCookie() {
            val cookieName = req.waitForCookie ?: return
            if (settled || !webViewReady) return
            val map = readCookiesForUrl(req.url)
            if (map.containsKey(cookieName) && !initialCookies.contains(cookieName)) {
                resolveWithPage()
            }
        }

        private fun resolveWithPage() {
            if (settled) return
            settled = true
            mainHandler.removeCallbacks(pollRunnable)
            mainHandler.removeCallbacks(timeoutRunnable)

            val wv = webView
            if (wv == null) {
                finalizeResolve(latestHtml)
                return
            }

            mainHandler.postDelayed(fallbackResolveRunnable, 1200L)
            wv.evaluateJavascript(HTML_SCRIPT) { raw ->
                mainHandler.removeCallbacks(fallbackResolveRunnable)
                val html = decodeJsString(raw) ?: latestHtml
                finalizeResolve(html)
            }
        }

        private fun finalizeResolve(html: String) {
            val cookieMap = readCookiesForUrl(req.url)
            val cookieString = cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }

            val cookieWritableMap = Arguments.createMap().apply {
                for ((k, v) in cookieMap) {
                    putString(k, v)
                }
            }
            val result = Arguments.createMap().apply {
                putString("data", html)
                putString("cookies", cookieString)
                putMap("cookieMap", cookieWritableMap)
                putString("url", req.url)
                putString("userAgent", req.userAgent)
            }
            cleanup()
            req.promise.resolve(result)
            showNext()
        }

        fun cancel() {
            if (settled) return
            settled = true
            cleanup()
            req.promise.reject("WAF_DIALOG_CANCELLED", "WAF_DIALOG_CANCELLED")
            showNext()
        }

        private fun cleanup() {
            mainHandler.removeCallbacks(pollRunnable)
            mainHandler.removeCallbacks(timeoutRunnable)
            mainHandler.removeCallbacks(fallbackResolveRunnable)

            try {
                webView?.stopLoading()
                webView?.destroy()
            } catch (_: Throwable) {
            }
            webView = null

            try {
                dialog?.dismiss()
            } catch (_: Throwable) {
            }
            dialog = null
            spinnerOverlay = null

            if (activeSession === this) {
                activeSession = null
            }
        }

        private fun readCookiesForUrl(url: String): Map<String, String> {
            return try {
                val cm = CookieManager.getInstance()
                cm.flush()
                parseCookieMap(cm.getCookie(url))
            } catch (_: Throwable) {
                emptyMap()
            }
        }

        private fun createButtonDrawable(
            normalColor: Int,
            focusedColor: Int,
            radiusDp: Float,
        ): android.graphics.drawable.StateListDrawable {
            val r = dpF(radiusDp)
            val focused = GradientDrawable().apply {
                setColor(focusedColor)
                cornerRadius = r
                setStroke(dp(2f), Color.WHITE)
            }
            val normal = GradientDrawable().apply {
                setColor(normalColor)
                cornerRadius = r
            }
            return android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focused)
                addState(intArrayOf(android.R.attr.state_pressed), focused)
                addState(intArrayOf(), normal)
            }
        }
    }

    companion object {
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        private const val HTML_SCRIPT =
            "(function(){try{return document.documentElement.outerHTML;}catch(e){return '';}})();"

        private fun decodeJsString(raw: String?): String? {
            if (raw.isNullOrBlank() || raw == "null") return null
            return try {
                JSONArray("[$raw]").optString(0, null)
            } catch (_: Exception) {
                null
            }
        }

        private fun parseCookieMap(raw: String?): Map<String, String> {
            if (raw.isNullOrBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (pair in raw.split(";")) {
                val trimmed = pair.trim()
                val eq = trimmed.indexOf('=')
                if (eq > 0) {
                    val k = trimmed.substring(0, eq).trim()
                    val v = trimmed.substring(eq + 1).trim()
                    if (k.isNotEmpty()) out[k] = v
                }
            }
            return out
        }
    }
}

class WafResolverPackage : ReactPackage {
    override fun createNativeModules(reactContext: ReactApplicationContext): List<NativeModule> {
        return listOf(WafResolverModule(reactContext))
    }

    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> {
        return emptyList()
    }
}
