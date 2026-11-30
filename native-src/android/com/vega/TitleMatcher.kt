package com.vega

import java.util.Locale
import kotlin.math.abs

/**
 * Exact Kotlin port of `src/lib/utils/titleMatcher.ts` + title normalization
 * helpers from `cinemetaService.ts`, used natively by CinemetaModule so
 * background catalog/hero matching stays completely off the JS thread.
 */
object TitleMatcher {

    private val ARTICLE_PREFIX = Regex("^(the|a|an)\\s+", RegexOption.IGNORE_CASE)
    private val TRAILING_YEAR = Regex("\\(?\\b(19|20)\\d{2}\\b\\)?\\s*$")
    private val BRACKETED = Regex("\\[[^\\]]*\\]|\\([^)]*\\)|\\{[^}]*\\}")
    private val DANGLING_BRACKETS = Regex("[\\[\\](){}]")
    private val NON_WORD = Regex("[^\\w\\s]", RegexOption.IGNORE_CASE)
    private val WHITESPACE = Regex("\\s+")
    private val DOT_UNDERSCORE = Regex("[._]+")
    private val DELIMITER_SPLIT = Regex("[:\\-\u2013]")
    private val PAREN_YEAR = Regex("\\((19|20)\\d{2}\\)")
    private val LOOSE_YEAR = Regex("\\b(19|20)\\d{2}\\b(?!\\d)")
    private val NON_DIGIT = Regex("[^\\d]")
    private val NORM_PARENS_YEAR = Regex("\\(\\d{4}\\)")
    private val NORM_NON_ALNUM = Regex("[^a-z0-9]+")

    private val RELEASE_MARKER = Regex(
        "\\b(dual audio|multi audio|multi[- ]sub(bed)?|dubbed|subbed|hindi|tamil|telugu|kannada|malayalam|punjabi|english|4k|2160p|1080p|720p|480p|bluray|blu-ray|webrip|web[- ]?dl|hdrip|hdcam|camrip|dvdrip|hdtc|hdts|remastered|extended( edition)?|director'?s cut|theatrical cut|unrated|uncut|imax|hdr10?|dolby atmos|dts|x264|x265|hevc|10bit|proper|repack|netflix|prime video|amazon prime|jiohotstar|hotstar|disney\\+?|disney plus|hbo max|apple tv\\+?|paramount\\+?|peacock|zee5|sonyliv|voot|mx player|crunchyroll|added|s\\d{1,2}e\\d{1,3}|s\\d{1,2}(?!\\w)|season\\s*\\d*|complete\\s*series|all\\s*episodes?)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val SERIES_TITLE_MARKER = Regex(
        "\\b(s\\d{1,2}e\\d{1,3}|s\\d{1,2}(?!\\w)|season\\s*\\d*|complete\\s*series|all\\s*episodes?|episodes?\\s*\\d+)\\b",
        RegexOption.IGNORE_CASE,
    )

    private const val YEAR_TOLERANCE = 2

    private val SERIES_KINDS = setOf("series", "tv", "tvseries", "tv_series", "show", "tvshow", "tv_show")
    private val MOVIE_KINDS = setOf("movie", "film")

    fun truncateAtReleaseMarker(raw: String): String {
        val match = RELEASE_MARKER.find(raw) ?: return raw
        if (match.range.first == 0) return raw
        return raw.substring(0, match.range.first)
    }

    fun extractYearFromTitle(raw: String?): String? {
        val input = raw.orEmpty()
        val truncated = truncateAtReleaseMarker(input)
        PAREN_YEAR.find(truncated)?.let { return it.value.replace(NON_DIGIT, "") }
        LOOSE_YEAR.find(truncated)?.let { return it.value }

        PAREN_YEAR.find(input)?.let { return it.value.replace(NON_DIGIT, "") }
        LOOSE_YEAR.find(input)?.let { return it.value }
        return null
    }

    fun cleanTitle(raw: String?): String {
        val truncated = truncateAtReleaseMarker(raw.orEmpty()).lowercase(Locale.US)
        val withoutBrackets = truncated.replace(BRACKETED, " ")
        val withoutPunctuation = withoutBrackets
            .replace(NON_WORD, " ")
            .replace(WHITESPACE, " ")
            .trim()
        return withoutPunctuation
            .replace(TRAILING_YEAR, "")
            .replace(ARTICLE_PREFIX, "")
            .replace(WHITESPACE, " ")
            .trim()
    }

    fun toSearchQuery(raw: String?): String {
        val truncated = truncateAtReleaseMarker(raw.orEmpty())
        val cleaned = truncated
            .replace(BRACKETED, " ")
            .replace(DANGLING_BRACKETS, " ")
            .replace(DOT_UNDERSCORE, " ")
            .replace(WHITESPACE, " ")
            .trim()
        val withoutYear = cleaned.replace(TRAILING_YEAR, "").replace(WHITESPACE, " ").trim()
        return withoutYear.ifEmpty { cleaned }
    }

    private fun splitMainAndSubtitle(raw: String): Pair<String, String> {
        val parts = raw.split(DELIMITER_SPLIT)
        val main = cleanTitle(parts.getOrElse(0) { "" })
        val subtitle = if (parts.size > 1) cleanTitle(parts.drop(1).joinToString(" ")) else ""
        return main to subtitle
    }

    private fun yearsAreCompatible(targetYear: String?, candidateYear: String?): Boolean {
        if (targetYear.isNullOrBlank() || candidateYear.isNullOrBlank()) return true
        val tY = targetYear.toIntOrNull() ?: return true
        val cY = candidateYear.toIntOrNull() ?: return true
        return abs(tY - cY) <= YEAR_TOLERANCE
    }

    fun isSeriesTitle(raw: String?): Boolean = SERIES_TITLE_MARKER.containsMatchIn(raw.orEmpty())

    fun normalizeMediaKind(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val v = raw.trim().lowercase(Locale.US)
        return when {
            v in SERIES_KINDS -> "series"
            v in MOVIE_KINDS -> "movie"
            else -> null
        }
    }

    fun inferMediaKind(type: String? = null, title: String? = null): String? {
        normalizeMediaKind(type)?.let { return it }
        if (!title.isNullOrEmpty() && isSeriesTitle(title)) return "series"
        return null
    }

    fun mediaKindsConflict(
        targetType: String? = null,
        candidateType: String? = null,
        targetTitle: String? = null,
        candidateTitle: String? = null,
    ): Boolean {
        val targetKind = inferMediaKind(targetType, targetTitle) ?: return false
        val candidateKind = inferMediaKind(candidateType, candidateTitle) ?: return false
        return targetKind != candidateKind
    }

    fun isStrictMatch(
        targetTitle: String,
        candidateTitle: String,
        targetYear: String? = null,
        candidateYear: String? = null,
        targetType: String? = null,
        candidateType: String? = null,
    ): Boolean {
        if (targetTitle.isEmpty() || candidateTitle.isEmpty()) return false
        if (mediaKindsConflict(targetType, candidateType, targetTitle, candidateTitle)) return false

        val normTarget = cleanTitle(targetTitle)
        val normCandidate = cleanTitle(candidateTitle)

        val resolvedTargetYear = targetYear?.takeIf { it.isNotEmpty() } ?: extractYearFromTitle(targetTitle)
        val resolvedCandidateYear = candidateYear?.takeIf { it.isNotEmpty() } ?: extractYearFromTitle(candidateTitle)
        val bothYearsKnown = !resolvedTargetYear.isNullOrEmpty() && !resolvedCandidateYear.isNullOrEmpty()
        val yearsOk = yearsAreCompatible(resolvedTargetYear, resolvedCandidateYear)

        if (normTarget.isNotEmpty() && normTarget == normCandidate) {
            return bothYearsKnown && yearsOk
        }

        if (!yearsOk) return false

        val hasDelimiter = DELIMITER_SPLIT.containsMatchIn(targetTitle) || DELIMITER_SPLIT.containsMatchIn(candidateTitle)
        if (!hasDelimiter) return false

        val (targetMain, targetSub) = splitMainAndSubtitle(targetTitle)
        val (candidateMain, candidateSub) = splitMainAndSubtitle(candidateTitle)

        if (targetMain.isEmpty() || targetMain != candidateMain) return false
        if (targetSub.isEmpty() || candidateSub.isEmpty()) return false

        return candidateSub.contains(targetSub) || targetSub.contains(candidateSub)
    }

    fun isAmbiguousYearMatch(
        targetTitle: String,
        candidateTitle: String,
        targetYear: String? = null,
        candidateYear: String? = null,
        targetType: String? = null,
        candidateType: String? = null,
    ): Boolean {
        if (targetTitle.isEmpty() || candidateTitle.isEmpty()) return false
        if (mediaKindsConflict(targetType, candidateType, targetTitle, candidateTitle)) return false

        val normTarget = cleanTitle(targetTitle)
        val normCandidate = cleanTitle(candidateTitle)
        if (normTarget.isEmpty() || normTarget != normCandidate) return false

        val resolvedTargetYear = targetYear?.takeIf { it.isNotEmpty() } ?: extractYearFromTitle(targetTitle)
        val resolvedCandidateYear = candidateYear?.takeIf { it.isNotEmpty() } ?: extractYearFromTitle(candidateTitle)
        return resolvedTargetYear.isNullOrEmpty() || resolvedCandidateYear.isNullOrEmpty()
    }

    fun normalizeCinemetaTitle(t: String?): String =
        (t ?: "")
            .lowercase(Locale.US)
            .replace(NORM_PARENS_YEAR, "")
            .replace(NORM_NON_ALNUM, " ")
            .trim()

    fun titlesAgree(canonical: String?, providerTitle: String?): Boolean {
        if (canonical.isNullOrEmpty() || providerTitle.isNullOrEmpty()) return true
        return normalizeCinemetaTitle(canonical) == normalizeCinemetaTitle(providerTitle) ||
            cleanTitle(canonical) == cleanTitle(providerTitle)
    }
}
