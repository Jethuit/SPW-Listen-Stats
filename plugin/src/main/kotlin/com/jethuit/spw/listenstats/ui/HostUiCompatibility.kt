package com.jethuit.spw.listenstats.ui

import java.lang.invoke.MethodType
import java.lang.reflect.Modifier

class IncompatibleStatisticsUi(val guidance: String, cause: Throwable? = null) :
    IllegalStateException(guidance, cause)

object HostUiCompatibility {
    fun check(hostVersion: String, pluginLoader: ClassLoader, hostLoader: ClassLoader): String {
        val guidance = "无法接入 SPW $hostVersion 的统计页面，请在插件配置中写入诊断日志"
        try {
            fun saltUi(name: String): Class<*> {
                val actual = Class.forName(name, false, pluginLoader)
                check(actual.classLoader === pluginLoader) {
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
            val fling = saltUi("com.moriafly.salt.ui.gestures.cupertino.CupertinoFlingBehaviorKt")
            checkMethod(fling, "getDefaultScrollMotionDurationScale", "()Landroidx/compose/ui/MotionDurationScale;", static = true)
            val gestures = Class.forName("androidx.compose.foundation.gestures.AbstractScrollableNodeKt", false, hostLoader)
            checkMethod(gestures, "getCanDragCalculation", "()Lkotlin/jvm/functions/Function1;", static = true)
            return "SPW $hostVersion; Salt UI=${theme.protectionDomain.codeSource?.location}"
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
