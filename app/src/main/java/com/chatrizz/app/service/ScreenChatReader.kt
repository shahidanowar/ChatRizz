package com.chatrizz.app.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlin.math.abs

data class ChatMessage(
    val sender: String, // "Them", "Me", or "Chat"
    val text: String,
    val top: Int,
    val left: Int
)

data class ChatSnapshot(
    val packageName: String,
    val appName: String,
    val contactName: String?,
    val messages: List<ChatMessage>,
    val currentDraft: String?
)

class ScreenChatReader(private val service: AccessibilityService) {

    fun captureCurrentChat(): ChatSnapshot? {
        val root = findActiveAppRoot() ?: return null
        val pkg = root.packageName?.toString().orEmpty()
        if (pkg.isBlank() || pkg == service.packageName) return null

        val dm = service.resources.displayMetrics
        val screenWidth = dm.widthPixels.coerceAtLeast(1)
        val screenHeight = dm.heightPixels.coerceAtLeast(1)

        // First pass: locate input box (bottom-most visible editable field) & collect raw text nodes
        val rawNodes = mutableListOf<RawTextNode>()
        var inputNodeTop = (screenHeight * 0.88f).toInt()
        var currentDraft: String? = null
        var bestInputBottom = -1

        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0

        while (stack.isNotEmpty() && visited < MAX_NODES) {
            val node = stack.removeLast()
            visited++

            if (!node.isVisibleToUser) continue

            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) continue

            val isEditable = node.isEditable ||
                node.className?.toString()?.contains("EditText", ignoreCase = true) == true

            if (isEditable && rect.top > screenHeight * 0.25f) {
                if (rect.bottom > bestInputBottom) {
                    bestInputBottom = rect.bottom
                    inputNodeTop = minOf(inputNodeTop, rect.top)
                    val text = node.text?.toString()?.trim().orEmpty()
                    val hint = node.hintText?.toString()?.trim().orEmpty()
                    if (text.isNotBlank() && !text.equals(hint, ignoreCase = true) && !isNoiseLabel(text)) {
                        currentDraft = text
                    }
                }
                // Don't include editable input text in message history
                continue
            }

            val text = node.text?.toString()?.trim().orEmpty()
            if (text.isNotBlank() && node.childCount == 0) {
                rawNodes.add(
                    RawTextNode(
                        text = text,
                        rect = rect,
                        viewId = node.viewIdResourceName.orEmpty(),
                        className = node.className?.toString().orEmpty()
                    )
                )
            } else if (text.isNotBlank() && node.childCount > 0) {
                // Some apps (Compose/custom views) set text directly on a parent node with children
                rawNodes.add(
                    RawTextNode(
                        text = text,
                        rect = rect,
                        viewId = node.viewIdResourceName.orEmpty(),
                        className = node.className?.toString().orEmpty()
                    )
                )
            }

            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }

        // Extract contact/header title from top bar
        val headerLimitY = (screenHeight * 0.14f).toInt()
        val contactName = rawNodes
            .filter {
                it.rect.top >= 0 &&
                    it.rect.bottom <= headerLimitY &&
                    it.text.length in 2..40 &&
                    !isTimestampOrDate(it.text) &&
                    !isNoiseLabel(it.text) &&
                    !isBatteryOrClock(it.text)
            }
            .sortedBy { it.rect.top }
            .firstOrNull()
            ?.text

        // Filter message body candidates
        val minBodyY = (screenHeight * 0.09f).toInt()
        val maxBodyY = inputNodeTop.coerceAtLeast((screenHeight * 0.40f).toInt())

        val candidates = rawNodes
            .filter { node ->
                node.rect.top >= minBodyY &&
                    node.rect.bottom <= maxBodyY + 12 &&
                    node.rect.left >= 0 &&
                    node.rect.right <= screenWidth + 12 &&
                    isLikelyMessage(node.text, node.rect, screenWidth)
            }
            .sortedWith(compareBy<RawTextNode> { it.rect.top }.thenBy { it.rect.left })

        // Deduplicate overlapping / identical nodes (common in RecyclerView/Compose trees)
        val deduped = mutableListOf<RawTextNode>()
        for (item in candidates) {
            val duplicate = deduped.any { existing ->
                existing.text == item.text &&
                    abs(existing.rect.top - item.rect.top) < 40 &&
                    abs(existing.rect.left - item.rect.left) < 40
            }
            if (!duplicate) {
                deduped.add(item)
            }
        }

        val messages = deduped
            .map { node ->
                ChatMessage(
                    sender = classifySender(node.rect, screenWidth),
                    text = node.text.replace(Regex("\\s+"), " ").trim(),
                    top = node.rect.top,
                    left = node.rect.left
                )
            }
            .takeLast(MAX_MESSAGES)

        if (messages.isEmpty()) return null

        return ChatSnapshot(
            packageName = pkg,
            appName = friendlyAppName(pkg),
            contactName = contactName,
            messages = messages,
            currentDraft = currentDraft
        )
    }

    fun insertReplyIntoActiveChat(reply: String): Boolean {
        val root = findActiveAppRoot() ?: return false
        val screenHeight = service.resources.displayMetrics.heightPixels.coerceAtLeast(1)

        var bestInput: AccessibilityNodeInfo? = null
        var bestBottom = -1

        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0

        while (stack.isNotEmpty() && visited < MAX_NODES) {
            val node = stack.removeLast()
            visited++
            if (!node.isVisibleToUser) continue

            val isEditable = node.isEditable ||
                node.className?.toString()?.contains("EditText", ignoreCase = true) == true

            if (isEditable) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                // Prefer the bottom-most visible editable field (avoids top search bars)
                if (rect.top > screenHeight * 0.25f && rect.bottom > bestBottom) {
                    bestBottom = rect.bottom
                    bestInput = node
                }
            }

            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }

        val target = bestInput ?: return false
        return try {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, reply)
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Exception) {
            false
        }
    }

    private fun findActiveAppRoot(): AccessibilityNodeInfo? {
        val windows = service.windows
        if (!windows.isNullOrEmpty()) {
            val appWindow = windows
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedByDescending { it.layer }
                .firstOrNull { win ->
                    val pkg = win.root?.packageName?.toString()
                    !pkg.isNullOrBlank() &&
                        pkg != service.packageName &&
                        pkg != "com.android.systemui"
                }
            appWindow?.root?.let { return it }
        }

        val activeRoot = service.rootInActiveWindow
        val pkg = activeRoot?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != service.packageName && pkg != "com.android.systemui") {
            return activeRoot
        }
        return null
    }

    private fun classifySender(rect: Rect, screenWidth: Int): String {
        val leftMargin = rect.left.coerceAtLeast(0)
        val rightMargin = (screenWidth - rect.right).coerceAtLeast(0)
        val centerX = (rect.left + rect.right) / 2f
        val delta = (screenWidth * 0.04f).toInt()

        // Clearly right-aligned bubble -> user ("Me")
        if (rightMargin + delta < leftMargin && rect.left > screenWidth * 0.16f) {
            return "Me"
        }
        // Clearly left-aligned bubble -> other person ("Them")
        if (leftMargin + delta < rightMargin && rect.right < screenWidth * 0.84f) {
            return "Them"
        }
        // Wide multi-line bubble fallback: slightly closer to right vs left
        return when {
            centerX > screenWidth * 0.54f -> "Me"
            centerX < screenWidth * 0.46f -> "Them"
            else -> "Chat"
        }
    }

    private fun isLikelyMessage(text: String, rect: Rect, screenWidth: Int): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > 1000) return false
        if (trimmed.length == 1 && !trimmed[0].isLetterOrDigit()) return false
        if (isTimestampOrDate(trimmed)) return false
        if (isNoiseLabel(trimmed)) return false

        // Skip centered narrow system banners (e.g., "End-to-end encrypted", "You matched")
        val center = (rect.left + rect.right) / 2f
        val isCentered = abs(center - screenWidth / 2f) < screenWidth * 0.06f
        if (isCentered && trimmed.lowercase().let {
                it.contains("end-to-end encrypted") ||
                    it.contains("messages and calls are") ||
                    it.contains("unread message") ||
                    it.startsWith("today") ||
                    it.startsWith("yesterday")
            }
        ) {
            return false
        }

        return true
    }

    private fun isTimestampOrDate(text: String): Boolean {
        val t = text.trim()
        return TIME_REGEX.matches(t) ||
            RELATIVE_TIME_REGEX.matches(t) ||
            SHORT_DATE_REGEX.matches(t)
    }

    private fun isBatteryOrClock(text: String): Boolean {
        return text.endsWith("%") && text.length <= 4
    }

    private fun isNoiseLabel(text: String): Boolean {
        return text.trim().lowercase() in NOISE_LABELS
    }

    private fun friendlyAppName(packageName: String): String {
        KNOWN_APPS[packageName]?.let { return it }
        return try {
            val pm = service.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (_: Exception) {
            packageName.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        }
    }

    private data class RawTextNode(
        val text: String,
        val rect: Rect,
        val viewId: String,
        val className: String
    )

    companion object {
        private const val MAX_NODES = 650
        private const val MAX_MESSAGES = 14

        private val TIME_REGEX = Regex(
            "^\\d{1,2}:\\d{2}(\\s?[AaPp][Mm])?$"
        )
        private val RELATIVE_TIME_REGEX = Regex(
            "^(\\d+\\s?[smhdw]|just now|yesterday|today|mon|tue|wed|thu|fri|sat|sun)$",
            RegexOption.IGNORE_CASE
        )
        private val SHORT_DATE_REGEX = Regex(
            "^((jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\s+\\d{1,2}(,?\\s+\\d{2,4})?|\\d{1,2}/\\d{1,2}(/\\d{2,4})?)$",
            RegexOption.IGNORE_CASE
        )

        private val NOISE_LABELS = setOf(
            "message", "messages", "type a message", "send", "send message", "reply",
            "seen", "delivered", "read", "sent", "sending...", "typing...",
            "online", "active now", "last seen", "offline",
            "emoji", "gif", "sticker", "stickers", "attach", "camera", "gallery",
            "voice message", "record", "call", "video call", "voice call",
            "search", "more options", "back", "forward", "copy", "delete",
            "unsend", "react", "like", "heart", "new messages", "1 unread message",
            "tap to view", "tap to load", "photo", "video", "audio", "edited"
        )

        private val KNOWN_APPS = mapOf(
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp Business",
            "com.instagram.android" to "Instagram",
            "org.telegram.messenger" to "Telegram",
            "org.telegram.messenger.web" to "Telegram",
            "com.tinder" to "Tinder",
            "co.hinge.app" to "Hinge",
            "com.bumble.app" to "Bumble",
            "com.snapchat.android" to "Snapchat",
            "com.discord" to "Discord",
            "com.google.android.apps.messaging" to "Messages",
            "com.facebook.orca" to "Messenger",
            "com.twitter.android" to "X",
            "org.thoughtcrime.securesms" to "Signal"
        )
    }
}
