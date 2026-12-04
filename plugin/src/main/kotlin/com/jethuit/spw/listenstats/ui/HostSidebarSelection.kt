@file:OptIn(androidx.compose.runtime.InternalComposeApi::class)

package com.jethuit.spw.listenstats.ui

import androidx.compose.runtime.*
import com.jethuit.spw.listenstats.PluginLog
import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal val LocalUnmaskedSidebarStyle = staticCompositionLocalOf<Any?> { null }

/** A scoped style copy hides the underlying route's highlight while statistics owns the sidebar. */
class HostSidebarSelection(control: Method) {
    private val owner = control.declaringClass
    private val styleType = owner.declaredMethods.single {
        Modifier.isStatic(it.modifiers) && it.parameterTypes.toList() == listOf(Composer::class.java) &&
            !it.returnType.isPrimitive
    }.returnType
    @Suppress("UNCHECKED_CAST")
    val local = owner.declaredMethods.single { Modifier.isStatic(it.modifiers) && it.parameterCount == 0 &&
        it.returnType == ProvidableCompositionLocal::class.java }.invoke(null) as ProvidableCompositionLocal<Any?>
    private val constructor = styleType.declaredConstructors.single {
        val p = it.parameterTypes
        p.size == 10 && p[0].isEnum && p[1] == control.parameterTypes[6] &&
            p.slice(2..5).all { type -> type == Long::class.javaPrimitiveType } &&
            p[6].name == "androidx.compose.ui.text.TextStyle" && p[7] == p[6] &&
            p[8].name == "androidx.compose.ui.graphics.Shape" && p[9] == Boolean::class.javaPrimitiveType
    }.also { check(it.trySetAccessible()) }
    private fun getter(type: Class<*>) = styleType.declaredMethods.single {
        it.parameterCount == 0 && it.returnType == type && !Modifier.isStatic(it.modifiers)
    }
    private val mode = getter(constructor.parameterTypes[0])
    private val dimensions = getter(constructor.parameterTypes[1])
    private val shape = getter(constructor.parameterTypes[8])
    private val indicator = getter(Boolean::class.javaPrimitiveType!!)
    private val color = styleType.declaredMethods.single {
        it.parameterTypes.toList() == listOf(Boolean::class.javaPrimitiveType) && it.returnType == Long::class.javaPrimitiveType
    }
    private val text = styleType.declaredMethods.single {
        it.parameterTypes.toList() == listOf(Boolean::class.javaPrimitiveType) && it.returnType == constructor.parameterTypes[6]
    }
    private val background = styleType.declaredMethods.single {
        it.parameterTypes.toList() == listOf(Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType) &&
            it.returnType == Long::class.javaPrimitiveType
    }
    private val invokeContent = Class.forName("kotlin.jvm.functions.Function2", false, control.declaringClass.classLoader)
        .getMethod("invoke", Any::class.java, Any::class.java)

    private var reportedStyleFailure = false

    private fun unselected(original: Any): Any {
        check(styleType.isInstance(original))
        val normalColor = color.invoke(original, false)
        val normalText = text.invoke(original, false)
        val normalBackground = background.invoke(original, false, false)
        val hoverBackground = background.invoke(original, false, true)
        val result = constructor.newInstance(mode.invoke(original), dimensions.invoke(original),
            normalColor, normalColor, normalBackground, hoverBackground,
            normalText, normalText, shape.invoke(original), false)
        check(color.invoke(result, false) == normalColor && color.invoke(result, true) == normalColor &&
            text.invoke(result, false) == normalText && text.invoke(result, true) == normalText &&
            background.invoke(result, true, false) == normalBackground &&
            background.invoke(result, false, true) == hoverBackground && indicator.invoke(result) == false) {
            "Native sidebar style contract changed"
        }
        return result
    }

    @Composable
    fun Provider(values: Array<out ProvidedValue<*>>, content: Any,
                 showSidebar: Boolean = StatsEntryPlacement.showSidebar) {
        val styleIndex = values.indexOfFirst { it.compositionLocal === local }
        val original = values.getOrNull(styleIndex)?.value
        val active = showSidebar && StatsHostState.visible && !StatsHostState.closing
        val neutral = if (active && original != null) remember(original) {
            try {
                unselected(original)
            } catch (failure: Exception) {
                // This copy only hides a highlight. Keep the host's provider and its content alive.
                if (!reportedStyleFailure) {
                    reportedStyleFailure = true
                    PluginLog.error("Keeping original sidebar style; selection masking unavailable", failure)
                }
                null
            }
        } else null
        val effective = Array(values.size + 1) { index ->
            when {
                index == values.size -> LocalUnmaskedSidebarStyle provides original
                index == styleIndex && active && neutral != null -> local provides neutral
                else -> values[index]
            }
        }
        // Keep one provider/content group for both states so native lists and effects stay mounted.
        CompositionLocalProvider(*effective) {
            invokeContent.invoke(content, currentComposer, 0)
        }
    }
}
