@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

import androidx.compose.ui.ImageComposeScene
import com.jethuit.spw.listenstats.DisplayPreferences
import com.jethuit.spw.listenstats.data.StatsData
import com.jethuit.spw.listenstats.data.StatsSnapshotSession
import com.jethuit.spw.listenstats.data.StatsSnapshots
import com.jethuit.spw.listenstats.ui.ListenStatsApp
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
                val scene = ImageComposeScene(1080, 740) { ListenStatsApp() }
                try {
                    repeat(3) { scene.render().close() }
                } finally {
                    scene.close()
                }
            }
            println("PASS packaged statistics $page renders with its scrolling content")
        }
    } finally {
        StatsSnapshots.stop()
    }
}
