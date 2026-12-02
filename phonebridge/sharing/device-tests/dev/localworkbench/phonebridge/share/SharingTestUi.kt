package dev.localworkbench.phonebridge.share

import android.app.Instrumentation
import android.view.accessibility.AccessibilityNodeInfo

/** Compose exposes virtual descendants. Walk only the target app's active window. */
internal fun Instrumentation.shareNode(label: String): AccessibilityNodeInfo? {
    val root = uiAutomation.rootInActiveWindow ?: return null
    if (root.packageName != targetContext.packageName) return null
    fun find(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (listOf(node.text,node.contentDescription).any { value ->
                val s=value?.toString().orEmpty()
                s==label || s.lineSequence().any{it==label} || (label.startsWith("PB-batch-") && s.startsWith(label))
            }) return node
        for (i in 0 until node.childCount) node.getChild(i)?.let { find(it) }?.let { return it }
        return null
    }
    return find(root)
}
