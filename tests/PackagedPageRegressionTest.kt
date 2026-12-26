@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, com.moriafly.salt.ui.UnstableSaltUiApi::class)

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.dp
import com.jethuit.spw.listenstats.DisplayPreferences
import com.jethuit.spw.listenstats.PluginState
import com.jethuit.spw.listenstats.data.ListeningEvent
import com.jethuit.spw.listenstats.data.ListeningEvents
import com.jethuit.spw.listenstats.data.ListeningSpan
import com.jethuit.spw.listenstats.data.StatsData
import com.jethuit.spw.listenstats.data.StatsSnapshotSession
import com.jethuit.spw.listenstats.data.StatsSnapshots
import com.jethuit.spw.listenstats.data.TrackMeta
import com.jethuit.spw.listenstats.ui.DarkStatsColors
import com.jethuit.spw.listenstats.ui.FloatingGlassContainer
import com.jethuit.spw.listenstats.ui.HostAppearance
import com.jethuit.spw.listenstats.ui.HostBytecodeIndex
import com.jethuit.spw.listenstats.ui.HostCapabilitySnapshot
import com.jethuit.spw.listenstats.ui.HostTargetCache
import com.jethuit.spw.listenstats.ui.HostUiBridge
import com.jethuit.spw.listenstats.ui.HostUiDiscovery
import com.jethuit.spw.listenstats.ui.HostUiRuntime
import com.jethuit.spw.listenstats.ui.HostSaltGlass
import com.jethuit.spw.listenstats.ui.LocalStatsColors
import com.jethuit.spw.listenstats.ui.LocalStatsGlassSource
import com.jethuit.spw.listenstats.ui.StatsHostState
import com.jethuit.spw.listenstats.ui.StatsPageFrame
import com.jethuit.spw.listenstats.ui.StatsPageLayers
import com.jethuit.spw.listenstats.ui.StatsTooltip
import com.jethuit.spw.listenstats.ui.TooltipData
import com.jethuit.spw.listenstats.ui.hostGlass
import com.jethuit.spw.listenstats.ui.hostGlassSource
import com.jethuit.spw.listenstats.ui.rememberHostGlassSource
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.ScrollState
import com.moriafly.salt.ui.rememberScrollState
import com.moriafly.salt.ui.verticalScroll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.SwingUtilities

fun main(args: Array<String>) = runBlocking {
    val archive = Path.of(args[0])
    val version = args[1]
    val bridge = checkArchiveContract(archive, version, Path.of(args[2]))
    HostUiRuntime.activate(bridge).use {
        checkFirstDraw()
        if (hostGlassStyle(Composer::class.java.classLoader) != null) checkGlassTooltip()
        checkMouseWheel()
    }
    println("PASS SPW $version archive contract; read-only discovery and offscreen rendering exercised")
}

private fun checkArchiveContract(archive: Path, version: String, scratch: Path): HostUiBridge {
    val hostLoader = Composer::class.java.classLoader
    check(hostLoader !== HostUiBridge::class.java.classLoader) { "Host and package were loaded in the same class loader" }
    check(Files.isSameFile(HostBytecodeIndex.source(Composer::class.java), archive)) { "Compose came from a different host" }
    val index = HostBytecodeIndex.read(archive)
    val targets = HostUiDiscovery.discover(index)
    val bridge = HostUiBridge(targets, hostLoader) { HostAppearance() }
    check(targets.transitions.size == 3 && targets.transitions.distinct().size == 3)
    check(targets.caption != null && bridge.caption != null) { "Caption discovery or reflection failed: ${bridge.warnings}" }
    check(targets.sidebar != null && bridge.sidebarSelection != null) { "Sidebar discovery or reflection failed: ${bridge.warnings}" }
    check(targets.theme != null && bridge.warnings.none { it.startsWith("theme reflection:") }) {
        "Theme discovery or reflection failed: ${bridge.warnings}"
    }
    check((bridge.queueNotifications != null) == (targets.queueNotification != null)) {
        "Discovered queue notification could not be prepared"
    }

    val capabilities = HostCapabilitySnapshot.capture(bridge, "archive contract")
    check(capabilities.targets == targets)
    if (targets.queueNotification != null) {
        check(capabilities.queueNotification == "prepared")
    } else {
        check(capabilities.queueNotification.startsWith("unavailable(") &&
            capabilities.queueNotification.endsWith("fallback=native"))
    }
    if (version.startsWith("1.19.") || version.startsWith("1.20.")) {
        check(capabilities.songPlayback == "singleSongTarget=available; insertNextTarget=available") {
            "Playback/insert-next signatures changed: ${capabilities.songPlayback}"
        }
    }
    val glassStyle = hostGlassStyle(hostLoader)
    check(capabilities.glass.startsWith(if (glassStyle != null) "glassHandles=available;" else "glassHandles=unavailable(") &&
        capabilities.glass.endsWith("glassStyle=${glassStyle ?: "unavailable"}")) {
        "Glass binding disagrees with the host material: ${capabilities.glass}"
    }

    val cache = HostTargetCache(scratch.resolve("host-targets.json"), "archive-contract")
    val identity = checkNotNull(cache.identity(archive))
    if (bridge.cacheable) {
        cache.publish(cache.prepare(identity, targets))
        val cached = checkNotNull(cache.read(identity)) { "Prepared host targets could not be read" }
        check(cached == targets) { "Cached host targets diverge from discovery" }
        check((HostUiBridge(cached, hostLoader) { HostAppearance() }.queueNotifications != null) ==
            (targets.queueNotification != null)) { "Cached queue notification could not be prepared" }
    }
    println("PASS archive SHA-256=${identity.digest}; containing layer, navigation, transition, caption, sidebar and theme signatures")
    println("CAPABILITIES ${capabilities.songPlayback}; ${capabilities.queueNotification}; ${capabilities.glass}")
    return bridge
}

private fun hostGlassStyle(loader: ClassLoader): String? {
    val style = runCatching { Class.forName("com.moriafly.salt.ui.popup.PopupMenuStyle", false, loader) }
        .getOrNull() ?: return null
    val effect = style.methods.singleOrNull { it.name == "getGlassEffect" }
    if (effect?.returnType?.name == "com.moriafly.salt.ui.material.GlassEffect") return "GlassEffect.Regular"
    val hasLegacyGlass = runCatching {
        Class.forName("com.moriafly.salt.ui.popup.PopupMenuMaterial", false, loader).getField("Glass")
    }.isSuccess
    return "PopupMenuMaterial.Glass".takeIf { hasLegacyGlass }
}

private fun checkGlassTooltip() {
    SwingUtilities.invokeAndWait {
        check(HostSaltGlass.popupSharesHostCanvas)
        val scene = ImageComposeScene(400, 300) {
            val backdrop = checkNotNull(rememberHostGlassSource())
            val shape = checkNotNull(HostSaltGlass.createShape(10.dp))
            val source = Modifier.hostGlassSource(backdrop)
            val material = Modifier.hostGlass(backdrop, shape, borderColor = null)
            check(source != Modifier && material != Modifier) { "Glass binding did not create drawing modifiers" }
            CompositionLocalProvider(LocalStatsGlassSource provides backdrop, LocalStatsColors provides DarkStatsColors) {
                Box(Modifier.fillMaxSize().then(source)) {
                    StatsTooltip(TooltipData("Fixture", "听歌时长", "1分钟", 60f, 60f))
                }
                FloatingGlassContainer(9.dp, DarkStatsColors.background, null, 4.dp) {
                    Box(Modifier.size(96.dp, 190.dp))
                }
            }
        }
        try {
            repeat(3) { scene.render().close() }
        } finally {
            scene.close()
        }
    }
    println("PASS host glass drawing modifiers, dropdown surface and tooltip offscreen rendering")
}

private suspend fun checkFirstDraw() {
    val track = TrackMeta("fixture", "Fixture song", "Fixture artist", "Fixture album", "", 120_000L)
    val event = ListeningEvent("fixture", track, listOf(ListeningSpan(System.currentTimeMillis() - 60_000L, 60_000L)),
        libraryId = "9987af08-851b-46e3-9306-369fe8e19d06")
    val data = ListeningEvents.aggregate(StatsData.empty(databaseFound = true), listOf(event))
    val session = StatsSnapshotSession(read = { data },
        preferences = { DisplayPreferences(pageAnimations = false) })
    StatsSnapshots.start(session, initialize = {})
    try {
        withTimeout(5000) { while (session.latest == null) delay(10) }
        for (page in listOf("overview", "ranking")) {
            System.setProperty("spw.listenstats.startpage", page)
            SwingUtilities.invokeAndWait {
                StatsHostState.open()
                val scene = ImageComposeScene(1080, 740) { StatsPageLayers(hostContent = {}) }
                try {
                    check(PluginState.statisticsFirstDrawAt == null)
                    repeat(3) { scene.render().close() }
                    check(PluginState.statisticsFirstDrawAt != null) { "$page never completed its first draw" }
                } finally {
                    scene.close()
                    StatsHostState.close()
                }
            }
            println("PASS packaged statistics $page renders with its scrolling content")
        }
    } finally {
        System.clearProperty("spw.listenstats.startpage")
        StatsSnapshots.stop()
    }
}

private suspend fun checkMouseWheel() {
    lateinit var scene: ImageComposeScene
    lateinit var scroll: ScrollState
    SwingUtilities.invokeAndWait {
        scene = ImageComposeScene(400, 300) {
            SaltTheme {
                StatsPageFrame(onBack = {}) { insets ->
                    scroll = rememberScrollState()
                    Box(Modifier.fillMaxSize().verticalScroll(scroll)) {
                        Box(Modifier.padding(insets).height(900.dp))
                    }
                }
            }
        }
    }
    try {
        SwingUtilities.invokeAndWait {
            scene.render().close()
            check(scroll.value == 0 && scroll.maxValue > 0)
            scene.sendPointerEvent(PointerEventType.Scroll, Offset(200f, 180f), scrollDelta = Offset(0f, 3f))
        }
        withTimeout(3000) {
            while (scroll.value == 0) {
                delay(16)
                SwingUtilities.invokeAndWait { scene.render().close() }
            }
        }
        println("PASS mouse wheel moves packaged Salt UI scrolling content")
    } finally {
        SwingUtilities.invokeAndWait { scene.close() }
    }
}
