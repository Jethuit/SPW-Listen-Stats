@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, com.moriafly.salt.ui.UnstableSaltUiApi::class)

package com.jethuit.spw.listenstats.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import com.jethuit.spw.listenstats.ui.StatsText as Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.role
import androidx.compose.ui.unit.dp
import com.jethuit.spw.listenstats.DisplayPreferences
import com.jethuit.spw.listenstats.PageOptions
import com.jethuit.spw.listenstats.PluginSession
import com.jethuit.spw.listenstats.data.StatsCalculations
import com.jethuit.spw.listenstats.data.StatsSnapshots
import com.jethuit.spw.listenstats.data.StatsSnapshotSession
import com.moriafly.salt.ui.Card as SaltCard
import com.moriafly.salt.ui.BasicButton
import com.moriafly.salt.ui.ButtonColors
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.SaltDynamicColors
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.rememberScrollState
import com.moriafly.salt.ui.saltConfigs
import com.moriafly.salt.ui.verticalScroll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate

enum class StatsPage { Overview, Ranking }

@Composable
fun ListenStatsApp() {
    val scrollState = rememberScrollState(0)
    val scope = rememberCoroutineScope()
    val scrollTop: () -> Unit = { scope.launch { scrollState.scrollTo(0) } }
    val entering = StatsHostState.entering
    val exiting = StatsHostState.closing
    val snapshots = remember { StatsSnapshots.current ?: StatsSnapshotSession() }
    val initial = remember { snapshots.latest }
    val initialDay = remember { initial?.today ?: LocalDate.now() }
    val sessionViewModel = remember { PluginSession.current?.statsViewModel }
    val viewModel = remember(sessionViewModel) {
        val firstPage = if (System.getProperty("spw.listenstats.startpage") == "ranking") {
            StatsPage.Ranking
        } else StatsPage.Overview
        (sessionViewModel ?: StatsViewModel(scope)).also { it.openPage(initial?.options ?: PageOptions(), initialDay, firstPage) }
    }
    val state by viewModel.state.collectAsState()
    val options = state.options
    val page = state.page
    val selection = state.selection
    val prepared = rememberPageStatistics(snapshots, initial, selection, state.reloadTick, canApply = !entering && !exiting)
    val snapshot = prepared?.data
    val preparedOverview = prepared?.overview
    val displayPreferences = prepared?.preferences ?: DisplayPreferences()
    val today = prepared?.today ?: initialDay
    val closeTicket = StatsHostState.closeTicket
    val focus = LocalFocusManager.current
    DisposableEffect(viewModel) {
        val presenter = StatsHostState.attachPresenter(viewModel::dismissDialog)
        onDispose {
            presenter.close()
            if (sessionViewModel == null) viewModel.close() else viewModel.flushPreferences()
        }
    }
    LaunchedEffect(Unit) { UiPerformanceProbe.mark("window_composed") }
    val entranceProbe = remember { if (UiPerformanceProbe.enabled) EntrancePerformanceProbe() else null }
    if (entranceProbe != null && entering && !exiting) {
        LaunchedEffect(entranceProbe) {
            while (true) withFrameNanos(entranceProbe::frame)
        }
    }
    LaunchedEffect(exiting) {
        if (exiting) {
            viewModel.dismissDialog()
            focus.clearFocus(force = true)
        }
    }

    SideEffect { StatsHostState.setAnimationsEnabled(displayPreferences.pageAnimations) }
    LaunchedEffect(displayPreferences.rankingPageSize) { viewModel.resetRankPage() }
    LaunchedEffect(state.scrollBottomRequest) {
        if (state.scrollBottomRequest > 0) {
            // Wait for the new page to be laid out, then keep the reader at the
            // bottom instead of leaving them at an arbitrary scroll offset.
            if (displayPreferences.pageAnimations) delay(StatsMotionDurationMillis.toLong())
            androidx.compose.runtime.withFrameNanos { }
            scrollState.scrollTo(scrollState.maxValue)
        }
    }

    CompositionLocalProvider(LocalStatsAnimationsEnabled provides displayPreferences.pageAnimations) {
    StatsTheme(inheritMaterial = LocalStatsMaterialBridge.current, initialFont = initial?.font) {
        val colors = LocalStatsColors.current
        val font = LocalHostFontFamily.current
        val inheritedText = SaltTheme.textStyles
        SaltTheme(configs = saltConfigs(colors.isDark), textStyles = inheritedText.copy(
            main = inheritedText.main.copy(fontFamily = font),
            sub = inheritedText.sub.copy(fontFamily = font),
            paragraph = inheritedText.paragraph.copy(fontFamily = font),
            largeTitle = inheritedText.largeTitle.copy(fontFamily = font)
        )) {
        val glassSource = rememberHostGlassSource()
        val ranking = rememberPageRanking(snapshot, options.rankingMode, options.rankingMetric, state.query,
            mayPrepare = !exiting && (page == StatsPage.Ranking || !entering))
        val displayedRankingEntries = ranking.entries
        val rankCount = displayedRankingEntries.size
        val totalPages = rankingTotalPages(rankCount, displayPreferences.rankingPageSize)
        val safePage = rankingSafePage(rankCount, state.rankPage, displayPreferences.rankingPageSize)
        LaunchedEffect(totalPages) { viewModel.clampRankPage(totalPages) }
        CompositionLocalProvider(LocalStatsGlassSource provides glassSource) {
        StatsPageEnter(exiting, exitMotion = StatsHostState.exitMotion, transitionTicket = closeTicket,
            onEntered = {
                if (StatsHostState.finishEnter(closeTicket)) {
                    entranceProbe?.entered()
                    UiPerformanceProbe.mark("window_entered")
                }
            }, onExited = {
            StatsHostState.finishClose(closeTicket)
        }) {
        Surface(
            Modifier.fillMaxSize().hostGlassSource(glassSource).then(entranceProbe?.modifier ?: Modifier),
            color = colors.pageBackground
        ) {
        StatsPageFrame(StatsHostState::requestClose, actions = {
            Row(verticalAlignment = Alignment.CenterVertically) {
            if (snapshot != null && !snapshot.libraryAccessDenied) {
            StatisticsBackupMenu(snapshot) {
                viewModel.imported()
                scrollTop()
            }
            }
            SettingsButton(onClick = {
                viewModel.dismissDialog()
                StatsNavigationHooks.openConfiguration()
            })
            AboutButton(onClick = { viewModel.showDialog(StatsPageDialog.About) })
            }
        }) { titlePadding ->
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val pageWidth = when {
                maxWidth > 1192.dp -> 1080.dp
                maxWidth > 900.dp -> maxWidth - 112.dp
                maxWidth > 600.dp -> maxWidth - 64.dp
                else -> (maxWidth - 36.dp).coerceAtLeast(280.dp)
            }
            Box(
                Modifier.fillMaxSize().verticalScroll(scrollState),
                contentAlignment = Alignment.TopCenter
            ) {
                        Column(
                            Modifier
                                .width(pageWidth)
                                .wrapContentHeight(unbounded = true)
                                .padding(top = titlePadding.calculateTopPadding(), bottom = 96.dp)
                        ) {
                            Box(Modifier.height(12.dp))
                            PageNav(page) { newPage ->
                                    if (page != newPage) {
                                        UiPerformanceProbe.mark("page_switch", "from=$page to=$newPage")
                                    viewModel.selectPage(newPage)
                                    scrollTop()
                                }
                            }
                            StatsPageBody(page) { shownPage ->
                            Column(Modifier.fillMaxWidth()) {
                            if (snapshot?.libraryAccessDenied == true) {
                                ErrorBanner(checkNotNull(snapshot.error))
                            } else if (snapshot == null) {
                                StatsPlaceholder(shownPage)
                            } else {
                            snapshot.storageWarning?.let { warning ->
                                ErrorBanner(warning)
                                Box(Modifier.height(18.dp))
                            }
                            if (snapshot.error != null) {
                                ErrorBanner(snapshot.error)
                                Box(Modifier.height(18.dp))
                            } else if (preparedOverview?.summary?.activeDays == 0) {
                                EmptyBanner()
                                Box(Modifier.height(18.dp))
                            }
                            when (shownPage) {
                                StatsPage.Overview -> OverviewPage(
                                    data = snapshot,
                                    prepared = preparedOverview,
                                    today = today,
                                    selection = selection,
                                    onYearSelected = viewModel::selectYear,
                                    onHeatmapRollingSelected = viewModel::selectRolling,
                                    onWeeklySelected = viewModel::selectWeekly,
                                    chartType = options.chartType,
                                    onDaySelected = viewModel::selectDay,
                                    onWeekSelected = viewModel::selectWeek,
                                    onRangePreset = { viewModel.selectRange(it, today) },
                                    onCustomRange = { viewModel.showDialog(StatsPageDialog.DateRange) },
                                    onChartType = viewModel::selectChart,
                                    onGranularity = viewModel::selectGranularity,
                                    scrollState = scrollState,
                                    displayPreferences = displayPreferences
                                )
                                StatsPage.Ranking -> RankingPage(
                                    entries = displayedRankingEntries,
                                    mode = options.rankingMode,
                                    onModeChange = viewModel::selectRankingMode,
                                    metric = options.rankingMetric,
                                    onMetricChange = viewModel::selectRankingMetric,
                                    query = state.query,
                                    onQueryChange = viewModel::search,
                                    page = safePage,
                                    pageSize = displayPreferences.rankingPageSize,
                                    loading = !ranking.ready && ranking.entries.isEmpty(),
                                    latinDurationUnits = displayPreferences.detailLatinDurationUnits,
                                    onPageChange = {
                                        val wasAtBottom = scrollState.maxValue > 0 &&
                                            scrollState.value >= scrollState.maxValue - 2
                                        viewModel.selectRankPage(it, wasAtBottom)
                                    }
                                )
                            }
                            }
                            }
                            }
                        }
                    }
        }
                }
                }
                if (state.dialog == StatsPageDialog.About && !exiting) {
                    AboutDialog(onClose = { viewModel.dismissDialog() })
                }
                if (state.dialog == StatsPageDialog.DateRange && snapshot != null && !exiting) {
                    val dateRange = StatsCalculations.range(
                        options.range,
                        today,
                        options.selectedDate,
                        options.customStart,
                        options.customEnd
                    )
                    DateRangeDialog(
                        initialStart = dateRange.start,
                        initialEnd = dateRange.endInclusive,
                        earliestYear = snapshot.dailyMillis.keys.minOfOrNull { it.year } ?: today.year,
                        onCancel = { viewModel.dismissDialog() },
                        onConfirm = viewModel::confirmRange
                    )
                }
            }
        }
        }
    }

}
}

@Composable
fun PageNav(page: StatsPage, onPage: (StatsPage) -> Unit) {
    val colors = LocalStatsColors.current
    var overviewWidth by remember { mutableStateOf(0) }
    var rankingWidth by remember { mutableStateOf(0) }
    var overviewContentWidth by remember { mutableStateOf(0) }
    var rankingContentWidth by remember { mutableStateOf(0) }
    Box {
        Row {
            NavTab(IconPaths.Dashboard, "听歌概览", page == StatsPage.Overview,
                flushStart = true,
                modifier = Modifier.onSizeChanged { overviewWidth = it.width },
                onContentWidthChanged = { overviewContentWidth = it }) {
                onPage(StatsPage.Overview)
            }
            NavTab(IconPaths.Leaderboard, "听歌排行", page == StatsPage.Ranking,
                modifier = Modifier.onSizeChanged { rankingWidth = it.width },
                onContentWidthChanged = { rankingContentWidth = it }) {
                onPage(StatsPage.Ranking)
            }
        }
        if (overviewWidth > 0 && rankingWidth > 0 && overviewContentWidth > 0 && rankingContentWidth > 0) {
            val duration = statsMotionDurationMillis()
            val left by animateFloatAsState(
                if (page == StatsPage.Overview) 0f
                    else overviewWidth + (rankingWidth - rankingContentWidth) / 2f,
                tween(duration, easing = PageEasing), label = "navigation-indicator-left")
            val width by animateFloatAsState(
                (if (page == StatsPage.Overview) overviewContentWidth else rankingContentWidth).toFloat(),
                tween(duration, easing = PageEasing), label = "navigation-indicator-width")
            Box(Modifier.matchParentSize().drawWith {
                val thickness = 2.dp.toPx()
                drawRect(colors.accent, topLeft = androidx.compose.ui.geometry.Offset(left, size.height - thickness),
                    size = androidx.compose.ui.geometry.Size(width, thickness))
            })
        }
    }
    Box(Modifier.height(24.dp))
}

@Composable
private fun NavTab(
    icon: String,
    label: String,
    active: Boolean,
    flushStart: Boolean = false,
    modifier: Modifier = Modifier,
    onContentWidthChanged: (Int) -> Unit,
    onClick: () -> Unit
) {
    val colors = LocalStatsColors.current
    var hovered by remember { mutableStateOf(false) }
    SaltTheme(configs = SaltTheme.configs.copy(indication = PlainNavIndication),
        dynamicColors = SaltDynamicColors(SaltTheme.colors, SaltTheme.colors)) {
    BasicButton(
        onClick = onClick,
        modifier = modifier.height(36.dp)
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .semantics { selected = active; role = androidx.compose.ui.semantics.Role.Tab },
        shape = AppShape(0.dp),
        size = ControlSize.Small,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
        colors = ButtonColors(Color.Transparent, colors.text, Color.Transparent, colors.muted)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Row(
                Modifier.padding(start = if (flushStart) 0.dp else 16.dp, end = 16.dp)
                    .onSizeChanged { onContentWidthChanged(it.width) },
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AppIcon(icon, if (active || hovered) colors.text else colors.muted, iconSize = 17.dp)
                Text(
                    label,
                    style = AppType.tab.copy(
                        color = if (active || hovered) colors.text else colors.muted,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Normal
                    )
                )
            }
        }
    }
    }
}

@Composable
private fun ErrorBanner(message: String) {
    val colors = LocalStatsColors.current
    SaltCard(
        shape = AppShape(10.dp),
        color = colors.subtle,
        border = androidx.compose.foundation.BorderStroke(1.dp, SolidColor(colors.line))
    ) {
        Text(
            "统计暂时不可用：$message",
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            style = AppType.bodySmall.copy(color = colors.danger)
        )
    }
}

@Composable
private fun EmptyBanner() {
    val colors = LocalStatsColors.current
    SaltCard(
        shape = AppShape(10.dp),
        color = colors.subtle
    ) {
        Text(
            "还没有可统计的听歌记录。播放歌曲后，统计会自动出现。",
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            style = AppType.bodySmall.copy(color = colors.muted)
        )
    }
}
