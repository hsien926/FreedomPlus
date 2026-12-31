// Kotlin · ObserverBindingStateTest.kt · JUnit 4 / JVM 11 · 注册计数与生命周期回归
package io.github.fplus.core.helper

import org.junit.Assert.*
import org.junit.Test

class ObserverBindingStateTest {
    private class Observer {
        var alive = true
        var registrations = 0
        var removals = 0
        var listeners = 0
    }

    private fun new_state() = ObserverBindingState<Observer>(
        is_alive = { it.alive },
        register = {
            check(it.alive)
            it.registrations++
            it.listeners++
        },
        unregister = {
            check(it.alive)
            it.removals++
            it.listeners--
        },
    )

    @Test fun binding_before_attach_does_not_register_a_floating_observer() {
        val state = new_state()
        state.attach(null)
        assertNull(state.observer)
        assertTrue(state.is_active)
        val window = Observer()
        state.attach(window)
        assertSame(window, state.observer)
        assertEquals(1, window.listeners)
    }

    @Test fun selected_and_resume_are_idempotent_on_the_same_window() {
        val state = new_state()
        val window = Observer()
        repeat(3) { state.attach(window) }
        assertEquals(1, window.registrations)
        state.cancel()
        assertEquals(1, window.removals)
        assertEquals(0, window.listeners)
    }

    @Test fun detach_removes_registration_but_reattach_restores_it() {
        val state = new_state()
        val first = Observer()
        val second = Observer()
        state.attach(first)
        state.detach()
        assertEquals(0, first.listeners)
        assertNull(state.observer)
        assertTrue(state.is_active)
        state.attach(second)
        assertSame(second, state.observer)
        assertEquals(1, second.listeners)
    }

    @Test fun changed_window_removes_old_listener_before_registering_new_one() {
        val state = new_state()
        val first = Observer()
        val second = Observer()
        state.attach(first)
        state.attach(second)
        assertEquals(1, first.removals)
        assertEquals(0, first.listeners)
        assertEquals(1, second.listeners)
    }

    @Test fun unselect_or_pause_cancels_automatic_reattach() {
        val state = new_state()
        val first = Observer()
        val second = Observer()
        state.attach(first)
        state.cancel()
        state.attach(second)
        assertFalse(state.is_active)
        assertNull(state.observer)
        assertEquals(0, first.listeners)
        assertEquals(0, second.registrations)
    }

    @Test fun cancel_before_first_attach_never_registers() {
        val state = new_state()
        state.attach(null)
        state.cancel()
        val window = Observer()
        state.attach(window)
        assertEquals(0, window.registrations)
    }

    @Test fun cancel_after_detach_is_terminal_and_idempotent() {
        val state = new_state()
        val window = Observer()
        state.attach(window)
        state.detach()
        state.cancel()
        state.cancel()
        state.attach(window)
        assertEquals(1, window.registrations)
        assertEquals(1, window.removals)
        assertNull(state.observer)
    }

    @Test fun destroyed_observer_is_not_called_during_cancel() {
        val state = new_state()
        val window = Observer()
        state.attach(window)
        window.alive = false
        state.cancel()
        assertFalse(state.is_active)
        assertNull(state.observer)
        assertEquals(0, window.removals)
    }

    @Test fun dead_observer_does_not_block_registration_on_a_new_window() {
        val state = new_state()
        val first = Observer()
        val second = Observer()
        state.attach(first)
        first.alive = false
        state.attach(second)
        assertSame(second, state.observer)
        assertEquals(1, second.registrations)
        assertEquals(0, first.removals)
    }

    @Test fun dead_current_observer_is_not_registered() {
        val state = new_state()
        val window = Observer().apply { alive = false }
        state.attach(window)
        assertNull(state.observer)
        assertEquals(0, window.registrations)
    }

    @Test fun reselect_after_cancel_uses_a_fresh_binding() {
        val window = Observer()
        val old = new_state()
        old.attach(window)
        old.cancel()
        val replacement = new_state()
        replacement.attach(window)
        old.attach(window)
        assertEquals(2, window.registrations)
        assertEquals(1, window.listeners)
        replacement.cancel()
        assertEquals(0, window.listeners)
    }

    @Test fun failed_registration_does_not_create_a_phantom_record() {
        val window = Observer()
        val state = ObserverBindingState<Observer>(
            is_alive = { it.alive },
            register = { throw IllegalStateException("registration failed") },
            unregister = { fail("不存在实际注册，不应移除") },
        )
        try {
            state.attach(window)
            fail("应暴露注册异常")
        } catch (_: IllegalStateException) {
            assertNull(state.observer)
        }
        state.cancel()
        assertFalse(state.is_active)
    }

    @Test fun removal_failure_still_releases_observer_and_cancels_state() {
        val window = Observer()
        val state = ObserverBindingState<Observer>(
            is_alive = { it.alive },
            register = {},
            unregister = { throw IllegalStateException("unexpected removal failure") },
        )
        state.attach(window)
        try {
            state.cancel()
            fail("存活观察者上的异常不应被吞掉")
        } catch (_: IllegalStateException) {
            assertNull(state.observer)
            assertFalse(state.is_active)
        }
    }
}
