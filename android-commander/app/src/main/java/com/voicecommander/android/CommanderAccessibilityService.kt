package com.voicecommander.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

data class ScreenNode(
    val text: String,
    val contentDescription: String,
    val className: String,
    val viewId: String,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val bounds: String,
)

/**
 * Provides live cross-app UI inspection and direct control inside open Android apps.
 * Only runs actions explicitly triggered by the user's command plan.
 */
class CommanderAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: CommanderAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand tree reading keeps battery usage low and avoids background tracking.
    }

    override fun onInterrupt() {
        // Nothing queued to cancel.
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun getActivePackage(): String {
        val root = rootInActiveWindow ?: return ""
        return root.packageName?.toString().orEmpty()
    }

    /**
     * Reads genuinely selected or focused text from the active app for verified Copy commands.
     */
    fun getSelectedOrFocusedText(): String {
        val root = rootInActiveWindow ?: return ""
        val nodes = collectAllNodes(root, limit = 300)
        for (node in nodes) {
            val text = node.text?.toString().orEmpty()
            val start = node.textSelectionStart
            val end = node.textSelectionEnd
            if (text.isNotEmpty() && start >= 0 && end > start && end <= text.length) {
                return text.substring(start, end).trim()
            }
        }
        val focused = nodes.firstOrNull { it.isFocused && !it.text.isNullOrBlank() }
        return focused?.text?.toString()?.trim().orEmpty()
    }

    /**
     * Collects root nodes from ALL visible interactive windows (active app + heads-up call popups
     * + system notification banners) so incoming call popups are visible and clickable.
     */
    private fun collectSearchRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            val allWindows = windows
            if (!allWindows.isNullOrEmpty()) {
                for (win in allWindows) {
                    val r = win.root ?: continue
                    // Skip our own floating orb overlay so we don't accidentally click ourselves
                    if (r.packageName?.toString() == packageName) continue
                    roots.add(r)
                }
            }
        } catch (_: Exception) {
        }
        if (roots.isEmpty()) {
            rootInActiveWindow?.let { roots.add(it) }
        }
        return roots
    }

    fun readScreenNodes(maxNodes: Int = 90): List<ScreenNode> {
        val roots = collectSearchRoots()
        if (roots.isEmpty()) return emptyList()
        val interactive = ArrayList<ScreenNode>()
        val passive = ArrayList<ScreenNode>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        roots.forEach { queue.add(it) }
        val rect = Rect()
        var visited = 0

        while (queue.isNotEmpty() && visited < 480 && (interactive.size < maxNodes)) {
            val node = queue.removeFirst()
            visited++
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.substringAfter(":id/").orEmpty()
            val isActionable = node.isEditable || node.isClickable || node.isScrollable
            val isInteresting = node.isVisibleToUser && (
                text.isNotEmpty() ||
                    desc.isNotEmpty() ||
                    node.isEditable ||
                    node.isScrollable ||
                    (node.isClickable && viewId.isNotEmpty())
                )

            if (isInteresting) {
                node.getBoundsInScreen(rect)
                val snap = ScreenNode(
                    text = text.take(80),
                    contentDescription = desc.take(80),
                    className = node.className?.toString()?.substringAfterLast('.').orEmpty(),
                    viewId = viewId.take(40),
                    clickable = node.isClickable,
                    editable = node.isEditable,
                    scrollable = node.isScrollable,
                    bounds = "[${rect.left},${rect.top}-${rect.right},${rect.bottom}]",
                )
                if (isActionable || desc.isNotEmpty()) {
                    interactive.add(snap)
                } else if (passive.size < maxNodes) {
                    passive.add(snap)
                }
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        val combined = ArrayList<ScreenNode>(maxNodes)
        combined.addAll(interactive.take(maxNodes))
        val remaining = (maxNodes - combined.size).coerceAtLeast(0)
        if (remaining > 0) {
            combined.addAll(passive.take(remaining))
        }
        return combined
    }

    fun clickNode(query: String): Pair<Boolean, String> {
        val roots = collectSearchRoots()
        if (roots.isEmpty()) {
            return false to "No active window available to click."
        }
        val target = normalize(query)
        if (target.isEmpty()) return false to "Empty click target."

        val candidates = ArrayList<AccessibilityNodeInfo>()
        for (r in roots) {
            candidates.addAll(collectAllNodes(r, limit = 300).filter { it.isVisibleToUser })
        }
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = 0.0
        var bestLabel = ""

        for (node in candidates) {
            val text = normalize(node.text?.toString().orEmpty())
            val desc = normalize(node.contentDescription?.toString().orEmpty())
            val viewId = normalize(node.viewIdResourceName?.substringAfter(":id/").orEmpty())
            val combined = listOf(text, desc, viewId).filter { it.isNotEmpty() }
            if (combined.isEmpty()) continue

            var score = 0.0
            var matchedLabel = node.text?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: node.contentDescription?.toString()?.trim()
                    ?.takeIf { it.isNotEmpty() }
                ?: node.viewIdResourceName?.substringAfter(":id/").orEmpty()

            for (field in combined) {
                when {
                    field == target -> score = maxOf(score, 1.0)
                    field.contains(target) && target.length >= 2 -> {
                        val ratio = target.length.toDouble() / field.length.toDouble()
                        score = maxOf(score, 0.72 + ratio * 0.22)
                    }
                    target.contains(field) && field.length >= 3 -> {
                        val ratio = field.length.toDouble() / target.length.toDouble()
                        score = maxOf(score, 0.62 + ratio * 0.20)
                    }
                    else -> {
                        val qTokens = tokenize(target)
                        val fTokens = tokenize(field)
                        if (qTokens.isNotEmpty() && fTokens.isNotEmpty()) {
                            val overlap = qTokens.count { qt ->
                                fTokens.any { ft -> ft == qt || (qt.length >= 4 && ft.startsWith(qt)) }
                            }
                            if (overlap > 0) {
                                val s = overlap.toDouble() / maxOf(qTokens.size, fTokens.size).toDouble()
                                score = maxOf(score, s * 0.80)
                            }
                        }
                    }
                }
            }

            if (score > 0.0) {
                val clickableSelfOrParent = findClickableAncestor(node)
                if (clickableSelfOrParent != null) {
                    score += 0.04
                }
                if (score > bestScore) {
                    bestScore = score
                    bestNode = node
                    bestLabel = matchedLabel
                }
            }
        }

        val chosen = bestNode ?: return false to "Could not find \"$query\" on the current screen."
        if (bestScore < 0.45) {
            return false to "No confident match for \"$query\" on screen."
        }

        val clickable = findClickableAncestor(chosen)
        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true to "Tapped \"${bestLabel.ifBlank { query }}\"."
        }

        // Fallback: dispatch tap gesture at node center
        val rect = Rect()
        chosen.getBoundsInScreen(rect)
        if (rect.width() > 0 && rect.height() > 0) {
            val tapped = dispatchTap(rect.centerX().toFloat(), rect.centerY().toFloat())
            if (tapped) {
                return true to "Tapped \"${bestLabel.ifBlank { query }}\" via gesture."
            }
        }
        return false to "Matched \"${bestLabel.ifBlank { query }}\", but could not click it."
    }

    fun typeIntoNode(
        targetQuery: String,
        text: String,
        pressEnter: Boolean,
    ): Pair<Boolean, String> {
        val root = rootInActiveWindow
            ?: return false to "No active window available for typing."

        val allNodes = collectAllNodes(root).filter { it.isVisibleToUser && it.isEditable }
        val targetNorm = normalize(targetQuery)

        val editable = when {
            targetNorm.isNotEmpty() -> {
                allNodes.maxByOrNull { node ->
                    val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        node.hintText?.toString().orEmpty()
                    } else {
                        ""
                    }
                    val fields = listOf(
                        normalize(hint),
                        normalize(node.contentDescription?.toString().orEmpty()),
                        normalize(node.text?.toString().orEmpty()),
                        normalize(node.viewIdResourceName?.substringAfter(":id/").orEmpty()),
                    ).filter { it.isNotEmpty() }
                    fields.maxOfOrNull { f ->
                        when {
                            f == targetNorm -> 1.0
                            f.contains(targetNorm) -> 0.8
                            targetNorm.contains(f) -> 0.7
                            else -> 0.0
                        }
                    } ?: 0.0
                }
            }
            else -> {
                allNodes.firstOrNull { it.isFocused } ?: allNodes.firstOrNull()
            }
        } ?: return false to "No editable text field found on the current screen."

        editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val typed = editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!typed) {
            return false to "Could not enter text into the field."
        }

        if (pressEnter) {
            val submitted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                editable.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } else {
                false
            }
            return true to if (submitted) {
                "Typed \"$text\" and submitted."
            } else {
                "Typed \"$text\" (tap or click the app's action button to submit)."
            }
        }

        return true to "Typed \"$text\"."
    }

    fun scroll(direction: String): Pair<Boolean, String> {
        val dir = direction.lowercase(Locale.ROOT).trim().ifBlank { "down" }
        val root = rootInActiveWindow
        val forward = dir == "down" || dir == "right"

        if (root != null) {
            val scrollNode = collectAllNodes(root).firstOrNull { it.isVisibleToUser && it.isScrollable }
            if (scrollNode != null) {
                val action = if (forward) {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                if (scrollNode.performAction(action)) {
                    return true to "Scrolled $dir."
                }
            }
        }

        // Fallback to swipe gesture
        val dm = resources.displayMetrics
        val cx = dm.widthPixels * 0.5f
        val cy = dm.heightPixels * 0.5f
        val path = Path()
        when (dir) {
            "up" -> {
                path.moveTo(cx, dm.heightPixels * 0.30f)
                path.lineTo(cx, dm.heightPixels * 0.78f)
            }
            "left" -> {
                path.moveTo(dm.widthPixels * 0.20f, cy)
                path.lineTo(dm.widthPixels * 0.80f, cy)
            }
            "right" -> {
                path.moveTo(dm.widthPixels * 0.80f, cy)
                path.lineTo(dm.widthPixels * 0.20f, cy)
            }
            else -> {
                path.moveTo(cx, dm.heightPixels * 0.78f)
                path.lineTo(cx, dm.heightPixels * 0.30f)
            }
        }

        val stroke = GestureDescription.StrokeDescription(path, 0L, 280L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val ok = dispatchGesture(gesture, null, null)
        return if (ok) {
            true to "Swiped $dir."
        } else {
            false to "Could not scroll $dir."
        }
    }

    fun runGlobalAction(name: String): Pair<Boolean, String> {
        val actionName = name.lowercase(Locale.ROOT).trim()
        val code = when (actionName) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications", "notification_shade" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "lock", "lock_screen" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    GLOBAL_ACTION_LOCK_SCREEN
                } else {
                    return false to "Lock screen action requires Android 9 or newer."
                }
            }
            else -> return false to "Unsupported system action: $name"
        }
        val ok = performGlobalAction(code)
        return if (ok) {
            true to "Performed $actionName."
        } else {
            false to "System rejected $actionName."
        }
    }

    private fun collectAllNodes(root: AccessibilityNodeInfo, limit: Int = 420): List<AccessibilityNodeInfo> {
        val list = ArrayList<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty() && list.size < limit) {
            val node = queue.removeFirst()
            list.add(node)
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return list
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops < 5) {
            if (cur.isClickable) return cur
            cur = cur.parent
            hops++
        }
        return null
    }

    private fun dispatchTap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun normalize(value: String): String =
        value.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun tokenize(value: String): List<String> =
        value.split(" ").map { it.trim() }.filter { it.length >= 2 }
}
