@file:OptIn(androidx.compose.runtime.InternalComposeApi::class)

package com.jethuit.spw.listenstats.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.shadow.ShadowContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.Dp
import com.jethuit.spw.listenstats.PluginLog
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

/**
 * Opaque handle to a host-side SaltUI `PopupBackdrop` instance (available on SPW 1.20+).
 * Null when running on hosts without a supported SaltUI glass material (such as SPW 1.19),
 * allowing callers to fall back cleanly to standard SaltUI / Material surfaces.
 */
class HostGlassSource internal constructor(internal val raw: Any)

val LocalStatsGlassSource = staticCompositionLocalOf<HostGlassSource?> { null }

/**
 * Bridges to the host's native `PopupBackdrop`, style factory and `menuMaterial` pipeline,
 * keeping a single `.spmod` package compatible with SPW 1.19.
 *
 * All reflective lookups happen once at initialization and validate exact JVM signatures via
 * `MethodHandles`; if a future host changes or removes these classes, it falls back safely.
 */
internal object HostSaltGlass {
    // PopupMenuDefaults.style defaults: keep material, default container, tint and backdrop colors.
    private const val StyleDefaultColorsMask = 2 or 4 or 16
    private const val StyleDefaultBorderMask = 8
    // SmoothRoundedRectangleShape defaults: keep radius (bit 0 = 0), default smoothing & topOnly.
    private const val ShapeDefaultOptionsMask = 2 or 4

    private class Handles(
        val newBackdrop: MethodHandle,
        val backdropSourceModifier: MethodHandle,
        val popupMenuDefaultsInstance: Any,
        val glassMaterial: Any,
        val glassStyle: String,
        val popupMenuStyle: MethodHandle,
        val darkGlassLuminanceLimit: MethodHandle,
        val newSmoothShape: MethodHandle,
        val menuMaterial: MethodHandle,
        val menuShadow: MethodHandle?
    )

    private val resolution: Result<Handles> by lazy { resolve() }
    private val handles: Handles? get() = resolution.getOrNull()

    /**
     * On Compose Desktop, Popups share the host Skiko canvas unless `compose.layers.type`
     * forces separate native windows/components. Glass inside a Popup can only sample the
     * main page's backdrop when the Popup shares the host canvas.
     */
    val popupSharesHostCanvas: Boolean
        get() {
            val layerType = System.getProperty("compose.layers.type")
            return layerType != "WINDOW" && layerType != "COMPONENT"
        }

    fun diagnostics(): String {
        val status = resolution.fold(
            onSuccess = { "available" },
            onFailure = { failure ->
                val reason = failure.message?.lineSequence()?.firstOrNull()
                "unavailable(${listOfNotNull(failure.javaClass.simpleName, reason).joinToString(" ")})"
            }
        )
        return "glassHandles=$status; popupSharesHostCanvas=$popupSharesHostCanvas; glassStyle=${handles?.glassStyle ?: "unavailable"}"
    }

    fun createBackdrop(windowInfo: WindowInfo): HostGlassSource? {
        val h = handles ?: return null
        return runCatching { HostGlassSource(h.newBackdrop.invoke(windowInfo)) }.getOrNull()
    }

    fun applySource(modifier: Modifier, source: HostGlassSource?): Modifier {
        if (source == null) return modifier
        val h = handles ?: return modifier
        return runCatching {
            val sourceMod = h.backdropSourceModifier.invoke(source.raw) as Modifier
            modifier.then(sourceMod)
        }.getOrDefault(modifier)
    }

    fun createShape(cornerRadius: Dp): Shape? {
        val h = handles ?: return null
        return runCatching {
            h.newSmoothShape.invoke(cornerRadius.value, 0f, false, ShapeDefaultOptionsMask, null) as Shape
        }.getOrNull()
    }

    fun menuShadow(shape: Shape, isDark: Boolean, graphicsContext: GraphicsContext): Modifier? {
        val shadow = handles?.menuShadow ?: return null
        return runCatching {
            shadow.invoke(Modifier, shape, isDark, false, graphicsContext.shadowContext) as Modifier
        }.getOrNull()
    }

    fun applyMenuGlass(
        modifier: Modifier,
        source: HostGlassSource,
        shape: Shape,
        borderColor: Color?,
        isDark: Boolean,
        textColorValue: Long,
        composer: Composer
    ): Modifier? {
        val h = handles ?: return null
        val defaultMask = if (borderColor == null) StyleDefaultColorsMask or StyleDefaultBorderMask
            else StyleDefaultColorsMask
        val style = h.popupMenuStyle.invoke(
            h.popupMenuDefaultsInstance,
            h.glassMaterial,
            0L,
            0L,
            borderColor?.value?.toLong() ?: 0L,
            0L,
            composer,
            6,
            defaultMask
        )
        val luminanceLimit = if (isDark) {
            h.darkGlassLuminanceLimit.invoke(style, textColorValue) as Float?
        } else {
            null
        }
        return h.menuMaterial.invoke(
            modifier,
            shape,
            style,
            source.raw,
            isDark,
            luminanceLimit,
            composer,
            0
        ) as Modifier
    }

    private fun resolve(): Result<Handles> {
        // Resolve exclusively from the host classloader that owns Compose Modifier so
        // PopupBackdrop, PopupMenuDefaults, and SaltTheme come from the same SPW host runtime.
        return runCatching {
            val loader = checkNotNull(Modifier::class.java.classLoader) { "Compose classloader unavailable" }
            val lookup = MethodHandles.publicLookup()
            val backdropClass = Class.forName("com.moriafly.salt.ui.popup.PopupBackdrop", false, loader)
            val styleClass = Class.forName("com.moriafly.salt.ui.popup.PopupMenuStyle", false, loader)
            val defaultsClass = Class.forName("com.moriafly.salt.ui.popup.PopupMenuDefaults", false, loader)
            val surfaceKt = Class.forName("com.moriafly.salt.ui.popup.MenuSurfaceMaterialKt", false, loader)
            val smoothShapeClass = Class.forName("com.moriafly.salt.ui.internal.SmoothRoundedRectangleShape", false, loader)
            val markerClass = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker", false, loader)

            val newBackdrop = lookup.findConstructor(
                backdropClass,
                MethodType.methodType(Void.TYPE, WindowInfo::class.java)
            )
            val backdropSourceModifier = lookup.findVirtual(
                backdropClass,
                "getSourceModifier",
                MethodType.methodType(Modifier::class.java)
            )
            val defaultsInstance = defaultsClass.getField("INSTANCE").get(null)
            val styleParameters = listOf(java.lang.Long.TYPE, java.lang.Long.TYPE, java.lang.Long.TYPE,
                java.lang.Long.TYPE, Composer::class.java, Integer.TYPE, Integer.TYPE)
            val styleFactory = defaultsClass.methods.single {
                it.name == "style-zf8z9n0" && it.returnType == styleClass &&
                    !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    it.parameterTypes.drop(1) == styleParameters
            }
            val materialClass = styleFactory.parameterTypes.first()
            val (glassMaterial, glassStyle) = when (materialClass.name) {
                "com.moriafly.salt.ui.popup.PopupMenuMaterial" ->
                    materialClass.getField("Glass").get(null) to "PopupMenuMaterial.Glass"
                "com.moriafly.salt.ui.material.GlassEffect" -> {
                    val regular = Class.forName("${materialClass.name}\$Regular", false, loader).asSubclass(materialClass)
                    regular.getConstructor().newInstance() to "GlassEffect.Regular"
                }
                else -> error("Unsupported SaltUI popup material ${materialClass.name}")
            }
            val popupMenuStyle = lookup.unreflect(styleFactory)
            val darkGlassLuminanceLimit = lookup.findStatic(
                surfaceKt,
                "darkGlassLuminanceLimit-4WTKRHQ",
                MethodType.methodType(Float::class.javaObjectType, styleClass, java.lang.Long.TYPE)
            )
            val newSmoothShape = lookup.findConstructor(
                smoothShapeClass,
                MethodType.methodType(
                    Void.TYPE,
                    java.lang.Float.TYPE,
                    java.lang.Float.TYPE,
                    java.lang.Boolean.TYPE,
                    Integer.TYPE,
                    markerClass
                )
            )
            val menuMaterial = lookup.findStatic(
                surfaceKt,
                "menuMaterial",
                MethodType.methodType(
                    Modifier::class.java,
                    Modifier::class.java,
                    smoothShapeClass,
                    styleClass,
                    backdropClass,
                    java.lang.Boolean.TYPE,
                    Float::class.javaObjectType,
                    Composer::class.java,
                    Integer.TYPE
                )
            )
            val menuShadow = runCatching {
                lookup.findStatic(
                    surfaceKt,
                    "menuShadow",
                    MethodType.methodType(
                        Modifier::class.java, Modifier::class.java, Shape::class.java,
                        java.lang.Boolean.TYPE, java.lang.Boolean.TYPE, ShadowContext::class.java
                    )
                )
            }.getOrNull()
            PluginLog.info("host SaltUI glass bridge enabled: $glassStyle")
            Handles(
                newBackdrop = newBackdrop,
                backdropSourceModifier = backdropSourceModifier,
                popupMenuDefaultsInstance = defaultsInstance,
                glassMaterial = glassMaterial,
                glassStyle = glassStyle,
                popupMenuStyle = popupMenuStyle,
                darkGlassLuminanceLimit = darkGlassLuminanceLimit,
                newSmoothShape = newSmoothShape,
                menuMaterial = menuMaterial,
                menuShadow = menuShadow
            )
        }.onFailure { failure ->
            PluginLog.info("host SaltUI glass unavailable, using fallback surfaces: ${failure.javaClass.simpleName} ${failure.message}")
        }
    }
}

@Composable
internal fun rememberHostGlassSource(): HostGlassSource? {
    val windowInfo = LocalWindowInfo.current
    return remember(windowInfo) { HostSaltGlass.createBackdrop(windowInfo) }
}

internal fun Modifier.hostGlassSource(source: HostGlassSource?): Modifier =
    HostSaltGlass.applySource(this, source)

@Composable
internal fun Modifier.hostGlass(
    source: HostGlassSource,
    shape: Shape,
    borderColor: Color?
): Modifier {
    val colors = LocalStatsColors.current
    val composer = currentComposer
    return HostSaltGlass.applyMenuGlass(
        modifier = this,
        source = source,
        shape = shape,
        borderColor = borderColor,
        isDark = colors.isDark,
        textColorValue = colors.text.value.toLong(),
        composer = composer
    ) ?: this
}
