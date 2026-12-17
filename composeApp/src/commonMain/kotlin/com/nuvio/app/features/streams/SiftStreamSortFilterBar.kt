package com.nuvio.app.features.streams

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import com.nuvio.app.core.ui.backdropControlColor
import com.nuvio.app.features.sift.SiftBadgeFilterOption
import com.nuvio.app.features.sift.SiftStreamSort

/**
 * Nuvio Sift: compact Sort + Multi-Badge (AND) filter bar for the source selector.
 * Works seamlessly on Mobile, Tablet, and the in-player Sources side panel.
 */
@Composable
internal fun SiftStreamSortFilterBar(
    sortMode: SiftStreamSort,
    onSortModeSelected: (SiftStreamSort) -> Unit,
    badgeOptions: List<SiftBadgeFilterOption>,
    selectedBadges: Set<String>,
    onToggleBadge: (String) -> Unit,
    onClearAll: () -> Unit,
    matchedStreamCount: Int,
    totalStreamCount: Int,
    modifier: Modifier = Modifier,
) {
    if (totalStreamCount <= 0 && selectedBadges.isEmpty() && sortMode == SiftStreamSort.DEFAULT) return

    val hasActiveFilterOrSort = sortMode != SiftStreamSort.DEFAULT || selectedBadges.isNotEmpty()
    val primary = MaterialTheme.colorScheme.primary
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    val chipSurface = backdropControlColor(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.52f))
    val chipText = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.88f)
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Row 1: Sort chips
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Sort",
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = labelColor,
                modifier = Modifier.padding(end = 2.dp),
            )
            SiftStreamSort.entries.forEach { option ->
                val selected = option == sortMode
                CompactFilterChip(
                    label = option.label,
                    selected = selected,
                    selectedContainer = primary,
                    selectedContent = onPrimary,
                    unselectedContainer = chipSurface,
                    unselectedContent = chipText,
                    onClick = { onSortModeSelected(option) },
                )
            }
            if (hasActiveFilterOrSort) {
                CompactFilterChip(
                    label = if (selectedBadges.isNotEmpty()) {
                        "Reset ($matchedStreamCount/$totalStreamCount)"
                    } else {
                        "Reset"
                    },
                    selected = false,
                    selectedContainer = primary,
                    selectedContent = onPrimary,
                    unselectedContainer = Color(0x33EF5350),
                    unselectedContent = Color(0xFFFF8A80),
                    borderColor = Color(0x66EF5350),
                    onClick = onClearAll,
                )
            }
        }

        // Row 2: Multi-select badge chips (strict AND filter: stream must have ALL selected badges)
        if (badgeOptions.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (selectedBadges.size > 1) "All (${selectedBadges.size})" else "Badges",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (selectedBadges.isNotEmpty()) primary else labelColor,
                    modifier = Modifier.padding(end = 2.dp),
                )
                badgeOptions.forEach { badge ->
                    val selected = badge.key in selectedBadges
                    val text = if (selected) "✓ ${badge.label}" else badge.label
                    CompactFilterChip(
                        label = text,
                        selected = selected,
                        selectedContainer = primary,
                        selectedContent = onPrimary,
                        unselectedContainer = chipSurface,
                        unselectedContent = chipText,
                        onClick = { onToggleBadge(badge.key) },
                    )
                }
            }
        }

        // Helpful inline empty banner when strict AND filter hides all loaded streams
        if (selectedBadges.isNotEmpty() && matchedStreamCount == 0 && totalStreamCount > 0) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0x28FF8A65))
                    .border(1.dp, Color(0x55FF8A65), RoundedCornerShape(12.dp))
                    .clickable(onClick = onClearAll)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "No sources have all ${selectedBadges.size} selected badges",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "Clear",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = primary,
                    modifier = Modifier.padding(start = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun CompactFilterChip(
    label: String,
    selected: Boolean,
    selectedContainer: Color,
    selectedContent: Color,
    unselectedContainer: Color,
    unselectedContent: Color,
    borderColor: Color? = null,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    val bg = if (selected) selectedContainer else unselectedContainer
    val fg = if (selected) selectedContent else unselectedContent
    val stroke = borderColor ?: if (selected) selectedContainer else Color.White.copy(alpha = 0.12f)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, stroke, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = fg,
            maxLines = 1,
        )
    }
}
