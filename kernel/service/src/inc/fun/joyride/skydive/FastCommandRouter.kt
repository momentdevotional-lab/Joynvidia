package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay

/**
 * Local zero-API-key command router for Nano.
 * Handles app launches, global navigation, visible node taps, and text entry in <300ms.
 */
class FastCommandRouter(
    private val service: AccessibilityService,
    private val cursorOverlay: NanoCursorOverlay? = null
) {
    data class RouteResult(val handled: Boolean, val spokenReply: String, val actionTag: String = "")
    private data class AppEntry(val key: String, val label: String, val pkg: String)

    private val cachedApps = mutableListOf<AppEntry>()
    private var cachedAtMs = 0L

    private val shortAliases = mapOf(
        "ig" to "instagram",
        "insta" to "instagram",
        "wa" to "whatsapp",
        "yt" to "youtube",
        "mail" to "gmail",
        "browser" to "chrome",
        "gallery" to "photos",
        "dialer" to "phone",
        "sms" to "messages",
        "alarm" to "clock"
    )

    fun refreshApps() {
        val pm = service.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching { pm.queryIntentActivities(intent, PackageManager.MATCH_ALL) }.getOrDefault(emptyList())
        val list = activities.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
            if (label.isEmpty()) null else AppEntry(label.lowercase(), label, pkg)
        }.distinctBy { it.pkg }
        synchronized(cachedApps) {
            cachedApps.clear()
            cachedApps.addAll(list)
            cachedAtMs = System.currentTimeMillis()
        }
    }

    suspend fun route(command: String): RouteResult {
        val trimmed = command.trim().replace(Regex("\\s+"), " ")
        val lower = trimmed.lowercase().trimEnd('.', '!', '?')
        if (lower.isEmpty()) return RouteResult(false, "")

        val globalAction = when (lower) {
            "go back", "back", "navigate back" -> AccessibilityService.GLOBAL_ACTION_BACK to "Going back."
            "go home", "home", "home screen" -> AccessibilityService.GLOBAL_ACTION_HOME to "Home."
            "recent apps", "recents", "overview" -> AccessibilityService.GLOBAL_ACTION_RECENTS to "Recent apps."
            "notifications", "open notifications", "show notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS to "Notifications."
            "quick settings", "open quick settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS to "Quick settings."
            else -> null
        }
        if (globalAction != null) {
            val ok = service.performGlobalAction(globalAction.first)
            return RouteResult(ok, if (ok) globalAction.second else "Couldn't do that right now.", "global:${globalAction.first}")
        }

        if (lower == "scroll down" || lower == "swipe down") {
            val ok = scroll(down = true)
            return RouteResult(ok, if (ok) "Scrolling down." else "Couldn't scroll down.", "scroll_down")
        }
        if (lower == "scroll up" || lower == "swipe up") {
            val ok = scroll(down = false)
            return RouteResult(ok, if (ok) "Scrolling up." else "Couldn't scroll up.", "scroll_up")
        }

        Regex("^(?:open|launch|start)\\s+(.+)$").find(lower)?.let { m ->
            val app = launchAppByName(m.groupValues[1].trim())
            if (app != null) return RouteResult(true, "Opening ${app.label}.", "open:${app.pkg}")
        }

        Regex("^(?:type|write|enter)\\s+(.+)$", RegexOption.IGNORE_CASE).find(trimmed)?.let { m ->
            val value = m.groupValues[1].trim().removeSurrounding("\"")
            val ok = injectText(value)
            return RouteResult(ok, if (ok) "Typed $value." else "No editable box found.", "type_text")
        }

        Regex("^(?:tap|click|press|select)\\s+(?:on\\s+|the\\s+)?(.+)$", RegexOption.IGNORE_CASE).find(trimmed)?.let { m ->
            val target = m.groupValues[1].trim().removeSurrounding("\"")
            val ok = tapNodeByLabel(target)
            return RouteResult(ok, if (ok) "Tapped $target." else "Couldn't find $target on screen.", "tap:$target")
        }

        return RouteResult(false, "")
    }

    private fun launchAppByName(raw: String): AppEntry? {
        if (synchronized(cachedApps) { cachedApps.isEmpty() || System.currentTimeMillis() - cachedAtMs > 60_000L }) {
            refreshApps()
        }
        val q = shortAliases[raw] ?: raw
        val match = synchronized(cachedApps) {
            cachedApps.firstOrNull { it.key == q }
                ?: cachedApps.firstOrNull { it.key.startsWith(q) }
                ?: cachedApps.firstOrNull { it.key.contains(q) }
                ?: cachedApps.firstOrNull { it.pkg.lowercase().contains(q.replace(" ", "")) }
        } ?: return null

        val intent = service.packageManager.getLaunchIntentForPackage(match.pkg) ?: return null
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching {
            service.startActivity(intent)
            match
        }.getOrNull()
    }

    private suspend fun scroll(down: Boolean): Boolean {
        cursorOverlay?.let { overlay ->
            val bounds = overlay.screenBounds()
            val x = bounds.width() * 0.5f
            val y1 = if (down) bounds.height() * 0.72f else bounds.height() * 0.28f
            val y2 = if (down) bounds.height() * 0.28f else bounds.height() * 0.72f
            return overlay.swipe(x, y1, x, y2, 220L)
        }
        val root = service.rootInActiveWindow ?: return false
        val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return findFirst(root) { it.isScrollable && it.isVisibleToUser }?.performAction(action) == true
    }

    private suspend fun tapNodeByLabel(label: String): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val q = label.lowercase()
        val exact = findFirst(root) { node ->
            node.isVisibleToUser && (
                node.text?.toString()?.trim()?.lowercase() == q ||
                    node.contentDescription?.toString()?.trim()?.lowercase() == q
                )
        }
        val node = exact ?: findFirst(root) { node ->
            node.isVisibleToUser && (
                node.text?.toString()?.lowercase()?.contains(q) == true ||
                    node.contentDescription?.toString()?.lowercase()?.contains(q) == true
                )
        } ?: return false

        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (cursorOverlay != null && !rect.isEmpty) {
            if (cursorOverlay.tapAt(rect.exactCenterX(), rect.exactCenterY())) return true
        }
        var cur: AccessibilityNodeInfo? = node
        repeat(5) {
            if (cur?.isClickable == true && cur?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return true
            cur = cur?.parent
        }
        return false
    }

    suspend fun injectText(text: String): Boolean {
        val node = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?.takeIf { it.isEditable && !it.isPassword }
            ?: findFirst(service.rootInActiveWindow) { it.isEditable && it.isEnabled && !it.isPassword }
            ?: return false

        if (!node.isFocused) {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            delay(180L)
        }
        val bundle = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)) return true

        val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        return runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText("Nano", text))
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }.getOrDefault(false)
    }

    private fun findFirst(root: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (root == null) return null
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var seen = 0
        while (q.isNotEmpty() && seen < 160) {
            val item = q.removeFirst()
            seen++
            if (predicate(item)) return item
            for (i in 0 until item.childCount) item.getChild(i)?.let(q::addLast)
        }
        return null
    }
}
