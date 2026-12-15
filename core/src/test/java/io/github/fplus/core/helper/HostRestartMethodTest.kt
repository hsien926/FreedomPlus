// Kotlin · HostRestartMethodTest.kt · JVM 11 / JUnit 4 · 重启签名回归
@file:Suppress("UNUSED_PARAMETER")
package io.github.fplus.core.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class HostRestartMethodTest {
    private class ContextValue
    private class OtherContext
    private class StaticRestart {
        companion object {
            @JvmStatic fun restart(context: ContextValue) = Unit
        }
    }
    private class InstanceRestart {
        fun restart(context: ContextValue) = Unit
    }
    private class WrongReturn {
        companion object {
            @JvmStatic fun restart(context: ContextValue): Boolean = true
        }
    }
    private class Ambiguous {
        companion object {
            @JvmStatic fun first(context: ContextValue) = Unit
            @JvmStatic fun second(context: ContextValue) = Unit
        }
    }

    @Test fun unique_static_void_context_is_selected() {
        val method = HostRestartMethod.select(StaticRestart::class.java, ContextValue::class.java)
        assertNotNull(method)
        assertEquals("restart", method?.name)
    }
    @Test fun instance_restart_is_rejected() {
        assertNull(HostRestartMethod.select(InstanceRestart::class.java, ContextValue::class.java))
    }
    @Test fun wrong_return_type_is_rejected() {
        assertNull(HostRestartMethod.select(WrongReturn::class.java, ContextValue::class.java))
    }
    @Test fun ambiguous_signature_is_rejected() {
        assertNull(HostRestartMethod.select(Ambiguous::class.java, ContextValue::class.java))
    }
    @Test fun context_type_must_match_exactly() {
        assertNull(HostRestartMethod.select(StaticRestart::class.java, OtherContext::class.java))
    }
    @Test fun missing_class_is_rejected() {
        assertNull(HostRestartMethod.select(null, ContextValue::class.java))
    }
}
