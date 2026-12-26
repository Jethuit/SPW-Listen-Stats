package com.jethuit.spw.listenstats.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import com.jethuit.spw.listenstats.PluginLog
import com.jethuit.spw.listenstats.PluginState
import com.jethuit.spw.listenstats.ui.StatsNavigationStateMachine.Event
import com.jethuit.spw.listenstats.ui.StatsNavigationStateMachine.ForwardHistory
import com.jethuit.spw.listenstats.ui.StatsNavigationStateMachine.Page
import kotlinx.coroutines.CompletableDeferred

enum class StatsExitMotion { Return, Navigate }

/** Host-composed statistics page. No separate AWT window and no floating overlay. */
object StatsHostState {
    private class Presenter(val dismissTopDialog: (() -> Boolean)?)

    // True only while the containing host-content wrapper is actually composed.
    var materialBridgeAvailable by mutableStateOf(false)
        internal set

    private var navigation by mutableStateOf(StatsNavigationStateMachine.State())
    private var presenter: Presenter? = null

    val visible: Boolean get() = navigation.visible
    val entering: Boolean get() = navigation.page == Page.Entering
    val closing: Boolean get() = navigation.closing
    val closeTicket: Long get() = navigation.motionTicket
    val exitMotion: StatsExitMotion get() = if (navigating) StatsExitMotion.Navigate else StatsExitMotion.Return
    val nativeNavigation: Boolean get() = (navigation.page as? Page.ExitingCover)?.nativeTransition ?: true
    val navigationTicket: Long get() = navigation.navigationTicket
    // One signal per accepted native navigation. Same-route plugin switches have no NavDisplay scene.
    internal var nativeCover: CompletableDeferred<Boolean>? = null
        private set
    internal var coveredRoute by mutableStateOf<Any?>(null, referentialEqualityPolicy())
        private set
    private val canAnimateClose: Boolean get() = visible && presenter != null
    val navigating: Boolean get() = navigation.page is Page.ExitingCover
    val revealHostOnExit: Boolean get() = !navigating
    internal val canRequestOpen: Boolean get() = navigation.canRequestOpen
    internal val canRestoreForward: Boolean get() = navigation.canRestoreForward

    /** Only a composed page can acknowledge completion; headless/unavailable pages close immediately. */
    fun attachPresenter(dismissTopDialog: (() -> Boolean)? = null): AutoCloseable {
        val current = Presenter(dismissTopDialog)
        presenter = current
        return AutoCloseable {
            if (presenter === current) {
                presenter = null
                // A completed exit can leave a newer open waiting for another tool.
                // Unexpected unmount while visible still cancels everything.
                if (visible) close()
            }
        }
    }

    fun open() { dispatch(Event.Show) }

    fun requestClose() {
        if (visible && !closing && presenter?.dismissTopDialog?.invoke() == true) return
        dispatch(Event.Back(canAnimateClose))
    }

    fun requestNavigation(nativeTransition: Boolean = true, preserveForward: Boolean = false,
                          outgoingRoute: Any? = null, destination: Any? = null) {
        if (visible) presenter?.dismissTopDialog?.invoke()
        val entries = HostUiRuntime.current?.entryContent
        coveredRoute = when {
            !canAnimateClose || !nativeTransition || destination == null -> null
            coveredRoute != null && coveredRoute != destination -> coveredRoute
            outgoingRoute != null && outgoingRoute != destination && entries?.contains(outgoingRoute) == true -> outgoingRoute
            else -> null
        }
        if (nativeTransition && canAnimateClose) {
            val mode = if (coveredRoute != null) "entry" else if ("page-transition" in PluginState.registeredHooks) "transition" else "layer"
            PluginLog.info("Statistics native exit: isolation=$mode")
        }
        dispatch(Event.HostNavigated(canAnimateClose, nativeTransition, preserveForward))
    }

    fun finishEnter(ticket: Long): Boolean = dispatch(Event.SpringFinished(ticket, exiting = false))

    fun finishClose(ticket: Long) {
        dispatch(Event.SpringFinished(ticket, exiting = true))
    }

    internal fun dispatch(event: Event): Boolean {
        val previous = navigation
        val (next, forwardHistory) = StatsNavigationStateMachine.transition(previous, event)
        when (forwardHistory) {
            ForwardHistory.Preserve -> Unit
            ForwardHistory.Clear -> StatsNavigationHooks.clearForwardReturn()
            ForwardHistory.Remember -> StatsNavigationHooks.rememberForwardReturn()
        }
        if (next === previous) return false
        if (next.page == Page.Entering && next.motionTicket != previous.motionTicket) {
            PluginState.statisticsFirstDrawAt = null
        }
        if (next.page !is Page.ExitingCover) {
            coveredRoute = null
            nativeCover = null
        } else if (next.navigationTicket != previous.navigationTicket) {
            nativeCover = if (coveredRoute == null && next.page.nativeTransition && "page-transition" in PluginState.registeredHooks) {
                CompletableDeferred()
            } else null
        }
        navigation = next
        return true
    }

    /** Forced teardown removes the page; no navigation is queued for later replay. */
    fun close() {
        // The EDT may run after PF4J has unloaded the plugin. Use only the existing
        // navigation state, without loading a new event or an animation class.
        try {
            presenter?.dismissTopDialog?.invoke()
        } finally {
            StatsNavigationHooks.clearForwardReturn()
            coveredRoute = null
            nativeCover = null
            navigation = navigation.stopped()
        }
    }

    fun consumeBack(): Boolean {
        if (!visible) return false
        requestClose()
        return true
    }
}
