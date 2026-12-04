package com.jethuit.spw.listenstats.ui

/** Navigation decisions independent of Compose, the host route, and the spring implementation. */
internal object StatsNavigationStateMachine {
    class OpenTicket

    sealed interface Page {
        data object Hidden : Page
        data object Entering : Page
        data object Visible : Page
        data object ExitingBack : Page
        data class ExitingCover(val nativeTransition: Boolean) : Page
    }

    // An open awaiting the host may coexist with a running exit. The exit can
    // finish before the host confirms without abandoning that open request.
    sealed interface Opening {
        val request: OpenTicket
        data class PreparingOpen(override val request: OpenTicket) : Opening
        data class AwaitingLeaveGuard(override val request: OpenTicket) : Opening
    }

    data class State(
        val page: Page = Page.Hidden,
        val opening: Opening? = null,
        val motionTicket: Long = 0L,
        val navigationTicket: Long = 0L
    ) {
        val visible: Boolean get() = page != Page.Hidden
        val closing: Boolean get() = page == Page.ExitingBack || page is Page.ExitingCover
        val canRequestOpen: Boolean get() = !visible || closing
        val canRestoreForward: Boolean get() = !visible || page == Page.ExitingBack
    }

    sealed interface Event {
        data class RequestOpen(val request: OpenTicket, val forwardReturn: Boolean) : Event
        data class Prepared(val request: OpenTicket) : Event
        data class LeaveGuardAccepted(val request: OpenTicket) : Event
        data class OpenFailed(val request: OpenTicket) : Event
        data object CancelOpen : Event
        data object NavigatorChanged : Event
        data object Show : Event
        data class Back(val animate: Boolean) : Event
        data class HostNavigated(val animate: Boolean, val nativeTransition: Boolean, val preserveForward: Boolean) : Event
        data class SpringFinished(val ticket: Long, val exiting: Boolean) : Event
        data object Stop : Event
    }

    enum class ForwardHistory { Preserve, Clear, Remember }
    data class Transition(val state: State, val forwardHistory: ForwardHistory = ForwardHistory.Preserve)

    fun transition(state: State, event: Event): Transition = when (event) {
        is Event.RequestOpen -> {
            val allowed = if (event.forwardReturn) state.canRestoreForward else state.canRequestOpen
            Transition(if (allowed) state.copy(opening = Opening.PreparingOpen(event.request)) else state)
        }
        is Event.Prepared -> {
            val opening = state.opening
            Transition(if (opening is Opening.PreparingOpen && opening.request === event.request) {
                state.copy(opening = Opening.AwaitingLeaveGuard(event.request))
            } else state)
        }
        is Event.LeaveGuardAccepted -> {
            val opening = state.opening
            if (opening is Opening.AwaitingLeaveGuard && opening.request === event.request) show(state)
            else Transition(state)
        }
        is Event.OpenFailed -> Transition(if (state.opening?.request === event.request) state.cancelOpen() else state)
        Event.CancelOpen -> Transition(state.cancelOpen())
        Event.NavigatorChanged -> Transition(state.cancelOpen(), ForwardHistory.Clear)
        Event.Show -> show(state)
        is Event.Back -> back(state, event.animate)
        is Event.HostNavigated -> navigate(state, event)
        is Event.SpringFinished -> Transition(springFinished(state, event))
        Event.Stop -> Transition(state.cancelOpen().moveTo(Page.Hidden), ForwardHistory.Clear)
    }

    private fun show(state: State): Transition =
        Transition(state.cancelOpen().moveTo(Page.Entering), ForwardHistory.Clear)

    private fun back(state: State, animate: Boolean): Transition = when (state.page) {
        Page.Hidden -> Transition(state.cancelOpen())
        is Page.ExitingCover -> Transition(state)
        Page.ExitingBack -> Transition(if (animate) state.cancelOpen() else state.cancelOpen().moveTo(Page.Hidden))
        Page.Entering, Page.Visible -> Transition(
            state.cancelOpen().moveTo(if (animate) Page.ExitingBack else Page.Hidden), ForwardHistory.Remember
        )
    }

    private fun navigate(state: State, event: Event.HostNavigated): Transition {
        val history = if (event.preserveForward) ForwardHistory.Preserve else ForwardHistory.Clear
        if (!state.visible) return Transition(state, history)
        val canceled = state.cancelOpen()
        if (!event.animate) return Transition(canceled.moveTo(Page.Hidden), history)
        val next = Page.ExitingCover(event.nativeTransition)
        val covered = if (canceled.page is Page.ExitingCover) canceled.copy(page = next) else canceled.moveTo(next)
        return Transition(covered.copy(navigationTicket = covered.navigationTicket + 1), history)
    }

    private fun springFinished(state: State, event: Event.SpringFinished): State = when {
        event.ticket != state.motionTicket -> state
        event.exiting && state.closing -> state.moveTo(Page.Hidden)
        !event.exiting && state.page == Page.Entering -> state.copy(page = Page.Visible)
        else -> state
    }

    private fun State.cancelOpen(): State = if (opening == null) this else copy(opening = null)

    private fun State.moveTo(page: Page): State = copy(page = page, motionTicket = motionTicket + 1)
}
