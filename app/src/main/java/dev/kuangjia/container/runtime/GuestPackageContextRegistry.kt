package dev.kuangjia.container.runtime

import java.util.concurrent.ConcurrentHashMap

internal class GuestPackageContextRegistry {
    private val contexts = ConcurrentHashMap<String, GuestContext>()

    fun register(context: GuestContext) {
        val previous = contexts.putIfAbsent(context.packageName, context)
        check(previous == null || previous === context) { "Guest package context already registered: ${context.packageName}" }
    }

    fun find(packageName: String): GuestContext? = contexts[packageName]

    fun clear() = contexts.clear()
}
