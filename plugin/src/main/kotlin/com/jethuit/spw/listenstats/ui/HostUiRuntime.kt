@file:OptIn(androidx.compose.runtime.InternalComposeApi::class)

package com.jethuit.spw.listenstats.ui

import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionLocal
import java.lang.invoke.MethodType
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** All reflected host members belong to one enable session. No process-lifetime lazy targets. */
class HostUiBridge(val targets: HostUiTargets, private val loader: ClassLoader,
    val readAppearance: () -> HostAppearance = HostAppearanceReader::read) {
    @Volatile var acceptingActions = true
        private set
    fun stopActions() { acceptingActions = false }
    // Prepared on the discovery worker before any statistics page can be presented.
    internal val songPlayback = SongPlaybackTargets(loader)
    val initialAppearance = readAppearance()
    private val preparationWarnings = mutableListOf<String>()
    @Volatile internal var registrationFailures: Map<String, String> = emptyMap()
    val warnings: List<String> get() = targets.warnings + preparationWarnings +
        registrationFailures.map { (name, reason) -> "$name registration: $reason" }
    val cacheable: Boolean get() = targets.caption != null && targets.theme != null &&
        transitions.isNotEmpty() && warnings.isEmpty()
    private fun <T> optional(role: String, prepare: () -> T): T? = runCatching(prepare)
        .onFailure { if (HookFailurePolicy.noRetry(it)) throw it; preparationWarnings += "$role reflection: ${it.message}" }.getOrNull()
    fun method(key: HostMethod): Method {
        val signature = MethodType.fromMethodDescriptorString(key.descriptor, loader)
        return Class.forName(key.className, false, loader).getDeclaredMethod(key.name, *signature.parameterArray()).also {
            check(it.returnType == signature.returnType() && it.trySetAccessible()) { "Host method unavailable: $key" }
        }
    }
    fun field(key: HostField): Field = Class.forName(key.owner.replace('/', '.'), false, loader)
        .getDeclaredField(key.name).also {
            check(it.type.descriptorString() == key.descriptor && it.trySetAccessible()) { "Host field unavailable: $key" }
        }

    val layer = method(targets.layer.target).also { check(Modifier.isStatic(it.modifiers)) }
    val navigatorType = Class.forName(targets.navigation.navigate.className, false, loader)
    // Current SPW exposes exactly one non-static java.util.List field on Navigator: its forward entries.
    // Read only, and reject ambiguity rather than guessing another field or editing either host stack.
    private val forwardEntries = runCatching {
        navigatorType.declaredFields.singleOrNull {
            it.type == java.util.List::class.java && !Modifier.isStatic(it.modifiers)
        }?.takeIf { it.trySetAccessible() }
    }.getOrNull()
    fun forwardHistory(navigator: Any): List<Any?>? = runCatching {
        (forwardEntries?.get(navigator) as? List<*>)?.toList()
    }.getOrNull()
    val navigate = method(targets.navigation.navigate)
    val stack = field(targets.navigation.stack)
    private val navigatorLocal = field(targets.navigation.local).also { check(Modifier.isStatic(it.modifiers)) }
    private val player = field(targets.navigation.player)
    private val expanded = method(targets.navigation.expanded)
    private val dialog = method(targets.navigation.dialog).also { check(Modifier.isStatic(it.modifiers)) }
    internal val queueNotifications = targets.queueNotification?.let { key -> optional("queue notification") {
        val coroutine = method(key.coroutine)
        val items = field(key.items)
        val success = method(key.success)
        check(coroutine.name == "invokeSuspend" && !Modifier.isStatic(coroutine.modifiers) &&
            coroutine.parameterTypes.toList() == listOf(Any::class.java) && coroutine.returnType == Any::class.java &&
            coroutine.declaringClass.superclass?.name == "kotlin.coroutines.jvm.internal.SuspendLambda") {
            "Queue coroutine signature changed"
        }
        check(items.declaringClass == coroutine.declaringClass && !Modifier.isStatic(items.modifiers) &&
            items.type.componentType?.name == "com.xuncorp.pisces.PiscesMediaItem") {
            "Queue coroutine items signature changed"
        }
        check(Modifier.isStatic(success.modifiers) && success.returnType == Void.TYPE &&
            success.parameterTypes.toList() == listOf(String::class.java)) {
            "Queue success signature changed"
        }
        QueueNotificationHooks.Targets(coroutine, items, success)
    } }
    init {
        method(targets.page.target)
        Class.forName(targets.page.callerClass, false, loader)
        Class.forName(targets.layer.callerClass, false, loader)
        listOf(targets.navigation.back, targets.navigation.forward, targets.navigation.replace).forEach { method(it) }
    }

    // Optional groups are prepared independently, before installing their hooks.
    internal val entryContent = targets.entryContent?.let { site -> optional("entry content") {
        val caller = Class.forName(site.callerClass, false, loader)
        check(caller.superclass?.name == "androidx.navigation3.runtime.NavEntryDecorator")
        val content = method(site.target)
        check(!Modifier.isStatic(content.modifiers) && content.declaringClass.name == "androidx.navigation3.runtime.NavEntry")
        val route = field(HostField(site.target.owner, "key", "Ljava/lang/Object;"))
        check(!Modifier.isStatic(route.modifiers))
        HostEntryIsolation(site, content, route)
    } }
    val transitions = if (targets.transitions.isEmpty()) emptyList() else optional("page transitions") {
        val scope = listOf("androidx.compose.animation.AnimatedContentTransitionScope")
        val expected = listOf(scope, scope, scope + "int")
        check(targets.transitions.map { it.parameters } == expected && targets.transitions.distinct().size == 3) {
            "Incomplete or ambiguous desktop transitions"
        }
        for (target in targets.transitions) {
            check(target.owner == targets.page.target.owner &&
                target.returnType == "Landroidx/compose/animation/ContentTransform;" &&
                Modifier.isStatic(method(target).modifiers)) { "Unexpected transition callback: $target" }
        }
        targets.transitions
    }.orEmpty()
    val caption = targets.caption?.let { key -> optional("caption") {
        method(key.entry.target)
        Class.forName(key.entry.callerClass, false, loader)
        method(key.control).also { check(Modifier.isStatic(it.modifiers)) }
    } }
    val sidebar = targets.sidebar?.let { key -> optional("sidebar") {
        method(key.entry.target)
        Class.forName(key.entry.callerClass, false, loader)
        method(key.control).also { check(Modifier.isStatic(it.modifiers)) } to method(key.route)
    } }
    val sidebarSelection = sidebar?.let { row -> optional("sidebar selection") {
        method(checkNotNull(targets.sidebar).style.target)
        HostSidebarSelection(row.first)
    } }
    private val theme = targets.theme?.let { key -> optional("theme") {
        val configs = method(key.configs)
        val dark = method(key.dark).also { check(!Modifier.isStatic(it.modifiers)) }
        if (Modifier.isStatic(configs.modifiers)) {
            { composer: Composer -> dark.invoke(configs.invoke(null, composer)) as Boolean }
        } else {
            val instance = configs.declaringClass.getField("INSTANCE").get(null)
            fun(composer: Composer): Boolean = dark.invoke(configs.invoke(instance, composer, 0)) as Boolean
        }
    } }
    @Suppress("UNCHECKED_CAST")
    fun local(): CompositionLocal<Any?> = navigatorLocal.get(null) as CompositionLocal<Any?>
    fun currentRoute(navigator: Any): Any? = (stack.get(navigator) as List<*>).lastOrNull()
    fun hasOverlay(navigator: Any): Boolean {
        val route = currentRoute(navigator)
        return (route != null && dialog.invoke(null, route) == true) || expanded.invoke(player.get(navigator)) == true
    }
    fun dark(composer: Composer): Boolean? = theme?.invoke(composer)
}

object HostUiRuntime {
    @Volatile var current: HostUiBridge? = null
        private set
    fun require(): HostUiBridge = checkNotNull(current) { "Host UI discovery is not ready" }
    fun activate(bridge: HostUiBridge): AutoCloseable {
        check(current == null) { "A host UI session is already active" }
        current = bridge
        return AutoCloseable { if (current === bridge) current = null }
    }
}
