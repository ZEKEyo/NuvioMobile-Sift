package com.nuvio.app.features.search

import com.nuvio.app.features.addons.httpGetText
import com.nuvio.app.features.catalog.CatalogTarget
import com.nuvio.app.features.home.HomeCatalogSection
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.home.PosterShape
import com.nuvio.app.features.sift.SiftPreferencesRepository
import com.nuvio.app.features.tmdb.TmdbSettingsRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.abs

/**
 * Nuvio Sift Phase 4: Unified Smart Search + Advanced Discover engine.
 *
 * - Parses natural-language queries ("anime", "foreign", "90s sci-fi", "korean thriller",
 *   "shorter top rated comedy", actor/director names) into structured discovery filters.
 * - Combines Movies + Series from all addon catalogs + TMDB smart results into a single
 *   relevance-ranked "Best Match" top row (exact > prefix > token > fuzzy + popularity).
 * - Resolves actors/directors via TMDB `/search/person` + `combined_credits` and category/mood
 *   queries via TMDB `/discover/{movie|tv}` at zero extra hosting cost.
 * - Persists user "Saved Discoveries" presets locally.
 */
object SiftSmartSearch {

    private const val TMDB_BASE = "https://api.themoviedb.org/3"
    private const val TMDB_POSTER_BASE = "https://image.tmdb.org/t/p/w500"
    private const val TMDB_BACKDROP_BASE = "https://image.tmdb.org/t/p/w780"
    private const val SAVED_DISCOVERIES_KEY = "sift_saved_discoveries_v1"

    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    data class AdvancedDiscoverFilter(
        val label: String = "",
        val naturalPrompt: String = "",
        val mediaType: String = "all", // "all", "movie", "series"
        val genreKey: String? = null,  // canonical genre key e.g. "action", "sci-fi"
        val language: String? = null,  // null = any, "foreign" = non-en, or ISO-639-1 ("ja", "ko", "es", "fr", "en", ...)
        val decade: String? = null,    // null = any, "2020s", "2010s", "2000s", "1990s", "1980s", "classic"
        val minYear: Int? = null,
        val maxYear: Int? = null,
        val minRating: Double? = null,
        val maxRuntimeMin: Int? = null,
        val minRuntimeMin: Int? = null,
        val hideWatched: Boolean = false,
        val animeOnly: Boolean = false,
        val sortBy: String = "popularity.desc",
    ) {
        fun isActive(): Boolean =
            naturalPrompt.isNotBlank() ||
                mediaType != "all" ||
                !genreKey.isNullOrBlank() ||
                !language.isNullOrBlank() ||
                !decade.isNullOrBlank() ||
                minYear != null ||
                maxYear != null ||
                minRating != null ||
                maxRuntimeMin != null ||
                minRuntimeMin != null ||
                hideWatched ||
                animeOnly

        fun defaultDisplayLabel(): String {
            if (label.isNotBlank()) return label
            val parts = buildList {
                if (naturalPrompt.isNotBlank()) add(naturalPrompt.trim().take(24))
                if (animeOnly) add("Anime")
                language?.let { lang ->
                    add(LANGUAGE_LABELS[lang] ?: lang.uppercase())
                }
                decade?.let { add(it) }
                genreKey?.let { g -> add(GENRE_LABELS[g] ?: g.replaceFirstChar { it.uppercase() }) }
                if (mediaType == "movie") add("Movies")
                else if (mediaType == "series") add("Series")
                minRating?.let { add("${it}+") }
                maxRuntimeMin?.let { add("≤${it}m") }
            }
            return parts.joinToString(" · ").ifBlank { "Custom Discovery" }
        }
    }

    data class SmartQueryIntent(
        val rawQuery: String,
        val residualTitleTerms: String,
        val filter: AdvancedDiscoverFilter,
        val isStructuredDiscovery: Boolean,
        val detectedChips: List<String>,
    )

    val GENRE_LABELS: Map<String, String> = linkedMapOf(
        "action" to "Action",
        "adventure" to "Adventure",
        "animation" to "Animation",
        "comedy" to "Comedy",
        "crime" to "Crime",
        "documentary" to "Documentary",
        "drama" to "Drama",
        "family" to "Family",
        "fantasy" to "Fantasy",
        "history" to "History",
        "horror" to "Horror",
        "music" to "Music",
        "mystery" to "Mystery",
        "romance" to "Romance",
        "sci-fi" to "Sci-Fi",
        "thriller" to "Thriller",
        "war" to "War",
        "western" to "Western",
    )

    val LANGUAGE_LABELS: Map<String, String> = linkedMapOf(
        "foreign" to "Foreign",
        "en" to "English",
        "ja" to "Japanese",
        "ko" to "Korean",
        "es" to "Spanish",
        "fr" to "French",
        "hi" to "Hindi",
        "de" to "German",
        "it" to "Italian",
        "zh" to "Chinese",
    )

    private val MOVIE_GENRE_IDS = mapOf(
        "action" to 28, "adventure" to 12, "animation" to 16, "comedy" to 35,
        "crime" to 80, "documentary" to 99, "drama" to 18, "family" to 10751,
        "fantasy" to 14, "history" to 36, "horror" to 27, "music" to 10402,
        "mystery" to 9648, "romance" to 10749, "sci-fi" to 878, "thriller" to 53,
        "war" to 10752, "western" to 37,
    )

    private val TV_GENRE_IDS = mapOf(
        "action" to 10759, "adventure" to 10759, "animation" to 16, "comedy" to 35,
        "crime" to 80, "documentary" to 99, "drama" to 18, "family" to 10751,
        "fantasy" to 10765, "history" to 10768, "horror" to 9648, "music" to 10402,
        "mystery" to 9648, "romance" to 18, "sci-fi" to 10765, "thriller" to 80,
        "war" to 10768, "western" to 37,
    )

    private val GENRE_SYNONYMS: List<Pair<Regex, String>> = listOf(
        Regex("\\b(sci[- ]?fi|science fiction|cyberpunk|space)\\b") to "sci-fi",
        Regex("\\b(rom[- ]?com|romance|romantic|love story)\\b") to "romance",
        Regex("\\b(action|martial arts|superhero|heist)\\b") to "action",
        Regex("\\b(comedy|comedies|funny|hilarious|sitcom)\\b") to "comedy",
        Regex("\\b(horror|scary|slasher|zombie|ghost)\\b") to "horror",
        Regex("\\b(thriller|thrillers|suspense|mind[- ]?bending|psychological)\\b") to "thriller",
        Regex("\\b(mystery|detective|whodunit)\\b") to "mystery",
        Regex("\\b(crime|gangster|mafia|noir)\\b") to "crime",
        Regex("\\b(drama|dramas|emotional|tearjerker)\\b") to "drama",
        Regex("\\b(fantasy|magic|dragons|medieval)\\b") to "fantasy",
        Regex("\\b(documentary|documentaries|docuseries|docu)\\b") to "documentary",
        Regex("\\b(animation|animated|cartoon)\\b") to "animation",
        Regex("\\b(family|kids|feel[- ]?good|wholesome)\\b") to "family",
        Regex("\\b(adventure|quest|survival)\\b") to "adventure",
        Regex("\\b(war|military|ww2)\\b") to "war",
        Regex("\\b(western|cowboy)\\b") to "western",
        Regex("\\b(history|historical|period)\\b") to "history",
        Regex("\\b(music|musical)\\b") to "music",
    )

    private val LANGUAGE_SYNONYMS: List<Pair<Regex, String>> = listOf(
        Regex("\\b(foreign|international|subtitled|non[- ]?english|world cinema)\\b") to "foreign",
        Regex("\\b(korean|k[- ]?drama|kdrama)\\b") to "ko",
        Regex("\\b(japanese|j[- ]?drama|jdrama)\\b") to "ja",
        Regex("\\b(spanish|latin|mexican)\\b") to "es",
        Regex("\\b(french)\\b") to "fr",
        Regex("\\b(indian|bollywood|hindi)\\b") to "hi",
        Regex("\\b(german)\\b") to "de",
        Regex("\\b(italian)\\b") to "it",
        Regex("\\b(chinese|cantonese|mandarin|hong kong)\\b") to "zh",
        Regex("\\b(english)\\b") to "en",
    )

    /**
     * Parses a user query (either in Search bar or "In your own words") into structured intent.
     */
    fun parseSmartQuery(rawQuery: String): SmartQueryIntent {
        val trimmed = rawQuery.trim()
        var working = trimmed.lowercase()
        val chips = mutableListOf<String>()

        var mediaType = "all"
        var animeOnly = false
        var genreKey: String? = null
        var language: String? = null
        var decade: String? = null
        var minYear: Int? = null
        var maxYear: Int? = null
        var minRating: Double? = null
        var maxRuntimeMin: Int? = null
        var minRuntimeMin: Int? = null
        var sortBy = "popularity.desc"

        // 1. Anime special case
        if (Regex("\\banime\\b").containsMatchIn(working)) {
            animeOnly = true
            genreKey = "animation"
            language = "ja"
            chips += "Anime"
            working = working.replace(Regex("\\banime\\b"), " ")
        }

        // 2. Media type hints
        when {
            Regex("\\b(movies?|films?|flicks?)\\b").containsMatchIn(working) -> {
                mediaType = "movie"
                chips += "Movies"
                working = working.replace(Regex("\\b(movies?|films?|flicks?)\\b"), " ")
            }
            Regex("\\b(tv shows?|shows?|series|sitcoms?|miniseries)\\b").containsMatchIn(working) -> {
                mediaType = "series"
                chips += "Series"
                working = working.replace(Regex("\\b(tv shows?|shows?|series|sitcoms?|miniseries)\\b"), " ")
            }
        }

        // 3. Language / Foreign
        if (language == null) {
            for ((regex, code) in LANGUAGE_SYNONYMS) {
                if (regex.containsMatchIn(working)) {
                    language = code
                    chips += (LANGUAGE_LABELS[code] ?: code.uppercase())
                    working = working.replace(regex, " ")
                    break
                }
            }
        }

        // 4. Genre / mood
        if (genreKey == null) {
            for ((regex, key) in GENRE_SYNONYMS) {
                if (regex.containsMatchIn(working)) {
                    genreKey = key
                    chips += (GENRE_LABELS[key] ?: key)
                    working = working.replace(regex, " ")
                    break
                }
            }
        }

        // 5. Decades / Recency / Explicit Year
        val decadeMatch = Regex("\\b(19)?(70|80|90)s\\b|\\b(2000|2010|2020)s\\b").find(working)
        if (decadeMatch != null) {
            val token = decadeMatch.value
            val startYear = when {
                token.endsWith("70s") -> 1970
                token.endsWith("80s") -> 1980
                token.endsWith("90s") -> 1990
                token == "2000s" -> 2000
                token == "2010s" -> 2010
                else -> 2020
            }
            decade = "${startYear}s"
            minYear = startYear
            maxYear = startYear + 9
            chips += decade
            working = working.replace(decadeMatch.value, " ")
        } else if (Regex("\\b(newer|recent|latest|new)\\b").containsMatchIn(working)) {
            minYear = 2022
            decade = "2020s"
            chips += "Newer"
            working = working.replace(Regex("\\b(newer|recent|latest|new)\\b"), " ")
        } else if (Regex("\\b(classic|old|vintage|retro)\\b").containsMatchIn(working)) {
            maxYear = 1999
            decade = "classic"
            chips += "Classic"
            working = working.replace(Regex("\\b(classic|old|vintage|retro)\\b"), " ")
        } else {
            val yearMatch = Regex("\\b(19[5-9]\\d|20[0-2]\\d)\\b").find(working)
            if (yearMatch != null) {
                val yr = yearMatch.value.toIntOrNull()
                if (yr != null) {
                    minYear = yr
                    maxYear = yr
                    chips += "$yr"
                    working = working.replace(yearMatch.value, " ")
                }
            }
        }

        // 6. Rating / Runtime modifiers
        if (Regex("\\b(top rated|best|highest rated|acclaimed|great|masterpiece)\\b").containsMatchIn(working)) {
            minRating = 7.5
            sortBy = "vote_average.desc"
            chips += "Top Rated"
            working = working.replace(Regex("\\b(top rated|best|highest rated|acclaimed|great|masterpiece)\\b"), " ")
        }
        if (Regex("\\b(short|shorter|quick|under 2 hours)\\b").containsMatchIn(working)) {
            maxRuntimeMin = 100
            chips += "Shorter"
            working = working.replace(Regex("\\b(short|shorter|quick|under 2 hours)\\b"), " ")
        } else if (Regex("\\b(long|epic)\\b").containsMatchIn(working)) {
            minRuntimeMin = 140
            chips += "Long"
            working = working.replace(Regex("\\b(long|epic)\\b"), " ")
        }

        // Strip filler glue words to check if anything title-like remains
        val residual = working
            .replace(Regex("\\b(a|an|the|about|with|for|me|find|show|good|really|very|some|like|from|in|of|to|watch)\\b"), " ")
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        val filter = AdvancedDiscoverFilter(
            naturalPrompt = trimmed,
            mediaType = mediaType,
            genreKey = genreKey,
            language = language,
            decade = decade,
            minYear = minYear,
            maxYear = maxYear,
            minRating = minRating,
            maxRuntimeMin = maxRuntimeMin,
            minRuntimeMin = minRuntimeMin,
            animeOnly = animeOnly,
            sortBy = sortBy,
        )

        val isStructured = chips.isNotEmpty() && residual.length <= 2
        return SmartQueryIntent(
            rawQuery = trimmed,
            residualTitleTerms = residual,
            filter = filter,
            isStructuredDiscovery = isStructured,
            detectedChips = chips.distinct(),
        )
    }

    /**
     * Builds a unified "Best Match" top row combining Movies + Series from all addon sections
     * and optional smart-fetched results, ranked by query match quality + popularity/rating.
     */
    fun buildUnifiedBestMatchSection(
        query: String,
        sections: List<HomeCatalogSection>,
        extraSmartItems: List<MetaPreview> = emptyList(),
        maxItems: Int = 24,
    ): HomeCatalogSection? {
        val normalizedQuery = normalizeText(query)
        if (normalizedQuery.isBlank()) return null

        val seenKeys = hashSetOf<String>()
        val candidates = mutableListOf<Pair<MetaPreview, Double>>()

        fun consider(item: MetaPreview, boost: Double) {
            if (item.name.isBlank()) return
            val dedupKey = "${canonicalType(item.type)}:${item.id.lowercase()}"
            val titleKey = "${canonicalType(item.type)}:${normalizeText(item.name)}:${extractYear(item) ?: 0}"
            if (!seenKeys.add(dedupKey) || !seenKeys.add(titleKey)) return
            val score = scoreMatch(item, normalizedQuery) + boost
            candidates += item to score
        }

        extraSmartItems.forEachIndexed { idx, item ->
            // Mild rank preservation for TMDB discover/person results
            consider(item, boost = 18.0 - (idx * 0.4).coerceAtMost(12.0))
        }
        sections.forEach { section ->
            section.items.forEachIndexed { idx, item ->
                consider(item, boost = (6.0 - idx * 0.25).coerceAtLeast(0.0))
            }
        }

        if (candidates.isEmpty()) return null

        val ranked = candidates
            .sortedByDescending { it.second }
            .take(maxItems)
            .map { it.first }

        val intent = parseSmartQuery(query)
        val subtitle = if (intent.detectedChips.isNotEmpty()) {
            "Movies & Series · ${intent.detectedChips.joinToString(" · ")}"
        } else {
            "Movies & Series ranked by relevance"
        }

        return HomeCatalogSection(
            key = "sift_best_match:${normalizedQuery}",
            title = "Best Match",
            subtitle = subtitle,
            addonName = "Sift Smart Search",
            target = sections.firstOrNull()?.target ?: CatalogTarget.Addon(
                manifestUrl = "sift://smart-search",
                contentType = "movie",
                catalogId = "sift_best_match",
            ),
            items = ranked,
            availableItemCount = ranked.size,
            hasMore = false,
        )
    }

    internal fun scoreMatch(item: MetaPreview, normalizedQuery: String): Double {
        val title = normalizeText(item.name)
        val queryTokens = normalizedQuery.split(' ').filter { it.length >= 2 }
        val titleTokens = title.split(' ').filter { it.isNotBlank() }

        var score = 0.0
        when {
            title == normalizedQuery -> score += 120.0
            title.startsWith("$normalizedQuery ") || title.startsWith("$normalizedQuery:") -> score += 92.0
            title.startsWith(normalizedQuery) -> score += 84.0
            title.contains(" $normalizedQuery ") || title.endsWith(" $normalizedQuery") -> score += 70.0
            title.contains(normalizedQuery) -> score += 55.0
            queryTokens.isNotEmpty() -> {
                val matched = queryTokens.count { qt ->
                    titleTokens.any { tt -> tt == qt || tt.startsWith(qt) }
                }
                val ratio = matched.toDouble() / queryTokens.size.toDouble()
                score += ratio * 52.0
            }
        }

        // Prefer shorter clean titles when prefix matches tie ("Naruto" over "Naruto Shippuden Movie 7...")
        if (score >= 55.0) {
            val lenDiff = abs(title.length - normalizedQuery.length).coerceAtMost(40)
            score -= lenDiff * 0.25
        }

        // Rating & popularity tie-breakers
        val rating = item.imdbRating?.toDoubleOrNull() ?: 0.0
        score += (rating.coerceIn(0.0, 10.0) * 1.4)
        val pop = item.popularity ?: 0.0
        score += (pop.coerceAtMost(500.0) / 50.0)
        val votes = item.voteCount ?: 0
        if (votes >= 500) score += 6.0 else if (votes >= 100) score += 3.0
        if (!item.poster.isNullOrBlank()) score += 4.0

        return score
    }

    /**
     * Fetches TMDB smart search enrichment for a query:
     * - If structured category/natural-language query (e.g. "anime", "90s sci-fi", "foreign thriller"),
     *   runs TMDB `/discover/movie` + `/discover/tv`.
     * - Otherwise also checks TMDB `/search/person` for actor/director filmography when the query
     *   looks like a person's name (2-3 capitalized/alpha words, or strong TMDB person match).
     */
    suspend fun fetchSmartSections(query: String): List<HomeCatalogSection> {
        val apiKey = runCatching { TmdbSettingsRepository.effectiveApiKey() }.getOrNull().orEmpty()
        if (apiKey.isBlank()) return emptyList()

        val intent = parseSmartQuery(query)
        val out = mutableListOf<HomeCatalogSection>()

        if (intent.isStructuredDiscovery || intent.detectedChips.size >= 2) {
            val items = discoverWithFilter(intent.filter, apiKey = apiKey, limit = 24)
            if (items.isNotEmpty()) {
                out += HomeCatalogSection(
                    key = "sift_smart_discover:${intent.rawQuery.lowercase()}",
                    title = "Smart Matches",
                    subtitle = intent.detectedChips.joinToString(" · ").ifBlank { intent.rawQuery },
                    addonName = "TMDB Smart Discover",
                    target = CatalogTarget.Addon(
                        manifestUrl = "sift://smart-discover",
                        contentType = if (intent.filter.mediaType == "series") "series" else "movie",
                        catalogId = "sift_smart_discover",
                    ),
                    items = items,
                )
            }
        }

        // Check for actor / director filmography
        val words = intent.rawQuery.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (!intent.isStructuredDiscovery && words.size in 1..4 && intent.rawQuery.length >= 3) {
            val personResult = searchPersonFilmography(intent.rawQuery, apiKey)
            if (personResult != null && personResult.second.isNotEmpty()) {
                out += HomeCatalogSection(
                    key = "sift_person:${personResult.first.lowercase()}",
                    title = "${personResult.first} — Credits",
                    subtitle = "Actor / Director filmography",
                    addonName = "TMDB Credits",
                    target = CatalogTarget.Addon(
                        manifestUrl = "sift://person",
                        contentType = "movie",
                        catalogId = "sift_person",
                    ),
                    items = personResult.second,
                )
            }
        }

        return out
    }

    /**
     * Executes an [AdvancedDiscoverFilter] against TMDB `/discover/movie` and/or `/discover/tv`.
     * Merges any natural-language prompt parsed from [AdvancedDiscoverFilter.naturalPrompt].
     */
    suspend fun discoverWithFilter(
        rawFilter: AdvancedDiscoverFilter,
        watchedKeys: Set<String> = emptySet(),
        fullyWatchedSeriesKeys: Set<String> = emptySet(),
        apiKey: String = runCatching { TmdbSettingsRepository.effectiveApiKey() }.getOrNull().orEmpty(),
        limit: Int = 30,
    ): List<MetaPreview> = coroutineScope {
        if (apiKey.isBlank()) return@coroutineScope emptyList()

        val filter = mergeNaturalPrompt(rawFilter)
        val wantMovies = filter.mediaType == "all" || filter.mediaType == "movie"
        val wantSeries = filter.mediaType == "all" || filter.mediaType == "series"

        val movieDeferred = if (wantMovies) {
            async { fetchTmdbDiscover(isSeries = false, filter = filter, apiKey = apiKey) }
        } else null
        val tvDeferred = if (wantSeries) {
            async { fetchTmdbDiscover(isSeries = true, filter = filter, apiKey = apiKey) }
        } else null

        val movies = movieDeferred?.await().orEmpty()
        val series = tvDeferred?.await().orEmpty()

        val merged = (movies + series)
            .distinctBy { "${it.type}:${it.id}" }
            .filter { item ->
                if (!filter.hideWatched) true
                else {
                    val key = "${item.type}:${item.id}"
                    key !in watchedKeys && key !in fullyWatchedSeriesKeys
                }
            }
            .sortedByDescending { item ->
                if (filter.sortBy == "vote_average.desc") {
                    (item.imdbRating?.toDoubleOrNull() ?: 0.0) * 100.0 + (item.popularity ?: 0.0) * 0.1
                } else {
                    item.popularity ?: 0.0
                }
            }
            .take(limit)

        merged
    }

    /**
     * Local filter fallback that filters already-loaded addon discover items by [AdvancedDiscoverFilter]
     * (used when TMDB is unavailable or alongside addon catalogs).
     */
    fun filterItemsLocally(
        items: List<MetaPreview>,
        rawFilter: AdvancedDiscoverFilter,
        watchedKeys: Set<String> = emptySet(),
        fullyWatchedSeriesKeys: Set<String> = emptySet(),
    ): List<MetaPreview> {
        val filter = mergeNaturalPrompt(rawFilter)
        return items.filter { item ->
            if (filter.mediaType != "all" && canonicalType(item.type) != filter.mediaType) return@filter false
            if (filter.hideWatched) {
                val key = "${item.type}:${item.id}"
                if (key in watchedKeys || key in fullyWatchedSeriesKeys) return@filter false
            }
            filter.genreKey?.let { gk ->
                val wanted = GENRE_LABELS[gk] ?: gk
                if (item.genres.isNotEmpty() && item.genres.none { it.contains(wanted, ignoreCase = true) }) {
                    return@filter false
                }
            }
            val yr = extractYear(item)
            if (filter.minYear != null && yr != null && yr < filter.minYear) return@filter false
            if (filter.maxYear != null && yr != null && yr > filter.maxYear) return@filter false
            val rating = item.imdbRating?.toDoubleOrNull()
            if (filter.minRating != null && rating != null && rating < filter.minRating) return@filter false
            if (filter.language == "foreign") {
                val lang = item.language?.lowercase()
                if (lang == "en" || lang == "english") return@filter false
            } else if (!filter.language.isNullOrBlank()) {
                val lang = item.language?.lowercase()
                if (lang != null && !lang.startsWith(filter.language.lowercase())) return@filter false
            }
            true
        }
    }

    internal fun mergeNaturalPrompt(raw: AdvancedDiscoverFilter): AdvancedDiscoverFilter {
        if (raw.naturalPrompt.isBlank()) return raw
        val parsed = parseSmartQuery(raw.naturalPrompt).filter
        return raw.copy(
            mediaType = if (raw.mediaType != "all") raw.mediaType else parsed.mediaType,
            genreKey = raw.genreKey ?: parsed.genreKey,
            language = raw.language ?: parsed.language,
            decade = raw.decade ?: parsed.decade,
            minYear = raw.minYear ?: parsed.minYear,
            maxYear = raw.maxYear ?: parsed.maxYear,
            minRating = raw.minRating ?: parsed.minRating,
            maxRuntimeMin = raw.maxRuntimeMin ?: parsed.maxRuntimeMin,
            minRuntimeMin = raw.minRuntimeMin ?: parsed.minRuntimeMin,
            animeOnly = raw.animeOnly || parsed.animeOnly,
            sortBy = if (raw.sortBy != "popularity.desc") raw.sortBy else parsed.sortBy,
        )
    }

    private suspend fun fetchTmdbDiscover(
        isSeries: Boolean,
        filter: AdvancedDiscoverFilter,
        apiKey: String,
    ): List<MetaPreview> {
        val path = if (isSeries) "discover/tv" else "discover/movie"
        val params = linkedMapOf(
            "api_key" to apiKey,
            "include_adult" to "false",
            "sort_by" to filter.sortBy,
            "page" to "1",
        )
        val genreIds = mutableListOf<Int>()
        if (filter.animeOnly) genreIds += 16
        filter.genreKey?.let { key ->
            val id = if (isSeries) TV_GENRE_IDS[key] else MOVIE_GENRE_IDS[key]
            if (id != null && id !in genreIds) genreIds += id
        }
        if (genreIds.isNotEmpty()) {
            params["with_genres"] = genreIds.joinToString(",")
        }
        when (val lang = filter.language) {
            null, "" -> Unit
            "foreign" -> {
                // Exclude English-original titles by requesting top international languages
                params["without_original_language"] = "en"
            }
            else -> params["with_original_language"] = lang
        }
        val (minY, maxY) = resolveYearBounds(filter)
        if (minY != null) {
            val key = if (isSeries) "first_air_date.gte" else "primary_release_date.gte"
            params[key] = "$minY-01-01"
        }
        if (maxY != null) {
            val key = if (isSeries) "first_air_date.lte" else "primary_release_date.lte"
            params[key] = "$maxY-12-31"
        }
        filter.minRating?.let {
            params["vote_average.gte"] = it.toString()
            params["vote_count.gte"] = "120"
        }
        filter.maxRuntimeMin?.let { params["with_runtime.lte"] = it.toString() }
        filter.minRuntimeMin?.let { params["with_runtime.gte"] = it.toString() }

        val url = buildUrl("$TMDB_BASE/$path", params)
        val body = runCatching { httpGetText(url) }.getOrNull() ?: return emptyList()
        val parsed = runCatching { json.decodeFromString<TmdbDiscoverResponse>(body) }.getOrNull()
            ?: return emptyList()

        return parsed.results.mapNotNull { item ->
            if (filter.language == "foreign" && item.originalLanguage.equals("en", ignoreCase = true)) {
                return@mapNotNull null
            }
            item.toMetaPreview(isSeries = isSeries)
        }
    }

    private suspend fun searchPersonFilmography(
        query: String,
        apiKey: String,
    ): Pair<String, List<MetaPreview>>? {
        val searchUrl = buildUrl(
            "$TMDB_BASE/search/person",
            mapOf("api_key" to apiKey, "query" to query, "include_adult" to "false"),
        )
        val searchBody = runCatching { httpGetText(searchUrl) }.getOrNull() ?: return null
        val searchResp = runCatching { json.decodeFromString<TmdbPersonSearchResponse>(searchBody) }.getOrNull()
            ?: return null

        val normQuery = normalizeText(query)
        val person = searchResp.results.firstOrNull { candidate ->
            val normName = normalizeText(candidate.name)
            normName == normQuery || normName.contains(normQuery) || normQuery.contains(normName)
        } ?: return null

        // Fetch combined_credits for fuller filmography (falls back to known_for)
        val creditsUrl = buildUrl(
            "$TMDB_BASE/person/${person.id}/combined_credits",
            mapOf("api_key" to apiKey),
        )
        val creditsBody = runCatching { httpGetText(creditsUrl) }.getOrNull()
        val creditsResp = creditsBody?.let {
            runCatching { json.decodeFromString<TmdbPersonCreditsResponse>(it) }.getOrNull()
        }

        val rawItems = if (creditsResp != null) {
            (creditsResp.cast + creditsResp.crew.filter {
                it.job.equals("Director", ignoreCase = true) ||
                    it.job.equals("Creator", ignoreCase = true) ||
                    it.job.equals("Writer", ignoreCase = true)
            })
        } else {
            person.knownFor
        }

        val items = rawItems
            .filter { it.mediaType == "movie" || it.mediaType == "tv" }
            .distinctBy { "${it.mediaType}:${it.id}" }
            .sortedByDescending { (it.popularity ?: 0.0) + ((it.voteCount ?: 0) * 0.01) }
            .take(20)
            .mapNotNull { it.toMetaPreview(isSeries = it.mediaType == "tv") }

        return person.name to items
    }

    private fun resolveYearBounds(filter: AdvancedDiscoverFilter): Pair<Int?, Int?> {
        if (filter.minYear != null || filter.maxYear != null) return filter.minYear to filter.maxYear
        return when (filter.decade) {
            "2020s" -> 2020 to 2029
            "2010s" -> 2010 to 2019
            "2000s" -> 2000 to 2009
            "1990s" -> 1990 to 1999
            "1980s" -> 1980 to 1989
            "classic" -> null to 1999
            else -> null to null
        }
    }

    // ---- Saved Discoveries persistence ----

    fun loadSavedDiscoveries(): List<AdvancedDiscoverFilter> {
        val raw = SiftPreferencesRepository.readString(SAVED_DISCOVERIES_KEY).orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<AdvancedDiscoverFilter>>(raw) }
            .getOrDefault(emptyList())
    }

    fun saveDiscovery(filter: AdvancedDiscoverFilter): List<AdvancedDiscoverFilter> {
        val labeled = if (filter.label.isBlank()) filter.copy(label = filter.defaultDisplayLabel()) else filter
        val updated = (listOf(labeled) + loadSavedDiscoveries().filterNot { it.label == labeled.label }).take(12)
        runCatching { SiftPreferencesRepository.writeString(SAVED_DISCOVERIES_KEY, json.encodeToString(updated)) }
        return updated
    }

    fun removeSavedDiscovery(label: String): List<AdvancedDiscoverFilter> {
        val updated = loadSavedDiscoveries().filterNot { it.label == label }
        runCatching { SiftPreferencesRepository.writeString(SAVED_DISCOVERIES_KEY, json.encodeToString(updated)) }
        return updated
    }

    private fun canonicalType(type: String): String =
        if (type.equals("tv", ignoreCase = true) || type.equals("series", ignoreCase = true)) "series" else "movie"

    private fun normalizeText(text: String): String =
        text.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun extractYear(item: MetaPreview): Int? {
        val src = item.rawReleaseDate ?: item.releaseInfo ?: return null
        return Regex("(19\\d{2}|20\\d{2})").find(src)?.value?.toIntOrNull()
    }

    private fun buildUrl(base: String, params: Map<String, String>): String {
        val query = params.entries.joinToString("&") { (k, v) ->
            "${encodeUrlParam(k)}=${encodeUrlParam(v)}"
        }
        return "$base?$query"
    }

    private fun encodeUrlParam(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when {
                ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.' || ch == '~' -> append(ch)
                ch == ' ' -> append("%20")
                else -> {
                    val bytes = ch.toString().encodeToByteArray()
                    for (b in bytes) {
                        append('%')
                        val hex = (b.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0')
                        append(hex)
                    }
                }
            }
        }
    }

    @Serializable
    private data class TmdbDiscoverResponse(
        val results: List<TmdbMediaItem> = emptyList(),
    )

    @Serializable
    private data class TmdbPersonSearchResponse(
        val results: List<TmdbPersonItem> = emptyList(),
    )

    @Serializable
    private data class TmdbPersonItem(
        val id: Int = 0,
        val name: String = "",
        @SerialName("known_for") val knownFor: List<TmdbMediaItem> = emptyList(),
    )

    @Serializable
    private data class TmdbPersonCreditsResponse(
        val cast: List<TmdbMediaItem> = emptyList(),
        val crew: List<TmdbMediaItem> = emptyList(),
    )

    @Serializable
    private data class TmdbMediaItem(
        val id: Int = 0,
        val title: String? = null,
        val name: String? = null,
        @SerialName("media_type") val mediaType: String? = null,
        val overview: String? = null,
        @SerialName("poster_path") val posterPath: String? = null,
        @SerialName("backdrop_path") val backdropPath: String? = null,
        @SerialName("release_date") val releaseDate: String? = null,
        @SerialName("first_air_date") val firstAirDate: String? = null,
        @SerialName("vote_average") val voteAverage: Double? = null,
        @SerialName("vote_count") val voteCount: Int? = null,
        val popularity: Double? = null,
        @SerialName("original_language") val originalLanguage: String? = null,
        val job: String? = null,
    ) {
        fun toMetaPreview(isSeries: Boolean): MetaPreview? {
            val displayName = (if (isSeries) name ?: title else title ?: name)?.trim().orEmpty()
            if (id <= 0 || displayName.isBlank()) return null
            val date = if (isSeries) firstAirDate else releaseDate
            val year = date?.take(4)?.takeIf { it.length == 4 }
            val ratingText = voteAverage?.takeIf { it > 0.0 }?.let {
                val rounded = ((it * 10.0).toInt() / 10.0)
                rounded.toString()
            }
            return MetaPreview(
                id = "tmdb:$id",
                type = if (isSeries) "series" else "movie",
                name = displayName,
                poster = posterPath?.let { "$TMDB_POSTER_BASE$it" },
                banner = backdropPath?.let { "$TMDB_BACKDROP_BASE$it" },
                posterShape = PosterShape.Poster,
                description = overview?.takeIf { it.isNotBlank() },
                releaseInfo = year,
                rawReleaseDate = date,
                popularity = popularity,
                voteCount = voteCount,
                imdbRating = ratingText,
                language = originalLanguage,
            )
        }
    }
}
