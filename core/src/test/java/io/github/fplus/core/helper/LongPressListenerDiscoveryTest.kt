// Kotlin · LongPressListenerDiscoveryTest.kt · JUnit 4 / JVM 11 · 监听器实例与替换行为回归
package io.github.fplus.core.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LongPressListenerDiscoveryTest {
    interface Callback { fun onPress(x: Float, y: Float) }
    class First : Callback { override fun onPress(x: Float, y: Float) = Unit }
    class Second : Callback { override fun onPress(x: Float, y: Float) = Unit }
    open class Boundary {
        var boundary_listener: Callback? = First()
    }
    open class Owner : Boundary() {
        var listener: Callback? = null
        var ignored: Runnable? = Runnable { }
        var concrete: First = First()
        companion object { @JvmField var static_listener: Callback = First() }
    }
    class Child : Owner()

    private val discovery = LongPressListenerDiscovery(Boundary::class.java)

    @Test fun same_owner_class_can_hold_different_listener_classes() {
        val first = Owner().apply { listener = First() }
        val second = Owner().apply { listener = Second() }
        assertSame(first.listener, discovery.listeners(first).single().second)
        assertSame(second.listener, discovery.listeners(second).single().second)
    }

    @Test fun replacement_is_read_after_fields_are_cached() {
        val owner = Owner().apply { listener = First() }
        val original_field = discovery.listeners(owner).single().first
        owner.listener = Second()
        val replacement = discovery.listeners(owner).single()
        assertSame(original_field, replacement.first)
        assertSame(owner.listener, replacement.second)
    }

    @Test fun null_listener_does_not_disable_later_discovery() {
        val owner = Owner()
        assertTrue(discovery.listeners(owner).isEmpty())
        owner.listener = First()
        assertSame(owner.listener, discovery.listeners(owner).single().second)
    }

    @Test fun clearing_listener_does_not_return_stale_object() {
        val owner = Owner().apply { listener = First() }
        discovery.listeners(owner)
        owner.listener = null
        assertTrue(discovery.listeners(owner).isEmpty())
    }

    @Test fun inherits_fields_but_stops_before_boundary_and_ignores_non_callbacks() {
        val child = Child().apply { listener = Second() }
        val found = discovery.listeners(child)
        assertEquals(listOf("listener"), found.map { it.first.name })
        assertSame(child.listener, found.single().second)
    }
}
