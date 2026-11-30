package com.vega

import com.facebook.react.ReactPackage
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.bridge.WritableArray
import com.facebook.react.bridge.WritableMap
import com.facebook.react.modules.network.OkHttpClientProvider
import com.facebook.react.uimanager.ViewManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToLong

/**
 * Native Kotlin coroutine engine implementing `src/lib/services/stremioAddon.ts`
 * + `stremioManifest.ts` parsing, caching, parallel fan-out, and prefetching.
 *
 * All Stremio HTTP requests, manifest/catalog/meta/episode/stream JSON parsing,
 * magnet formatting, and background prewarming run on `Dispatchers.IO` off the
 * React Native JS thread.
 */
class StremioAddonModule(reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    private data class LoadedManifest(
        val manifest: JSONObject,
        val base: String,
    )

    private data class NormalizedExtra(
        val name: String,
        val isRequired: Boolean,
        val options: List<String>? = null,
        val defaultValue: String? = null,
    )

    private data class StreamCacheEntry(
        val createdAtMs: Long,
        var ttlMs: Long,
        val deferred: CompletableDeferred<List<JSONObject>>,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client by lazy {
        OkHttpClientProvider.getOkHttpClient().newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private val cacheLock = Any()
    private val manifestCache = HashMap<String, CompletableDeferred<LoadedManifest>>()
    private val metaCache = LinkedHashMap<String, CompletableDeferred<JSONObject>>(64, 0.75f, true)
    private val streamCache = LinkedHashMap<String, StreamCacheEntry>(64, 0.75f, false)
    private val catalogHints = ConcurrentHashMap<String, String>()
    private val activeJobs = ConcurrentHashMap<String, Job>()

    @Volatile
    private var debouncePrefetchJob: Job? = null

    override fun getName(): String = "StremioAddonModule"

    override fun invalidate() {
        debouncePrefetchJob?.cancel()
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        scope.cancel()
        synchronized(cacheLock) {
            manifestCache.clear()
            metaCache.clear()
            streamCache.clear()
        }
        catalogHints.clear()
        super.invalidate()
    }

    @ReactMethod
    fun cancel(requestId: String?) {
        if (!requestId.isNullOrBlank()) {
            activeJobs.remove(requestId)?.cancel()
        }
    }

    @ReactMethod
    fun inspectManifestForInstall(rawUrl: String, promise: Promise) {
        scope.launch {
            try {
                val manifestUrl = normalizeAddonManifestUrl(rawUrl)
                val (manifest, _) = loadManifest(manifestUrl)
                val resources = resourceNames(manifest)
                val catalogs = manifest.optJSONArray("catalogs") ?: JSONArray()
                val hasStreams = "stream" in resources
                val hasMeta = "meta" in resources
                val hasCatalog = "catalog" in resources || catalogs.length() > 0
                if (!hasStreams && !hasMeta && !hasCatalog) {
                    promise.reject("STREMIO_INVALID_ADDON", "This addon offers no streams, catalogs or metadata")
                    return@launch
                }
                val base = toBase(manifestUrl)
                val value = "$STREMIO_PROVIDER_PREFIX${hashString(base)}"
                promise.resolve(Arguments.createMap().apply {
                    putString("manifestUrl", manifestUrl)
                    putString("value", value)
                    putString("name", manifest.optString("name", "Stremio addon"))
                    putString("version", manifest.optString("version", "1.0.0").ifBlank { "1.0.0" })
                    putString("logo", manifest.optString("logo", ""))
                    putBoolean("hasStreams", hasStreams)
                    putBoolean("usesNuvioCatalog", true)
                })
            } catch (e: Exception) {
                promise.reject("STREMIO_INSTALL_ERROR", e.message ?: "Failed to inspect manifest", e)
            }
        }
    }

    @ReactMethod
    fun getStremioSettingsSchema(
        manifestUrl: String,
        addonDisplayName: String?,
        nuvioManifestUrl: String,
        promise: Promise,
    ) {
        scope.launch {
            try {
                val (manifest, _) = loadManifest(manifestUrl)
                val addonCatalogs = browsableCatalogs(manifest).take(MAX_ADDON_ROWS)
                val hasAddonCatalogs = addonCatalogs.isNotEmpty()
                val addonLabel = manifest.optString("name", "").ifBlank {
                    addonDisplayName?.takeIf { it.isNotBlank() } ?: "Stremio addon"
                }

                val nuvioCatalogs = try {
                    val (nuvioManifest, _) = loadManifest(nuvioManifestUrl)
                    browsableCatalogs(nuvioManifest).take(MAX_FALLBACK_ROWS)
                } catch (_: Exception) {
                    emptyList()
                }

                val categoryOptions = Arguments.createArray()
                nuvioCatalogs.forEach { c ->
                    val type = c.optString("type", "")
                    val id = c.optString("id", "")
                    categoryOptions.pushMap(Arguments.createMap().apply {
                        putString(
                            "label",
                            if (hasAddonCatalogs) "Nuvio \u00B7 ${formatCatalogLabel(c)}" else formatCatalogLabel(c),
                        )
                        putString("value", "nuvio|$type|$id")
                    })
                }
                addonCatalogs.forEach { c ->
                    val type = c.optString("type", "")
                    val id = c.optString("id", "")
                    categoryOptions.pushMap(Arguments.createMap().apply {
                        putString("label", "$addonLabel \u00B7 ${formatCatalogLabel(c)}")
                        putString("value", "addon|$type|$id")
                    })
                }

                val fields = Arguments.createArray()
                if (hasAddonCatalogs) {
                    fields.pushMap(Arguments.createMap().apply {
                        putString("key", STREMIO_NUVIO_CATALOG_KEY)
                        putString("type", "toggle")
                        putString("label", "Nuvio Catalog")
                        putString(
                            "description",
                            "Show Nuvio catalog rows on Home. Only one catalog source can be disabled at once.",
                        )
                        putBoolean("defaultValue", true)
                    })
                    fields.pushMap(Arguments.createMap().apply {
                        putString("key", STREMIO_ADDON_CATALOG_KEY)
                        putString("type", "toggle")
                        putString("label", "$addonLabel Catalog")
                        putString(
                            "description",
                            "Show catalog rows provided by $addonLabel on Home. Only one catalog source can be disabled at once.",
                        )
                        putBoolean("defaultValue", true)
                    })
                }
                fields.pushMap(Arguments.createMap().apply {
                    putString("key", STREMIO_HIDE_CATALOGS_KEY)
                    putString("type", "multiselect")
                    putString("label", "Hide catalogs")
                    putString("description", "Catalog categories you never browse on Home.")
                    putArray("options", categoryOptions)
                    putArray("defaultValue", Arguments.createArray())
                })
                promise.resolve(fields)
            } catch (e: Exception) {
                promise.reject("STREMIO_SETTINGS_ERROR", e.message ?: "Failed to build settings schema", e)
            }
        }
    }

    @ReactMethod
    fun getStremioCatalog(
        manifestUrl: String,
        nuvioManifestUrl: String,
        nuvioPrefEnabled: Boolean,
        addonPrefEnabled: Boolean,
        hiddenFilters: ReadableArray?,
        promise: Promise,
    ) {
        scope.launch {
            try {
                val (manifest, _) = loadManifest(manifestUrl)
                val addonCatalogs = browsableCatalogs(manifest).take(MAX_ADDON_ROWS)
                val hasAddonCatalogs = addonCatalogs.isNotEmpty()

                var nuvioEnabled = if (hasAddonCatalogs) nuvioPrefEnabled else true
                val addonEnabled = if (hasAddonCatalogs) addonPrefEnabled else false
                if (hasAddonCatalogs && !nuvioEnabled && !addonEnabled) {
                    nuvioEnabled = true
                }

                val hidden = HashSet<String>()
                if (hiddenFilters != null) {
                    for (i in 0 until hiddenFilters.size()) {
                        hiddenFilters.getString(i)?.let { hidden.add(it) }
                    }
                }

                val rows = Arguments.createArray()
                val usedTitles = HashSet<String>()

                if (nuvioEnabled) {
                    try {
                        val (nuvioManifest, _) = loadManifest(nuvioManifestUrl)
                        for (c in browsableCatalogs(nuvioManifest).take(MAX_FALLBACK_ROWS)) {
                            val type = c.optString("type", "")
                            val id = c.optString("id", "")
                            val filter = "nuvio|$type|$id"
                            if (filter in hidden) continue
                            val rowTitle = formatCatalogLabel(c)
                            usedTitles.add(rowTitle)
                            rows.pushMap(Arguments.createMap().apply {
                                putString("title", rowTitle)
                                putString("filter", filter)
                            })
                        }
                    } catch (_: Exception) {
                    }
                }

                if (addonEnabled && hasAddonCatalogs) {
                    val addonName = manifest.optString("name", "Addon")
                    for (c in addonCatalogs) {
                        val type = c.optString("type", "")
                        val id = c.optString("id", "")
                        val filter = "addon|$type|$id"
                        if (filter in hidden) continue
                        val baseTitle = formatCatalogLabel(c)
                        val title = if (baseTitle in usedTitles) "$addonName - $baseTitle" else baseTitle
                        rows.pushMap(Arguments.createMap().apply {
                            putString("title", title)
                            putString("filter", filter)
                        })
                    }
                }

                promise.resolve(rows)
            } catch (e: Exception) {
                promise.reject("STREMIO_CATALOG_ERROR", e.message ?: "Failed to load catalog", e)
            }
        }
    }

    @ReactMethod
    fun getStremioPosts(
        manifestUrl: String,
        nuvioManifestUrl: String,
        filter: String,
        page: Int,
        requestId: String?,
        promise: Promise,
    ) {
        val job = scope.launch {
            try {
                val parts = filter.split('|')
                if (parts.size < 3) {
                    promise.resolve(Arguments.createArray())
                    return@launch
                }
                val source = parts[0]
                val type = parts[1]
                val id = parts.drop(2).joinToString("|")
                if (type.isEmpty() || id.isEmpty()) {
                    promise.resolve(Arguments.createArray())
                    return@launch
                }
                val targetUrl = if (source == "nuvio") nuvioManifestUrl else manifestUrl
                val (manifest, _) = loadManifest(targetUrl)
                val catalogs = manifest.optJSONArray("catalogs") ?: JSONArray()
                var descriptor: JSONObject? = null
                for (i in 0 until catalogs.length()) {
                    val c = catalogs.optJSONObject(i) ?: continue
                    if (c.optString("id") == id && c.optString("type") == type) {
                        descriptor = c
                        break
                    }
                }
                val extraArgs = descriptor?.let { resolveCatalogDefaultExtras(it) } ?: emptyMap()
                val skip = if (page > 1) (page - 1) * 100 else 0
                val path = buildCatalogPathWithExtras(type, id, extraArgs, skip)
                val posts = fetchMetas(buildAddonEndpointUrl(targetUrl, path), type)
                promise.resolve(posts)
            } catch (e: CancellationException) {
                promise.reject("ABORTED", "Aborted", e)
            } catch (e: Exception) {
                promise.reject("STREMIO_POSTS_ERROR", e.message ?: "Failed to fetch posts", e)
            } finally {
                if (!requestId.isNullOrBlank()) activeJobs.remove(requestId)
            }
        }
        if (!requestId.isNullOrBlank()) activeJobs[requestId] = job
    }

    @ReactMethod
    fun getStremioDirectMatch(
        manifestUrl: String,
        providerValue: String,
        imdbId: String,
        type: String,
        title: String,
        year: String?,
        poster: String?,
        promise: Promise,
    ) {
        scope.launch {
            try {
                if (!IMDB_ID_REGEX.matches(imdbId) || !isMediaType(type)) {
                    promise.resolve(null)
                    return@launch
                }
                val (manifest, _) = loadManifest(manifestUrl)
                val resources = manifest.optJSONArray("resources") ?: JSONArray()
                var streamResObj: JSONObject? = null
                var foundStream = false
                for (i in 0 until resources.length()) {
                    val r = resources.opt(i)
                    if (r is String && r == "stream") {
                        foundStream = true
                        break
                    } else if (r is JSONObject && r.optString("name") == "stream") {
                        foundStream = true
                        streamResObj = r
                        break
                    }
                }
                if (!foundStream) {
                    promise.resolve(null)
                    return@launch
                }

                val typesArr = streamResObj?.optJSONArray("types") ?: manifest.optJSONArray("types")
                if (typesArr != null && typesArr.length() > 0) {
                    var typeOk = false
                    for (i in 0 until typesArr.length()) {
                        if (typesArr.optString(i) == type) {
                            typeOk = true
                            break
                        }
                    }
                    if (!typeOk) {
                        promise.resolve(null)
                        return@launch
                    }
                }

                val prefixesArr = streamResObj?.optJSONArray("idPrefixes") ?: manifest.optJSONArray("idPrefixes")
                if (prefixesArr != null && prefixesArr.length() > 0) {
                    var prefixOk = false
                    for (i in 0 until prefixesArr.length()) {
                        val pref = prefixesArr.optString(i, "")
                        if (pref.isNotEmpty() && imdbId.startsWith(pref)) {
                            prefixOk = true
                            break
                        }
                    }
                    if (!prefixOk) {
                        promise.resolve(null)
                        return@launch
                    }
                }

                val lowerId = imdbId.lowercase(Locale.US)
                promise.resolve(Arguments.createMap().apply {
                    putString("id", lowerId)
                    putString("type", type)
                    putString("title", title)
                    putString("link", "$type/$lowerId")
                    putString("image", poster ?: "")
                    poster?.let { putString("poster", it) }
                    year?.let { putString("year", it) }
                    putString("imdb_id", lowerId)
                    putString("provider", providerValue)
                })
            } catch (e: Exception) {
                promise.reject("STREMIO_DIRECT_ERROR", e.message ?: "Direct match failed", e)
            }
        }
    }

    @ReactMethod
    fun searchStremio(
        manifestUrl: String,
        nuvioManifestUrl: String,
        searchQuery: String,
        page: Int,
        requestId: String?,
        promise: Promise,
    ) {
        val job = scope.launch {
            try {
                val query = searchQuery.trim()
                if (query.isEmpty() || page > 1) {
                    promise.resolve(Arguments.createArray())
                    return@launch
                }

                var targets = try {
                    val (manifest, base) = loadManifest(manifestUrl)
                    searchableFrom(manifest, base)
                } catch (_: Exception) {
                    emptyList()
                }
                if (targets.isEmpty()) {
                    targets = try {
                        val (nuvioManifest, nuvioBase) = loadManifest(nuvioManifestUrl)
                        searchableFrom(nuvioManifest, nuvioBase)
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
                if (targets.isEmpty()) {
                    targets = listOf(
                        Triple(CINEMETA_BASE, "movie", "top"),
                        Triple(CINEMETA_BASE, "series", "top"),
                    )
                }

                val results = coroutineScope {
                    targets.map { (base, type, id) ->
                        async {
                            try {
                                val endpoint = buildAddonEndpointUrl(
                                    base,
                                    buildCatalogPathWithExtras(type, id, mapOf("search" to query), 0),
                                )
                                fetchMetasList(endpoint, type)
                            } catch (_: Exception) {
                                emptyList()
                            }
                        }
                    }.awaitAll()
                }

                val seen = HashSet<String>()
                val out = Arguments.createArray()
                for (list in results) {
                    for (post in list) {
                        val link = post.optString("__link", "")
                        if (link.isEmpty() || !seen.add(link)) continue
                        out.pushMap(postJsonToWritableMap(post))
                    }
                }
                promise.resolve(out)
            } catch (e: CancellationException) {
                promise.reject("ABORTED", "Aborted", e)
            } catch (e: Exception) {
                promise.reject("STREMIO_SEARCH_ERROR", e.message ?: "Search failed", e)
            } finally {
                if (!requestId.isNullOrBlank()) activeJobs.remove(requestId)
            }
        }
        if (!requestId.isNullOrBlank()) activeJobs[requestId] = job
    }

    @ReactMethod
    fun getStremioMeta(
        manifestUrl: String,
        nuvioManifestUrl: String,
        providerValue: String,
        link: String,
        promise: Promise,
    ) {
        scope.launch {
            try {
                val (type, id) = splitLink(link)
                coroutineScope {
                    val streamsDeferred = if (type != "series") {
                        async { movieStreamsFor(manifestUrl, providerValue, type, id) }
                    } else {
                        null
                    }
                    val meta = fetchRawMeta(manifestUrl, nuvioManifestUrl, providerValue, type, id)
                    val isSeries = type == "series" || meta.optString("type") == "series"
                    val rawImdb = meta.optString("imdb_id", "")
                    val imdbId = when {
                        rawImdb.isNotEmpty() -> rawImdb
                        IMDB_ID_REGEX.matches(id) -> id
                        else -> null
                    }

                    val tags = Arguments.createArray()
                    val year = meta.opt("year")?.toString()?.takeIf { it.isNotBlank() && it != "null" }
                        ?: meta.opt("releaseInfo")?.toString()?.takeIf { it.isNotBlank() && it != "null" }?.take(4)
                        ?: ""
                    if (year.isNotEmpty()) tags.pushString(year)
                    meta.optJSONArray("genres")?.let { genresArr ->
                        for (i in 0 until minOf(4, genresArr.length())) {
                            genresArr.optString(i, "").takeIf { it.isNotBlank() }?.let { tags.pushString(it) }
                        }
                    }

                    val cast = Arguments.createArray()
                    val castArr = meta.optJSONArray("cast")
                    if (castArr != null) {
                        for (i in 0 until minOf(10, castArr.length())) {
                            castArr.optString(i, "").takeIf { it.isNotBlank() }?.let { cast.pushString(it) }
                        }
                    } else {
                        meta.optJSONObject("app_extras")?.optJSONArray("cast")?.let { extrasCast ->
                            for (i in 0 until minOf(10, extrasCast.length())) {
                                val item = extrasCast.opt(i)
                                val name = (item as? JSONObject)?.optString("name") ?: item?.toString()
                                if (!name.isNullOrBlank()) cast.pushString(name)
                            }
                        }
                    }

                    val movieStreams = if (!isSeries) {
                        streamsDeferred?.await() ?: movieStreamsFor(manifestUrl, providerValue, type, id)
                    } else {
                        emptyList()
                    }

                    val linkList = Arguments.createArray()
                    if (isSeries) {
                        val seasons = HashSet<Int>()
                        meta.optJSONArray("videos")?.let { videos ->
                            for (i in 0 until videos.length()) {
                                val s = seasonOf(videos.optJSONObject(i))
                                if (s != null) seasons.add(s)
                            }
                        }
                        if (seasons.isEmpty()) seasons.add(1)
                        val ordered = seasons.sortedWith { a, b ->
                            when {
                                a == b -> 0
                                a == 0 -> 1
                                b == 0 -> -1
                                else -> a - b
                            }
                        }
                        for (s in ordered) {
                            linkList.pushMap(Arguments.createMap().apply {
                                putString("title", "Season $s")
                                putString("episodesLink", "$type/$id#$s")
                            })
                        }
                    } else if (movieStreams.isNotEmpty()) {
                        movieStreams.forEachIndexed { idx, s ->
                            val serverName = s.optString("server", "Stream")
                            val rawQ = s.optString("quality", "").takeIf { it.isNotBlank() }
                            val qLabel = when {
                                rawQ == "2160" -> "4K"
                                rawQ != null -> "${rawQ}p"
                                else -> null
                            }
                            val alreadyInTitle = qLabel != null && serverName.contains(qLabel, ignoreCase = true)
                            val sizeStr = s.optString("size", "").takeIf { it.isNotBlank() }
                            val descStr = s.optString("description", "").takeIf { it.isNotBlank() }

                            val directLinks = Arguments.createArray().apply {
                                pushMap(Arguments.createMap().apply {
                                    putString("title", "Play")
                                    putString("link", "$type/$id#$idx")
                                    putString("type", "movie")
                                    sizeStr?.let { putString("size", it) }
                                })
                            }
                            linkList.pushMap(Arguments.createMap().apply {
                                putString("title", serverName)
                                if (qLabel != null && !alreadyInTitle) putString("quality", qLabel)
                                descStr?.let { putString("description", it) }
                                sizeStr?.let { putString("size", it) }
                                putArray("directLinks", directLinks)
                            })
                        }
                    } else {
                        val directLinks = Arguments.createArray().apply {
                            pushMap(Arguments.createMap().apply {
                                putString("title", "Play")
                                putString("link", "$type/$id")
                                putString("type", "movie")
                            })
                        }
                        linkList.pushMap(Arguments.createMap().apply {
                            putString("title", meta.optString("name", ""))
                            putArray("directLinks", directLinks)
                        })
                    }

                    val ratingVal = when {
                        meta.has("imdbRating") && !meta.isNull("imdbRating") -> meta.opt("imdbRating")?.toString()
                        meta.has("rating") && !meta.isNull("rating") -> meta.opt("rating")?.toString()
                        else -> catalogHints["$type/$id"]
                    }?.takeIf { it.isNotBlank() && it != "null" }

                    val info = Arguments.createMap().apply {
                        putString("title", meta.optString("name", ""))
                        val bg = meta.optString("background", "")
                        val poster = meta.optString("poster", "")
                        putString("image", bg.ifBlank { poster })
                        poster.takeIf { it.isNotBlank() }?.let { putString("poster", it) }
                        meta.optString("logo", "").takeIf { it.isNotBlank() }?.let { putString("logo", it) }
                        putString("synopsis", meta.optString("description", ""))
                        imdbId?.let { putString("imdbId", it) }
                        val tmdbRaw = when {
                            meta.has("moviedb_id") && !meta.isNull("moviedb_id") -> meta.opt("moviedb_id")?.toString()
                            meta.has("tmdb_id") && !meta.isNull("tmdb_id") -> meta.opt("tmdb_id")?.toString()
                            else -> null
                        }?.takeIf { it.isNotBlank() && it != "null" }
                        tmdbRaw?.let { putString("tmdbId", it) }
                        putString("type", if (isSeries) "series" else "movie")
                        putBoolean("populateMeta", imdbId != null)
                        putArray("tags", tags)
                        putArray("cast", cast)
                        ratingVal?.let { putString("rating", it) }
                        youtubeUrl(meta)?.let { putString("trailerUrl", it) }
                        putArray("linkList", linkList)
                    }
                    promise.resolve(info)
                }
            } catch (e: Exception) {
                promise.reject("STREMIO_META_ERROR", e.message ?: "Failed to load metadata", e)
            }
        }
    }

    @ReactMethod
    fun getStremioEpisodes(
        manifestUrl: String,
        nuvioManifestUrl: String,
        providerValue: String,
        url: String,
        promise: Promise,
    ) {
        scope.launch {
            try {
                val hashIdx = url.lastIndexOf('#')
                val linkPart = if (hashIdx >= 0) url.substring(0, hashIdx) else url
                val season = if (hashIdx >= 0) url.substring(hashIdx + 1).toIntOrNull() ?: 1 else 1
                val (type, id) = splitLink(linkPart)
                val meta = fetchRawMeta(manifestUrl, nuvioManifestUrl, providerValue, type, id)
                val videos = meta.optJSONArray("videos") ?: JSONArray()

                data class EpEntry(val epNum: Int, val map: WritableMap)
                val list = mutableListOf<EpEntry>()
                for (i in 0 until videos.length()) {
                    val v = videos.optJSONObject(i) ?: continue
                    val vSeason = seasonOf(v) ?: 1
                    if (vSeason != season) continue
                    val epNum = when {
                        v.has("episode") && !v.isNull("episode") -> v.optInt("episode", 0)
                        v.has("number") && !v.isNull("number") -> v.optInt("number", 0)
                        else -> 0
                    }.let { if (it > 0) it else list.size + 1 }

                    val rawName = v.optString("title", "").ifBlank { v.optString("name", "") }.trim()
                    val bare = rawName.isEmpty() || BARE_EP_REGEX.matches(rawName)
                    val videoId = v.optString("id", "").ifBlank { "$id:$season:$epNum" }
                    val thumb = v.optString("thumbnail", "").takeIf { it.isNotBlank() }
                    val desc = v.optString("overview", "").ifBlank { v.optString("description", "") }.takeIf { it.isNotBlank() }

                    val m = Arguments.createMap().apply {
                        putString("id", videoId)
                        putString("title", if (bare) "Episode $epNum" else "E$epNum - $rawName")
                        putString("link", "$type/$videoId")
                        thumb?.let { putString("image", it) }
                        desc?.let { putString("description", it) }
                    }
                    list.add(EpEntry(epNum, m))
                }
                list.sortBy { it.epNum }
                val out = Arguments.createArray()
                list.forEach { out.pushMap(it.map) }
                promise.resolve(out)
            } catch (e: Exception) {
                promise.reject("STREMIO_EPISODES_ERROR", e.message ?: "Failed to load episodes", e)
            }
        }
    }

    @ReactMethod
    fun getStremioStreams(
        manifestUrl: String,
        providerValue: String,
        link: String,
        promise: Promise,
    ) {
        scope.launch {
            try {
                val hashIdx = link.lastIndexOf('#')
                val plain = if (hashIdx >= 0) link.substring(0, hashIdx) else link
                val pick = if (hashIdx >= 0) link.substring(hashIdx + 1).toIntOrNull() else null
                val (type, id) = splitLink(plain)
                val all = loadStreams(manifestUrl, providerValue, type, id)
                val out = Arguments.createArray()
                if (pick != null && pick in all.indices) {
                    out.pushMap(streamJsonToWritableMap(all[pick]))
                } else {
                    all.forEach { out.pushMap(streamJsonToWritableMap(it)) }
                }
                promise.resolve(out)
            } catch (e: Exception) {
                promise.reject("STREMIO_STREAMS_ERROR", e.message ?: "Failed to load streams", e)
            }
        }
    }

    @ReactMethod
    fun warmStremioAddons(manifestUrls: ReadableArray, nuvioManifestUrl: String) {
        for (i in 0 until manifestUrls.size()) {
            val url = manifestUrls.getString(i) ?: continue
            scope.launch {
                try {
                    loadManifest(url)
                } catch (_: Exception) {
                }
            }
        }
        scope.launch {
            try {
                loadManifest(nuvioManifestUrl)
            } catch (_: Exception) {
            }
        }
    }

    @ReactMethod
    fun prefetchStremioDetails(
        manifestUrl: String,
        nuvioManifestUrl: String,
        providerValue: String,
        link: String,
    ) {
        scope.launch {
            try {
                val (type, id) = splitLink(link)
                launch {
                    try {
                        fetchRawMeta(manifestUrl, nuvioManifestUrl, providerValue, type, id)
                    } catch (_: Exception) {
                    }
                }
                if (type != "series") {
                    movieStreamsFor(manifestUrl, providerValue, type, id)
                }
            } catch (_: Exception) {
            }
        }
    }

    @ReactMethod
    fun scheduleStremioStreamPrefetch(
        manifestUrl: String,
        providerValue: String,
        links: ReadableArray,
    ) {
        val linkStrings = extractUniquePlainLinks(links)
        debouncePrefetchJob?.cancel()
        debouncePrefetchJob = scope.launch {
            delay(150L)
            warmStreamsInternal(manifestUrl, providerValue, linkStrings)
        }
    }

    @ReactMethod
    fun prefetchStremioStreams(
        manifestUrl: String,
        providerValue: String,
        links: ReadableArray,
    ) {
        val linkStrings = extractUniquePlainLinks(links)
        scope.launch {
            warmStreamsInternal(manifestUrl, providerValue, linkStrings)
        }
    }

    // ---- Internal Stremio Network / Cache Implementation --------------------

    private fun extractUniquePlainLinks(links: ReadableArray): List<String> {
        val out = mutableListOf<String>()
        val seen = HashSet<String>()
        for (i in 0 until links.size()) {
            val link = links.getString(i)?.takeIf { it.isNotBlank() } ?: continue
            val hashIdx = link.lastIndexOf('#')
            val plain = if (hashIdx >= 0) link.substring(0, hashIdx) else link
            if (seen.add(plain)) out.add(plain)
        }
        return out
    }

    private suspend fun warmStreamsInternal(
        manifestUrl: String,
        providerValue: String,
        plainLinks: List<String>,
    ) {
        for (plain in plainLinks) {
            scope.launch {
                try {
                    val (type, id) = splitLink(plain)
                    loadStreams(manifestUrl, providerValue, type, id)
                } catch (_: Exception) {
                }
            }
        }
    }

    private suspend fun loadManifest(manifestUrl: String): LoadedManifest {
        var deferred: CompletableDeferred<LoadedManifest>? = null
        var isOwner = false
        synchronized(cacheLock) {
            val existing = manifestCache[manifestUrl]
            if (existing != null) {
                deferred = existing
            } else {
                val created = CompletableDeferred<LoadedManifest>()
                manifestCache[manifestUrl] = created
                deferred = created
                isOwner = true
            }
        }
        if (!isOwner) return deferred!!.await()

        val target = deferred!!
        return try {
            val data = try {
                fetchJson(manifestUrl, timeoutMs = 15_000L)
            } catch (e: Exception) {
                throw IOException("Could not load addon manifest (${e.message ?: "network error"})", e)
            }
            val id = data.optString("id", "")
            val name = data.optString("name", "")
            if (id.isEmpty() || name.isEmpty()) {
                throw IOException("That URL is not a valid Stremio addon manifest")
            }
            if (!data.has("resources") || data.optJSONArray("resources") == null) {
                data.put("resources", JSONArray())
            }
            if (!data.has("catalogs") || data.optJSONArray("catalogs") == null) {
                data.put("catalogs", JSONArray())
            }
            val loaded = LoadedManifest(manifest = data, base = toBase(manifestUrl))
            target.complete(loaded)
            loaded
        } catch (t: Throwable) {
            synchronized(cacheLock) {
                if (manifestCache[manifestUrl] === target) manifestCache.remove(manifestUrl)
            }
            target.completeExceptionally(t)
            throw t
        }
    }

    private suspend fun fetchRawMeta(
        manifestUrl: String,
        nuvioManifestUrl: String,
        providerValue: String,
        type: String,
        id: String,
    ): JSONObject {
        val key = "$providerValue|$type/$id"
        var deferred: CompletableDeferred<JSONObject>? = null
        var isOwner = false
        synchronized(cacheLock) {
            val existing = metaCache[key]
            if (existing != null) {
                deferred = existing
            } else {
                val created = CompletableDeferred<JSONObject>()
                metaCache[key] = created
                while (metaCache.size > 60) {
                    val oldest = metaCache.entries.firstOrNull()?.key ?: break
                    metaCache.remove(oldest)
                }
                deferred = created
                isOwner = true
            }
        }
        if (!isOwner) return deferred!!.await()

        val target = deferred!!
        return try {
            val bases = mutableListOf<String>()
            try {
                val (addonManifest, addonBase) = loadManifest(manifestUrl)
                if ("meta" in resourceNames(addonManifest)) bases.add(addonBase)
            } catch (_: Exception) {
            }
            try {
                val (nuvioManifest, nuvioBase) = loadManifest(nuvioManifestUrl)
                if ("meta" in resourceNames(nuvioManifest)) bases.add(nuvioBase)
            } catch (_: Exception) {
            }
            if (IMDB_PREFIX_REGEX.containsMatchIn(id) && isMediaType(type)) {
                bases.add(CINEMETA_BASE)
            }

            fun metaUrl(base: String) =
                buildAddonEndpointUrl(base, "meta/${encodeUriComponent(type)}/${encodeUriComponent(id)}.json")

            var primary: JSONObject? = null
            var primaryIdx = -1
            for (i in bases.indices) {
                try {
                    val data = fetchJson(metaUrl(bases[i]), timeoutMs = 15_000L)
                    val metaObj = data.optJSONObject("meta")
                    if (metaObj != null && metaObj.optString("name", "").isNotBlank()) {
                        primary = metaObj
                        primaryIdx = i
                        break
                    }
                } catch (_: Exception) {
                }
            }
            val found = primary ?: throw IOException("No metadata found for this title")

            if (!hasRating(found) && primaryIdx + 1 < bases.size) {
                for (base in bases.subList(primaryIdx + 1, bases.size)) {
                    try {
                        val data = fetchJson(metaUrl(base), timeoutMs = 8_000L)
                        val m = data.optJSONObject("meta")
                        if (m != null && hasRating(m)) {
                            val r = if (m.has("imdbRating") && !m.isNull("imdbRating")) m.opt("imdbRating") else m.opt("rating")
                            found.put("imdbRating", r)
                            break
                        }
                    } catch (_: Exception) {
                    }
                }
            }

            target.complete(found)
            found
        } catch (t: Throwable) {
            synchronized(cacheLock) {
                if (metaCache[key] === target) metaCache.remove(key)
            }
            target.completeExceptionally(t)
            throw t
        }
    }

    private suspend fun movieStreamsFor(
        manifestUrl: String,
        providerValue: String,
        type: String,
        id: String,
    ): List<JSONObject> {
        return try {
            val (manifest, _) = loadManifest(manifestUrl)
            if ("stream" !in resourceNames(manifest)) return emptyList()
            withTimeout(15_000L) {
                loadStreams(manifestUrl, providerValue, type, id)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun loadStreams(
        manifestUrl: String,
        providerValue: String,
        type: String,
        id: String,
    ): List<JSONObject> {
        val key = "$providerValue|$type/$id"
        val now = System.currentTimeMillis()
        var entryToAwait: StreamCacheEntry? = null
        var isOwner = false

        synchronized(cacheLock) {
            val existing = streamCache[key]
            if (existing != null && now - existing.createdAtMs < existing.ttlMs) {
                entryToAwait = existing
            } else {
                val created = StreamCacheEntry(
                    createdAtMs = now,
                    ttlMs = STREAM_CACHE_MS,
                    deferred = CompletableDeferred(),
                )
                streamCache[key] = created
                while (streamCache.size > STREAM_CACHE_MAX) {
                    val oldest = streamCache.entries.firstOrNull()?.key ?: break
                    streamCache.remove(oldest)
                }
                entryToAwait = created
                isOwner = true
            }
        }

        if (!isOwner) return entryToAwait!!.deferred.await()

        val entry = entryToAwait!!
        return try {
            val list = fetchStreamList(manifestUrl, type, id)
            if (list.isEmpty()) entry.ttlMs = EMPTY_STREAM_CACHE_MS
            entry.deferred.complete(list)
            list
        } catch (t: Throwable) {
            synchronized(cacheLock) {
                if (streamCache[key] === entry) streamCache.remove(key)
            }
            entry.deferred.completeExceptionally(t)
            throw t
        }
    }

    private suspend fun fetchStreamList(
        manifestUrl: String,
        type: String,
        id: String,
    ): List<JSONObject> {
        val (manifest, base) = loadManifest(manifestUrl)
        if ("stream" !in resourceNames(manifest)) {
            throw IOException("${manifest.optString("name", "Addon")} does not provide streams")
        }
        val streamUrl = buildAddonEndpointUrl(
            base,
            "stream/${encodeUriComponent(type)}/${encodeUriComponent(id)}.json",
        )
        val data = try {
            fetchJson(streamUrl, timeoutMs = 30_000L)
        } catch (_: Exception) {
            delay(400L)
            fetchJson(streamUrl, timeoutMs = 30_000L)
        }
        val raw = data.optJSONArray("streams") ?: JSONArray()
        val seen = HashSet<String>()
        val out = mutableListOf<JSONObject>()
        val addonFallbackName = manifest.optString("name", "Stream")

        for (i in 0 until raw.length()) {
            val s = raw.optJSONObject(i) ?: continue
            val rawUrl = s.optString("url", "").takeIf { it.isNotBlank() }
            val infoHash = s.optString("infoHash", "").takeIf { it.isNotBlank() }
            val isTorrent = rawUrl == null && infoHash != null
            if (rawUrl == null && !isTorrent) continue
            val streamLink = if (isTorrent) buildMagnet(s, infoHash!!) else rawUrl!!
            if (!seen.add(streamLink)) continue

            val name = s.optString("name", "").ifBlank { addonFallbackName }
                .replace(Regex("\\s*\\n\\s*"), " ")
                .trim()
            val titleOrDesc = s.optString("title", "").ifBlank { s.optString("description", "") }
            val lines = titleOrDesc.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            val linesJoined = lines.joinToString(" ")
            val behaviorHints = s.optJSONObject("behaviorHints")
            val headers = behaviorHints?.optJSONObject("proxyHeaders")?.optJSONObject("request")

            val sizeLabel = if (behaviorHints != null && behaviorHints.has("videoSize") && !behaviorHints.isNull("videoSize")) {
                val bytes = behaviorHints.optDouble("videoSize", -1.0)
                if (bytes > 0.0) formatBytes(bytes) else null
            } else {
                null
            } ?: parseFileSizeText(linesJoined)

            val item = JSONObject().apply {
                put("server", name)
                put("link", streamLink)
                put(
                    "type",
                    when {
                        isTorrent -> "torrent"
                        M3U8_REGEX.containsMatchIn(streamLink) -> "m3u8"
                        MKV_REGEX.containsMatchIn(streamLink) -> "mkv"
                        else -> "mp4"
                    },
                )
                parseQuality("${s.optString("name", "")} $linesJoined")?.let { put("quality", it) }
                put("tags", JSONArray().apply { lines.take(3).forEach { put(it) } })
                if (lines.isNotEmpty()) put("description", lines.joinToString("\n"))
                sizeLabel?.let { put("size", it) }
                s.optJSONArray("subtitles")?.let { subs ->
                    mapSubtitlesJson(subs)?.let { put("subtitles", it) }
                }
                headers?.let { put("headers", it) }
            }
            out.add(item)
        }
        return out
    }

    private suspend fun fetchMetasList(url: String, fallbackType: String): List<JSONObject> {
        val data = fetchJson(url, timeoutMs = 20_000L)
        val metas = data.optJSONArray("metas") ?: return emptyList()
        val out = ArrayList<JSONObject>(metas.length())
        for (i in 0 until metas.length()) {
            val m = metas.optJSONObject(i) ?: continue
            toPostJson(m, fallbackType)?.let { out.add(it) }
        }
        return out
    }

    private suspend fun fetchMetas(url: String, fallbackType: String): WritableArray {
        val list = fetchMetasList(url, fallbackType)
        val arr = Arguments.createArray()
        list.forEach { arr.pushMap(postJsonToWritableMap(it)) }
        return arr
    }

    private fun toPostJson(m: JSONObject, fallbackType: String): JSONObject? {
        val title = m.optString("name", "").ifBlank { m.optString("title", "") }.trim()
        val id = m.opt("id")?.toString()?.trim()?.takeIf { it != "null" && it.isNotEmpty() } ?: return null
        if (title.isEmpty()) return null

        val resolvedType = m.optString("type", "").trim().ifEmpty { fallbackType }
        val background = m.optString("background", "")
            .ifBlank { m.optString("banner", "") }
            .ifBlank { m.optString("landscapePoster", "") }
            .takeIf { it.isNotBlank() }
        val poster = m.optString("poster", "").takeIf { it.isNotBlank() }
        val rating = when {
            m.has("imdbRating") && !m.isNull("imdbRating") -> m.opt("imdbRating")?.toString()
            m.has("rating") && !m.isNull("rating") -> m.opt("rating")?.toString()
            else -> null
        }?.takeIf { it.isNotBlank() && it != "null" }
        if (rating != null) {
            catalogHints["$resolvedType/$id"] = rating
        }
        val posterShape = m.optString("posterShape", "").trim().lowercase(Locale.US).takeIf { it.isNotEmpty() }
        val year = m.opt("year")?.toString()?.takeIf { it.isNotBlank() && it != "null" }
            ?: m.opt("releaseInfo")?.toString()?.takeIf { it.isNotBlank() && it != "null" }?.take(4)
        val extra = m.optString("description", "").ifBlank { m.optString("overview", "") }.takeIf { it.isNotBlank() }
        val rawImdb = m.optString("imdb_id", "").trim()
        val imdbId = if (IMDB_ID_REGEX.matches(rawImdb)) rawImdb.lowercase(Locale.US) else null
        val tmdbRaw = when {
            m.has("moviedb_id") && !m.isNull("moviedb_id") -> m.opt("moviedb_id")?.toString()
            m.has("tmdb_id") && !m.isNull("tmdb_id") -> m.opt("tmdb_id")?.toString()
            m.has("tmdbId") && !m.isNull("tmdbId") -> m.opt("tmdbId")?.toString()
            else -> null
        }?.takeIf { it.isNotBlank() && it != "null" }

        return JSONObject().apply {
            put("id", id)
            put("type", resolvedType)
            put("title", title)
            put("__link", "$resolvedType/$id")
            put("image", poster ?: background ?: "")
            poster?.let { put("poster", it) }
            background?.let { put("background", it) }
            posterShape?.let { put("posterShape", it) }
            extra?.let { put("extra", it) }
            year?.let { put("year", it) }
            rating?.let { put("rating", it) }
            m.optJSONArray("genres")?.let { put("genres", it) }
            imdbId?.let { put("imdb_id", it) }
            tmdbRaw?.let { put("tmdb_id", it) }
        }
    }

    private fun postJsonToWritableMap(post: JSONObject): WritableMap = Arguments.createMap().apply {
        putString("id", post.optString("id"))
        putString("type", post.optString("type"))
        putString("title", post.optString("title"))
        putString("link", post.optString("__link"))
        putString("image", post.optString("image"))
        post.optString("poster", "").takeIf { it.isNotBlank() }?.let { putString("poster", it) }
        post.optString("background", "").takeIf { it.isNotBlank() }?.let { putString("background", it) }
        post.optString("posterShape", "").takeIf { it.isNotBlank() }?.let { putString("posterShape", it) }
        post.optString("extra", "").takeIf { it.isNotBlank() }?.let { putString("extra", it) }
        post.optString("year", "").takeIf { it.isNotBlank() }?.let { putString("year", it) }
        post.optString("rating", "").takeIf { it.isNotBlank() }?.let { putString("rating", it) }
        post.optString("imdb_id", "").takeIf { it.isNotBlank() }?.let { putString("imdb_id", it) }
        post.optString("tmdb_id", "").takeIf { it.isNotBlank() }?.let { putString("tmdb_id", it) }
        post.optJSONArray("genres")?.let { arr ->
            putArray("genres", Arguments.createArray().apply {
                for (i in 0 until arr.length()) {
                    arr.optString(i, "").takeIf { it.isNotBlank() }?.let { pushString(it) }
                }
            })
        }
    }

    private fun streamJsonToWritableMap(s: JSONObject): WritableMap = Arguments.createMap().apply {
        putString("server", s.optString("server", "Stream"))
        putString("link", s.optString("link", ""))
        putString("type", s.optString("type", "mp4"))
        s.optString("quality", "").takeIf { it.isNotBlank() }?.let { putString("quality", it) }
        s.optString("description", "").takeIf { it.isNotBlank() }?.let { putString("description", it) }
        s.optString("size", "").takeIf { it.isNotBlank() }?.let { putString("size", it) }
        s.optJSONArray("tags")?.let { arr ->
            putArray("tags", Arguments.createArray().apply {
                for (i in 0 until arr.length()) pushString(arr.optString(i, ""))
            })
        }
        s.optJSONArray("subtitles")?.let { subs ->
            putArray("subtitles", Arguments.createArray().apply {
                for (i in 0 until subs.length()) {
                    val sub = subs.optJSONObject(i) ?: continue
                    pushMap(Arguments.createMap().apply {
                        putString("title", sub.optString("title", "Subtitle"))
                        putString("language", sub.optString("language", "en"))
                        putString("type", sub.optString("type", "application/x-subrip"))
                        putString("uri", sub.optString("uri", ""))
                    })
                }
            })
        }
        s.optJSONObject("headers")?.let { h ->
            val hm = Arguments.createMap()
            val keys = h.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                h.opt(k)?.toString()?.let { hm.putString(k, it) }
            }
            putMap("headers", hm)
        }
    }

    private suspend fun fetchJson(url: String, timeoutMs: Long = 20_000L): JSONObject {
        val perCallClient = if (timeoutMs != 30_000L) {
            client.newBuilder().readTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        } else {
            client
        }
        val req = Request.Builder().url(url).get().build()
        return suspendCancellableCoroutine { cont ->
            val call = perCallClient.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!res.isSuccessful) {
                            if (cont.isActive) cont.resumeWithException(IOException("HTTP ${res.code}"))
                            return
                        }
                        val body = res.body?.string()
                        if (body.isNullOrBlank()) {
                            if (cont.isActive) cont.resumeWithException(IOException("Empty response body"))
                            return
                        }
                        try {
                            val json = JSONObject(body)
                            if (cont.isActive) cont.resume(json)
                        } catch (e: Exception) {
                            if (cont.isActive) cont.resumeWithException(e)
                        }
                    }
                }
            })
        }
    }

    // ---- Manifest / Formatting Helpers -------------------------------------

    private fun splitAddonBaseUrl(rawUrl: String): Pair<String, String> {
        var trimmed = rawUrl.trim()
        if (trimmed.lowercase(Locale.US).startsWith("stremio://")) {
            trimmed = "https://" + trimmed.substring("stremio://".length)
        }
        val qIdx = trimmed.indexOf('?')
        val rawPath = (if (qIdx >= 0) trimmed.substring(0, qIdx) else trimmed).trimEnd('/')
        val query = if (qIdx >= 0) trimmed.substring(qIdx) else ""
        val basePath = rawPath.replace(Regex("/manifest\\.json$", RegexOption.IGNORE_CASE), "").trimEnd('/')
        return basePath to query
    }

    private fun normalizeAddonManifestUrl(rawUrl: String): String {
        val (basePath, query) = splitAddonBaseUrl(rawUrl)
        if (!Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(basePath)) {
            throw IllegalArgumentException("Addon URL must start with http(s):// or stremio://")
        }
        return "$basePath/manifest.json$query"
    }

    private fun toBase(manifestUrl: String): String {
        val (basePath, query) = splitAddonBaseUrl(manifestUrl)
        return "$basePath$query"
    }

    private fun buildAddonEndpointUrl(manifestOrBaseUrl: String, resourcePath: String): String {
        val (basePath, query) = splitAddonBaseUrl(manifestOrBaseUrl)
        val cleanResource = resourcePath.trimStart('/')
        return "$basePath/$cleanResource$query"
    }

    private fun parseCatalogExtras(cat: JSONObject): List<NormalizedExtra> {
        val rawExtras = cat.optJSONArray("extra") ?: JSONArray()
        val reqArr = cat.optJSONArray("extraRequired") ?: JSONArray()
        val requiredSet = HashSet<String>()
        for (i in 0 until reqArr.length()) {
            val s = reqArr.optString(i, "").trim().lowercase(Locale.US)
            if (s.isNotEmpty()) requiredSet.add(s)
        }

        val out = mutableListOf<NormalizedExtra>()
        val seen = HashSet<String>()
        for (i in 0 until rawExtras.length()) {
            val raw = rawExtras.opt(i)
            if (raw is String) {
                val name = raw.trim().lowercase(Locale.US)
                if (name.isEmpty() || !seen.add(name)) continue
                out.add(NormalizedExtra(name = name, isRequired = name in requiredSet))
            } else if (raw is JSONObject) {
                val name = raw.optString("name", "").trim().lowercase(Locale.US)
                if (name.isEmpty() || !seen.add(name)) continue
                val reqVal = raw.opt("isRequired")
                val isReq = reqVal == true ||
                    reqVal?.toString()?.equals("true", ignoreCase = true) == true ||
                    reqVal == 1 ||
                    name in requiredSet
                val optArr = raw.optJSONArray("options")
                val options = if (optArr != null) {
                    (0 until optArr.length())
                        .mapNotNull { idx -> optArr.opt(idx)?.takeIf { it != JSONObject.NULL }?.toString() }
                        .filter { it.isNotEmpty() }
                        .takeIf { it.isNotEmpty() }
                } else {
                    null
                }
                val defVal = raw.optString("default", "").trim().takeIf { it.isNotEmpty() }
                out.add(NormalizedExtra(name = name, isRequired = isReq, options = options, defaultValue = defVal))
            }
        }
        for (reqName in requiredSet) {
            if (seen.add(reqName)) out.add(NormalizedExtra(name = reqName, isRequired = true))
        }
        return out
    }

    private fun catalogSupportsExtra(cat: JSONObject, extraName: String): Boolean {
        val target = extraName.lowercase(Locale.US)
        if (parseCatalogExtras(cat).any { it.name == target }) return true
        val sup = cat.optJSONArray("extraSupported")
        if (sup != null) {
            for (i in 0 until sup.length()) {
                if (sup.optString(i, "").trim().lowercase(Locale.US) == target) return true
            }
        }
        val req = cat.optJSONArray("extraRequired")
        if (req != null) {
            for (i in 0 until req.length()) {
                if (req.optString(i, "").trim().lowercase(Locale.US) == target) return true
            }
        }
        return false
    }

    private fun resolveCatalogDefaultExtras(cat: JSONObject): Map<String, String>? {
        if (cat.optString("id", "").isEmpty() || cat.optString("type", "").trim().isEmpty()) return null
        val extras = parseCatalogExtras(cat)
        if (extras.any { it.name == "search" && it.isRequired }) return null
        val resolved = LinkedHashMap<String, String>()
        for (e in extras) {
            if (!e.isRequired) continue
            when {
                !e.defaultValue.isNullOrEmpty() -> resolved[e.name] = e.defaultValue
                !e.options.isNullOrEmpty() -> resolved[e.name] = e.options[0]
                else -> return null
            }
        }
        return resolved
    }

    private fun shouldShowCatalogOnHome(cat: JSONObject): Boolean {
        if (cat.optString("id", "").isEmpty() || cat.optString("type", "").trim().isEmpty()) return false
        if (cat.has("showInHome") && cat.opt("showInHome") == false) return false
        return resolveCatalogDefaultExtras(cat) != null
    }

    private fun browsableCatalogs(manifest: JSONObject): List<JSONObject> {
        val arr = manifest.optJSONArray("catalogs") ?: return emptyList()
        val out = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            if (shouldShowCatalogOnHome(c)) out.add(c)
        }
        return out
    }

    private fun searchableFrom(manifest: JSONObject, base: String): List<Triple<String, String, String>> {
        val arr = manifest.optJSONArray("catalogs") ?: return emptyList()
        val out = mutableListOf<Triple<String, String, String>>()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val id = c.optString("id", "")
            val type = c.optString("type", "").trim()
            if (id.isNotEmpty() && type.isNotEmpty() && catalogSupportsExtra(c, "search")) {
                out.add(Triple(base, type, id))
                if (out.size >= 6) break
            }
        }
        return out
    }

    private fun buildCatalogPathWithExtras(
        type: String,
        id: String,
        extraArgs: Map<String, String>?,
        skip: Int,
    ): String {
        val params = mutableListOf<Pair<String, String>>()
        extraArgs?.forEach { (k, v) ->
            if (k.isNotEmpty() && v.isNotEmpty()) params.add(k to v)
        }
        if (skip > 0 && params.none { it.first == "skip" }) {
            params.add("skip" to skip.toString())
        }
        val base = "catalog/${encodeUriComponent(type)}/${encodeUriComponent(id)}"
        if (params.isEmpty()) return "$base.json"
        val encoded = params.joinToString("&") { (k, v) ->
            "${encodeUriComponent(k)}=${encodeUriComponent(v)}"
        }
        return "$base/$encoded.json"
    }

    private fun resourceNames(manifest: JSONObject): Set<String> {
        val arr = manifest.optJSONArray("resources") ?: return emptySet()
        val set = HashSet<String>()
        for (i in 0 until arr.length()) {
            when (val r = arr.opt(i)) {
                is String -> if (r.isNotBlank()) set.add(r)
                is JSONObject -> r.optString("name", "").takeIf { it.isNotBlank() }?.let { set.add(it) }
            }
        }
        return set
    }

    private fun formatTypeLabel(type: String): String {
        val key = type.trim().lowercase(Locale.US)
        TYPE_LABEL[key]?.let { return it }
        return if (key.isEmpty()) "Catalog" else key.replaceFirstChar { it.titlecase(Locale.US) }
    }

    private fun formatCatalogLabel(c: JSONObject): String =
        "${c.optString("name", "").ifBlank { c.optString("id", "") }} - ${formatTypeLabel(c.optString("type", ""))}"

    private fun splitLink(link: String): Pair<String, String> {
        val idx = link.indexOf('/')
        if (idx <= 0) throw IllegalArgumentException("Invalid Stremio link: $link")
        return link.substring(0, idx) to link.substring(idx + 1)
    }

    private fun seasonOf(v: JSONObject?): Int? {
        if (v == null || !v.has("season") || v.isNull("season")) return null
        val n = v.optDouble("season", -1.0)
        return if (n.isFinite() && n >= 0.0) n.toInt() else null
    }

    private fun hasRating(m: JSONObject?): Boolean {
        if (m == null) return false
        val raw = if (m.has("imdbRating") && !m.isNull("imdbRating")) m.opt("imdbRating") else m.opt("rating")
        val n = raw?.toString()?.toDoubleOrNull() ?: return false
        return n.isFinite() && n > 0.0
    }

    private fun youtubeUrl(meta: JSONObject): String? {
        val ts = meta.optJSONArray("trailerStreams")?.optJSONObject(0)?.optString("ytId", "")?.takeIf { it.isNotBlank() }
        if (ts != null) return "https://www.youtube.com/watch?v=$ts"
        val trailers = meta.optJSONArray("trailers") ?: return null
        for (i in 0 until trailers.length()) {
            val t = trailers.optJSONObject(i) ?: continue
            val src = t.optString("source", "")
            if ((t.optString("type") == "Trailer" || src.isNotEmpty()) && src.isNotEmpty()) {
                return "https://www.youtube.com/watch?v=$src"
            }
        }
        return null
    }

    private fun parseQuality(text: String): String? = when {
        Q_4K.containsMatchIn(text) -> "2160"
        Q_1080.containsMatchIn(text) -> "1080"
        Q_720.containsMatchIn(text) -> "720"
        Q_480.containsMatchIn(text) -> "480"
        Q_360.containsMatchIn(text) -> "360"
        else -> null
    }

    private fun buildMagnet(s: JSONObject, infoHash: String): String {
        val trackers = mutableListOf<String>()
        s.optJSONArray("sources")?.let { src ->
            for (i in 0 until src.length()) {
                val x = src.optString(i, "")
                if (x.startsWith("tracker:")) trackers.add(x.substring("tracker:".length))
            }
        }
        val list = if (trackers.isNotEmpty()) trackers else DEFAULT_TRACKERS
        val dn = s.optJSONObject("behaviorHints")?.optString("filename", "")?.takeIf { it.isNotBlank() }
            ?: s.optString("title", "").split('\n').firstOrNull().orEmpty()
        val sb = StringBuilder("magnet:?xt=urn:btih:").append(infoHash)
        if (dn.isNotEmpty()) sb.append("&dn=").append(encodeUriComponent(dn))
        list.forEach { t -> sb.append("&tr=").append(encodeUriComponent(t)) }
        return sb.toString()
    }

    private fun mapSubtitlesJson(subs: JSONArray): JSONArray? {
        val out = JSONArray()
        for (i in 0 until subs.length()) {
            val sub = subs.optJSONObject(i) ?: continue
            val url = sub.optString("url", "").trim()
            if (url.isEmpty()) continue
            val lang = sub.optString("lang", "").ifBlank { "Subtitle" }
            out.put(JSONObject().apply {
                put("title", lang)
                put("language", sub.optString("lang", "en").ifBlank { "en" }.take(2).lowercase(Locale.US))
                put("type", if (VTT_REGEX.containsMatchIn(url)) "text/vtt" else "application/x-subrip")
                put("uri", url)
            })
        }
        return if (out.length() > 0) out else null
    }

    private fun formatBytes(bytes: Double): String? {
        if (!bytes.isFinite() || bytes <= 0.0) return null
        val gb = 1024.0 * 1024.0 * 1024.0
        val mb = 1024.0 * 1024.0
        return when {
            bytes >= gb -> {
                val v = ((bytes / gb) * 100.0).roundToLong() / 100.0
                val text = if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()
                "$text GB"
            }
            bytes >= mb -> "${(bytes / mb).roundToLong()} MB"
            else -> null
        }
    }

    private fun parseFileSizeText(text: String): String? {
        val match = SIZE_REGEX.find(text) ?: return null
        val rawNum = match.groupValues[1]
        val normalizedNum = if (COMMA_THOUSANDS.matches(rawNum)) {
            rawNum.replace(",", "")
        } else {
            rawNum.replace(",", ".")
        }.let { n ->
            val p = n.toDoubleOrNull()
            if (p != null && p.isFinite()) {
                if (p == p.toLong().toDouble()) p.toLong().toString() else p.toString()
            } else {
                n
            }
        }
        val unit = when (match.groupValues[2].lowercase(Locale.US)) {
            "tb" -> "TB"
            "gb" -> "GB"
            "mb" -> "MB"
            "tib" -> "TiB"
            "gib" -> "GiB"
            "mib" -> "MiB"
            else -> match.groupValues[2]
        }
        return "$normalizedNum $unit"
    }

    private fun isMediaType(t: String): Boolean = t == "movie" || t == "series"

    private fun encodeUriComponent(s: String): String =
        URLEncoder.encode(s, "UTF-8")
            .replace("+", "%20")
            .replace("%21", "!")
            .replace("%27", "'")
            .replace("%28", "(")
            .replace("%29", ")")
            .replace("%7E", "~")

    private fun hashString(s: String): String {
        var h = 5381
        for (ch in s) {
            h = (h shl 5) + h + ch.code
        }
        return (h.toLong() and 0xFFFFFFFFL).toString(36)
    }

    companion object {
        private const val STREMIO_PROVIDER_PREFIX = "stremio-"
        private const val STREMIO_NUVIO_CATALOG_KEY = "stremio_nuvioCatalogEnabled"
        private const val STREMIO_ADDON_CATALOG_KEY = "stremio_addonCatalogEnabled"
        private const val STREMIO_HIDE_CATALOGS_KEY = "stremio_hideCatalogs"
        private const val CINEMETA_BASE = "https://v3-cinemeta.strem.io"
        private const val MAX_FALLBACK_ROWS = 10
        private const val MAX_ADDON_ROWS = 40
        private const val STREAM_CACHE_MS = 10 * 60 * 1000L
        private const val EMPTY_STREAM_CACHE_MS = 20 * 1000L
        private const val STREAM_CACHE_MAX = 80

        private val TYPE_LABEL = mapOf(
            "movie" to "Movies",
            "series" to "Series",
            "anime" to "Anime",
            "tv" to "Live TV",
            "channel" to "Channels",
            "channels" to "Channels",
            "events" to "Events",
            "event" to "Events",
        )

        private val DEFAULT_TRACKERS = listOf(
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.demonii.com:1337/announce",
            "udp://tracker.torrent.eu.org:451/announce",
        )

        private val IMDB_ID_REGEX = Regex("^tt\\d+$", RegexOption.IGNORE_CASE)
        private val IMDB_PREFIX_REGEX = Regex("^tt\\d+", RegexOption.IGNORE_CASE)
        private val BARE_EP_REGEX = Regex("^(episode|ep|e)\\s*\\d+$", RegexOption.IGNORE_CASE)
        private val M3U8_REGEX = Regex("\\.m3u8(\\?|$)", RegexOption.IGNORE_CASE)
        private val MKV_REGEX = Regex("\\.mkv(\\?|$)", RegexOption.IGNORE_CASE)
        private val VTT_REGEX = Regex("\\.vtt(\\?|$)", RegexOption.IGNORE_CASE)
        private val Q_4K = Regex("(2160p?|\\b4k\\b|\\buhd\\b)", RegexOption.IGNORE_CASE)
        private val Q_1080 = Regex("1080p?", RegexOption.IGNORE_CASE)
        private val Q_720 = Regex("720p?", RegexOption.IGNORE_CASE)
        private val Q_480 = Regex("480p?", RegexOption.IGNORE_CASE)
        private val Q_360 = Regex("360p?", RegexOption.IGNORE_CASE)
        private val SIZE_REGEX = Regex("(?:^|[^\\w.,])(\\d{1,4}(?:[.,]\\d{1,3})?)\\s?(TB|GB|MB|TiB|GiB|MiB)\\b", RegexOption.IGNORE_CASE)
        private val COMMA_THOUSANDS = Regex("^\\d{1,3},\\d{3}$")
    }
}

class StremioAddonPackage : ReactPackage {
    override fun createNativeModules(reactContext: ReactApplicationContext): List<NativeModule> =
        listOf(StremioAddonModule(reactContext))

    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> =
        emptyList()
}
