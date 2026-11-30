package com.vega

import android.net.Uri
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Native Kotlin coroutine implementation of `src/lib/services/cinemetaService.ts`.
 *
 * Moves all Cinemeta HTTP requests, multi-hundred-episode JSON parsing, bounded
 * LRU caching, TMDB disambiguation fan-outs, title matching, and D-pad sweep
 * prewarming off the React Native JS thread onto `Dispatchers.IO`.
 */
class CinemetaModule(reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    private data class SearchHit(
        val imdbId: String,
        val type: String,
        val name: String,
        val year: String?,
        val background: String?,
        val description: String?,
        val releaseInfo: String?,
        val rating: String?,
        val genres: List<String>,
    ) {
        fun toWritableMap(): WritableMap = Arguments.createMap().apply {
            putString("imdbId", imdbId)
            putString("type", type)
            putString("name", name)
            year?.let { putString("year", it) }
            background?.let { putString("background", it) }
            description?.let { putString("description", it) }
            releaseInfo?.let { putString("releaseInfo", it) }
            rating?.let { putString("rating", it) }
            putArray("genres", Arguments.createArray().apply {
                genres.forEach { pushString(it) }
            })
        }
    }

    private data class ProviderTitleQuery(
        val title: String,
        val type: String?,
        val year: String?,
        val tmdbId: String?,
        val preferTopRanked: Boolean,
        val imdbId: String?,
        val populateMeta: Boolean,
        val needsDescription: Boolean,
    )

    private data class PickedCinemeta(
        val hit: SearchHit,
        val meta: JSONObject? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client by lazy {
        OkHttpClientProvider.getOkHttpClient().newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    private val cacheLock = Any()
    private val metaCache = LinkedHashMap<String, JSONObject>(64, 0.75f, true)
    private val metaInFlight = HashMap<String, CompletableDeferred<JSONObject?>>()
    private val searchCache = LinkedHashMap<String, Deferred<List<SearchHit>>>(64, 0.75f, true)

    override fun getName(): String = "CinemetaModule"

    override fun invalidate() {
        scope.cancel()
        synchronized(cacheLock) {
            metaInFlight.clear()
            searchCache.clear()
            metaCache.clear()
        }
        super.invalidate()
    }

    @ReactMethod
    fun fetchCinemetaMeta(imdbId: String?, type: String?, promise: Promise) {
        scope.launch {
            try {
                val meta = fetchMetaInternal(imdbId, type)
                promise.resolve(meta?.let { metaJsonToWritableMap(it) })
            } catch (_: Exception) {
                promise.resolve(null)
            }
        }
    }

    @ReactMethod
    fun fetchMatchingCinemetaMeta(
        imdbId: String?,
        type: String?,
        knownTitle: String?,
        promise: Promise,
    ) {
        scope.launch {
            try {
                val meta = fetchMetaInternal(imdbId, type)
                if (meta != null && TitleMatcher.titlesAgree(meta.optString("name", ""), knownTitle.orEmpty())) {
                    promise.resolve(metaJsonToWritableMap(meta))
                } else {
                    promise.resolve(null)
                }
            } catch (_: Exception) {
                promise.resolve(null)
            }
        }
    }

    @ReactMethod
    fun searchCinemetaCatalog(query: String?, type: String?, promise: Promise) {
        scope.launch {
            try {
                val kind = if (type == "series") "series" else "movie"
                val hits = searchCatalogInternal(query.orEmpty(), kind)
                val out = Arguments.createArray()
                hits.forEach { out.pushMap(it.toWritableMap()) }
                promise.resolve(out)
            } catch (_: Exception) {
                promise.resolve(Arguments.createArray())
            }
        }
    }

    @ReactMethod
    fun findCinemetaMetaForProviderTitle(queryMap: ReadableMap, promise: Promise) {
        scope.launch {
            try {
                val q = parseQuery(queryMap)
                val picked = pickCinemetaForProviderTitle(q)
                if (picked == null) {
                    promise.resolve(null)
                    return@launch
                }
                val meta = picked.meta ?: fetchMetaInternal(picked.hit.imdbId, picked.hit.type)
                promise.resolve(meta?.let { metaJsonToWritableMap(it) })
            } catch (_: Exception) {
                promise.resolve(null)
            }
        }
    }

    @ReactMethod
    fun resolveCinemetaMeta(inputMap: ReadableMap, promise: Promise) {
        scope.launch {
            try {
                val q = parseQuery(inputMap)
                val byId = resolveByProviderId(q)
                if (byId != null) {
                    promise.resolve(Arguments.createMap().apply {
                        putMap("meta", metaJsonToWritableMap(byId))
                        putString("source", "id")
                    })
                    return@launch
                }
                val picked = pickCinemetaForProviderTitle(q)
                val byTitle = picked?.let { it.meta ?: fetchMetaInternal(it.hit.imdbId, it.hit.type) }
                if (byTitle != null) {
                    promise.resolve(Arguments.createMap().apply {
                        putMap("meta", metaJsonToWritableMap(byTitle))
                        putString("source", "title")
                    })
                } else {
                    promise.resolve(null)
                }
            } catch (_: Exception) {
                promise.resolve(null)
            }
        }
    }

    @ReactMethod
    fun resolveCinemetaHero(inputMap: ReadableMap, promise: Promise) {
        scope.launch {
            try {
                val q = parseQuery(inputMap)
                val byId = resolveByProviderId(q)
                if (byId != null) {
                    promise.resolve(heroFromMeta(byId, "id"))
                    return@launch
                }

                val picked = pickCinemetaForProviderTitle(q)
                if (picked == null) {
                    promise.resolve(null)
                    return@launch
                }
                if (picked.meta != null) {
                    promise.resolve(heroFromMeta(picked.meta, "title"))
                    return@launch
                }

                val hit = picked.hit
                if (!hit.background.isNullOrEmpty() && (!hit.description.isNullOrEmpty() || !q.needsDescription)) {
                    promise.resolve(heroFromHit(hit))
                    return@launch
                }

                val meta = fetchMetaInternal(hit.imdbId, hit.type)
                if (meta != null) {
                    promise.resolve(heroFromMeta(meta, "title"))
                } else if (!hit.background.isNullOrEmpty()) {
                    promise.resolve(heroFromHit(hit))
                } else {
                    promise.resolve(null)
                }
            } catch (_: Exception) {
                promise.resolve(null)
            }
        }
    }

    @ReactMethod
    fun completeCinemetaHero(heroMap: ReadableMap, promise: Promise) {
        scope.launch {
            try {
                val complete = heroMap.hasKey("complete") && heroMap.getBoolean("complete")
                val type = if (heroMap.hasKey("type")) heroMap.getString("type") else null
                val imdbId = if (heroMap.hasKey("imdbId")) heroMap.getString("imdbId") else null
                if (complete || type.isNullOrEmpty() || imdbId.isNullOrEmpty()) {
                    promise.resolve(copyHeroMap(heroMap))
                    return@launch
                }
                val meta = fetchMetaInternal(imdbId, type)
                if (meta == null) {
                    promise.resolve(copyHeroMap(heroMap))
                    return@launch
                }
                val source = if (heroMap.hasKey("source")) heroMap.getString("source") ?: "title" else "title"
                val full = heroFromMeta(meta, source)
                if (!full.hasKey("background") && heroMap.hasKey("background")) {
                    heroMap.getString("background")?.let { full.putString("background", it) }
                }
                if (!full.hasKey("description") && heroMap.hasKey("description")) {
                    heroMap.getString("description")?.let { full.putString("description", it) }
                }
                if (!full.hasKey("rating") && heroMap.hasKey("rating")) {
                    heroMap.getString("rating")?.let { full.putString("rating", it) }
                }
                if (!full.hasKey("year") && heroMap.hasKey("year")) {
                    heroMap.getString("year")?.let { full.putString("year", it) }
                }
                if (!full.hasKey("genres") && heroMap.hasKey("genres")) {
                    heroMap.getArray("genres")?.let {
                        val copy = Arguments.createArray()
                        for (i in 0 until it.size()) {
                            it.getString(i)?.let { g -> copy.pushString(g) }
                        }
                        full.putArray("genres", copy)
                    }
                }
                promise.resolve(full)
            } catch (_: Exception) {
                promise.resolve(copyHeroMap(heroMap))
            }
        }
    }

    private fun copyHeroMap(src: ReadableMap): WritableMap {
        val out = Arguments.createMap()
        val it = src.keySetIterator()
        while (it.hasNextKey()) {
            val k = it.nextKey()
            if (src.isNull(k)) continue
            when (src.getType(k)) {
                com.facebook.react.bridge.ReadableType.Boolean -> out.putBoolean(k, src.getBoolean(k))
                com.facebook.react.bridge.ReadableType.Number -> out.putDouble(k, src.getDouble(k))
                com.facebook.react.bridge.ReadableType.String -> out.putString(k, src.getString(k))
                com.facebook.react.bridge.ReadableType.Array -> {
                    src.getArray(k)?.let { arr ->
                        val copy = Arguments.createArray()
                        for (i in 0 until arr.size()) {
                            arr.getString(i)?.let { s -> copy.pushString(s) }
                        }
                        out.putArray(k, copy)
                    }
                }
                else -> Unit
            }
        }
        return out
    }

    @ReactMethod
    fun prewarmCinemetaForTitle(title: String?, type: String?) {
        val providerTitle = title.orEmpty()
        val searchText = TitleMatcher.toSearchQuery(providerTitle)
        if (searchText.isEmpty()) return

        val knownKind = TitleMatcher.inferMediaKind(type, providerTitle)
        val kinds = if (knownKind != null) listOf(knownKind) else listOf("series", "movie")
        val wanted = TitleMatcher.cleanTitle(providerTitle)

        kinds.forEach { kind ->
            scope.launch {
                try {
                    val hits = searchCatalogInternal(searchText, kind)
                    hits.asSequence()
                        .filter { TitleMatcher.cleanTitle(it.name) == wanted }
                        .take(PREWARM_META_LIMIT)
                        .forEach { h ->
                            launch { fetchMetaInternal(h.imdbId, h.type) }
                        }
                } catch (_: Exception) {
                }
            }
        }
    }

    // ---- Internal Coroutine Implementations --------------------------------

    private suspend fun fetchMetaInternal(imdbId: String?, type: String?): JSONObject? {
        val cleanId = imdbId?.trim()?.lowercase(Locale.US) ?: return null
        if (!cleanId.startsWith("tt")) return null
        val mediaType = if (type == "series") "series" else "movie"
        val key = "$mediaType::$cleanId"

        var deferredToAwait: CompletableDeferred<JSONObject?>? = null
        var isOwner = false

        synchronized(cacheLock) {
            metaCache[key]?.let { return it }
            val existing = metaInFlight[key]
            if (existing != null) {
                deferredToAwait = existing
            } else {
                val created = CompletableDeferred<JSONObject?>()
                metaInFlight[key] = created
                deferredToAwait = created
                isOwner = true
            }
        }

        if (!isOwner) {
            return deferredToAwait!!.await()
        }

        val deferred = deferredToAwait!!
        val result: JSONObject? = try {
            val url = "$CINEMETA_BASE/meta/$mediaType/${Uri.encode(cleanId)}.json"
            val root = getJson(url)
            root?.optJSONObject("meta")
        } catch (_: Exception) {
            null
        }

        synchronized(cacheLock) {
            metaInFlight.remove(key)
            if (result != null) {
                metaCache[key] = result
                while (metaCache.size > META_CACHE_LIMIT) {
                    val oldestKey = metaCache.entries.firstOrNull()?.key ?: break
                    metaCache.remove(oldestKey)
                }
            }
        }
        deferred.complete(result)
        return result
    }

    private suspend fun searchCatalogInternal(query: String, type: String): List<SearchHit> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val key = "$type::${q.lowercase(Locale.US)}"

        val deferred: Deferred<List<SearchHit>> = synchronized(cacheLock) {
            searchCache[key] ?: scope.async {
                try {
                    val encoded = Uri.encode(q)
                    val url = "$CINEMETA_BASE/catalog/$type/top/search=$encoded.json"
                    val root = getJson(url) ?: run {
                        synchronized(cacheLock) { searchCache.remove(key) }
                        return@async emptyList()
                    }
                    val metas = root.optJSONArray("metas") ?: return@async emptyList()
                    val hits = ArrayList<SearchHit>(metas.length())
                    for (i in 0 until metas.length()) {
                        val m = metas.optJSONObject(i) ?: continue
                        val name = m.optString("name", "").ifBlank { m.optString("title", "") }
                        val rawId = m.optString("imdb_id", "").ifBlank { m.optString("id", "") }
                        if (name.isBlank() || !IMDB_ID_REGEX.matches(rawId)) continue

                        val rel = if (m.has("releaseInfo") && !m.isNull("releaseInfo")) m.opt("releaseInfo")?.toString() else null
                        val yrRaw = rel ?: m.opt("year")?.toString().orEmpty()
                        val year = YEAR_IN_TEXT.find(yrRaw)?.value

                        val genresArr = m.optJSONArray("genres") ?: m.optJSONArray("genre")
                        val genres = mutableListOf<String>()
                        if (genresArr != null) {
                            for (g in 0 until genresArr.length()) {
                                val item = genresArr.opt(g)
                                if (item is String && item.isNotBlank()) genres.add(item)
                            }
                        }

                        val rating = if (m.has("imdbRating") && !m.isNull("imdbRating")) {
                            m.opt("imdbRating")?.toString()?.takeIf { it.isNotBlank() }
                        } else {
                            null
                        }

                        hits.add(
                            SearchHit(
                                imdbId = rawId.lowercase(Locale.US),
                                type = type,
                                name = name,
                                year = year,
                                background = m.optString("background", "").takeIf { it.isNotBlank() },
                                description = m.optString("description", "").takeIf { it.isNotBlank() },
                                releaseInfo = rel,
                                rating = rating,
                                genres = genres,
                            ),
                        )
                    }
                    hits
                } catch (_: Exception) {
                    synchronized(cacheLock) { searchCache.remove(key) }
                    emptyList()
                }
            }.also { created ->
                searchCache[key] = created
                while (searchCache.size > SEARCH_CACHE_LIMIT) {
                    val oldestKey = searchCache.entries.firstOrNull()?.key ?: break
                    searchCache.remove(oldestKey)
                }
            }
        }

        return deferred.await()
    }

    private suspend fun pickCinemetaForProviderTitle(query: ProviderTitleQuery): PickedCinemeta? {
        val providerTitle = query.title
        val searchText = TitleMatcher.toSearchQuery(providerTitle)
        if (searchText.isEmpty()) return null

        val knownKind = TitleMatcher.inferMediaKind(query.type, providerTitle)
        val kinds = if (knownKind != null) listOf(knownKind) else listOf("series", "movie")

        val hits = kotlinx.coroutines.coroutineScope {
            kinds.map { k -> async { searchCatalogInternal(searchText, k) } }.awaitAll().flatten()
        }
        if (hits.isEmpty()) return null

        val conflicting = HashSet<String>()
        val tmdbId = query.tmdbId?.trim()?.takeIf { it.isNotEmpty() }
        if (tmdbId != null) {
            val candidates = hits.take(TMDB_CHECK_LIMIT)
            val metas = kotlinx.coroutines.coroutineScope {
                candidates.map { h -> async { fetchMetaInternal(h.imdbId, h.type) } }.awaitAll()
            }
            for (i in candidates.indices) {
                val m = metas[i] ?: continue
                if (m.has("moviedb_id") && !m.isNull("moviedb_id")) {
                    val mTmdb = m.opt("moviedb_id")?.toString()?.trim()
                    if (mTmdb == tmdbId) {
                        return PickedCinemeta(candidates[i], m)
                    } else if (!mTmdb.isNullOrEmpty()) {
                        conflicting.add(candidates[i].imdbId)
                    }
                }
            }
        }

        val viable = hits.filter { it.imdbId !in conflicting }
        val titleYear = TitleMatcher.extractYearFromTitle(providerTitle)
        val yearAttempts = mutableListOf(query.year?.takeIf { it.isNotEmpty() } ?: titleYear)
        if (!query.year.isNullOrEmpty() && query.year != titleYear) {
            yearAttempts.add(titleYear)
        }

        var pick: SearchHit? = null
        var sameTitled: List<SearchHit> = emptyList()
        for (year in yearAttempts) {
            pick = viable.firstOrNull { h ->
                TitleMatcher.isStrictMatch(h.name, providerTitle, h.year, year, h.type, knownKind)
            }
            if (pick != null) break

            val ambiguous = viable.filter { h ->
                TitleMatcher.isAmbiguousYearMatch(h.name, providerTitle, h.year, year, h.type, knownKind)
            }
            if (ambiguous.size == 1) {
                pick = ambiguous[0]
                break
            }
            if (ambiguous.size > 1 && sameTitled.isEmpty()) {
                sameTitled = ambiguous
            }
        }

        if (pick == null && query.preferTopRanked && knownKind == "series" && sameTitled.size > 1) {
            pick = sameTitled.firstOrNull { it.type == "series" }
        }

        return pick?.let { PickedCinemeta(it) }
    }

    private suspend fun resolveByProviderId(input: ProviderTitleQuery): JSONObject? {
        val rawImdb = input.imdbId?.trim() ?: return null
        if (!IMDB_ID_REGEX.matches(rawImdb)) return null
        val providerKind = TitleMatcher.normalizeMediaKind(input.type)
        val order = if (providerKind == "movie") listOf("movie", "series") else listOf("series", "movie")
        val lowerId = rawImdb.lowercase(Locale.US)
        for (kind in order) {
            val meta = fetchMetaInternal(lowerId, kind)
            if (meta != null && (input.populateMeta || TitleMatcher.titlesAgree(meta.optString("name", ""), input.title))) {
                return meta
            }
        }
        return null
    }

    private fun getJson(url: String): JSONObject? {
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) return null
            val body = res.body?.string() ?: return null
            if (body.isBlank()) return null
            return JSONObject(body)
        }
    }

    private fun parseQuery(map: ReadableMap): ProviderTitleQuery {
        fun str(key: String): String? =
            if (map.hasKey(key) && !map.isNull(key)) map.getString(key) else null

        fun anyStr(key: String): String? {
            if (!map.hasKey(key) || map.isNull(key)) return null
            return when (map.getType(key)) {
                com.facebook.react.bridge.ReadableType.String -> map.getString(key)
                com.facebook.react.bridge.ReadableType.Number -> {
                    val d = map.getDouble(key)
                    if (d == d.toLong().toDouble()) d.toLong().toString() else d.toString()
                }
                else -> null
            }
        }

        return ProviderTitleQuery(
            title = str("title").orEmpty(),
            type = str("type"),
            year = anyStr("year"),
            tmdbId = anyStr("tmdbId"),
            preferTopRanked = map.hasKey("preferTopRanked") && !map.isNull("preferTopRanked") && map.getBoolean("preferTopRanked"),
            imdbId = str("imdbId"),
            populateMeta = map.hasKey("populateMeta") && !map.isNull("populateMeta") && map.getBoolean("populateMeta"),
            needsDescription = map.hasKey("needsDescription") && !map.isNull("needsDescription") && map.getBoolean("needsDescription"),
        )
    }

    private fun formatRuntime(raw: Any?): String? {
        val str = raw?.toString()?.trim() ?: return null
        if (str.isEmpty()) return null
        return if (DIGITS_ONLY.matches(str)) "$str min" else str
    }

    private fun heroFromMeta(meta: JSONObject, source: String): WritableMap {
        val out = Arguments.createMap()
        val imdbId = meta.optString("imdb_id", "").ifBlank { meta.optString("id", "") }
        out.putString("imdbId", imdbId)
        out.putString("name", meta.optString("name", ""))
        meta.optString("background", "").takeIf { it.isNotBlank() }?.let { out.putString("background", it) }
        meta.optString("description", "").takeIf { it.isNotBlank() }?.let { out.putString("description", it) }

        val rating = if (meta.has("imdbRating") && !meta.isNull("imdbRating")) {
            meta.opt("imdbRating")?.toString()?.takeIf { it.isNotBlank() }
        } else if (meta.has("rating") && !meta.isNull("rating")) {
            meta.opt("rating")?.toString()?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        rating?.let { out.putString("rating", it) }

        val yr = if (meta.has("releaseInfo") && !meta.isNull("releaseInfo")) {
            meta.opt("releaseInfo")?.toString()?.takeIf { it.isNotBlank() }
        } else if (meta.has("year") && !meta.isNull("year")) {
            meta.opt("year")?.toString()?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        yr?.let { out.putString("year", it) }

        meta.optJSONArray("genres")?.takeIf { it.length() > 0 }?.let { arr ->
            out.putArray("genres", Arguments.createArray().apply {
                for (i in 0 until arr.length()) {
                    arr.optString(i, "").takeIf { it.isNotBlank() }?.let { pushString(it) }
                }
            })
        }
        meta.optJSONArray("cast")?.takeIf { it.length() > 0 }?.let { arr ->
            out.putArray("cast", Arguments.createArray().apply {
                for (i in 0 until minOf(3, arr.length())) {
                    arr.optString(i, "").takeIf { it.isNotBlank() }?.let { pushString(it) }
                }
            })
        }
        formatRuntime(if (meta.has("runtime") && !meta.isNull("runtime")) meta.opt("runtime") else null)
            ?.let { out.putString("runtime", it) }
        out.putString("source", source)
        out.putBoolean("complete", true)
        return out
    }

    private fun heroFromHit(hit: SearchHit): WritableMap = Arguments.createMap().apply {
        putString("imdbId", hit.imdbId)
        putString("name", hit.name)
        hit.background?.let { putString("background", it) }
        hit.description?.let { putString("description", it) }
        hit.rating?.let { putString("rating", it) }
        (hit.releaseInfo ?: hit.year)?.let { putString("year", it) }
        if (hit.genres.isNotEmpty()) {
            putArray("genres", Arguments.createArray().apply { hit.genres.forEach { pushString(it) } })
        }
        putString("source", "title")
        putBoolean("complete", false)
        putString("type", hit.type)
    }

    private fun metaJsonToWritableMap(meta: JSONObject): WritableMap {
        val out = Arguments.createMap()
        out.putString("id", meta.optString("id", ""))
        meta.optString("imdb_id", "").takeIf { it.isNotBlank() }?.let { out.putString("imdb_id", it) }
        if (meta.has("moviedb_id") && !meta.isNull("moviedb_id")) {
            out.putString("moviedb_id", meta.opt("moviedb_id")?.toString())
        }
        out.putString("name", meta.optString("name", ""))
        if (meta.has("releaseInfo") && !meta.isNull("releaseInfo")) {
            out.putString("releaseInfo", meta.opt("releaseInfo")?.toString())
        }
        if (meta.has("year") && !meta.isNull("year")) {
            out.putString("year", meta.opt("year")?.toString())
        }
        if (meta.has("runtime") && !meta.isNull("runtime")) {
            out.putString("runtime", meta.opt("runtime")?.toString())
        }
        meta.optString("logo", "").takeIf { it.isNotBlank() }?.let { out.putString("logo", it) }
        meta.optString("background", "").takeIf { it.isNotBlank() }?.let { out.putString("background", it) }
        meta.optString("description", "").takeIf { it.isNotBlank() }?.let { out.putString("description", it) }
        if (meta.has("imdbRating") && !meta.isNull("imdbRating")) {
            out.putString("imdbRating", meta.opt("imdbRating")?.toString())
        }
        if (meta.has("rating") && !meta.isNull("rating")) {
            out.putString("rating", meta.opt("rating")?.toString())
        }
        meta.optJSONArray("genres")?.let { arr ->
            out.putArray("genres", Arguments.createArray().apply {
                for (i in 0 until arr.length()) {
                    arr.optString(i, "").takeIf { it.isNotBlank() }?.let { pushString(it) }
                }
            })
        }
        meta.optJSONArray("cast")?.let { arr ->
            out.putArray("cast", Arguments.createArray().apply {
                for (i in 0 until arr.length()) {
                    arr.optString(i, "").takeIf { it.isNotBlank() }?.let { pushString(it) }
                }
            })
        }
        meta.optJSONArray("videos")?.let { arr ->
            val videos = Arguments.createArray()
            for (i in 0 until arr.length()) {
                val v = arr.optJSONObject(i) ?: continue
                val vm = Arguments.createMap()
                v.optString("id", "").takeIf { it.isNotBlank() }?.let { vm.putString("id", it) }
                if (v.has("season") && !v.isNull("season")) vm.putInt("season", v.optInt("season"))
                if (v.has("episode") && !v.isNull("episode")) vm.putInt("episode", v.optInt("episode"))
                if (v.has("number") && !v.isNull("number")) vm.putInt("number", v.optInt("number"))
                v.optString("name", "").takeIf { it.isNotBlank() }?.let { vm.putString("name", it) }
                v.optString("title", "").takeIf { it.isNotBlank() }?.let { vm.putString("title", it) }
                v.optString("overview", "").takeIf { it.isNotBlank() }?.let { vm.putString("overview", it) }
                v.optString("thumbnail", "").takeIf { it.isNotBlank() }?.let { vm.putString("thumbnail", it) }
                v.optString("released", "").takeIf { it.isNotBlank() }?.let { vm.putString("released", it) }
                videos.pushMap(vm)
            }
            out.putArray("videos", videos)
        }
        return out
    }

    companion object {
        private const val CINEMETA_BASE = "https://v3-cinemeta.strem.io"
        private const val META_CACHE_LIMIT = 60
        private const val SEARCH_CACHE_LIMIT = 200
        private const val TMDB_CHECK_LIMIT = 5
        private const val PREWARM_META_LIMIT = 3

        private val IMDB_ID_REGEX = Regex("^tt\\d+$", RegexOption.IGNORE_CASE)
        private val YEAR_IN_TEXT = Regex("(19|20)\\d{2}")
        private val DIGITS_ONLY = Regex("^\\d+$")
    }
}

class CinemetaPackage : ReactPackage {
    override fun createNativeModules(reactContext: ReactApplicationContext): List<NativeModule> =
        listOf(CinemetaModule(reactContext))

    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> =
        emptyList()
}
