package com.vega

import android.util.Base64
import android.webkit.CookieManager
import com.facebook.react.modules.network.OkHttpClientProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Kotlin ports of `urlGuard.ts`, `rateLimiter.ts`, `providerFetch.ts`, and
 * `crypto` / `getCookies` RPCs from `providerRpc.ts` so every provider HTTP
 * call, redirect hop, SSRF check, rate limit, and cookie merge runs inside
 * Kotlin without crossing the React Native bridge.
 */
object ProviderUrlGuard {

    private fun isPrivateIpv4(parts: List<Int>): Boolean {
        val first = parts[0]
        val second = parts[1]
        if (first == 10 || first == 127 || first == 0) return true
        if (first == 169 && second == 254) return true
        if (first == 172 && second in 16..31) return true
        if (first == 192 && second == 168) return true
        if (first == 100 && second in 64..127) return true
        return first >= 224
    }

    fun isPrivateHostname(hostname: String): Boolean {
        val normalized = hostname.lowercase(Locale.US).removePrefix("[").removeSuffix("]")
        if (normalized.isEmpty() ||
            normalized == "localhost" ||
            normalized == "::1" ||
            normalized == "::" ||
            normalized == "0.0.0.0" ||
            normalized.endsWith(".localhost") ||
            normalized.endsWith(".local") ||
            normalized.endsWith(".internal")
        ) {
            return true
        }

        val ipv4 = normalized.split('.')
        if (ipv4.size == 4) {
            val parts = ipv4.map { it.toIntOrNull() }
            if (parts.all { it != null && it in 0..255 }) {
                return isPrivateIpv4(parts.filterNotNull())
            }
        }

        if (normalized.contains(':')) {
            return normalized.startsWith("fc") ||
                normalized.startsWith("fd") ||
                normalized.startsWith("fe8") ||
                normalized.startsWith("fe9") ||
                normalized.startsWith("fea") ||
                normalized.startsWith("feb")
        }

        return false
    }

    fun validateProviderUrl(rawValue: String?): HttpUrl {
        val trimmed = rawValue?.trim()
        if (trimmed.isNullOrEmpty()) {
            throw IOException("Provider URL is required")
        }
        val parsed = trimmed.toHttpUrlOrNull()
            ?: throw IOException("Provider URL is not valid")
        if (parsed.scheme != "http" && parsed.scheme != "https") {
            throw IOException("Provider URL is not allowed")
        }
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            throw IOException("Provider URL is not allowed")
        }
        if (isPrivateHostname(parsed.host)) {
            throw IOException("Provider URL is not allowed")
        }
        return parsed
    }
}

class ProviderDomainRateLimiter(
    private val requestsPerSecond: Double = 5.0,
    private val burst: Double = 10.0,
    private val maxConcurrentPerHost: Int = 6,
    private val maxConcurrentTotal: Int = 24,
    private val maxQueueWaitMs: Long = 20_000L,
    private val maxQueuedPerHost: Int = 64,
) {
    private class HostState(
        var tokens: Double,
        var lastRefillMs: Long,
        var active: Int = 0,
        var waiting: Int = 0,
    )

    private val lock = Any()
    private val hosts = HashMap<String, HostState>()
    private var totalActive = 0

    private fun bucketKey(url: HttpUrl): String {
        val normalized = url.host.lowercase(Locale.US)
        return runCatching { url.topPrivateDomain() }.getOrNull() ?: normalized
    }

    private fun refill(state: HostState, now: Long) {
        val elapsedMs = now - state.lastRefillMs
        if (elapsedMs <= 0L) return
        val gained = (elapsedMs / 1000.0) * requestsPerSecond
        if (gained > 0.0) {
            state.tokens = min(burst, state.tokens + gained)
            state.lastRefillMs = now
        }
    }

    suspend fun acquire(url: HttpUrl): () -> Unit {
        val key = bucketKey(url)
        val deadline = System.currentTimeMillis() + maxQueueWaitMs
        var countedAsWaiter = false

        try {
            while (true) {
                var waitReasonTooMany = false
                var reserved = false
                synchronized(lock) {
                    val now = System.currentTimeMillis()
                    val state = hosts.getOrPut(key) { HostState(burst, now) }
                    refill(state, now)

                    if (state.tokens >= 1.0 &&
                        state.active < maxConcurrentPerHost &&
                        totalActive < maxConcurrentTotal
                    ) {
                        if (countedAsWaiter) {
                            state.waiting = (state.waiting - 1).coerceAtLeast(0)
                            countedAsWaiter = false
                        }
                        state.tokens = (state.tokens - 1.0).coerceAtLeast(0.0)
                        state.active += 1
                        totalActive += 1
                        reserved = true
                    } else if (!countedAsWaiter) {
                        if (state.waiting >= maxQueuedPerHost) {
                            waitReasonTooMany = true
                        } else {
                            state.waiting += 1
                            countedAsWaiter = true
                        }
                    }
                }

                if (waitReasonTooMany) {
                    throw IOException("Too many pending requests for $key")
                }
                if (reserved) {
                    var released = false
                    return {
                        if (!released) {
                            released = true
                            synchronized(lock) {
                                hosts[key]?.let { s ->
                                    s.active = (s.active - 1).coerceAtLeast(0)
                                }
                                totalActive = (totalActive - 1).coerceAtLeast(0)
                            }
                        }
                    }
                }

                if (System.currentTimeMillis() >= deadline) {
                    throw IOException("Rate limit wait exceeded for $key")
                }
                delay(60L)
            }
        } catch (t: Throwable) {
            if (countedAsWaiter) {
                synchronized(lock) {
                    hosts[key]?.let { s -> s.waiting = (s.waiting - 1).coerceAtLeast(0) }
                }
            }
            throw t
        }
    }
}

object ProviderHttpExecutor {

    private const val REQUEST_TIMEOUT_MS = 30_000L
    private const val MAX_REDIRECTS = 10
    private const val MAX_RESPONSE_BYTES = 32 * 1024 * 1024

    private val BLOCKED_REQUEST_HEADERS = setOf("set-cookie", "set-cookie2")
    private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)

    private val COMMON_ANDROID_HEADERS = linkedMapOf(
        "sec-ch-ua" to "\"Not_A Brand\";v=\"8\", \"Chromium\";v=\"120\", \"Android WebView\";v=\"120\"",
        "sec-ch-ua-mobile" to "?1",
        "sec-ch-ua-platform" to "\"Android\"",
        "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
    )

    private val rateLimiter = ProviderDomainRateLimiter()

    suspend fun fetch(
        rawUrl: String?,
        initObj: JSONObject?,
        activeCalls: ConcurrentHashMap<String, Call>,
        callKey: String,
    ): JSONObject {
        val url = ProviderUrlGuard.validateProviderUrl(rawUrl)
        val release = rateLimiter.acquire(url)
        try {
            val headers = normalizeHeaders(initObj?.optJSONArray("headers"))
            val bodyObj = initObj?.optJSONObject("body")
            val bodyKind = bodyObj?.optString("kind", "none") ?: "none"
            if (bodyKind == "base64") {
                val ct = bodyObj?.optString("contentType", "")?.takeIf { it.isNotEmpty() }
                if (ct != null && !hasHeader(headers, "content-type")) {
                    headers["Content-Type"] = ct
                }
            }

            val cookieKey = findHeaderKey(headers, "cookie")
            val cookieManager = try {
                CookieManager.getInstance().apply { setAcceptCookie(true) }
            } catch (_: Throwable) {
                null
            }

            if (cookieKey != null && !headers[cookieKey].isNullOrEmpty() && cookieManager != null) {
                headers[cookieKey]!!.split(';').forEach { pair ->
                    val trimmed = pair.trim()
                    if (trimmed.contains('=')) {
                        cookieManager.setCookie(url.toString(), trimmed)
                    }
                }
                cookieManager.flush()
            }

            val nativeCookieHeader = cookieManager?.getCookie(url.toString())?.takeIf { it.isNotBlank() }
            if (nativeCookieHeader != null) {
                if (cookieKey != null && !headers[cookieKey].isNullOrEmpty()) {
                    val suppliedNames = headers[cookieKey]!!
                        .split(';')
                        .mapNotNull { it.substringBefore('=', "").trim().takeIf { n -> n.isNotEmpty() } }
                        .toSet()
                    val missing = nativeCookieHeader
                        .split(';')
                        .map { it.trim() }
                        .filter { c ->
                            val name = c.substringBefore('=', "").trim()
                            name.isNotEmpty() && name !in suppliedNames
                        }
                    if (missing.isNotEmpty()) {
                        headers[cookieKey] = "${headers[cookieKey]}; ${missing.joinToString("; ")}"
                    }
                } else {
                    headers["Cookie"] = nativeCookieHeader
                }
            }

            val followRedirects = initObj?.optString("redirect", "follow") != "manual"
            var hopUrl = url
            var method = (initObj?.optString("method", "GET") ?: "GET").uppercase(Locale.US)
            var hopBodyObj = bodyObj
            var hopBodyKind = bodyKind

            for (redirects in 0..MAX_REDIRECTS) {
                val receivedCookies = mutableListOf<String>()
                val recordingJar = object : CookieJar {
                    override fun loadForRequest(url: HttpUrl): List<Cookie> = emptyList()
                    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                        synchronized(receivedCookies) {
                            cookies.forEach { receivedCookies.add(it.toString()) }
                        }
                    }
                }

                val client = OkHttpClientProvider.getOkHttpClient().newBuilder()
                    .cookieJar(recordingJar)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .connectTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .readTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .writeTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .build()

                val reqBuilder = Request.Builder().url(hopUrl)
                for ((k, v) in headers) {
                    if (k.isNotBlank()) reqBuilder.addHeader(k, v)
                }

                val reqBody: RequestBody? = when (hopBodyKind) {
                    "base64" -> {
                        val b64 = hopBodyObj?.optString("value", "") ?: ""
                        val ct = hopBodyObj?.optString("contentType", "")?.takeIf { it.isNotEmpty() }?.toMediaTypeOrNull()
                        Base64.decode(b64, Base64.DEFAULT).toRequestBody(ct)
                    }
                    "text" -> {
                        val txt = hopBodyObj?.optString("value", "") ?: ""
                        txt.toRequestBody(null)
                    }
                    else -> null
                }

                if (method == "POST" || method == "PUT" || method == "PATCH" || method == "DELETE") {
                    reqBuilder.method(method, reqBody ?: "".toRequestBody(null))
                } else {
                    reqBuilder.method(method, null)
                }

                val call = client.newCall(reqBuilder.build())
                activeCalls[callKey] = call
                try {
                    call.execute().use { res ->
                        val status = res.code
                        val statusText = res.message
                        val finalUrl = res.request.url.toString()

                        val location = res.header("Location")
                        val isRedirect = status in REDIRECT_STATUSES

                        if (!followRedirects || !isRedirect || location.isNullOrBlank()) {
                            val responseHeaders = JSONArray()
                            for (name in res.headers.names()) {
                                val isSetCookie = name.equals("set-cookie", ignoreCase = true)
                                for (value in res.headers.values(name)) {
                                    responseHeaders.put(JSONArray().put(name).put(value))
                                    if (isSetCookie) {
                                        responseHeaders.put(JSONArray().put("x-set-cookie").put(value))
                                    }
                                }
                            }

                            val bodyBase64 = if (followRedirects || !isRedirect) {
                                val rb = res.body
                                if (rb != null) {
                                    val len = rb.contentLength()
                                    if (len > MAX_RESPONSE_BYTES) {
                                        throw IOException("Provider response is too large")
                                    }
                                    val baos = ByteArrayOutputStream()
                                    rb.byteStream().use { stream ->
                                        val buf = ByteArray(8192)
                                        while (true) {
                                            val count = stream.read(buf)
                                            if (count < 0) break
                                            if (baos.size() + count > MAX_RESPONSE_BYTES) {
                                                throw IOException("Provider response is too large")
                                            }
                                            baos.write(buf, 0, count)
                                        }
                                    }
                                    Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                                } else {
                                    ""
                                }
                            } else {
                                ""
                            }

                            return JSONObject().apply {
                                put("status", status)
                                put("statusText", statusText)
                                put("url", finalUrl)
                                put("headers", responseHeaders)
                                put("bodyBase64", bodyBase64)
                            }
                        }

                        if (redirects >= MAX_REDIRECTS) {
                            throw IOException("Too many provider redirects")
                        }

                        val nextUrl = try {
                            val resolved = hopUrl.resolve(location)?.toString()
                                ?: URI(hopUrl.toString()).resolve(location).toString()
                            ProviderUrlGuard.validateProviderUrl(resolved)
                        } catch (_: Exception) {
                            throw IOException("Provider request redirected to a blocked host")
                        }

                        if (status == 303 || ((status == 301 || status == 302) && method != "GET" && method != "HEAD")) {
                            if (method != "HEAD") method = "GET"
                            hopBodyObj = null
                            hopBodyKind = "none"
                            deleteHeader(headers, "content-type")
                            deleteHeader(headers, "content-length")
                        }

                        if ("${nextUrl.host}:${nextUrl.port}" != "${hopUrl.host}:${hopUrl.port}") {
                            deleteHeader(headers, "authorization")
                        }

                        val currentCookie = getHeaderValue(headers, "cookie")
                        deleteHeader(headers, "cookie")
                        if (nextUrl.host == hopUrl.host) {
                            val hopCookiesCopy = synchronized(receivedCookies) { receivedCookies.toList() }
                            val merged = mergeCookieHeader(currentCookie, hopCookiesCopy)
                            if (merged.isNotEmpty()) {
                                headers["Cookie"] = merged
                            }
                        } else {
                            val nextHostCookies = cookieManager?.getCookie(nextUrl.toString())
                            if (!nextHostCookies.isNullOrBlank()) {
                                headers["Cookie"] = nextHostCookies
                            }
                        }

                        hopUrl = nextUrl
                    }
                } finally {
                    activeCalls.remove(callKey, call)
                }
            }

            throw IOException("Too many provider redirects")
        } catch (ce: CancellationException) {
            throw IOException("Provider request aborted", ce)
        } finally {
            release()
        }
    }

    private fun normalizeHeaders(entries: JSONArray?): LinkedHashMap<String, String> {
        val merged = LinkedHashMap(COMMON_ANDROID_HEADERS)
        if (entries == null) return merged
        for (i in 0 until entries.length()) {
            val pair = entries.optJSONArray(i) ?: continue
            if (pair.length() < 2) continue
            val key = pair.optString(0, "").trim()
            val value = pair.opt(1)?.toString() ?: ""
            if (key.isEmpty() || key.lowercase(Locale.US) in BLOCKED_REQUEST_HEADERS) continue
            if (key.contains('\r') || key.contains('\n') || value.contains('\r') || value.contains('\n')) {
                throw IOException("Invalid header value")
            }
            deleteHeader(merged, key)
            merged[key] = value
        }
        return merged
    }

    private fun findHeaderKey(headers: Map<String, String>, target: String): String? =
        headers.keys.firstOrNull { it.equals(target, ignoreCase = true) }

    private fun hasHeader(headers: Map<String, String>, target: String): Boolean =
        findHeaderKey(headers, target) != null

    private fun getHeaderValue(headers: Map<String, String>, target: String): String? =
        findHeaderKey(headers, target)?.let { headers[it] }

    private fun deleteHeader(headers: MutableMap<String, String>, target: String) {
        val keys = headers.keys.filter { it.equals(target, ignoreCase = true) }
        keys.forEach { headers.remove(it) }
    }

    private fun mergeCookieHeader(existing: String?, setCookies: List<String>): String {
        val map = LinkedHashMap<String, String>()
        if (!existing.isNullOrBlank()) {
            existing.split(';').forEach { part ->
                val eq = part.indexOf('=')
                if (eq > 0) map[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
            }
        }
        setCookies.forEach { raw ->
            val pair = raw.substringBefore(';')
            val eq = pair.indexOf('=')
            if (eq > 0) map[pair.substring(0, eq).trim()] = pair.substring(eq + 1).trim()
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }
}

object ProviderRpcCrypto {
    private val secureRandom = SecureRandom()

    private val ALGO_MAP = mapOf(
        "MD5" to "MD5",
        "SHA-1" to "SHA-1",
        "SHA-256" to "SHA-256",
        "SHA-384" to "SHA-384",
        "SHA-512" to "SHA-512",
    )

    fun getCookiesMap(rawUrl: String?): JSONObject {
        val url = ProviderUrlGuard.validateProviderUrl(rawUrl).toString()
        val header = try {
            CookieManager.getInstance().apply { setAcceptCookie(true) }.getCookie(url).orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val map = JSONObject()
        for (part in header.split(';')) {
            val eq = part.indexOf('=')
            if (eq > 0) {
                map.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim())
            }
        }
        return map
    }

    fun handleCrypto(args: JSONObject?): Any {
        val method = args?.optString("method", "").orEmpty()
        if (method == "digestStringAsync") {
            val data = args?.optString("data", "") ?: ""
            if (data.length > 5 * 1024 * 1024) {
                throw IOException("Digest input is too large")
            }
            val rawAlgo = args?.optString("algorithm", "SHA-256") ?: "SHA-256"
            val javaAlgo = ALGO_MAP[rawAlgo]
                ?: throw IOException("Unsupported digest algorithm: $rawAlgo")
            val bytes = MessageDigest.getInstance(javaAlgo).digest(data.toByteArray(StandardCharsets.UTF_8))
            val encoding = args?.optJSONObject("options")?.optString("encoding", "hex") ?: "hex"
            return if (encoding.equals("base64", ignoreCase = true)) {
                Base64.encodeToString(bytes, Base64.NO_WRAP)
            } else {
                bytes.joinToString("") { "%02x".format(it) }
            }
        }

        if (method == "getRandomBytesAsync") {
            val count = args?.optInt("byteCount", 0) ?: 0
            if (count <= 0) throw IOException("byteCount must be a positive integer")
            if (count > 1024) throw IOException("byteCount is too large")
            val buf = ByteArray(count)
            secureRandom.nextBytes(buf)
            return Base64.encodeToString(buf, Base64.NO_WRAP)
        }

        throw IOException("Unsupported crypto method: $method")
    }
}
