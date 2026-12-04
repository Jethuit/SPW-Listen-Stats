@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.jethuit.spw.listenstats.ui

import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/**
 * Suppress only the success call made by native queue coroutines carrying our exact item.
 * Optional: when inactive, queue insertion still runs and the host shows its own success notification.
 */
internal object QueueNotificationHooks {
    class Targets(val coroutine: Method, val items: Field, val success: Method)
    private class ItemRef(item: Any, queue: ReferenceQueue<Any>? = null) : WeakReference<Any>(item, queue) {
        private val identity = System.identityHashCode(item)
        override fun hashCode() = identity
        override fun equals(other: Any?) = this === other ||
            (other is ItemRef && get() != null && get() === other.get())
    }
    private class Session(val targets: Targets) {
        @Volatile var enabled = true
        val expired = ReferenceQueue<Any>()
        val items = ConcurrentHashMap<ItemRef, Boolean>()
        fun clean() { while (true) items.remove(expired.poll() as? ItemRef ?: break) }
    }
    private class Entered(val previous: Session?, val items: Array<*>?, val owned: Boolean)
    @Volatile private var current: Session? = null
    private val executing = ThreadLocal<Session?>()

    fun isRegistered(targets: Targets): Boolean = current?.let { it.enabled && it.targets === targets } == true

    /**
     * Mark [item] so its native queue coroutine skips the success notification.
     * Returns null when the hooks are not active; the caller then keeps the host's native notification.
     */
    fun track(item: Any): AutoCloseable? {
        val session = current?.takeIf { it.enabled } ?: return null
        session.clean()
        val key = ItemRef(item, session.expired)
        session.items[key] = true
        return AutoCloseable { session.items.remove(key) }
    }

    fun register(targets: Targets,
                 addHook: (String, String, List<String>, MethodHook) -> AutoCloseable): AutoCloseable {
        check(current == null) { "Queue notification hooks already active" }
        val session = Session(targets)
        val entered = Collections.synchronizedMap(IdentityHashMap<MethodHookParam, Entered>())
        val handles = HookHandles()
        fun hook(method: Method, callback: MethodHook): AutoCloseable = addHook(
            method.declaringClass.name, method.name, method.parameterTypes.map { it.name }, callback)
        try {
            handles += hook(targets.coroutine, object : MethodHook(100) {
                override fun before(call: MethodHookParam) {
                    session.clean()
                    val items = runCatching { targets.items.get(call.thisObject) as? Array<*> }.getOrNull()
                    val owned = session.enabled && items?.any { it != null && session.items.containsKey(ItemRef(it)) } == true
                    entered[call] = Entered(executing.get(), items, owned)
                    // An unrelated nested queue operation must not inherit an owned operation's scope.
                    if (owned) executing.set(session) else executing.remove()
                }
                override fun after(call: MethodHookParam) {
                    val scope = entered.remove(call) ?: return
                    try {
                        if (scope.owned && (call.throwable != null || call.result !== COROUTINE_SUSPENDED)) {
                            scope.items?.filterNotNull()?.forEach { session.items.remove(ItemRef(it)) }
                        }
                    } finally {
                        if (scope.previous == null) executing.remove() else executing.set(scope.previous)
                    }
                }
            })
            handles += hook(targets.success, object : MethodHook(100) {
                override fun before(call: MethodHookParam) {
                    if (session.enabled && executing.get() === session) call.setResult(null)
                }
            })
        } catch (failure: Throwable) {
            session.enabled = false
            throw handles.registrationFailed(failure)
        }
        current = session
        return AutoCloseable {
            session.enabled = false
            session.items.clear()
            if (current === session) current = null
            handles.close()
        }
    }

}
