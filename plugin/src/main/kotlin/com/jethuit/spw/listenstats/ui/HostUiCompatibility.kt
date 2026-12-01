package com.jethuit.spw.listenstats.ui

import com.jethuit.spw.listenstats.updates.PluginVersion
import java.lang.invoke.MethodType
import java.lang.reflect.Modifier

class IncompatibleStatisticsUi(val guidance: String, cause: Throwable? = null) :
    IllegalStateException(guidance, cause)

object HostUiCompatibility {
    fun check(hostVersion: String, pluginLoader: ClassLoader, hostLoader: ClassLoader): String {
        val target = pluginLoader.getResourceAsStream("META-INF/listenstats-spw-series")
            ?.bufferedReader()?.use { it.readText().trim() }
        val hostSeries = PluginVersion.parse(hostVersion)?.series
        val guidance = "SPW ${hostSeries?.let { "$it.x" } ?: hostVersion} 的统计页面不可用，请选用对应宿主的安装包"
        if (target !in setOf("1.19", "1.20") || target != hostSeries) {
            throw IncompatibleStatisticsUi("$guidance（本包适配 SPW ${target?.let { "$it.x" } ?: "未声明"}）")
        }
        try {
            fun saltUi(name: String): Class<*> {
                val actual = Class.forName(name, false, pluginLoader)
                val hostClass = try { Class.forName(name, false, hostLoader) }
                catch (_: ClassNotFoundException) { null }
                check(if (target == "1.20") actual === hostClass
                    else hostClass == null && actual.classLoader === pluginLoader) {
                    "Unexpected Salt UI class origin: $name (${actual.protectionDomain.codeSource?.location})"
                }
                return actual
            }
            val theme = saltUi("com.moriafly.salt.ui.SaltTheme")
            checkMethod(theme, "getConfigs", "(Landroidx/compose/runtime/Composer;I)Lcom/moriafly/salt/ui/SaltConfigs;")
            val screen = saltUi("com.moriafly.salt.ui.screen.BasicScreenKt")
            checkMethod(screen, "BasicScreen", "(Lkotlin/jvm/functions/Function0;Landroidx/compose/ui/Modifier;" +
                "Ljava/lang/String;Ljava/lang/String;Lkotlin/jvm/functions/Function2;Landroidx/compose/foundation/layout/PaddingValues;" +
                "Lkotlin/jvm/functions/Function4;Lcom/moriafly/salt/ui/screen/BasicScreenStyle;Lkotlin/jvm/functions/Function4;" +
                "Landroidx/compose/runtime/Composer;II)V", static = true)
            val scroll = saltUi("com.moriafly.salt.ui.ScrollKt")
            checkMethod(scroll, "verticalScroll\$default", "(Landroidx/compose/ui/Modifier;Lcom/moriafly/salt/ui/ScrollState;" +
                "ZLandroidx/compose/foundation/gestures/FlingBehavior;ZILjava/lang/Object;)Landroidx/compose/ui/Modifier;", static = true)
            val flingOwner = if (target == "1.20") "AbstractScrollableNodeKt" else "ScrollableKt"
            val gestures = Class.forName("androidx.compose.foundation.gestures.$flingOwner", false, hostLoader)
            checkMethod(gestures, "getDefaultScrollMotionDurationScale", "()Landroidx/compose/ui/MotionDurationScale;", static = true)
            return "SPW $target.x; Salt UI=${theme.protectionDomain.codeSource?.location}"
        } catch (failure: ReflectiveOperationException) {
            throw IncompatibleStatisticsUi(guidance, failure)
        } catch (failure: IllegalStateException) {
            throw IncompatibleStatisticsUi(guidance, failure)
        } catch (failure: LinkageError) {
            throw IncompatibleStatisticsUi(guidance, failure)
        }
    }

    private fun checkMethod(owner: Class<*>, name: String, descriptor: String, static: Boolean = false) {
        val type = MethodType.fromMethodDescriptorString(descriptor, owner.classLoader)
        val method = owner.getDeclaredMethod(name, *type.parameterArray())
        check(Modifier.isPublic(method.modifiers) && Modifier.isStatic(method.modifiers) == static &&
            method.returnType == type.returnType()) { "Unexpected signature: ${owner.name}.$name$descriptor" }
    }
}
