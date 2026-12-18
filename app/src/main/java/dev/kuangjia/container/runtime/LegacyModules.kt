package dev.kuangjia.container.runtime

import android.content.res.XResources
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.*
import de.robv.android.xposed.callbacks.*
import dev.kuangjia.container.hook.HookEngine
import dev.kuangjia.container.store.snapshot
import io.github.libxposed.api.XposedInterface

/** Process-local module callbacks; never injected into the real zygote or system server. */
object LegacyModules {
    private val typedArrayHandles = mutableListOf<XposedInterface.HookHandle>()
    private var layoutHandle: XposedInterface.HookHandle? = null
    fun load(type: Class<*>, modulePath: String, packageName: String) {
        val module = ModuleInitialization.run(packageName, type.name, "construct") {
            type.getDeclaredConstructor().newInstance().also {
                require(it is IXposedHookLoadPackage || it is IXposedHookInitPackageResources || it is IXposedHookZygoteInit) { "Legacy entry does not implement IXposedMod" }
            }
        }
        if (module is IXposedHookZygoteInit) ModuleInitialization.run(packageName, type.name, "initZygote") { module.initZygote(IXposedHookZygoteInit.StartupParam::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance().apply {
            this.modulePath = modulePath; startsSystemServer = false
        }) }
        if (module is IXposedHookLoadPackage) ModuleInitialization.run(packageName, type.name, "handleLoadPackage") { module.handleLoadPackage(XC_LoadPackage.LoadPackageParam(XposedBridge.CopyOnWriteSortedSet()).apply {
            this.packageName = GuestRuntime.info.packageName; processName = GuestRuntime.processName
            classLoader = GuestRuntime.loader; appInfo = GuestRuntime.info.applicationInfo!!.snapshot(); isFirstApplication = true
        }) }
        if (module is IXposedHookInitPackageResources) ModuleInitialization.run(packageName, type.name, "handleInitPackageResources") {
            installLayoutCallback()
            installTypedArrayCallbacks()
            module.handleInitPackageResources(XC_InitPackageResources.InitPackageResourcesParam(XposedBridge.CopyOnWriteSortedSet()).apply {
                this.packageName = GuestRuntime.info.packageName; res = GuestRuntime.resources as XResources
            })
        }
    }
    private fun installLayoutCallback() {
        if (layoutHandle != null) return
        val method = LayoutInflater::class.java.getDeclaredMethod("inflate", Int::class.javaPrimitiveType, ViewGroup::class.java, Boolean::class.javaPrimitiveType)
        layoutHandle = HookEngine.builder(method).intercept { chain ->
            val inflater = chain.thisObject as LayoutInflater
            val resources = inflater.context.resources
            val parent = chain.getArg(1) as? ViewGroup
            val attach = chain.getArg(2) as Boolean
            val count = parent?.childCount ?: 0
            val result = chain.proceed()
            if (resources is XResources) {
                try {
                    val view = if (attach && parent != null && parent.childCount > count) parent.getChildAt(count) else result as? View
                    if (view != null) resources.dispatchLayout(chain.getArg(0) as Int, view)
                } catch (failure: Throwable) { XposedBridge.log(failure) }
            }
            result
        }
    }
    private fun installTypedArrayCallbacks() {
        if (typedArrayHandles.isNotEmpty()) return
        val getters = mapOf("getText" to "getText", "getString" to "getString", "getBoolean" to "getBoolean",
            "getInt" to "getInteger", "getInteger" to "getInteger", "getColor" to "getColor",
            "getColorStateList" to "getColorStateList", "getDimension" to "getDimension",
            "getDimensionPixelOffset" to "getDimensionPixelOffset", "getDimensionPixelSize" to "getDimensionPixelSize",
            "getDrawable" to "getDrawable", "getTextArray" to "getTextArray")
        for (method in android.content.res.TypedArray::class.java.declaredMethods) {
            val resourceGetter = getters[method.name] ?: continue
            if (method.parameterTypes.firstOrNull() != Int::class.javaPrimitiveType) continue
            val getter = XResources::class.java.getMethod(resourceGetter, Int::class.javaPrimitiveType)
            typedArrayHandles += HookEngine.builder(method).intercept { chain ->
                val array = chain.thisObject as android.content.res.TypedArray
                val resources = array.resources
                val id = array.getResourceId(chain.getArg(0) as Int, 0)
                if (resources is XResources && resources.hasReplacement(id)) {
                    try { getter.invoke(resources, id) }
                    catch (failure: java.lang.reflect.InvocationTargetException) { throw failure.targetException }
                } else chain.proceed()
            }
        }
    }
    fun clear() {
        XposedBridge.clearGuestHooks()
        typedArrayHandles.forEach { it.unhook() }; typedArrayHandles.clear()
        layoutHandle?.unhook(); layoutHandle = null
        XResources.clearGuestState()
    }
}
