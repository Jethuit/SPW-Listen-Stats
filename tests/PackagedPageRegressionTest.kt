@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

import androidx.compose.ui.ImageComposeScene
import com.jethuit.spw.listenstats.DisplayPreferences
import com.jethuit.spw.listenstats.PluginState
import com.jethuit.spw.listenstats.data.StatsData
import com.jethuit.spw.listenstats.data.StatsSnapshotSession
import com.jethuit.spw.listenstats.data.StatsSnapshots
import com.jethuit.spw.listenstats.ui.StatsHostState
import com.jethuit.spw.listenstats.ui.StatsOverlay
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
    } finally {
        StatsSnapshots.stop()
    }
}
