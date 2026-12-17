package com.nuvio.app.features.sift

import com.nuvio.app.features.catalog.CatalogTarget
import com.nuvio.app.features.home.HomeCatalogSection
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.search.SiftSmartSearch
import com.nuvio.app.features.watchprogress.ContinueWatchingClickAction
import com.nuvio.app.features.watchprogress.ContinueWatchingPreferencesUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SiftPhase3And4Test {

    @Test
    fun continueWatchingDefaultsToDetails() {
        assertEquals(ContinueWatchingClickAction.DETAILS, ContinueWatchingPreferencesUiState().clickAction)
    }

    @Test
    fun parseSmartQueryDetectsNaturalLanguageFilters() {
        val anime = SiftSmartSearch.parseSmartQuery("top rated anime")
        assertTrue(anime.filter.animeOnly)
        assertEquals("ja", anime.filter.language)
        assertEquals("animation", anime.filter.genreKey)
        assertEquals(7.5, anime.filter.minRating)
        assertTrue(anime.isStructuredDiscovery)

        val korean = SiftSmartSearch.parseSmartQuery("90s korean thriller movie")
        assertEquals("movie", korean.filter.mediaType)
        assertEquals("ko", korean.filter.language)
        assertEquals("thriller", korean.filter.genreKey)
        assertEquals("1990s", korean.filter.decade)
        assertEquals(1990, korean.filter.minYear)
        assertEquals(1999, korean.filter.maxYear)
        assertTrue(korean.isStructuredDiscovery)

        val foreignShort = SiftSmartSearch.parseSmartQuery("shorter foreign comedy")
        assertEquals("foreign", foreignShort.filter.language)
        assertEquals("comedy", foreignShort.filter.genreKey)
        assertEquals(100, foreignShort.filter.maxRuntimeMin)
        assertTrue(foreignShort.isStructuredDiscovery)
    }

    @Test
    fun unifiedBestMatchCombinesMoviesAndSeriesRankedByRelevance() {
        val dummyTarget = CatalogTarget.Addon(manifestUrl = "https://a", contentType = "movie", catalogId = "top")
        val movieSection = HomeCatalogSection(
            key = "movies",
            title = "Movies",
            subtitle = "",
            addonName = "Cinemeta",
            target = dummyTarget,
            items = listOf(
                MetaPreview(id = "tt1", type = "movie", name = "Dune: Part Two", imdbRating = "8.5", popularity = 200.0),
                MetaPreview(id = "tt2", type = "movie", name = "Dune", imdbRating = "8.0", popularity = 180.0),
            ),
        )
        val seriesSection = HomeCatalogSection(
            key = "series",
            title = "Series",
            subtitle = "",
            addonName = "Cinemeta",
            target = dummyTarget,
            items = listOf(
                MetaPreview(id = "tt3", type = "series", name = "Dune: Prophecy", imdbRating = "7.4", popularity = 120.0),
                MetaPreview(id = "tt2", type = "movie", name = "Dune", imdbRating = "8.0", popularity = 180.0), // dup
            ),
        )

        val best = SiftSmartSearch.buildUnifiedBestMatchSection("dune", listOf(movieSection, seriesSection))
        assertNotNull(best)
        assertEquals("Best Match", best.title)
        assertEquals(3, best.items.size)
        assertEquals("Dune", best.items.first().name)
        assertTrue(best.items.any { it.type == "series" && it.name == "Dune: Prophecy" })
    }

    @Test
    fun localDiscoverFilteringRespectsForeignRatingAndHideWatched() {
        val items = listOf(
            MetaPreview(id = "tt1", type = "movie", name = "Parasite", imdbRating = "8.5", language = "ko", genres = listOf("Thriller")),
            MetaPreview(id = "tt2", type = "movie", name = "English Flick", imdbRating = "8.2", language = "en", genres = listOf("Thriller")),
            MetaPreview(id = "tt3", type = "movie", name = "Low Rated Foreign", imdbRating = "5.5", language = "fr", genres = listOf("Thriller")),
        )
        val filter = SiftSmartSearch.AdvancedDiscoverFilter(
            language = "foreign",
            minRating = 7.5,
            hideWatched = true,
        )
        val kept = SiftSmartSearch.filterItemsLocally(items, filter, watchedKeys = emptySet())
        assertEquals(listOf("Parasite"), kept.map { it.name })

        val hidden = SiftSmartSearch.filterItemsLocally(items, filter, watchedKeys = setOf("movie:tt1"))
        assertTrue(hidden.isEmpty())
    }

    @Test
    fun companionNormalizesAddressAndParsesStatusJson() {
        assertEquals("192.168.1.42:8787", SiftTvCompanionClient.normalizeAddress("192.168.1.42"))
        assertEquals("192.168.1.42:9000", SiftTvCompanionClient.normalizeAddress("http://192.168.1.42:9000/status"))

        val parsed = SiftTvCompanionClient.parseStatusJson(
            """{"ok":true,"deviceName":"Living Room Onn Box","active":true,"title":"The Office","subtitle":"S7 · E21","isPlaying":true,"positionMs":13000,"durationMs":1947000,"hasNextEpisode":true}"""
        )
        assertNotNull(parsed)
        assertEquals("Living Room Onn Box", parsed.deviceName)
        assertEquals("The Office", parsed.title)
        assertTrue(parsed.isPlaying)
        assertEquals(13000L, parsed.positionMs)
        assertFalse(parsed.subtitle.isBlank())
    }
}
