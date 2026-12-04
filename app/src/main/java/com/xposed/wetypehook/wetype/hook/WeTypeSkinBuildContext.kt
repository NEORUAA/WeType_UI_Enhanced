package com.xposed.wetypehook.wetype.hook

import android.content.Context
import android.content.res.Resources
import android.util.TypedValue
import com.xposed.wetypehook.xposed.Log
import com.xposed.wetypehook.xposed.hookBefore
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

internal object WeTypeSkinBuildContext {
    private val buildDarkMode = ThreadLocal<Boolean?>()

    fun currentDarkMode(): Boolean? = buildDarkMode.get()

    inline fun <T> withBuildDarkMode(isDark: Boolean, block: () -> T): T {
        val previous = buildDarkMode.get()
        buildDarkMode.set(isDark)
        return try {
            block()
        } finally {
            if (previous == null) buildDarkMode.remove() else buildDarkMode.set(previous)
        }
    }

    fun resolveTargetDarkMode(
        theme: Resources.Theme? = null,
        resources: Resources? = null,
        themeDarkMode: (Resources.Theme) -> Boolean? = WeTypeThemeMode::themeDarkMode,
        fallback: (Resources?) -> Boolean
    ): Boolean {
        currentDarkMode()?.let { return it }
        theme?.let(themeDarkMode)?.let { return it }
        return fallback(resources)
    }

    fun install() {
        val targets = WeTypeThemeMode.getSkinBuildTargets() ?: run {
            Log.i("Unavailable: WeType skin build context targets")
            return
        }
        installDrawablePairHook(targets.drawablePairMethod)
        installResColorCacheBypass(targets.resColorCacheMethod)
        installAttrColorCacheBypass(targets.attrColorCacheMethod)
    }

    fun prepareForHotReload() {
        buildDarkMode.remove()
    }

    private fun installDrawablePairHook(method: Method?) {
        if (method == null) {
            Log.i("Unavailable: WeType skin drawable pair context")
            return
        }
        val fn0Interface = method.parameterTypes.getOrNull(1)?.takeIf {
            it.isInterface && it == method.parameterTypes.getOrNull(2)
        } ?: return
        runCatching {
            method.hookBefore { param ->
                val lightFn = param[1]
                if (lightFn != null && fn0Interface.isInstance(lightFn)) {
                    param[1] = wrapFunction0WithDarkMode(fn0Interface, lightFn, isDark = false)
                }
                val darkFn = param[2]
                if (darkFn != null && fn0Interface.isInstance(darkFn)) {
                    param[2] = wrapFunction0WithDarkMode(fn0Interface, darkFn, isDark = true)
                }
            }
            Log.i("Success: Hook WeType skin drawable pair context (${method.declaringClass.name})")
        }.onFailure {
            Log.i("Failed: Hook WeType skin drawable pair context")
            Log.i(it)
        }
    }

    private fun installResColorCacheBypass(method: Method?) {
        if (method == null) {
            Log.i("Unavailable: WeType resource color cache bypass")
            return
        }
        runCatching {
            method.hookBefore { param ->
                if (currentDarkMode() == null) return@hookBefore
                val context = param[0] as? Context
                val resId = param[1] as? Int ?: return@hookBefore
                if (context == null) {
                    param.result = 0
                    return@hookBefore
                }
                runCatching {
                    @Suppress("DEPRECATION")
                    context.resources.getColor(resId)
                }.onSuccess { color ->
                    param.result = color
                }
            }
            Log.i("Success: Hook WeType resource color cache bypass (${method.declaringClass.name})")
        }.onFailure {
            Log.i("Failed: Hook WeType resource color cache bypass")
            Log.i(it)
        }
    }

    private fun installAttrColorCacheBypass(method: Method?) {
        if (method == null) {
            Log.i("Unavailable: WeType attr color cache bypass")
            return
        }
        runCatching {
            method.hookBefore { param ->
                val targetDark = currentDarkMode() ?: return@hookBefore
                val context = param[0] as? Context
                val attrResId = param[1] as? Int ?: return@hookBefore
                val theme = WeTypeThemeMode.themeForDarkMode(targetDark)
                    ?: context?.theme
                    ?: return@hookBefore
                runCatching {
                    resolveThemeAttributeInt(theme, attrResId)
                }.onSuccess { color ->
                    param.result = color
                }
            }
            Log.i("Success: Hook WeType attr color cache bypass (${method.declaringClass.name})")
        }.onFailure {
            Log.i("Failed: Hook WeType attr color cache bypass")
            Log.i(it)
        }
    }

    private fun resolveThemeAttributeInt(
        theme: Resources.Theme,
        attrResId: Int,
        depth: Int = 0
    ): Int {
        if (attrResId == 0 || depth >= 8) return 0
        val outValue = TypedValue()
        if (!theme.resolveAttribute(attrResId, outValue, true)) return 0
        if (outValue.type == TypedValue.TYPE_ATTRIBUTE) {
            return resolveThemeAttributeInt(theme, outValue.data, depth + 1)
        }
        return outValue.data
    }
}

internal fun wrapFunction0WithDarkMode(
    fn0Interface: Class<*>,
    target: Any,
    isDark: Boolean
): Any = Proxy.newProxyInstance(
    fn0Interface.classLoader,
    arrayOf(fn0Interface)
) { _, method, args ->
    val invokeTarget: () -> Any? = {
        try {
            if (args == null) method.invoke(target) else method.invoke(target, *args)
        } catch (error: InvocationTargetException) {
            throw error.targetException ?: error
        }
    }
    if (method.declaringClass == Any::class.java) {
        invokeTarget()
    } else {
        WeTypeSkinBuildContext.withBuildDarkMode(isDark, invokeTarget)
    }
}
