@file:OptIn(androidx.compose.runtime.InternalComposeApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.jethuit.spw.listenstats.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.DrawModifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import com.jethuit.spw.listenstats.PluginLog
import com.xuncorp.spw.workshop.api.hook.ComposableHook
import com.xuncorp.spw.workshop.api.hook.UiHookCall
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.IdentityHashMap

/** SPW can draw both entries long after the incoming transition starts. Keep the old
 * composition and its saved state intact, but omit its pixels during a statistics exit. */
internal class HostEntryIsolation(
    val site: HostUiSite,
    private val content: Method,
    private val key: Field
) : ComposableHook() {
    // Compose compares remember keys by value. Match the instance tracked by mounted and coveredRoute.
    private class RouteIdentity(private val route: Any?) {
        override fun equals(other: Any?): Boolean = other is RouteIdentity && route === other.route
        override fun hashCode(): Int = System.identityHashCode(route)
    }

    private val mounted = IdentityHashMap<Any, Int>()
    private var reported = false

    fun contains(route: Any): Boolean = mounted.containsKey(route)

    @Composable
    override fun Content(call: UiHookCall) {
        val entry = checkNotNull(call.thisObject)
        val route = key.get(entry)
        val drawing = remember(RouteIdentity(route)) {
            object : DrawModifier {
                override fun ContentDrawScope.draw() {
                    if (route == null || StatsHostState.coveredRoute !== route) drawContent()
                }
            }
        }
        DisposableEffect(drawing) {
            if (!reported) {
                reported = true
                PluginLog.info("Native navigation entry isolation composed")
            }
            mounted[route] = (mounted[route] ?: 0) + 1
            onDispose {
                val count = mounted[route] ?: 0
                if (count <= 1) mounted.remove(route) else mounted[route] = count - 1
            }
        }
        Box(drawing, propagateMinConstraints = true) {
            content.invoke(entry, currentComposer, 0)
        }
    }
}
