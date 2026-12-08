package com.barrandfarm.podwash.ui.queue

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barrandfarm.podwash.ui.data.Episode
import com.barrandfarm.podwash.ui.data.QueueSource
import com.barrandfarm.podwash.ui.data.SettingsSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

data class QueueUiState(
    val isLoading: Boolean = true,
    val upNext: List<Episode> = emptyList(),
    val forecast: List<Episode> = emptyList(),
    val smartAutoplay: Boolean = true,
    val isReordering: Boolean = false
) {
    val canReorder: Boolean get() = upNext.size > 1
}

class QueueViewModel(private val queue: QueueSource, settings: SettingsSource) : ViewModel() {
    private val reordering = MutableStateFlow(false)

    val state: StateFlow<QueueUiState> = combine(queue.upNext, queue.forecast, settings.settings, reordering) {
            upNext,
            forecast,
            s,
            editing
        ->
        QueueUiState(false, upNext, forecast.take(2), s.smartAutoplay, editing && upNext.size > 1)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), QueueUiState())

    fun setReordering(value: Boolean) {
        reordering.value = value
    }

    fun move(from: Int, to: Int) {
        val size = state.value.upNext.size
        if (from == to || from !in 0 until size || to !in 0 until size) return
        queue.move(from, to)
    }

    fun moveToTop(index: Int) {
        state.value.upNext.getOrNull(index)?.let { queue.moveToTop(it.key) }
    }
}
