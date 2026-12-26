package com.jethuit.spw.listenstats.ui

import com.jethuit.spw.listenstats.PluginState

/** One diagnostic read uses the same reflected bridge and distinguishes preparation from registration. */
internal data class HostCapabilitySnapshot(
    val discovery: String,
    val targets: HostUiTargets?,
    val warnings: List<String>,
    val songPlayback: String,
    val queueNotification: String,
    val glass: String
) {
    fun diagnosticText(): String = listOf(
        "hostUiDiscovery=$discovery; hostUiTargets=${targets ?: "unavailable"}",
        "hostCapabilityWarnings=$warnings",
        "entryIsolationRegistered=${"entry-isolation" in PluginState.registeredHooks}",
        "pageTransition=" + when {
            targets == null -> "inactive"
            "page-transition" in PluginState.registeredHooks -> "native"
            "page" in PluginState.registeredHooks -> "layer fade"
            else -> "inactive"
        },
        songPlayback,
        "queueNotification=$queueNotification",
        glass
    ).joinToString("\n")

    companion object {
        fun capture(bridge: HostUiBridge? = HostUiRuntime.current, discovery: String = PluginState.discoveryStatus): HostCapabilitySnapshot {
            val prepared = bridge?.queueNotifications
            val queueWarning = bridge?.targets?.queueNotificationWarning
            val registrationFailure = bridge?.registrationFailures?.get("queue-notification")
            val queue = when {
                bridge == null -> "inactive"
                prepared != null && QueueNotificationHooks.isRegistered(prepared) -> "registered"
                registrationFailure != null -> "unavailable($registrationFailure); fallback=native"
                prepared != null -> "prepared"
                else -> {
                    val reason = queueWarning ?: bridge.warnings.firstOrNull { it.startsWith("queue notification reflection:") }
                        ?: "no structural target"
                    "unavailable($reason); fallback=native"
                }
            }
            return HostCapabilitySnapshot(
                discovery = discovery,
                targets = bridge?.targets,
                warnings = bridge?.warnings.orEmpty() + listOfNotNull(queueWarning),
                songPlayback = bridge?.songPlayback?.diagnostics() ?: "singleSongTarget=inactive; insertNextTarget=inactive",
                queueNotification = queue,
                glass = HostSaltGlass.diagnostics()
            )
        }
    }
}
