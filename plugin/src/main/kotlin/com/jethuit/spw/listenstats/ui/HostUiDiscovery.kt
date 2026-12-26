package com.jethuit.spw.listenstats.ui

import net.bytebuddy.jar.asm.Type

/**
 * Structural discovery adapted from SPW-Lyrics (MIT, GaBoron, 2026).
 * Salt Layer, native transitions and back-overlay priority are statistics-specific rules.
 * See META-INF/LICENSE-SPW-Lyrics and docs/THIRD-PARTY.md.
 */
object HostUiDiscovery {
    private const val COMPOSE = "(Landroidx/compose/runtime/Composer;I)V"
    private const val STACK = "Landroidx/navigation3/runtime/NavBackStack;"
    private const val LOCAL = "Landroidx/compose/runtime/ProvidableCompositionLocal;"
    private const val LAYER = "(Landroidx/compose/ui/Modifier;ZLkotlin/jvm/functions/Function3;Landroidx/compose/runtime/Composer;II)V"
    private const val CAPTION = "(Lkotlin/jvm/functions/Function0;Ljava/lang/String;Landroidx/compose/ui/Modifier;ZLjava/lang/String;FLkotlin/jvm/functions/Function3;Landroidx/compose/runtime/Composer;II)V"
    private const val CONFIG = "(Landroidx/compose/runtime/Composer;)L"
    private const val PLAYBACK_CONTROLLER = "com/xuncorp/voxzen/service/PlaybackController"
    private const val QUEUE_ITEMS = "[Lcom/xuncorp/pisces/PiscesMediaItem;"
    private const val INVOKE_SUSPEND = "(Ljava/lang/Object;)Ljava/lang/Object;"
    private const val QUEUE_SUCCESS = "(Ljava/lang/String;)V"

    fun discover(index: HostBytecodeIndex): HostUiTargets {
        val bodies = index.methods
        val content = unique(bodies.filter { b -> b.method.descriptor == COMPOSE && b.calls.any {
            it.owner.startsWith("androidx/navigation3/ui/") && it.descriptor.contains("Landroidx/compose/runtime/Composer;")
        } }, "navigation content")
        val root = unique(bodies.filter { b -> b.method.owner == content.method.owner &&
            b.method.descriptor == COMPOSE && b.isStatic && b.calls.any {
                it.owner == "androidx/compose/animation/SharedTransitionScopeKt"
            } }, "navigation root")
        val page = site(index, root.method)
        // Stay outside AppNavigation, where other tools draw their pages. Its navigation
        // lambda and the call of the containing Layer must belong to the same class.
        val layerCall = unique(bodies.filter { it.method.owner == page.caller }.flatMap { it.calls }
            .filter { it.descriptor == LAYER }, "containing Layer call")
        val layerBody = requireNotNull(index.body(layerCall)) { "Containing Layer is not indexed" }
        check(layerBody.isStatic && layerBody.calls.any { it.descriptor == LAYER } &&
            layerBody.calls.any { it.owner == "androidx/compose/ui/draw/DrawModifierKt" }) {
            "Containing Layer decoration structure changed"
        }
        val layer = HostUiSite(layerCall, page.caller)
        checkSite(index, layer)

        val stackRead = unique(content.calls.filter { it.descriptor == "()$STACK" }.distinct(), "back stack getter")
        val navOwner = stackRead.owner
        val stack = unique(index.fields.filter { it.owner == navOwner && it.descriptor == STACK }, "back stack")
        val getter = requireNotNull(index.body(stackRead)) { "Missing back stack accessor" }
        check(!getter.isStatic && getter.fields == listOf(stack)) { "Back stack accessor changed" }
        val operations = bodies.filter { it.method.owner == navOwner && !it.isStatic && it.isPublic &&
            it.method.returnType == "V" && !it.method.name.startsWith("<") && stack in it.fields }
        fun HostMethodBody.adds() = calls.any { it.owner == "androidx/navigation3/runtime/NavBackStack" && it.name == "add" }
        val back = unique(operations.filter { b -> b.method.descriptor == "()V" && !b.adds() && b.calls.any {
            it.owner == "kotlin/collections/CollectionsKt" && it.name == "removeLastOrNull"
        } }, "back action")
        val navigate = unique(operations.filter { b -> b.method.parameters.size == 1 && b.adds() && b.calls.any {
            it.owner == "kotlin/jvm/internal/Intrinsics" && it.name == "areEqual"
        } }, "navigate action")
        val replace = unique(operations.filter { it.method.descriptor == navigate.method.descriptor &&
            it.method != navigate.method && it.adds() }, "replace action")
        val forward = unique(operations.filter { it.method.descriptor == "()V" && it.adds() }, "forward action")
        check(operations.map { it.method }.toSet() == setOf(back.method, navigate.method, replace.method, forward.method)) {
            "Unrecognized back stack operations"
        }
        val local = unique(content.fields.filter { it.owner == root.method.owner && it.descriptor == LOCAL }.distinct(),
            "navigator composition local")
        val dialog = unique(back.calls.filter { it.descriptor == "(Landroidx/navigation3/runtime/NavKey;)Z" }.distinct(),
            "dialog predicate")
        check(index.body(dialog)?.isStatic == true) { "Dialog predicate must be static" }
        val playerStates = back.fields.filter { it.owner == navOwner && it.descriptor.startsWith("L") }.distinct()
            .flatMap { field -> back.calls.filter { it.owner == field.descriptor.removePrefix("L").removeSuffix(";") &&
                it.descriptor == "()Z" && index.body(it)?.isStatic == false }.distinct().map { field to it } }
        val (player, expanded) = unique(playerStates, "player expansion state used by back")
        val navigation = HostNavigationTargets(stack, local, navigate.method, replace.method, forward.method, back.method,
            player, expanded, dialog)

        // A change to a visual effect must not block a verified page and navigator.
        val warnings = mutableListOf<String>()
        fun <T> optional(role: String, discover: () -> T): T? = try { discover() } catch (failure: IllegalStateException) {
            warnings += "$role: ${failure.message}"; null
        }
        val transitions = optional("page transitions") { desktopTransitions(index, root.method.owner) }
        val caption = optional("titlebar") { caption(index) }
        val theme = caption?.let { optional("theme") { theme(index, it.control.owner) } }
        val sidebar = optional("sidebar") { sidebar(index) }
        // A missing queue coroutine is a supported fallback and may be cached for this archive.
        var queueWarning: String? = null
        val queue = try { queueNotification(index) } catch (failure: IllegalStateException) {
            queueWarning = failure.message ?: failure.javaClass.simpleName
            null
        }
        return HostUiTargets(page, layer, navigation, transitions?.callbacks.orEmpty(), caption, theme, warnings, sidebar,
            queue, queueWarning, entryContent(index, root.method.owner), forwardFadeIn = transitions?.forwardFadeIn ?: true)
    }

    // Only SPW's own state-preserving entry decorator, never a global NavEntry replacement.
    private fun entryContent(index: HostBytecodeIndex, navigationOwner: String): HostUiSite? {
        val target = HostMethod("androidx/navigation3/runtime/NavEntry", "Content", COMPOSE)
        val constructors = index.methods.asSequence().filter { it.method.owner == navigationOwner }
            .flatMap { it.calls }.filter { it.name == "<init>" }.map { it.owner }.toSet()
        val candidates = index.methods.filter { it.method.owner in constructors }
        val caller = candidates.singleOrNull { target in it.calls }?.method?.owner ?: return null
        if (candidates.sumOf { body -> body.calls.count { it == target } } != 1) return null
        val wrapsState = candidates.any { body ->
            body.method.owner == caller && body.calls.any {
                it.owner == "androidx/compose/runtime/saveable/SaveableStateHolder" && it.name == "SaveableStateProvider"
            }
        }
        return if (wrapsState) HostUiSite(target, caller) else null
    }

    private data class DesktopTransitions(val callbacks: List<HostMethod>, val forwardFadeIn: Boolean)

    private fun desktopTransitions(index: HostBytecodeIndex, owner: String): DesktopTransitions {
        val transformType = "Landroidx/compose/animation/ContentTransform;"
        val factories = index.methods.filter {
            it.method.owner == owner && it.isStatic && it.method.returnType == transformType
        }
        val scope = listOf("androidx.compose.animation.AnimatedContentTransitionScope")

        // SPW 1.21 delegates the forward motion to a shared no-argument factory.
        // Inspect that body, but only ever hook its navigation callback.
        fun implementation(callback: HostMethodBody): HostMethodBody {
            val delegate = callback.calls.filterNot { it.owner == "kotlin/jvm/internal/Intrinsics" }
                .singleOrNull() ?: return callback
            if (delegate.owner != owner || delegate.descriptor != "()$transformType") return callback
            return index.body(delegate)?.takeIf { it.isStatic } ?: callback
        }

        fun matches(body: HostMethodBody, slide: String): Boolean {
            val effects = body.calls.filter { it.owner == "androidx/compose/animation/EnterExitTransitionKt" }
            return body.calls.any { it.owner == "androidx/compose/animation/core/AnimationSpecKt" && it.name.startsWith("spring") } &&
                body.calls.any { it.owner == "androidx/compose/animation/ContentTransform" && it.name == "<init>" } &&
                effects.any { it.name == slide } && effects.any { it.name.startsWith("fadeOut") } &&
                (slide == "slideIn" || effects.any { it.name.startsWith("fadeIn") })
        }

        fun callback(parameters: List<String>, slide: String): HostMethodBody = unique(factories.filter {
            it.method.parameters == parameters && matches(implementation(it), slide)
        }, "desktop $slide $parameters")

        val forward = callback(scope, "slideIn")
        val targets = listOf(forward.method, callback(scope, "slideOut").method, callback(scope + "int", "slideOut").method)
        check(targets.distinct().size == 3) { "Ambiguous desktop transition callbacks" }
        val forwardFadeIn = implementation(forward).calls.any {
            it.owner == "androidx/compose/animation/EnterExitTransitionKt" && it.name.startsWith("fadeIn")
        }
        return DesktopTransitions(targets, forwardFadeIn)
    }

    /** Follow the public queue action into the coroutine and require one static success call. */
    private fun queueNotification(index: HostBytecodeIndex): QueueNotificationTarget {
        val add = unique(index.methods.filter { body ->
            val method = body.method
            if (method.owner != PLAYBACK_CONTROLLER || method.name != "addToPlayNext" ||
                !body.isPublic || body.isStatic || method.returnType != "V") return@filter false
            val parameters = Type.getArgumentTypes(method.descriptor)
            parameters.size == 2 && parameters[1].descriptor == QUEUE_ITEMS &&
                parameters[0].sort == Type.OBJECT && index.queueClasses[parameters[0].internalName]?.isEnum == true
        }, "queue controller action")
        val serviceCall = unique(add.calls.filter { target ->
            target.name == add.method.name && target.descriptor == add.method.descriptor && target.owner != PLAYBACK_CONTROLLER
        }, "queue service call")
        val service = checkNotNull(index.body(serviceCall)) { "Queue service method is not indexed" }
        val coroutineOwner = unique(service.constructedTypes.filter {
            index.queueClasses[it]?.parent == HostBytecodeIndex.SUSPEND_LAMBDA
        }, "queue coroutine")
        val coroutine = checkNotNull(index.body(HostMethod(coroutineOwner, "invokeSuspend", INVOKE_SUSPEND))) {
            "Queue coroutine invokeSuspend is not indexed"
        }
        check(!coroutine.isStatic) { "Queue coroutine invokeSuspend must be an instance method" }
        val items = unique(index.queueClasses.getValue(coroutineOwner).instanceFields.filter {
            it.descriptor == QUEUE_ITEMS
        }, "queue coroutine items")
        val success = unique(coroutine.staticCalls.filter { it.descriptor == QUEUE_SUCCESS }, "queue success call")
        return QueueNotificationTarget(coroutine.method, items, success)
    }

    /** Follow the native route row, its public accessor and the lazy-item call site. */
    private fun sidebar(index: HostBytecodeIndex): HostSidebarTargets {
        fun row(method: HostMethod): Boolean = method.parameters.let { p ->
            p.size == 11 && p.take(5) == listOf("java.lang.String", "boolean", "androidx.compose.ui.Modifier",
                "boolean", "androidx.compose.ui.Modifier") &&
                p.takeLast(4) == listOf("kotlin.jvm.functions.Function3", "androidx.compose.runtime.Composer", "int", "int") &&
                method.returnType == "V" && index.body(method)?.isStatic == true
        }
        val routeRow = unique(index.methods.filter { body ->
            body.isStatic && body.method.parameters.size == 3 &&
                body.method.parameters.takeLast(2) == listOf("androidx.compose.runtime.Composer", "int") &&
                body.calls.any(::row) && body.calls.any {
                    it.owner == "org/jetbrains/compose/resources/StringResourcesKt" && it.name == "stringResource"
                }
        }, "sidebar route row")
        val getter = unique(routeRow.calls.filter {
            it.className == routeRow.method.parameters.first() && it.parameters.isEmpty() && it.returnType.startsWith("L")
        }.distinct(), "sidebar route getter")
        val accessor = unique(index.methods.filter {
            it.isStatic && it.isPublic && it.method.owner == routeRow.method.owner &&
                it.method.descriptor == routeRow.method.descriptor && routeRow.method in it.calls
        }, "sidebar route accessor")
        // Lazy item lambdas erase Composer to Object in Function4.invoke.
        val caller = unique(index.methods.filter { body ->
            body.method.owner != accessor.method.owner && accessor.method in body.calls &&
                body.method.parameters == List(4) { "java.lang.Object" } && body.method.returnType == "Ljava/lang/Object;"
        }.map { it.method.owner }.distinct(), "sidebar lazy-item caller")
        val entry = HostUiSite(accessor.method, caller).also { checkSite(index, it) }
        val provider = unique(index.methods.filter { it.method.owner == routeRow.method.owner }.flatMap { it.calls }
            .filter { it.owner == "androidx/compose/runtime/CompositionLocalKt" && it.name == "CompositionLocalProvider" &&
                it.parameters.firstOrNull() in setOf("androidx.compose.runtime.ProvidedValue", "androidx.compose.runtime.ProvidedValue[]") &&
                it.parameters.drop(1) == listOf("kotlin.jvm.functions.Function2", "androidx.compose.runtime.Composer", "int")
            }.distinct(), "sidebar style provider")
        val style = HostUiSite(provider, routeRow.method.owner).also { checkSite(index, it) }
        return HostSidebarTargets(entry, unique(routeRow.calls.filter(::row).distinct(),
            "sidebar row control"), getter, style)
    }

    private fun caption(index: HostBytecodeIndex): HostCaptionTargets {
        val control = unique(index.methods.filter { b -> b.method.descriptor == CAPTION && b.isStatic && b.calls.any {
            it.descriptor == CAPTION.replace("String;F", "String;")
        } }, "caption control").method
        val quick = unique(index.methods.filter { it.method.descriptor == COMPOSE && control in it.calls }, "caption entry").method
        val quickSite = site(index, quick)
        val row = unique(index.methods.filter { it.method.owner == quickSite.caller && quick in it.calls }, "caption row")
        check(row.calls.count { it.owner == "androidx/compose/foundation/layout/RowKt" && it.name == "rowMeasurePolicy" } == 1) {
            "Caption row structure changed"
        }
        val entries = row.calls.filter { it.descriptor == COMPOSE && index.body(it)?.isStatic == true &&
            it.owner != "androidx/compose/runtime/ComposerKt" }
        val position = entries.indexOf(quick)
        check(position > 0) { "Caption predecessor missing" }
        // Debug is called even in release builds. The adjacent Cast call in 1.20 is conditional.
        val debug = unique(entries.take(position).filter {
            index.body(it)?.composeTrace?.startsWith("com.xuncorp.voxzen.ui.main.titlebar.DebugCaptionButton (") == true
        }, "debug caption entry")
        return HostCaptionTargets(site(index, debug).also { check(it.caller == quickSite.caller) }, control)
    }

    private fun theme(index: HostBytecodeIndex, captionOwner: String): HostThemeTargets {
        fun objectType(method: HostMethod) = method.returnType.removePrefix("L").removeSuffix(";")
        fun readsConfig(body: HostMethodBody) = body.calls.any {
            it.owner == "androidx/compose/runtime/Composer" && it.name == "consume"
        }
        fun readsDark(body: HostMethodBody) = !body.isStatic && body.method.descriptor == "()Z" &&
            body.fields.any { it.descriptor == "Landroidx/compose/runtime/MutableState;" } &&
            body.calls.any { it.owner == "java/lang/Boolean" && it.name == "booleanValue" }
        val captionCalls = index.methods.filter { it.method.owner == captionOwner }.flatMap { it.calls }.distinct()
        val saltColors = HostMethod("com/moriafly/salt/ui/SaltTheme", "getColors",
            "(Landroidx/compose/runtime/Composer;I)Lcom/moriafly/salt/ui/SaltColors;")
        if (saltColors in captionCalls) {
            val calls = checkNotNull(index.body(saltColors)).calls.distinct()
            val configs = unique(calls.filter { it.owner == saltColors.owner && it.descriptor ==
                "(Landroidx/compose/runtime/Composer;I)Lcom/moriafly/salt/ui/SaltConfigs;" &&
                index.body(it)?.let { body -> !body.isStatic && readsConfig(body) } == true }, "Salt theme config")
            val dark = unique(calls.filter { it.owner == objectType(configs) &&
                index.body(it)?.let(::readsDark) == true }, "Salt dark theme")
            return HostThemeTargets(configs, dark)
        }
        fun palette(method: HostMethod): Boolean {
            val body = index.body(method) ?: return false
            if (!body.isStatic) return false
            val owner = objectType(method)
            val colors = index.methods.count { b -> b.method.owner == owner && b.method.descriptor == "()J" &&
                b.calls.any { it.owner == "androidx/compose/ui/graphics/Color" && it.descriptor == "()J" } }
            return colors >= 3 && body.calls.filter { it.descriptor == "()L$owner;" }.distinct().size == 2
        }
        val access = unique(captionCalls.filter { it.descriptor.startsWith(CONFIG) && palette(it) }, "caption palette")
        val body = index.body(access)!!
        val configs = body.calls.distinct().filter { method -> method.descriptor.startsWith(CONFIG) &&
            index.body(method)?.let { b -> b.isStatic && readsConfig(b) } == true }
        return unique(configs.flatMap { config -> body.calls.distinct().filter { method ->
            method.owner == objectType(config) && index.body(method)?.let(::readsDark) == true
        }.map { HostThemeTargets(config, it) } }, "reactive dark theme")
    }

    private fun site(index: HostBytecodeIndex, target: HostMethod): HostUiSite {
        val caller = unique(index.methods.filter { it.method.owner != target.owner && target in it.calls &&
            it.method.descriptor.contains("Landroidx/compose/runtime/Composer;") }.map { it.method.owner }.distinct(), "UI caller of $target")
        return HostUiSite(target, caller).also { checkSite(index, it) }
    }

    private fun checkSite(index: HostBytecodeIndex, site: HostUiSite) {
        val count = index.methods.filter { it.method.owner == site.caller }.sumOf { b -> b.calls.count { it == site.target } }
        check(count == 1) { "UI call site $site is not unique: $count" }
    }

    private fun <T> unique(matches: List<T>, role: String): T {
        check(matches.size == 1) { "$role: expected one match, found ${matches.size}" }
        return matches.single()
    }
}
