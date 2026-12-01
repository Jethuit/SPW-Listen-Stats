@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, com.moriafly.salt.ui.UnstableSaltUiApi::class)

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.dp
import com.jethuit.spw.listenstats.DisplayPreferences
import com.jethuit.spw.listenstats.PluginState
import com.jethuit.spw.listenstats.data.StatsData
import com.jethuit.spw.listenstats.data.StatsSnapshotSession
import com.jethuit.spw.listenstats.data.StatsSnapshots
import com.jethuit.spw.listenstats.ui.StatsHostState
import com.jethuit.spw.listenstats.ui.StatsOverlay
import com.jethuit.spw.listenstats.ui.StatsPageFrame
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.ScrollState
import com.moriafly.salt.ui.rememberScrollState
import com.moriafly.salt.ui.verticalScroll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import javax.swing.SwingUtilities

fun main() = runBlocking {
    val session = StatsSnapshotSession(read = { StatsData.empty(databaseFound = true) },
        preferences = { DisplayPreferences(pageAnimations = false) })
    StatsSnapshots.start(session, initialize = {})
    try {
        withTimeout(5000) { while (session.latest == null) delay(10) }
        for (page in listOf("overview", "ranking")) {
            System.setProperty("spw.listenstats.startpage", page)
            SwingUtilities.invokeAndWait {
                StatsHostState.open()
                val scene = ImageComposeScene(1080, 740) { StatsOverlay() }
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
        checkMouseWheel()
    } finally {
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
