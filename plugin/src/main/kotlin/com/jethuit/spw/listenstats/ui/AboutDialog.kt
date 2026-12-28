@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class, com.moriafly.salt.ui.UnstableSaltUiApi::class)

package com.jethuit.spw.listenstats.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.jethuit.spw.listenstats.PluginLog
import com.jethuit.spw.listenstats.PluginState
import com.jethuit.spw.listenstats.Prefs
import com.jethuit.spw.listenstats.updates.ReleasesUrl
import com.jethuit.spw.listenstats.updates.Updates
import com.moriafly.salt.ui.BasicButton
import com.moriafly.salt.ui.ButtonColors
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.SaltDynamicColors
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Switcher
import com.moriafly.salt.ui.rememberScrollState
import com.moriafly.salt.ui.verticalScroll
import java.awt.Desktop
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ProjectHomeUrl = "https://github.com/Jethuit/SPW-Listen-Stats"
private val ProjectLinks = listOf(
    "项目主页 ↗" to ProjectHomeUrl,
    "问题反馈 ↗" to "$ProjectHomeUrl/issues",
    "开源许可" to "$ProjectHomeUrl/blob/main/LICENSE"
)

@Composable
fun AboutButton(onClick: () -> Unit) {
    val colors = LocalStatsColors.current
    val updates = remember { Updates.current }
    val update by updates.notice.collectAsState()
    Box(Modifier.size(40.dp)) {
        BasicButton(
            onClick = onClick,
            modifier = Modifier.fillMaxSize().semantics {
                contentDescription = if (update.hasUpdate) "关于听歌统计，有可用更新" else "关于听歌统计"
            },
            size = ControlSize.Regular,
            shape = AppShape(8.dp),
            colors = ButtonColors(Color.Transparent, colors.text, Color.Transparent, colors.muted),
            contentPadding = PaddingValues(0.dp)
        ) { AppIcon(IconPaths.Info, colors.text, iconSize = 20.dp) }
        if (update.hasUpdate) {
            Box(Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 6.dp).size(6.dp)
                .drawWith { drawCircle(colors.accent) })
        }
    }
}

@Composable
fun AboutDialog(onClose: () -> Unit) {
    val theme = LocalStatsColors.current
    val colors = if (theme.isDark) theme.copy(
        background = Color(0xFF303030),
        controlBackground = Color(0xFF3C3C3C),
        line = Color(0xFF505050),
        muted = Color(0xFFB0B4B7),
        accent = Color(0xFF4CC2FF)
    ) else theme
    val body = AppType.body.copy(fontSize = 14.sp, color = colors.text)
    val secondary = AppType.bodySmall.copy(lineHeight = 17.sp, color = colors.muted)
    val scope = rememberCoroutineScope()
    val closeFocus = remember { FocusRequester() }
    var storeEdition by remember { mutableStateOf<Boolean?>(null) }
    var saving by remember { mutableStateOf(false) }
    var openingLink by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val updates = remember { Updates.current }
    val update by updates.notice.collectAsState()

    fun openLink(url: String) {
        if (openingLink) return
        openingLink = true
        scope.launch {
            val failure = withContext(Dispatchers.IO) {
                runCatching { Desktop.getDesktop().browse(URI(url)) }.exceptionOrNull()
            }
            if (failure != null) {
                PluginLog.error("opening project page failed", failure)
                error = "无法打开浏览器：$url"
            }
            openingLink = false
        }
    }

    LaunchedEffect(Unit) {
        runCatching { closeFocus.requestFocus() }
        storeEdition = withContext(Dispatchers.IO) { Prefs.microsoftStoreEdition() }
        if (storeEdition == null) error = "设置读取失败，请关闭后重试。"
    }

    fun savePreference(requested: Boolean) {
        if (storeEdition == null || saving) return
        saving = true
        error = null
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                Prefs.setMicrosoftStoreEdition(requested)
            }
            if (saved) {
                storeEdition = requested
                updates.preferenceChanged(requested)
            } else error = "设置保存失败，请重试。"
            saving = false
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            usePlatformDefaultWidth = false
        )
    ) {
        CompositionLocalProvider(LocalStatsGlassSource provides null, LocalStatsColors provides colors) {
            Surface(
                modifier = Modifier
                    .padding(16.dp)
                    .widthIn(max = 520.dp)
                    .heightIn(max = 656.dp)
                    .fillMaxWidth()
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                            onClose(); true
                        } else false
                    }
                    .focusProperties { canFocus = false; onExit = { cancelFocusChange() } }
                    .focusTarget(),
                color = colors.background,
                shape = AppShape(10.dp),
                border = BorderStroke(1.dp, SolidColor(colors.line))
            ) {
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 34.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        StatsText("关于听歌统计", Modifier.weight(1f), style = body.copy(
                            fontSize = 20.sp, lineHeight = 29.sp, fontWeight = FontWeight.Bold
                        ))
                        StatsText("v${PluginState.pluginVersion.removePrefix("v")}", style = secondary)
                    }
                    Column(
                        Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(Modifier.padding(end = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                StatsText("作者", style = body.copy(color = colors.muted))
                                StatsText("Jethuit", style = body)
                            }
                            StatsText("QQ交流群：1051086957", style = body)
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ProjectLinks.forEach { (label, url) ->
                                AboutAction(label, enabled = !openingLink, link = true) { openLink(url) }
                            }
                        }
                        Box(Modifier.fillMaxWidth().padding(vertical = 12.dp).height(1.dp).background(colors.line))
                        val enabled = storeEdition != null && !saving
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 34.dp)
                                .toggleable(
                                    value = storeEdition == true,
                                    interactionSource = null,
                                    indication = null,
                                    enabled = enabled,
                                    role = Role.Switch,
                                    onValueChange = ::savePreference
                                ),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                StatsText("自动检查更新", style = body)
                                StatsText("每天检查一次，检查失败时不打扰", style = secondary)
                            }
                            val palette = SaltTheme.colors.copy(highlight = colors.accent)
                            SaltTheme(configs = SaltTheme.configs, dynamicColors = SaltDynamicColors(palette, palette)) {
                                Switcher(state = storeEdition == true)
                            }
                        }
                        val time = remember(update.checkedAt) {
                            if (update.checkedAt > 0) DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                                .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(update.checkedAt))
                            else "尚无记录"
                        }
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            StatsText("上次成功检查：$time", Modifier.padding(end = 12.dp),
                                style = body.copy(color = colors.muted))
                            StatsText(when {
                                update.checking -> "正在检查…"
                                update.error -> "检查失败"
                                update.hasUpdate -> update.releaseVersion?.let { "有可用更新 v$it" } ?: "有可用更新"
                                update.checkedAt > 0 -> "已是最新版本"
                                else -> "尚未检查"
                            }, style = body.copy(color = when {
                                update.checking -> colors.muted
                                update.error -> colors.danger
                                update.hasUpdate -> colors.accent
                                else -> colors.text
                            }))
                        }
                        if (update.error && !update.checking) {
                            StatsText(update.message, style = secondary.copy(color = colors.danger))
                        }
                        error?.let { StatsText(it, style = secondary.copy(color = colors.danger)) }
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.line))
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FlowRow(
                            Modifier.padding(end = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            AboutAction("检查更新", enabled = !update.checking, onClick = updates::checkManually)
                            AboutAction("前往下载", enabled = !openingLink) {
                                openLink(if (update.hasUpdate) update.releaseUrl else "$ReleasesUrl/latest")
                            }
                        }
                        AboutAction("关闭", Modifier.focusRequester(closeFocus), primary = true, onClick = onClose)
                    }
                }
            }
        }
    }
}

@Composable
private fun AboutAction(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    link: Boolean = false,
    primary: Boolean = false,
    onClick: () -> Unit
) {
    val colors = LocalStatsColors.current
    val background = when {
        link -> Color.Transparent
        primary -> colors.accent
        else -> colors.controlBackground
    }
    val text = when {
        !enabled -> colors.muted
        link -> colors.accent
        primary -> Color.White
        else -> colors.text
    }
    BasicButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 34.dp),
        enabled = enabled,
        size = ControlSize.Small,
        shape = CircleShape,
        colors = ButtonColors(background, text, background, colors.muted),
        contentPadding = PaddingValues(horizontal = if (link) 8.dp else 16.dp, vertical = 6.dp)
    ) {
        StatsText(label, style = AppType.action.copy(color = text, fontWeight = FontWeight.Medium))
    }
}
