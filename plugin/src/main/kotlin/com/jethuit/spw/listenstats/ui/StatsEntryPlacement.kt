package com.jethuit.spw.listenstats.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jethuit.spw.listenstats.PluginSession
import com.jethuit.spw.listenstats.Prefs
import java.awt.EventQueue
import kotlinx.coroutines.*

/** One enable session owns the preference poll and both entry visibility states. */
internal class EntryPlacementSession(private val scope: CoroutineScope) : AutoCloseable {
    @Volatile private var alive = true
    private var sidebarRequested by mutableStateOf(false)
    private var sidebarReady by mutableStateOf(false)
    private var titlebarReady by mutableStateOf(false)
    private var poll: Job? = null
    val showSidebar: Boolean get() = alive && sidebarReady && (sidebarRequested || !titlebarReady)
    val showTitlebar: Boolean get() = alive && titlebarReady && !showSidebar

    fun start(read: () -> Boolean? = Prefs::sidebarEntry, intervalMillis: Long = 750,
              publish: ((() -> Unit) -> Unit) = { EventQueue.invokeLater(it) }) {
        check(poll == null && alive)
        poll = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val value = read()
                if (value != null) publish {
                    if (alive && scope.isActive) sidebarRequested = value
                }
                delay(intervalMillis)
            }
        }
    }

    fun installed(sidebar: Boolean, titlebar: Boolean): AutoCloseable {
        sidebarReady = sidebar
        titlebarReady = titlebar
        return AutoCloseable {
            sidebarReady = false
            titlebarReady = false
        }
    }

    override fun close() {
        alive = false
        poll?.cancel()
        sidebarReady = false
        titlebarReady = false
    }
}

object StatsEntryPlacement {
    private var standalone by mutableStateOf<EntryPlacementSession?>(null)
    private val current get() = PluginSession.current?.entryPlacement ?: standalone
    val showSidebar: Boolean get() = current?.showSidebar == true
    val showTitlebar: Boolean get() = current?.showTitlebar == true

    fun start(read: () -> Boolean? = Prefs::sidebarEntry, intervalMillis: Long = 750,
              publish: ((() -> Unit) -> Unit) = { EventQueue.invokeLater(it) }) {
        stop()
        standalone = EntryPlacementSession(CoroutineScope(SupervisorJob() + Dispatchers.IO)).also {
            it.start(read, intervalMillis, publish)
        }
    }

    fun installed(sidebar: Boolean, titlebar: Boolean): AutoCloseable =
        checkNotNull(current) { "Entry placement session not started" }.installed(sidebar, titlebar)

    fun stop() {
        standalone?.close()
        standalone = null
    }
}
