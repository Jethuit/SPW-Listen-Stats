package com.jethuit.spw.listenstats.ui

import com.jethuit.spw.listenstats.PageOptions
import com.jethuit.spw.listenstats.Prefs
import com.jethuit.spw.listenstats.data.ChartType
import com.jethuit.spw.listenstats.data.Granularity
import com.jethuit.spw.listenstats.data.OverviewSelection
import com.jethuit.spw.listenstats.data.RangePreset
import com.jethuit.spw.listenstats.data.RankingMetric
import com.jethuit.spw.listenstats.data.RankingMode
import com.jethuit.spw.listenstats.data.StatsCalculations
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.LocalDate

internal enum class StatsPageDialog { About, DateRange }

internal data class StatsUiState(
    val page: StatsPage = StatsPage.Overview,
    val options: PageOptions = PageOptions(),
    val heatmapYear: Int = LocalDate.now().year,
    val heatmapRolling: Boolean = false,
    val heatmapWeekly: Boolean = false,
    val query: String = "",
    val rankPage: Int = 1,
    val scrollBottomRequest: Int = 0,
    val reloadTick: Int = 0,
    val dialog: StatsPageDialog? = null
) {
    val selection: OverviewSelection
        get() = OverviewSelection(heatmapYear, heatmapRolling, heatmapWeekly,
            options.range, options.selectedDate, options.customStart, options.customEnd, options.granularity)
}

/** Page events are handled together and persisted in one debounced configuration save. */
internal class StatsViewModel(
    private val scope: CoroutineScope,
    private val queuePreferences: (Map<String, String>) -> Unit = Prefs::putStringsAsync
) : AutoCloseable {
    private val mutableState = MutableStateFlow(StatsUiState())
    val state = mutableState.asStateFlow()
    private val pendingPreferences = LinkedHashMap<String, String>()
    private val editedKeys = HashSet<String>()
    private var debounce: Job? = null
    private var closed = false

    @Synchronized
    fun openPage(saved: PageOptions, today: LocalDate, page: StatsPage) {
        if (closed) return
        val current = state.value.options
        // A quick reopen can outrun the asynchronous preference write.
        val options = saved.copy(
            chartType = if ("chartType" in editedKeys) current.chartType else saved.chartType,
            granularity = if ("granularity" in editedKeys) current.granularity else saved.granularity,
            range = if ("range" in editedKeys) current.range else saved.range,
            selectedDate = if ("selectedDate" in editedKeys) current.selectedDate else saved.selectedDate,
            customStart = if ("customStart" in editedKeys) current.customStart else saved.customStart,
            customEnd = if ("customEnd" in editedKeys) current.customEnd else saved.customEnd,
            rankingMode = if ("rankingMode" in editedKeys) current.rankingMode else saved.rankingMode,
            rankingMetric = if ("rankingMetric" in editedKeys) current.rankingMetric else saved.rankingMetric
        ).withDateDefaults(today)
        mutableState.value = StatsUiState(page = page, options = options, heatmapYear = today.year)
    }

    fun selectPage(page: StatsPage) = update { copy(page = page) }
    fun selectYear(year: Int) = update { copy(heatmapYear = year) }
    fun selectRolling(rolling: Boolean) = update { copy(heatmapRolling = rolling) }
    fun selectChart(chart: ChartType) = update { copy(options = options.copy(chartType = chart)) }
    fun selectGranularity(granularity: Granularity) = update { copy(options = options.copy(granularity = granularity)) }
    fun selectWeekly(weekly: Boolean) = update {
        if (heatmapWeekly == weekly) this else copy(
            heatmapWeekly = weekly,
            options = options.copy(
                range = StatsCalculations.rangeAfterHeatmapModeChange(options.range, options.selectedDate),
                selectedDate = null
            )
        )
    }

    fun selectDay(date: LocalDate) = update {
        val selection = if (options.selectedDate == date && options.range == RangePreset.Selected) {
            options.copy(range = RangePreset.Today, selectedDate = null)
        } else options.copy(range = RangePreset.Selected, selectedDate = date)
        copy(options = selection)
    }

    fun selectWeek(start: LocalDate, end: LocalDate) = update {
        val selection = if (options.range == RangePreset.Custom && options.selectedDate == start &&
            options.customStart == start && options.customEnd == end) {
            options.copy(range = RangePreset.Today, selectedDate = null, customStart = null, customEnd = null)
        } else options.copy(range = RangePreset.Custom, selectedDate = start, customStart = start, customEnd = end)
        copy(options = selection)
    }

    fun selectRange(preset: RangePreset, today: LocalDate) = update {
        val date = if (preset == RangePreset.Selected) options.selectedDate ?: today else null
        copy(options = options.copy(range = preset, selectedDate = date))
    }

    fun confirmRange(start: LocalDate, end: LocalDate) = update {
        copy(options = options.copy(range = RangePreset.Custom, selectedDate = null, customStart = start, customEnd = end),
            dialog = null)
    }

    fun search(query: String) = update {
        if (this.query == query) this else copy(query = query, rankPage = 1)
    }

    fun selectRankingMode(mode: RankingMode) = update {
        if (options.rankingMode == mode) this else copy(options = options.copy(rankingMode = mode), rankPage = 1)
    }

    fun selectRankingMetric(metric: RankingMetric) = update {
        if (options.rankingMetric == metric) this else copy(options = options.copy(rankingMetric = metric), rankPage = 1)
    }

    fun selectRankPage(page: Int, scrollBottom: Boolean) = update {
        copy(rankPage = page, scrollBottomRequest = if (scrollBottom) scrollBottomRequest + 1 else scrollBottomRequest)
    }

    fun resetRankPage() = update { copy(rankPage = 1) }
    fun clampRankPage(totalPages: Int) = update { copy(rankPage = rankPage.coerceAtMost(totalPages)) }
    fun imported() = update { copy(reloadTick = reloadTick + 1, rankPage = 1) }
    fun showDialog(dialog: StatsPageDialog) = update { copy(dialog = dialog) }

    @Synchronized
    fun dismissDialog(): Boolean {
        if (closed || state.value.dialog == null) return false
        mutableState.value = state.value.copy(dialog = null)
        return true
    }

    @Synchronized
    private fun update(reduce: StatsUiState.() -> StatsUiState) {
        if (closed) return
        val before = state.value
        val after = before.reduce()
        mutableState.value = after
        if (before.options == after.options) return
        val old = preferenceValues(before.options)
        val edits = preferenceValues(after.options).filter { (key, value) -> old[key] != value }
        editedKeys.addAll(edits.keys)
        pendingPreferences.putAll(edits)
        debounce?.cancel()
        debounce = scope.launch {
            delay(150L)
            flushPreferences()
        }
    }

    @Synchronized
    fun flushPreferences() {
        if (pendingPreferences.isEmpty()) return
        queuePreferences(pendingPreferences.toMap())
        pendingPreferences.clear()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        debounce?.cancel()
        flushPreferences()
        mutableState.value = StatsUiState()
    }

    private fun preferenceValues(options: PageOptions): Map<String, String> = mapOf(
        "chartType" to options.chartType.storage,
        "granularity" to options.granularity.storage,
        "range" to options.range.storage,
        "selectedDate" to (options.selectedDate?.toString() ?: ""),
        "customStart" to (options.customStart?.toString() ?: ""),
        "customEnd" to (options.customEnd?.toString() ?: ""),
        "rankingMode" to options.rankingMode.storage,
        "rankingMetric" to options.rankingMetric.storage
    )
}
