// Kotlin · BottomBarBackgroundScopeTest.kt · JUnit 4 / JVM 11 · 底栏背景作用域回归
package io.github.fplus.core.helper

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BottomBarBackgroundScopeTest {
    private class Node(var parent: Node? = null)

    @Test fun bar_and_nested_children_are_in_scope() {
        val scope = BottomBarBackgroundScope<Node>()
        val bar = Node()
        val child = Node(bar)
        val nested = Node(child)
        scope.track_bar(bar)
        for (node in listOf(bar, child, nested)) {
            assertTrue(scope.contains(node) { it.parent })
        }
    }

    @Test fun unrelated_views_are_out_of_scope() {
        val scope = BottomBarBackgroundScope<Node>()
        scope.track_bar(Node())
        assertFalse(scope.contains(Node()) { it.parent })
    }

    @Test fun tracked_ancestor_does_not_include_sibling_controls() {
        val scope = BottomBarBackgroundScope<Node>()
        val container = Node()
        val bar = Node(container)
        val sibling = Node(container)
        val sibling_child = Node(sibling)
        scope.track_bar(bar)
        scope.track_ancestor(container)
        assertTrue(scope.contains(container) { it.parent })
        assertTrue(scope.contains(bar) { it.parent })
        assertFalse(scope.contains(sibling) { it.parent })
        assertFalse(scope.contains(sibling_child) { it.parent })
    }

    @Test fun ancestor_registration_does_not_register_its_entire_subtree() {
        val scope = BottomBarBackgroundScope<Node>()
        val ancestor = Node()
        val child = Node(ancestor)
        scope.track_ancestor(ancestor)
        assertTrue(scope.contains(ancestor) { it.parent })
        assertFalse(scope.contains(child) { it.parent })
    }

    @Test fun parent_walk_keeps_the_existing_twelve_level_limit() {
        val scope = BottomBarBackgroundScope<Node>()
        val root = Node()
        scope.track_bar(root)
        var child = root
        repeat(11) { child = Node(child) }
        assertTrue(scope.contains(child) { it.parent })
        assertFalse(scope.contains(Node(child)) { it.parent })
    }

    @Test fun cyclic_parent_chain_is_bounded() {
        val scope = BottomBarBackgroundScope<Node>()
        val node = Node()
        node.parent = node
        assertFalse(scope.contains(node) { it.parent })
    }
}
