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

internal fun normalizeVoiceCommand(command: String): String {
    var normalized = command.trim().replace(Regex("\\s+"), " ")
    normalized = normalized.replace(Regex("(?i)^(?:hey\\s+)?nano(?:[, ]+|$)"), "")
    normalized = normalized.replace(
        Regex("(?i)^(?:(?:please\\s+)?(?:can|could|would|will) you(?: please)?|please)\\s+"),
        ""
    )
    normalized = normalized.replace(Regex("(?i)\\s+(?:please|for me)$"), "")
    return normalized.trim().trimEnd('.', '!', '?').trim()
}

internal fun splitVoiceCommandSequence(command: String): List<String> {
    val normalized = normalizeVoiceCommand(command)
    if (normalized.isEmpty()) return emptyList()
    val boundary = Regex(
        "(?i)\\s+(?:and then|then|and)\\s+" +
            "(?=(?:open|launch|start|go to|scroll|swipe|tap|click|press|select|type|write|enter|paste|" +
            "go back|back|go home|home|recents|recent apps|notifications|quick settings)\\b)"
    )
    return normalized.split(boundary).map(::normalizeVoiceCommand).filter(String::isNotEmpty)
}

/**
 * Local zero-API-key command router for Nano.
 * Handles app launches, global navigation, visible node taps, and text entry in <300ms.
 */
class FastCommandRouter(
    private val service: AccessibilityService,
    private val cursorOverlay: NanoCursorOverlay? = null
) {
    data class RouteResult(
        val recognized: Boolean,
        val succeeded: Boolean,
        val spokenReply: String,
        val actionTag: String = ""
    )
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
        val steps = splitVoiceCommandSequence(command)
        if (steps.isEmpty()) return RouteResult(false, false, "")
        val results = mutableListOf<RouteResult>()
        for (step in steps) {
            val previous = results.lastOrNull()
            if (previous?.succeeded == true &&
                (previous.actionTag.startsWith("open:") || previous.actionTag.startsWith("global:"))
            ) {
                delay(350L)
            }
            results += routeSingle(step)
        }
        if (results.size == 1) return results.single()
        return RouteResult(
            recognized = results.any { it.recognized },
            succeeded = results.all { it.recognized && it.succeeded },
            spokenReply = results.mapIndexed { index, result ->
                result.spokenReply.ifBlank { "I didn't understand step ${index + 1}." }
            }.joinToString(" "),
            actionTag = results.joinToString("+") { it.actionTag }.take(120)
        )
    }

    private suspend fun routeSingle(trimmed: String): RouteResult {
        val actionText = trimmed.replace(Regex("(?i)\\s+now$"), "").trim()
        val lower = actionText.lowercase()
        if (lower.isEmpty()) return RouteResult(false, false, "")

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
            return RouteResult(true, ok, if (ok) globalAction.second else "Couldn't do that right now.", "global:${globalAction.first}")
        }

        if (lower in setOf("scroll down", "swipe down", "scroll to bottom", "scroll down a bit", "scroll down a little")) {
            val ok = scroll(down = true)
            return RouteResult(true, ok, if (ok) "Scrolling down." else "Couldn't scroll down.", "scroll_down")
        }
        if (lower in setOf("scroll up", "swipe up", "scroll to top", "scroll up a bit", "scroll up a little")) {
            val ok = scroll(down = false)
            return RouteResult(true, ok, if (ok) "Scrolling up." else "Couldn't scroll up.", "scroll_up")
        }

        Regex("^(?:open|launch|start|go to)\\s+(.+)$").find(lower)?.let { m ->
            val target = m.groupValues[1].trim().removePrefix("the ").removeSuffix(" app").trim()
            val app = launchAppByName(target)
            return if (app != null) {
                RouteResult(true, true, "Opening ${app.label}.", "open:${app.pkg}")
            } else {
                RouteResult(true, false, "I couldn't find an installed app called $target.", "open:$target")
            }
        }

        Regex("^(?:type|write|enter|paste)\\s+(.+?)(?:\\s+(?:into|in)\\s+(?:the\\s+)?(.+))?$", RegexOption.IGNORE_CASE)
            .find(trimmed)?.let { m ->
            val value = m.groupValues[1].trim().removeSurrounding("\"")
            val field = m.groupValues.getOrNull(2)?.trim()?.takeIf(String::isNotEmpty)
            val tappedField = field == null || tapNodeByLabel(field)
            val ok = tappedField && injectText(value)
            val reply = when {
                ok -> "Typed $value."
                field != null && !tappedField -> "I couldn't find the $field field on screen."
                else -> "I couldn't find an editable text field. Open or tap a text field first."
            }
            return RouteResult(true, ok, reply, "type_text")
        }

        Regex("^(?:tap|click|press|select)\\s+(?:on\\s+|the\\s+)?(.+)$", RegexOption.IGNORE_CASE).find(actionText)?.let { m ->
            val target = m.groupValues[1].trim().removeSurrounding("\"")
            val ok = tapNodeByLabel(target)
            return RouteResult(true, ok, if (ok) "Tapped $target." else "Couldn't find $target on screen.", "tap:$target")
        }

        return RouteResult(false, false, "")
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
        val normalized = label.lowercase().trim()
        val withoutArticle = normalized.removePrefix("the ")
        val queries = listOf(
            normalized,
            normalized.removeSuffix(" field"),
            normalized.removeSuffix(" box"),
            normalized.removeSuffix(" button"),
            withoutArticle,
            withoutArticle.removeSuffix(" field"),
            withoutArticle.removeSuffix(" box"),
            withoutArticle.removeSuffix(" button")
        ).distinct().filter(String::isNotEmpty)
        var node: AccessibilityNodeInfo? = null
        for (query in queries) {
            node = findFirst(root) { candidate ->
                candidate.isVisibleToUser && (
                    candidate.text?.toString()?.trim()?.lowercase() == query ||
                        candidate.contentDescription?.toString()?.trim()?.lowercase() == query
                    )
            }
            if (node != null) break
        }
        if (node == null) {
            for (query in queries) {
                node = findFirst(root) { candidate ->
                    candidate.isVisibleToUser && (
                        candidate.text?.toString()?.lowercase()?.contains(query) == true ||
                            candidate.contentDescription?.toString()?.lowercase()?.contains(query) == true
                        )
                }
                if (node != null) break
            }
        }
        val targetNode = node ?: return false

        val rect = Rect()
        targetNode.getBoundsInScreen(rect)
        if (cursorOverlay != null && !rect.isEmpty) {
            if (cursorOverlay.tapAt(rect.exactCenterX(), rect.exactCenterY())) return true
        }
        var cur: AccessibilityNodeInfo? = targetNode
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
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val focused = cursorOverlay != null && !bounds.isEmpty &&
                cursorOverlay.tapAt(bounds.exactCenterX(), bounds.exactCenterY())
            if (!focused) node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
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
