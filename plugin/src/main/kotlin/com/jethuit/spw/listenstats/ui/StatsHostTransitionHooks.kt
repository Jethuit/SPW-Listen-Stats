@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.jethuit.spw.listenstats.ui

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.snap
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam

/** Native incoming scenes cover statistics; their obsolete underlying scene must not reappear. */
object StatsHostTransitionHooks {
    val TARGET_CLASS: String get() = HostUiRuntime.require().targets.page.target.className

    fun register(addHook: (String, List<String>, MethodHook) -> AutoCloseable): AutoCloseable {
        val bridge = HostUiRuntime.require()
        val handles = HookHandles()
        try {
            for (target in bridge.transitions) {
                handles += addHook(target.name, target.parameters, object : MethodHook(50) {
                    override fun after(call: MethodHookParam) {
                        if (HostUiRuntime.current !== bridge || !bridge.acceptingActions) return
                        if (!StatsHostState.navigating || !StatsHostState.nativeNavigation) return
                        if (StatsHostState.coveredRoute != null) return
                        val original = call.result as? ContentTransform
                        if (call.isOriginalSkipped || call.throwable != null || original == null) {
                            StatsHostState.nativeCover?.complete(false)
                            return
                        }
                        call.setResult(ContentTransform(original.targetContentEnter, fadeOut(snap()),
                            original.targetContentZIndex, original.sizeTransform))
                        StatsHostState.nativeCover?.complete(true)
                    }
                })
            }
        } catch (failure: Throwable) {
            throw handles.registrationFailed(failure)
        }
        return handles
    }
}
