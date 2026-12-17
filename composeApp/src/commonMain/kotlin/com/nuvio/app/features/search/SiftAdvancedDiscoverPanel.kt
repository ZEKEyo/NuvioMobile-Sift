package com.nuvio.app.features.search

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nuvio.app.core.ui.NuvioInputField
import com.nuvio.app.core.ui.NuvioTokens

/**
 * Nuvio Sift Phase 4: "Describe it. Filter it. Find it." Advanced Discover control panel
 * with natural-language prompt, quick refinement pills, fine-grained filters, and Saved Discoveries.
 */
@Composable
internal fun SiftAdvancedDiscoverBar(
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    filter: SiftSmartSearch.AdvancedDiscoverFilter,
    onFilterChange: (SiftSmartSearch.AdvancedDiscoverFilter) -> Unit,
    savedDiscoveries: List<SiftSmartSearch.AdvancedDiscoverFilter>,
    onSaveDiscovery: () -> Unit,
    onApplySaved: (SiftSmartSearch.AdvancedDiscoverFilter) -> Unit,
    onRemoveSaved: (String) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = filter.isActive()
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Quick action row: Advanced Discover toggle + one-tap quick pills
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DiscoverPill(
                label = if (active) "Advanced Discover •" else "Advanced Discover",
                selected = expanded || active,
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = if (expanded || active) Color.Black else MaterialTheme.colorScheme.onSurface,
                    )
                },
                onClick = onToggleExpanded,
            )
            DiscoverPill(
                label = "Shorter",
                selected = filter.maxRuntimeMin == 100,
                onClick = {
                    onFilterChange(
                        filter.copy(maxRuntimeMin = if (filter.maxRuntimeMin == 100) null else 100),
                    )
                },
            )
            DiscoverPill(
                label = "Newer",
                selected = filter.decade == "2020s",
                onClick = {
                    onFilterChange(
                        filter.copy(decade = if (filter.decade == "2020s") null else "2020s", minYear = null, maxYear = null),
                    )
                },
            )
            DiscoverPill(
                label = "Top rated",
                selected = filter.minRating == 7.5,
                onClick = {
                    onFilterChange(
                        filter.copy(
                            minRating = if (filter.minRating == 7.5) null else 7.5,
                            sortBy = if (filter.minRating == 7.5) "popularity.desc" else "vote_average.desc",
                        ),
                    )
                },
            )
            DiscoverPill(
                label = "Anime",
                selected = filter.animeOnly,
                onClick = {
                    val next = !filter.animeOnly
                    onFilterChange(
                        filter.copy(
                            animeOnly = next,
                            language = if (next) "ja" else if (filter.language == "ja") null else filter.language,
                            genreKey = if (next) "animation" else if (filter.genreKey == "animation") null else filter.genreKey,
                        ),
                    )
                },
            )
            DiscoverPill(
                label = "Foreign",
                selected = filter.language == "foreign",
                onClick = {
                    onFilterChange(
                        filter.copy(language = if (filter.language == "foreign") null else "foreign"),
                    )
                },
            )
            if (active) {
                DiscoverPill(
                    label = "Reset",
                    selected = false,
                    onClick = onReset,
                )
            }
        }

        // Saved discoveries strip
        if (savedDiscoveries.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Bookmark,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                savedDiscoveries.forEach { saved ->
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f))
                            .clickable { onApplySaved(saved) }
                            .padding(start = 11.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = saved.label.ifBlank { saved.defaultDisplayLabel() },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Remove saved discovery",
                            modifier = Modifier
                                .size(14.dp)
                                .clickable { onRemoveSaved(saved.label) },
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // Expanded Advanced Discover fine-grained panel
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                    .border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
                        shape = RoundedCornerShape(16.dp),
                    )
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "In your own words",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (active) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f))
                                .clickable(onClick = onSaveDiscovery)
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.BookmarkBorder,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "Save discovery",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                NuvioInputField(
                    value = filter.naturalPrompt,
                    onValueChange = { onFilterChange(filter.copy(naturalPrompt = it)) },
                    placeholder = "e.g. 90s Korean thriller, funny short movie, top rated anime...",
                    shape = RoundedCornerShape(NuvioTokens.Radius.lg),
                )

                // Type selector
                FilterGroupRow(label = "Type") {
                    listOf("all" to "All", "movie" to "Movies", "series" to "Series").forEach { (key, title) ->
                        DiscoverPill(
                            label = title,
                            selected = filter.mediaType == key,
                            onClick = { onFilterChange(filter.copy(mediaType = key)) },
                        )
                    }
                }

                // Genre selector
                FilterGroupRow(label = "Genre") {
                    DiscoverPill(
                        label = "Any",
                        selected = filter.genreKey == null,
                        onClick = { onFilterChange(filter.copy(genreKey = null)) },
                    )
                    SiftSmartSearch.GENRE_LABELS.forEach { (key, title) ->
                        DiscoverPill(
                            label = title,
                            selected = filter.genreKey == key,
                            onClick = {
                                onFilterChange(filter.copy(genreKey = if (filter.genreKey == key) null else key))
                            },
                        )
                    }
                }

                // Language / Region selector
                FilterGroupRow(label = "Language") {
                    DiscoverPill(
                        label = "Any",
                        selected = filter.language == null,
                        onClick = { onFilterChange(filter.copy(language = null)) },
                    )
                    SiftSmartSearch.LANGUAGE_LABELS.forEach { (code, title) ->
                        DiscoverPill(
                            label = title,
                            selected = filter.language == code,
                            onClick = {
                                onFilterChange(filter.copy(language = if (filter.language == code) null else code))
                            },
                        )
                    }
                }

                // Decade selector
                FilterGroupRow(label = "Decade") {
                    listOf(
                        null to "Any",
                        "2020s" to "2020s",
                        "2010s" to "2010s",
                        "2000s" to "2000s",
                        "1990s" to "90s",
                        "1980s" to "80s",
                        "classic" to "Classic",
                    ).forEach { (key, title) ->
                        DiscoverPill(
                            label = title,
                            selected = filter.decade == key,
                            onClick = { onFilterChange(filter.copy(decade = key, minYear = null, maxYear = null)) },
                        )
                    }
                }

                // Rating + Runtime + Hide Watched
                FilterGroupRow(label = "Rating & Length") {
                    listOf(null to "Any ★", 7.0 to "7.0+ ★", 7.5 to "7.5+ ★", 8.0 to "8.0+ ★").forEach { (rating, title) ->
                        DiscoverPill(
                            label = title,
                            selected = filter.minRating == rating,
                            onClick = { onFilterChange(filter.copy(minRating = rating)) },
                        )
                    }
                    DiscoverPill(
                        label = "≤ 100m",
                        selected = filter.maxRuntimeMin == 100,
                        onClick = {
                            onFilterChange(filter.copy(maxRuntimeMin = if (filter.maxRuntimeMin == 100) null else 100))
                        },
                    )
                    DiscoverPill(
                        label = "Hide watched",
                        selected = filter.hideWatched,
                        onClick = { onFilterChange(filter.copy(hideWatched = !filter.hideWatched)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun FilterGroupRow(
    label: String,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            content()
        }
    }
}

@Composable
private fun DiscoverPill(
    label: String,
    selected: Boolean,
    leadingIcon: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val bg = if (selected) Color.White else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
    val fg = if (selected) Color.Black else MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) leadingIcon()
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = fg,
        )
    }
}
