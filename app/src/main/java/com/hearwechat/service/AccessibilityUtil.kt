package com.hearwechat.service

import android.view.accessibility.AccessibilityNodeInfo

object AccessibilityUtil {

    fun findFirstByText(root: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (root == null || text.isBlank()) return null
        val results = root.findAccessibilityNodeInfosByText(text)
        return results.firstOrNull()
    }

    fun findFirstByViewId(root: AccessibilityNodeInfo?, viewId: String): AccessibilityNodeInfo? {
        if (root == null || viewId.isBlank()) return null
        return try {
            root.findAccessibilityNodeInfosByViewId(viewId).firstOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    fun findFirstByClassName(root: AccessibilityNodeInfo?, className: String): AccessibilityNodeInfo? {
        if (root == null || className.isBlank()) return null
        return traverse(root) { node ->
            node.className?.toString() == className
        }
    }

    fun findFirstEditable(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        return traverse(root) { node -> node.isEditable }
    }

    fun findClickableAncestor(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var current = node
        while (current != null) {
            if (current.isClickable) return current
            current = current.parent
        }
        return null
    }

    private fun traverse(
        node: AccessibilityNodeInfo?,
        matcher: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        if (matcher(node)) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index)
            val found = traverse(child, matcher)
            if (found != null) return found
        }
        return null
    }
}
