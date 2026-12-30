package com.xposed.wetypehook.wetype.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

private fun interface HostFunction0 {
    fun invoke(): String
}

class WeTypeSkinBuildContextTest {
    @Test
    fun nestedBuildDirectionsRestorePreviousModeAndCleanUp() {
        assertNull(WeTypeSkinBuildContext.currentDarkMode())
        WeTypeSkinBuildContext.withBuildDarkMode(true) {
            assertEquals(true, WeTypeSkinBuildContext.currentDarkMode())
            WeTypeSkinBuildContext.withBuildDarkMode(false) {
                assertEquals(false, WeTypeSkinBuildContext.currentDarkMode())
            }
            assertEquals(true, WeTypeSkinBuildContext.currentDarkMode())
        }
        assertNull(WeTypeSkinBuildContext.currentDarkMode())
    }

    @Test
    fun exceptionInsideBuildDirectionRestoresPreviousState() {
        WeTypeSkinBuildContext.withBuildDarkMode(false) {
            val expected = IllegalStateException("boom")
            val thrown = assertThrows(IllegalStateException::class.java) {
                WeTypeSkinBuildContext.withBuildDarkMode(true) {
                    assertEquals(true, WeTypeSkinBuildContext.currentDarkMode())
                    throw expected
                }
            }
            assertSame(expected, thrown)
            assertEquals(false, WeTypeSkinBuildContext.currentDarkMode())
        }
        assertNull(WeTypeSkinBuildContext.currentDarkMode())
    }

    @Test
    fun wrappedFunction0SuppliesLightAndDarkBuildDirectionAndForwardsObjectMethods() {
        val observedModes = mutableListOf<Boolean?>()
        val target = object : HostFunction0 {
            override fun invoke(): String {
                observedModes += WeTypeSkinBuildContext.currentDarkMode()
                return "ok:${WeTypeSkinBuildContext.currentDarkMode()}"
            }

            override fun toString(): String = "target-string:${WeTypeSkinBuildContext.currentDarkMode()}"
        }

        val lightProxy = wrapFunction0WithDarkMode(HostFunction0::class.java, target, isDark = false) as HostFunction0
        val darkProxy = wrapFunction0WithDarkMode(HostFunction0::class.java, target, isDark = true) as HostFunction0

        assertEquals("target-string:null", lightProxy.toString())
        assertEquals("ok:false", lightProxy.invoke())
        assertEquals("ok:true", darkProxy.invoke())
        assertEquals(listOf(false, true), observedModes)
        assertNull(WeTypeSkinBuildContext.currentDarkMode())
    }

    @Test
    fun wrappedFunction0UnwrapsTargetExceptionsAndRestoresDirection() {
        val boom = IllegalArgumentException("host error")
        val target = HostFunction0 { throw boom }
        val proxy = wrapFunction0WithDarkMode(HostFunction0::class.java, target, isDark = true) as HostFunction0

        val thrown = assertThrows(IllegalArgumentException::class.java) {
            proxy.invoke()
        }
        assertSame(boom, thrown)
        assertNull(WeTypeSkinBuildContext.currentDarkMode())
    }

    @Test
    fun resolveTargetDarkModeFollowsPriorityOrder() {
        assertEquals(false, WeTypeSkinBuildContext.withBuildDarkMode(false) {
            WeTypeSkinBuildContext.resolveTargetDarkMode(
                theme = null,
                themeDarkMode = { true },
                fallback = { true }
            )
        })
        assertEquals(true, WeTypeSkinBuildContext.withBuildDarkMode(true) {
            WeTypeSkinBuildContext.resolveTargetDarkMode(
                theme = null,
                themeDarkMode = { false },
                fallback = { false }
            )
        })
        assertEquals(false, WeTypeSkinBuildContext.resolveTargetDarkMode(
            theme = null,
            themeDarkMode = { null },
            fallback = { false }
        ))
        assertEquals(true, WeTypeSkinBuildContext.resolveTargetDarkMode(
            theme = null,
            themeDarkMode = { null },
            fallback = { true }
        ))
    }
}
