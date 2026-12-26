@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, com.moriafly.salt.ui.UnstableSaltUiApi::class)

package com.jethuit.spw.listenstats.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Surface
import com.moriafly.salt.ui.Card as SaltCard
import com.moriafly.salt.ui.LocalTextStyle
import com.moriafly.salt.ui.BasicButton
import com.moriafly.salt.ui.ButtonColors
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.popup.PopupMenuItem
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.rememberScrollState
import com.moriafly.salt.ui.verticalScroll
import com.jethuit.spw.listenstats.ui.StatsText as Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

data class SegmentOption(
    val key: String,
    val label: String? = null,
    val icon: String? = null,
    val tooltip: String? = null
)

private val ControlHeight = 34.dp

@Composable
fun BackupMenu(onImport: () -> Unit, onExport: () -> Unit) {
    val colors = LocalStatsColors.current
    val options = listOf("import" to "导入", "export" to "导出")
    CompactMenuButton("更多操作", options, onSelected = {
        when (it) {
            "import" -> onImport()
            "export" -> onExport()
        }
    }, buttonSize = 40.dp) {
        Box(Modifier.size(20.dp).drawWith {
            for (x in listOf(0.2f, 0.5f, 0.8f)) {
                drawCircle(colors.text, radius = 1.6.dp.toPx(),
                    center = androidx.compose.ui.geometry.Offset(size.width * x, size.height / 2f))
            }
        })
    }
}

@Composable
fun CompactMenuButton(
    description: String,
    options: List<Pair<String, String>>,
    selected: String? = null,
    onSelected: (String) -> Unit,
    buttonSize: Dp = 36.dp,
    checkable: Boolean = false,
    icon: @Composable () -> Unit
) {
    val colors = LocalStatsColors.current
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val labelWidth = options.maxOfOrNull { measurer.measure(it.second, SaltTheme.textStyles.main).size.width } ?: 0
    val menuWidth = if (checkable) {
        (with(density) { labelWidth.toDp() } + 56.dp).coerceAtLeast(112.dp)
    } else with(density) { labelWidth.toDp() } + SaltTheme.dimens.padding * 2
    var expanded by remember { mutableStateOf(false) }
    val exiting = LocalStatsPageExiting.current
    LaunchedEffect(exiting) { if (exiting) expanded = false }
    var anchor by remember { mutableStateOf<IntRect?>(null) }
    Box(Modifier.onGloballyPositioned {
        val bounds = it.boundsInWindow()
        anchor = IntRect(bounds.left.roundToInt(), bounds.top.roundToInt(),
            bounds.right.roundToInt(), bounds.bottom.roundToInt())
    }) {
        BasicButton(
            onClick = { expanded = !expanded },
            modifier = Modifier.size(buttonSize).semantics { contentDescription = description },
            size = ControlSize.Regular,
            shape = AppShape(8.dp),
            colors = ButtonColors(Color.Transparent, colors.text, Color.Transparent, colors.muted),
            contentPadding = PaddingValues(0.dp)
        ) {
            icon()
        }
        val bounds = anchor
        if (!exiting && expanded && bounds != null) {
            Popup(
                popupPositionProvider = remember(bounds, density, checkable) {
                    SelectMenuPositionProvider(bounds, with(density) { 4.dp.roundToPx() },
                        alignEnd = !checkable, alignCenter = checkable)
                },
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true, dismissOnClickOutside = true)
            ) {
                FloatingGlassContainer(
                    cornerRadius = 9.dp,
                    fallbackColor = if (checkable) SaltTheme.colors.popup else colors.background,
                    fallbackShadow = 4.dp,
                    fallbackBorder = if (checkable) BorderStroke(Dp.Hairline, SolidColor(SaltTheme.colors.stroke))
                        else BorderStroke(1.dp, SolidColor(colors.line))
                ) {
                    // Backup actions stay compact; selectable toolbar menus reserve a check column.
                    Column(Modifier.width(menuWidth).then(if (checkable) Modifier.padding(4.dp) else Modifier)) {
                        options.forEach { (value, label) ->
                            if (checkable) {
                                CheckedMenuItem(label, value == selected) {
                                    expanded = false
                                    onSelected(value)
                                }
                            } else {
                                Surface(color = if (value == selected) colors.controlBackground else Color.Transparent) {
                                    PopupMenuItem(onClick = {
                                        expanded = false
                                        onSelected(value)
                                    }, text = label)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Desktop menu geometry: a reserved leading check column, compact rows and an inset hover fill. */
@Composable
private fun CheckedMenuItem(label: String, checked: Boolean, onClick: () -> Unit) {
    val colors = SaltTheme.colors
    HoverColor(Color.Transparent, colors.text.copy(alpha = 0.06f)) { background ->
        BasicButton(onClick = onClick,
            modifier = Modifier.fillMaxWidth().height(32.dp).semantics {
                selected = checked
                role = Role.RadioButton
            },
            size = ControlSize.Small,
            shape = AppShape(3.dp),
            colors = ButtonColors(background, colors.text, background, colors.subText),
            contentPadding = PaddingValues(horizontal = 8.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                    if (checked) Box(Modifier.size(18.dp).drawWith {
                        val path = androidx.compose.ui.graphics.Path().apply {
                            moveTo(size.width * 0.16f, size.height * 0.51f)
                            lineTo(size.width * 0.40f, size.height * 0.74f)
                            lineTo(size.width * 0.85f, size.height * 0.25f)
                        }
                        drawPath(path, colors.text, style = androidx.compose.ui.graphics.drawscope.Stroke(1.3.dp.toPx()))
                    })
                }
                Box(Modifier.width(8.dp))
                Text(label, style = SaltTheme.textStyles.main.copy(color = colors.text))
            }
        }
    }
}

@Composable
fun HoverColor(
    normal: Color,
    hover: Color,
    tooltip: String? = null,
    tooltipDelayMillis: Long = 0,
    content: @Composable (Color) -> Unit
) {
    var hoverEntry by remember { mutableStateOf<Any?>(null) }
    Box(
        Modifier
            .onPointerEvent(PointerEventType.Enter) { hoverEntry = Any() }
            .onPointerEvent(PointerEventType.Exit) { hoverEntry = null }
    ) {
        val entry = hoverEntry
        content(if (entry != null) hover else normal)
        if (entry != null && tooltip != null) {
            var tooltipVisible by remember(entry, tooltip, tooltipDelayMillis) {
                mutableStateOf(tooltipDelayMillis <= 0)
            }
            if (!tooltipVisible) {
                LaunchedEffect(entry, tooltip, tooltipDelayMillis) {
                    delay(tooltipDelayMillis)
                    tooltipVisible = true
                }
            }
            if (tooltipVisible) StatsTooltip(TooltipData(tooltip, "", "", 0f, 0f), controlTooltipPosition)
        }
    }
}

@Composable
fun IconAction(
    path: String,
    label: String,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    buttonSize: Dp = 34.dp,
    iconSize: Dp = 19.dp,
    tooltip: String? = label
) {
    val colors = LocalStatsColors.current
    HoverColor(Color.Transparent, colors.hover, tooltip) { background ->
        Surface(
            onClick = onClick,
            modifier = modifier.size(buttonSize).semantics { contentDescription = label },
            shape = AppShape(8.dp),
            color = background
        ) {
            Box(Modifier.size(buttonSize), contentAlignment = Alignment.Center) {
                AppIcon(path, tint, iconSize = iconSize)
            }
        }
    }
}

@Composable
fun TextAction(
    path: String,
    label: String,
    tint: Color,
    onClick: () -> Unit
) {
    val colors = LocalStatsColors.current
    HoverColor(Color.Transparent, colors.hover) { background ->
        Surface(
            onClick = onClick,
            modifier = Modifier.height(34.dp),
            shape = AppShape(8.dp),
            color = background
        ) {
            Row(
                Modifier.fillMaxHeight().padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AppIcon(path, colors.muted, iconSize = 19.dp)
                Text(label, style = AppType.action.copy(color = tint))
            }
        }
    }
}

@Composable
fun SegmentedControl(
    options: List<SegmentOption>,
    selected: String,
    onSelected: (String) -> Unit,
    iconOnly: Boolean = false
) {
    val colors = LocalStatsColors.current
    Surface(
        modifier = Modifier.height(ControlHeight),
        color = colors.controlBackground,
        shape = AppShape(8.dp)
    ) {
        Row(
            Modifier.fillMaxHeight().padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            options.forEach { option ->
                val active = option.key == selected
                HoverColor(
                    if (active) colors.selectedControlBackground else Color.Transparent,
                    if (active) colors.selectedControlBackground else colors.hover,
                    tooltip = null
                ) { background ->
                    val foreground = if (active) colors.text else colors.muted
                    BasicButton(
                        onClick = { onSelected(option.key) },
                        modifier = Modifier.height(ControlHeight - 6.dp)
                            .then(if (iconOnly) Modifier.width(32.dp) else Modifier)
                            .semantics {
                                contentDescription = option.tooltip ?: option.label.orEmpty()
                                this.selected = active
                            },
                        shape = AppShape(5.dp),
                        colors = ButtonColors(background, foreground, background, colors.muted),
                        border = if (active) BorderStroke(1.dp, SolidColor(colors.line)) else null,
                        contentPadding = PaddingValues(horizontal = if (iconOnly) 7.dp else 8.dp)
                    ) {
                        option.icon?.let { AppIcon(it, foreground, iconSize = 17.dp) }
                        if (!iconOnly && option.label != null) {
                            Text(option.label, style = AppType.tiny.copy(color = foreground))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SelectBox(
    label: String,
    options: List<Pair<String, String>>,
    selected: String? = null,
    onSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
    minWidth: Dp = 0.dp,
    fixedWidth: Dp? = null
) {
    val colors = LocalStatsColors.current
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val optionTextStyle = LocalTextStyle.current.merge(AppType.bodySmall)
    val longestTextPx = remember(options, optionTextStyle) {
        options.maxOfOrNull { measurer.measure(it.second, optionTextStyle).size.width } ?: 0
    }
    val optionWidth = with(density) {
        (longestTextPx + 20.dp.toPx()).toDp()
    }.coerceAtLeast(132.dp)
    val naturalMenuWidth = optionWidth + 12.dp
    var triggerWidthPx by remember { mutableStateOf(0) }
    val triggerWidthDp = with(density) { triggerWidthPx.toDp() }
    val menuWidth = if (triggerWidthPx > 0) {
        minOf(triggerWidthDp, naturalMenuWidth)
    } else {
        naturalMenuWidth
    }
    var expanded by remember { mutableStateOf(false) }
    val exiting = LocalStatsPageExiting.current
    LaunchedEffect(exiting) { if (exiting) expanded = false }
    var anchorBounds by remember { mutableStateOf<IntRect?>(null) }
    Box(
        modifier.onGloballyPositioned {
            val bounds = it.boundsInWindow()
            triggerWidthPx = it.size.width
            anchorBounds = IntRect(
                bounds.left.roundToInt(),
                bounds.top.roundToInt(),
                bounds.right.roundToInt(),
                bounds.bottom.roundToInt()
            )
        }
    ) {
        BasicButton(
            onClick = { expanded = true },
            modifier = Modifier.height(ControlHeight)
                .then(if (fixedWidth != null) Modifier.width(fixedWidth) else Modifier),
            shape = AppShape(8.dp),
            colors = ButtonColors(colors.controlBackground, colors.text, colors.controlBackground, colors.muted),
            contentPadding = PaddingValues(0.dp)
        ) {
            Row(
                Modifier
                    .fillMaxHeight()
                    .then(when {
                        fixedWidth != null -> Modifier.fillMaxWidth()
                        minWidth > 0.dp -> Modifier.widthIn(min = minWidth)
                        else -> Modifier
                    })
                    .padding(
                        start = if (fixedWidth != null) 10.dp else 12.dp,
                        end = if (fixedWidth != null) 6.dp else 8.dp
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    label,
                    modifier = if (fixedWidth != null) Modifier.weight(1f) else Modifier,
                    style = AppType.bodySmall.copy(color = colors.text),
                    maxLines = if (fixedWidth != null) 1 else Int.MAX_VALUE
                )
                Box(Modifier.width(if (fixedWidth != null) 4.dp else 8.dp))
                AppIcon(
                    IconPaths.KeyboardArrowDown,
                    colors.muted,
                    iconSize = 24.dp
                )
            }
        }
        if (expanded && !exiting) {
            val anchor = anchorBounds
            if (anchor != null) {
                Popup(
                    popupPositionProvider = remember(anchor, density) {
                        SelectMenuPositionProvider(anchor, with(density) { 4.dp.roundToPx() })
                    },
                    onDismissRequest = { expanded = false },
                    properties = PopupProperties(focusable = true, dismissOnClickOutside = true)
                ) {
                    FloatingGlassContainer(
                        modifier = Modifier.width(menuWidth),
                        cornerRadius = 9.dp,
                        fallbackColor = colors.background,
                        fallbackBorder = BorderStroke(1.dp, SolidColor(colors.line)),
                        fallbackShadow = 4.dp
                    ) {
                        Box(Modifier.padding(6.dp)) {
                            Column(
                                Modifier
                                    .heightIn(max = 320.dp)
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                options.forEach { (value, text) ->
                                    val isSelected = value == selected
                                    HoverColor(
                                        if (isSelected) colors.controlBackground else Color.Transparent,
                                        colors.hover
                                    ) { background ->
                                        BasicButton(
                                            onClick = {
                                                expanded = false
                                                onSelected(value)
                                            },
                                            modifier = Modifier.fillMaxWidth().height(ControlHeight)
                                                .semantics { this.selected = isSelected },
                                            shape = AppShape(5.dp),
                                            colors = ButtonColors(background, colors.text, background, colors.muted),
                                            contentPadding = PaddingValues(horizontal = 10.dp)
                                        ) {
                                            Text(
                                                text,
                                                modifier = Modifier.fillMaxWidth(),
                                                maxLines = 1,
                                                style = AppType.bodySmall.copy(color = colors.text)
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
    }
}

private class SelectMenuPositionProvider(
    private val anchor: IntRect,
    private val gapPx: Int,
    private val alignEnd: Boolean = false,
    private val alignCenter: Boolean = false
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
    ): IntOffset {
        var x = when {
            alignCenter -> (anchor.left + anchor.right - popupContentSize.width) / 2
            alignEnd -> anchor.right - popupContentSize.width
            else -> anchor.left
        }
        var y = anchor.bottom + gapPx
        if (y + popupContentSize.height > windowSize.height) {
            y = anchor.top - popupContentSize.height - gapPx
        }
        x = x.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
        y = y.coerceIn(0, (windowSize.height - popupContentSize.height).coerceAtLeast(0))
        return IntOffset(x, y)
    }
}

@Composable
fun SectionHeading(
    icon: String,
    title: String,
    caption: String? = null,
    controlsGap: Dp = 12.dp,
    headingHeight: Dp = 42.dp,
    titleStyle: TextStyle = AppType.sectionTitle,
    controls: @Composable () -> Unit
) {
    val colors = LocalStatsColors.current
    val heading: @Composable () -> Unit = {
        Column {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AppIcon(icon, colors.muted, iconSize = 19.dp)
                Text(title, style = titleStyle.copy(color = colors.text))
            }
            if (caption != null) {
                Text(
                    caption,
                    modifier = Modifier.padding(top = 7.dp),
                    style = AppType.bodySmall.copy(color = colors.muted)
                )
            }
        }
    }
    val actions: @Composable () -> Unit = {
        Row(
            horizontalArrangement = Arrangement.spacedBy(controlsGap),
            verticalAlignment = Alignment.CenterVertically
        ) {
            controls()
        }
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = headingHeight),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.weight(1f, fill = false)) { heading() }
        actions()
    }
}

@Composable
fun SummaryStrip(
    columnCount: Int,
    modifier: Modifier = Modifier,
    content: @Composable (itemWidth: Dp) -> Unit
) {
    val colors = LocalStatsColors.current
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val itemWidth = (maxWidth - 8.dp) / columnCount
        SaltCard(
            modifier = Modifier.fillMaxWidth(),
            shape = AppShape(15.dp),
            color = colors.cardBackground,
            border = BorderStroke(1.dp, SolidColor(colors.line))
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 23.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    content(itemWidth)
                }
            }
        }
    }
}

@Composable
fun VerticalRule(color: Color, height: Dp) {
    Box(Modifier.width(1.dp).height(height).drawWith { drawRect(color = color) })
}

data class TooltipData(
    val title: String,
    val label: String,
    val value: String,
    val x: Float,
    val y: Float
)

internal class FixedPositionProvider(
    private val position: IntOffset,
    private val gap: Int
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: androidx.compose.ui.unit.IntRect,
        windowSize: androidx.compose.ui.unit.IntSize,
        layoutDirection: androidx.compose.ui.unit.LayoutDirection,
        popupContentSize: androidx.compose.ui.unit.IntSize
    ): IntOffset {
        return IntOffset(
            UiGeometry.popupAxis(anchorBounds.left, position.x, popupContentSize.width, windowSize.width, gap),
            UiGeometry.popupAxis(anchorBounds.top, position.y, popupContentSize.height, windowSize.height, gap)
        )
    }
}

// A control tooltip must leave its trigger clickable, including in a short viewport.
private val controlTooltipPosition = object : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize,
                                   layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        val x = anchorBounds.left.coerceIn(0, maxX)
        val above = anchorBounds.top - popupContentSize.height
        if (anchorBounds.bottom <= maxY) return IntOffset(x, anchorBounds.bottom)
        if (above >= 0) return IntOffset(x, above)
        val beside = if (anchorBounds.right <= maxX) anchorBounds.right else anchorBounds.left - popupContentSize.width
        return IntOffset(beside.coerceIn(0, maxX), anchorBounds.top.coerceIn(0, maxY))
    }
}

@Composable
fun StatsTooltip(data: TooltipData?, positionProvider: PopupPositionProvider? = null) {
    if (data == null) return
    val colors = LocalStatsColors.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val position = IntOffset(data.x.toInt(), data.y.toInt())
    Popup(popupPositionProvider = positionProvider ?: FixedPositionProvider(position, with(density) { 14.dp.roundToPx() })) {
        FloatingGlassContainer(
            cornerRadius = 10.dp,
            fallbackColor = colors.tooltipBackground,
            fallbackBorder = null,
            fallbackShadow = 8.dp,
            isTooltip = true
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                Text(
                    data.title,
                    style = AppType.bodySmall.copy(color = colors.tooltipText)
                )
                if (data.label.isNotEmpty()) {
                Box(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        data.label,
                        style = AppType.bodySmall.copy(color = colors.tooltipText.copy(alpha = 0.7f))
                    )
                    Text(
                        data.value,
                        style = AppType.bodySmall.copy(color = colors.tooltipText)
                    )
                }
                }
            }
        }
    }
}

@Composable
internal fun FloatingGlassContainer(
    cornerRadius: Dp,
    fallbackColor: Color,
    fallbackBorder: BorderStroke?,
    fallbackShadow: Dp,
    isTooltip: Boolean = false,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val glassSource = LocalStatsGlassSource.current
    val shape = if (glassSource != null && HostSaltGlass.popupSharesHostCanvas) {
        remember(cornerRadius) { HostSaltGlass.createShape(cornerRadius) }
    } else null
    if (glassSource != null && shape != null) {
        val colors = LocalStatsColors.current
        val borderColor = if (isTooltip) colors.tooltipText.copy(alpha = 0.06f) else null
        Box(modifier) {
            if (!isTooltip) {
                val shadow = HostSaltGlass.menuShadow(shape, colors.isDark, LocalGraphicsContext.current)
                    ?: Modifier.shadow(fallbackShadow, shape, clip = false)
                Box(Modifier.matchParentSize().then(shadow))
            }
            // Constrain the backdrop's expanded sampling area to the same outline as the menu.
            // Keep text out of the glass tone filter and the shadow outside both clips.
            Box(Modifier.matchParentSize().clip(shape).hostGlass(glassSource, shape, borderColor))
            Box(Modifier.clip(shape)) { content() }
        }
    } else {
        Surface(
            modifier = modifier,
            shape = AppShape(cornerRadius),
            color = fallbackColor,
            border = fallbackBorder,
            shadowElevation = fallbackShadow,
            content = content
        )
    }
}
