package com.xposed.wetypehook.wetype.hook

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.util.Log
import com.xposed.wetypehook.wetype.graphics.WeTypeColorOsMaterial
import com.xposed.wetypehook.wetype.settings.WeTypeSettings
import org.luckypray.dexkit.DexKitBridge
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

internal data class SkinBuildTargets(
    val drawablePairMethod: Method?,
    val attrColorCacheMethod: Method?,
    val resColorCacheMethod: Method?
)

/** Reads the active keyboard skin, including the host's manual light/dark override. */
internal object WeTypeThemeMode {
    private const val TAG = "MIUIIME.Theme"
    private const val HOST_SKIN_PACKAGE = "com.tencent.wetype.plugin.hld.skin."
    private const val HOST_SKIN_UTILS_PACKAGE = "com.tencent.wetype.plugin.hld.skin.utils."
    private const val HOST_UTILS_PACKAGE = "com.tencent.wetype.plugin.hld.utils."
    private const val MANAGER_CACHE_PREFIX = "com.xposed.wetypehook.com.tencent.wetype.skin.v2"
    private const val CACHE_ENTRY_COUNT = 5
    private var installedClassLoader: ClassLoader? = null
    private var installedSourceIdentity: String? = null
    private var installedProvider: (() -> Boolean?)? = null
    private var colorOsSearchSkin: SearchSkin? = null
    private var skinThemes: SkinThemes? = null
    private var skinBuildTargets: SkinBuildTargets? = null

    @Volatile private var originalSearchSkin: Int? = null

    private data class ResolvedSkinHooks(
        val darkModeAccessor: Method,
        val buildTargets: SkinBuildTargets
    )

    @Synchronized
    fun install(classLoader: ClassLoader, sourceDir: String) {
        val source = File(sourceDir)
        val sourceIdentity = "$sourceDir\n${source.length()}\n${source.lastModified()}"
        if (installedClassLoader === classLoader && installedSourceIdentity == sourceIdentity) {
            // Settings cleanup may have detached this provider without retiring this object.
            WeTypeSettings.setHostDarkModeProvider(installedProvider)
            return
        }
        installedClassLoader = classLoader
        installedSourceIdentity = sourceIdentity
        installedProvider = null
        colorOsSearchSkin = null
        skinThemes = null
        skinBuildTargets = null
        WeTypeSettings.setHostDarkModeProvider(null)

        val cacheKey = "$MANAGER_CACHE_PREFIX.${Integer.toHexString(sourceDir.hashCode())}"
        val resolvedHooks = runCatching {
            readCachedHooks(classLoader, cacheKey, sourceIdentity)?.let { return@runCatching it }
            System.loadLibrary("dexkit")
            DexKitBridge.create(sourceDir).use { bridge ->
                // The log tag identifies the manager without depending on obfuscated names.
                val manager = bridge.findMethod {
                    matcher {
                        returnType = String::class.java.name
                        paramCount = 0
                        usingStrings("ImeSkinManager")
                    }
                }.mapNotNull { result ->
                    runCatching { result.getMethodInstance(classLoader) }.getOrNull()
                }.filter { method ->
                    method.name == "getTAG" &&
                        method.declaringClass.name.startsWith(HOST_SKIN_PACKAGE)
                }.map { it.declaringClass }.distinct().singleOrNull()
                    ?: error("Could not uniquely identify the host skin manager")

                val darkModeAccessor = resolveDarkModeAccessor(manager)
                    ?: error("Could not uniquely identify the host skin mode accessor")
                val buildTargets = resolveSkinBuildTargets(bridge, classLoader)
                // Only strings cross module generations. This avoids retaining the old loader
                // or reopening its native library while Android has not unloaded it yet.
                runCatching {
                    val payload = listOf(
                        sourceIdentity,
                        manager.name,
                        serializeMethod(buildTargets.drawablePairMethod),
                        serializeMethod(buildTargets.attrColorCacheMethod),
                        serializeMethod(buildTargets.resColorCacheMethod)
                    ).joinToString("\n")
                    System.setProperty(cacheKey, payload)
                }
                ResolvedSkinHooks(darkModeAccessor, buildTargets)
            }
        }.onFailure {
            Log.w(TAG, "Host skin mode unavailable; using resource configuration", it)
        }.getOrNull() ?: return

        val accessor = resolvedHooks.darkModeAccessor
        skinBuildTargets = resolvedHooks.buildTargets
        skinThemes = runCatching { SkinThemes(accessor.declaringClass) }
            .onFailure { Log.w(TAG, "Host light/dark themes unavailable", it) }.getOrNull()

        val failed = AtomicBoolean(false)
        val reading = ThreadLocal<Boolean>()
        val provider: () -> Boolean? = {
            if (failed.get() || reading.get() == true) {
                null
            } else {
                reading.set(true)
                try {
                    runCatching { accessor.invoke(null) as Boolean }.getOrElse {
                        // A broken host accessor must not throw or log on every resource read.
                        if (failed.compareAndSet(false, true)) {
                            Log.w(TAG, "Host skin mode read failed; using resource configuration", it)
                        }
                        null
                    }
                } finally {
                    // Initializing a host skin manager may itself resolve a themed resource.
                    reading.remove()
                }
            }
        }
        installedProvider = provider
        if (WeTypeColorOsMaterial.isSupported) {
            colorOsSearchSkin = runCatching { SearchSkin(accessor.declaringClass) }
                .onFailure { Log.w(TAG, "ColorOS search skin unavailable", it) }.getOrNull()
        }
        WeTypeSettings.setHostDarkModeProvider(provider)
        Log.i(TAG, "Resolved host skin mode from ${accessor.declaringClass.name}")
    }

    fun getSkinBuildTargets(): SkinBuildTargets? = skinBuildTargets

    fun themeForDarkMode(isDark: Boolean): Resources.Theme? =
        skinThemes?.themeForDarkMode(isDark)

    fun themeDarkMode(theme: Resources.Theme?): Boolean? =
        skinThemes?.themeDarkMode(theme)

    fun isPreferredDarkMode(resources: Resources): Boolean {
        // The saved toggle belongs to the selected skin, even while the search editor uses dark colors.
        originalSearchSkin?.let { return it == colorOsSearchSkin?.darkIndex }
        return WeTypeSettings.isHostDarkMode(resources)
    }

    fun updateColorOsSearchSkin(useDark: Boolean, configuration: Configuration? = null) {
        val skin = colorOsSearchSkin ?: return
        if (!useDark && originalSearchSkin == null) return
        runCatching {
            val manager = skin.manager.invoke(null) ?: return
            val current = skin.current.invoke(manager) as Int
            if (useDark) {
                if (current == skin.darkIndex) return
                originalSearchSkin = current
                skin.change.invoke(manager, skin.darkIndex)
            } else {
                val original = originalSearchSkin ?: return
                if (current == skin.darkIndex) skin.restore(manager, original, configuration)
                originalSearchSkin = null
            }
        }.onFailure { Log.w(TAG, "Could not update the ColorOS search skin", it) }
    }

    private class SkinThemes(managerType: Class<*>) {
        private val themeByIndex: Method = managerType.declaredMethods.single { method ->
            Modifier.isStatic(method.modifiers) &&
                method.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType)) &&
                method.returnType == Resources.Theme::class.java
        }.apply { isAccessible = true }

        private val lightIndex: Int
        private val darkIndex: Int
        private val readingTheme = ThreadLocal<Boolean>()

        init {
            val skinEnum = managerType.declaredMethods.single { method ->
                !Modifier.isStatic(method.modifiers) && method.parameterCount == 0 && method.returnType.isEnum
            }.returnType
            val idGetter = skinEnum.declaredMethods.single { method ->
                !Modifier.isStatic(method.modifiers) && method.parameterCount == 0 &&
                    method.returnType == Int::class.javaPrimitiveType
            }.apply { isAccessible = true }
            val constants = checkNotNull(skinEnum.enumConstants)
            val darkConstant = constants.single { (it as Enum<*>).name == "SKIN_DARK" }
            val lightConstant = constants.singleOrNull {
                val enumName = (it as Enum<*>).name
                enumName == "SKIN_WHITE" || enumName == "SKIN_LIGHT"
            } ?: constants.single { it !== darkConstant }
            lightIndex = idGetter.invoke(lightConstant) as Int
            darkIndex = idGetter.invoke(darkConstant) as Int
        }

        fun themeForDarkMode(isDark: Boolean): Resources.Theme? {
            if (readingTheme.get() == true) return null
            readingTheme.set(true)
            return try {
                runCatching {
                    themeByIndex.invoke(null, if (isDark) darkIndex else lightIndex) as? Resources.Theme
                }.getOrNull()
            } finally {
                readingTheme.remove()
            }
        }

        fun themeDarkMode(theme: Resources.Theme?): Boolean? {
            if (theme == null || readingTheme.get() == true) return null
            val light = themeForDarkMode(false) ?: return null
            val dark = themeForDarkMode(true) ?: return null
            if (light === dark) return null
            return when {
                theme === dark -> true
                theme === light -> false
                else -> null
            }
        }
    }

    private class SearchSkin(type: Class<*>) {
        private val configurationHandler = type.declaredMethods.single { method ->
            !Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE &&
                method.parameterCount == 2 && method.parameterTypes[1] == Configuration::class.java
        }.apply { isAccessible = true }
        private val owner = type.declaredFields.single { Modifier.isStatic(it.modifiers) && it.type == type }
            .apply { isAccessible = true }
        private val managerType = configurationHandler.parameterTypes[0]
        val manager: Method = type.declaredMethods.single { method ->
            Modifier.isStatic(method.modifiers) && method.parameterCount == 0 && method.returnType == managerType
        }.apply { isAccessible = true }
        val current: Method = managerType.declaredMethods.single { method ->
            !Modifier.isStatic(method.modifiers) && method.parameterCount == 0 &&
                method.returnType == Int::class.javaPrimitiveType
        }.apply { isAccessible = true }
        val change: Method = managerType.declaredMethods.single { method ->
            !Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE &&
                method.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
        }.apply { isAccessible = true }

        val darkIndex: Int = type.declaredMethods.single { method ->
            !Modifier.isStatic(method.modifiers) && method.parameterCount == 0 && method.returnType.isEnum
        }.returnType.let { skin ->
            val dark = checkNotNull(skin.enumConstants).single { (it as Enum<*>).name == "SKIN_DARK" }
            skin.declaredMethods.single { method ->
                !Modifier.isStatic(method.modifiers) && method.parameterCount == 0 &&
                    method.returnType == Int::class.javaPrimitiveType
            }.apply { isAccessible = true }.invoke(dark) as Int
        }

        fun restore(target: Any, original: Int, configuration: Configuration?) {
            // Re-evaluate the host's preference after a system or manual theme change in Search.
            if (configuration != null && runCatching {
                    configurationHandler.invoke(owner.get(null), target, configuration)
                }.isSuccess) return
            change.invoke(target, original)
        }
    }

    private fun resolveSkinBuildTargets(bridge: DexKitBridge, classLoader: ClassLoader): SkinBuildTargets {
        val drawablePairMethod = runCatching {
            bridge.findMethod {
                matcher {
                    returnType = "void"
                    paramCount = 3
                    usingStrings("<this>", "drawable", "darkDrawable")
                }
            }.mapNotNull { data ->
                runCatching { data.getMethodInstance(classLoader) }.getOrNull()
            }.singleOrNull { method ->
                Modifier.isStatic(method.modifiers) &&
                    method.declaringClass.name.startsWith(HOST_SKIN_UTILS_PACKAGE) &&
                    method.parameterTypes[1].isInterface &&
                    method.parameterTypes[1] == method.parameterTypes[2] &&
                    method.parameterTypes[1].declaredMethods.count {
                        !Modifier.isStatic(it.modifiers) && it.parameterCount == 0
                    } == 1
            }?.apply { isAccessible = true }
        }.onFailure {
            Log.w(TAG, "Host skin drawable pair builder unavailable", it)
        }.getOrNull()

        val cacheCandidates = runCatching {
            bridge.findMethod {
                matcher {
                    returnType = "int"
                    paramCount = 2
                    usingStrings("UICacheMap get:")
                }
            }.mapNotNull { data ->
                val method = runCatching { data.getMethodInstance(classLoader) }.getOrNull()
                    ?: return@mapNotNull null
                if (Modifier.isStatic(method.modifiers) ||
                    !method.declaringClass.name.startsWith(HOST_UTILS_PACKAGE) ||
                    !method.parameterTypes.contentEquals(
                        arrayOf(Context::class.java, Int::class.javaPrimitiveType)
                    )
                ) {
                    return@mapNotNull null
                }
                data to method
            }
        }.onFailure {
            Log.w(TAG, "Host UI color cache methods unavailable", it)
        }.getOrDefault(emptyList())

        val attrColorCacheMethod = cacheCandidates.singleOrNull { (data, method) ->
            val outerName = method.declaringClass.enclosingClass?.name
                ?: method.declaringClass.name.substringBefore('$')
            data.invokes.any { callee ->
                callee.declaredClassName == outerName &&
                    callee.paramTypeNames == listOf("int") &&
                    callee.returnTypeName == "int"
            }
        }?.second?.apply { isAccessible = true }

        val resColorCacheMethod = cacheCandidates.singleOrNull { (data, method) ->
            val outerName = method.declaringClass.enclosingClass?.name
                ?: method.declaringClass.name.substringBefore('$')
            data.invokes.any { callee ->
                callee.declaredClassName != outerName &&
                    callee.paramTypeNames == listOf(Context::class.java.name, "int") &&
                    callee.returnTypeName == "int"
            }
        }?.second?.apply { isAccessible = true }

        return SkinBuildTargets(
            drawablePairMethod = drawablePairMethod,
            attrColorCacheMethod = attrColorCacheMethod,
            resColorCacheMethod = resColorCacheMethod
        )
    }

    private fun readCachedHooks(
        classLoader: ClassLoader,
        cacheKey: String,
        sourceIdentity: String
    ): ResolvedSkinHooks? = runCatching {
        val entry = System.getProperty(cacheKey) ?: return@runCatching null
        val parts = entry.split('\n')
        // sourceIdentity spans 3 lines (sourceDir, length, lastModified).
        val idParts = sourceIdentity.split('\n')
        if (parts.size != idParts.size + CACHE_ENTRY_COUNT - 1) return@runCatching null
        if (parts.take(idParts.size) != idParts) return@runCatching null
        val managerClass = parts[idParts.size]
        if (!managerClass.startsWith(HOST_SKIN_PACKAGE)) return@runCatching null
        val darkModeAccessor = resolveDarkModeAccessor(Class.forName(managerClass, false, classLoader))
            ?: return@runCatching null
        val drawablePair = decodeCachedMethod(classLoader, parts[idParts.size + 1]) ?: return@runCatching null
        val attrCache = decodeCachedMethod(classLoader, parts[idParts.size + 2]) ?: return@runCatching null
        val resCache = decodeCachedMethod(classLoader, parts[idParts.size + 3]) ?: return@runCatching null
        ResolvedSkinHooks(
            darkModeAccessor = darkModeAccessor,
            buildTargets = SkinBuildTargets(
                drawablePairMethod = drawablePair.value,
                attrColorCacheMethod = attrCache.value,
                resColorCacheMethod = resCache.value
            )
        )
    }.getOrNull()

    private class DecodedMethod(val value: Method?)

    private fun serializeMethod(method: Method?): String {
        if (method == null) return ""
        val params = method.parameterTypes.joinToString(",") { it.name }
        return "${method.declaringClass.name}|${method.name}|$params"
    }

    private fun decodeCachedMethod(classLoader: ClassLoader, encoded: String): DecodedMethod? {
        if (encoded.isEmpty()) return DecodedMethod(null)
        val parts = encoded.split('|')
        if (parts.size != 3) return null
        val paramNames = if (parts[2].isEmpty()) emptyList() else parts[2].split(',')
        val clazz = Class.forName(parts[0], false, classLoader)
        val method = clazz.declaredMethods.firstOrNull { candidate ->
            candidate.name == parts[1] && candidate.parameterTypes.map { it.name } == paramNames
        }?.apply { isAccessible = true } ?: return null
        return DecodedMethod(method)
    }

    private fun resolveDarkModeAccessor(manager: Class<*>): Method? {
        // The manager owns the light, dark, and current skin themes. Requiring those
        // accessors excludes unrelated classes that happen to reuse its log tag.
        val methods = manager.declaredMethods
        val hasTagGetter = methods.any { method ->
            method.name == "getTAG" && method.parameterTypes.isEmpty() &&
                method.returnType == String::class.java && !Modifier.isStatic(method.modifiers)
        }
        if (!hasTagGetter) return null
        val ownsSkinThemes = methods.count { method ->
            Modifier.isStatic(method.modifiers) &&
                method.parameterTypes.isEmpty() &&
                method.returnType == Resources.Theme::class.java
        } >= 2
        if (!ownsSkinThemes) return null

        return methods.singleOrNull { method ->
            Modifier.isStatic(method.modifiers) &&
                method.parameterTypes.isEmpty() &&
                method.returnType == Boolean::class.javaPrimitiveType
        }?.apply { isAccessible = true }
    }
}
