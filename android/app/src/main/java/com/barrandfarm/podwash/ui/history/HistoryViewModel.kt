package com.barrandfarm.podwash.ui.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barrandfarm.podwash.ui.data.Episode
import com.barrandfarm.podwash.ui.data.HistoryEntry
import com.barrandfarm.podwash.ui.data.HistorySource
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

data class HistorySection(val title: String, val episodes: List<Episode>)

data class HistoryUiState(val isLoading: Boolean = true, val sections: List<HistorySection> = emptyList()) {
    val isEmpty: Boolean get() = !isLoading && sections.isEmpty()
}

object HistoryGrouping {
    private val format = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

    /** Groups by local completion day, newest first; undated entries go last. One row per episode. */
    fun group(entries: List<HistoryEntry>, today: LocalDate): List<HistorySection> {
        val unique = entries
            .groupBy { it.episode.key }
            .map { (_, list) -> list.maxWithOrNull(compareBy(nullsFirst()) { it.completedOn })!! }
        val dated = unique.filter { it.completedOn != null }.sortedByDescending { it.completedOn }
        val sections = dated.groupBy { it.completedOn!! }.map { (date, list) ->
            val title = when (date) {
                today -> "Today"
                today.minusDays(1) -> "Yesterday"
                else -> date.format(format)
            }
            HistorySection(title, list.map { it.episode })
        }.toMutableList()
        val undated = unique.filter { it.completedOn == null }
        if (undated.isNotEmpty()) sections += HistorySection("Previously marked played", undated.map { it.episode })
        return sections
    }
}

class HistoryViewModel(source: HistorySource, today: () -> LocalDate = LocalDate::now) : ViewModel() {
    val state: StateFlow<HistoryUiState> = source.entries
        .map { HistoryUiState(false, HistoryGrouping.group(it, today())) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HistoryUiState())
}
