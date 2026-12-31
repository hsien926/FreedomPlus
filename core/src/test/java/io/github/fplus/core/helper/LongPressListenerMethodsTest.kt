// Kotlin · LongPressListenerMethodsTest.kt · JUnit 4 / JVM 11 · 长按监听继承回归
package io.github.fplus.core.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LongPressListenerMethodsTest {
    interface Callback { fun onPress(x: Float, y: Float) }
    interface ChildCallback : Callback
    open class Parent : Callback {
        override fun onPress(x: Float, y: Float) = Unit
        fun wrongReturn(x: Float, y: Float): Boolean = true
        fun wrongParameters(x: Int, y: Int) = Unit
        companion object { @JvmStatic fun staticCallback(x: Float, y: Float) = Unit }
    }
    class Inherited : Parent()
    class Overridden : Parent() { override fun onPress(x: Float, y: Float) = Unit }

    @Test fun finds_inherited_interface_signature() {
        assertTrue(LongPressListenerMethods.hasCallback(ChildCallback::class.java))
    }

    @Test fun hooks_inherited_implementation_and_excludes_other_signatures() {
        val methods = LongPressListenerMethods.callbacks(Inherited::class.java)
        assertEquals(1, methods.size)
        assertEquals(Parent::class.java, methods.single().declaringClass)
        assertEquals("onPress", methods.single().name)
    }

    @Test fun override_is_not_also_hooked_on_parent() {
        val methods = LongPressListenerMethods.callbacks(Overridden::class.java)
        assertEquals(1, methods.size)
        assertEquals(Overridden::class.java, methods.single().declaringClass)
    }

    @Test fun abstract_interface_is_not_a_hook_target() {
        assertTrue(LongPressListenerMethods.callbacks(ChildCallback::class.java).isEmpty())
    }
}
