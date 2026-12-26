package com.chatrizz.app.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlin.math.abs

data class ChatMessage(
    val sender: String, // "Me", "Them", or "Them (Name)"
    val text: String,
    val quotedText: String? = null,
    val top: Int = 0,
    val left: Int = 0
)

data class ChatSnapshot(
    val packageName: String,
    val appName: String,
    val contactName: String?,
    val isGroupChat: Boolean,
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
        val density = dm.density.coerceAtLeast(1f)

        // 1. Locate bottom input field (to clip bottom chrome and capture any draft)
        val inputInfo = findInputBox(root, screenHeight)
        val maxBodyY = (inputInfo?.top ?: (screenHeight * 0.88f).toInt())
            .coerceAtLeast((screenHeight * 0.35f).toInt())

        // 2. Locate primary scrollable chat list (RecyclerView / ListView / ScrollView)
        val chatList = findChatListContainer(root, screenWidth, screenHeight, maxBodyY)
        val chatListRect = chatList?.let { node -> Rect().also { node.getBoundsInScreen(it) } }

        // Determine strict header bottom boundary so title/subtitle NEVER leak into chat messages
        val headerBottomY = if (chatListRect != null && chatListRect.top in (screenHeight * 0.06f).toInt()..(screenHeight * 0.28f).toInt()) {
            chatListRect.top
        } else {
            (screenHeight * 0.145f).toInt()
        }

        // 3. Extract chat title / header metadata strictly from above headerBottomY
        val headerInfo = extractHeaderInfo(root, screenWidth, headerBottomY)

        // 4. Parse messages: row-by-row inside chatList when available, else geometry fallback
        val parsedMessages = if (chatList != null && chatListRect != null) {
            parseMessagesFromChatList(
                chatList = chatList,
                chatListRect = chatListRect,
                maxBodyY = maxBodyY,
                screenWidth = screenWidth,
                density = density,
                contactName = headerInfo.title
            )
        } else {
            parseMessagesFallback(
                root = root,
                minBodyY = headerBottomY,
                maxBodyY = maxBodyY,
                screenWidth = screenWidth,
                contactName = headerInfo.title
            )
        }

        val finalMessages = parsedMessages.takeLast(MAX_MESSAGES)
        if (finalMessages.isEmpty()) return null

        val distinctOtherSenders = finalMessages
            .map { it.sender }
            .filter { it.startsWith("Them (") }
            .toSet()
        val isGroup = headerInfo.isGroup || distinctOtherSenders.size >= 2

        return ChatSnapshot(
            packageName = pkg,
            appName = friendlyAppName(pkg),
            contactName = headerInfo.title,
            isGroupChat = isGroup,
            messages = finalMessages,
            currentDraft = inputInfo?.draft
        )
    }

    fun insertReplyIntoActiveChat(reply: String): Boolean {
        val root = findActiveAppRoot() ?: return false
        val screenHeight = service.resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val inputNode = findInputBox(root, screenHeight)?.node ?: return false

        return try {
            inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, reply)
            }
            inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Exception) {
            false
        }
    }

    // -------------------------------------------------------------------------
    // 1. Input box & Chat list discovery
    // -------------------------------------------------------------------------

    private data class InputBoxInfo(
        val node: AccessibilityNodeInfo,
        val top: Int,
        val draft: String?
    )

    private fun findInputBox(root: AccessibilityNodeInfo, screenHeight: Int): InputBoxInfo? {
        var bestNode: AccessibilityNodeInfo? = null
        var bestTop = screenHeight
        var bestBottom = -1
        var draft: String? = null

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
                if (rect.top > screenHeight * 0.28f && rect.bottom > bestBottom) {
                    bestBottom = rect.bottom
                    bestTop = rect.top
                    bestNode = node

                    val text = node.text?.toString()?.trim().orEmpty()
                    val hint = node.hintText?.toString()?.trim().orEmpty()
                    draft = if (text.isNotBlank() &&
                        !text.equals(hint, ignoreCase = true) &&
                        !isNoiseLabel(text)
                    ) {
                        text
                    } else {
                        null
                    }
                }
                continue
            }

            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }

        val target = bestNode ?: return null
        return InputBoxInfo(target, bestTop, draft)
    }

    private fun findChatListContainer(
        root: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int,
        maxBodyY: Int
    ): AccessibilityNodeInfo? {
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = -1L

        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0

        while (stack.isNotEmpty() && visited < MAX_NODES) {
            val node = stack.removeLast()
            visited++
            if (!node.isVisibleToUser) continue

            val cls = node.className?.toString().orEmpty()
            val isListLike = cls.contains("RecyclerView", ignoreCase = true) ||
                cls.contains("ListView", ignoreCase = true) ||
                node.isScrollable

            if (isListLike && node.childCount > 0) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val visibleBottom = minOf(rect.bottom, maxBodyY)
                val visibleHeight = (visibleBottom - rect.top).coerceAtLeast(0)

                if (rect.width() >= screenWidth * 0.72f &&
                    visibleHeight >= screenHeight * 0.25f &&
                    rect.top < screenHeight * 0.60f
                ) {
                    val viewId = shortViewId(node.viewIdResourceName)
                    // Avoid horizontal carousels or story bars
                    val isHorizontal = viewId.contains("story") ||
                        viewId.contains("tray") ||
                        viewId.contains("horizontal") ||
                        viewId.contains("tab") ||
                        viewId.contains("emoji")

                    if (!isHorizontal) {
                        var score = rect.width().toLong() * visibleHeight.toLong()
                        // Strongly prefer RecyclerView / ListView over generic ScrollViews
                        if (cls.contains("RecyclerView", ignoreCase = true) ||
                            cls.contains("ListView", ignoreCase = true)
                        ) {
                            score *= 2L
                        }
                        if (viewId == "list" || viewId.contains("message") || viewId.contains("chat")) {
                            score = (score * 1.5).toLong()
                        }
                        if (score > bestScore) {
                            bestScore = score
                            bestNode = node
                        }
                    }
                }
            }

            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }

        return bestNode
    }

    // -------------------------------------------------------------------------
    // 2. Header / Title extraction (strictly separated from message body)
    // -------------------------------------------------------------------------

    private data class HeaderInfo(
        val title: String?,
        val isGroup: Boolean
    )

    private fun extractHeaderInfo(
        root: AccessibilityNodeInfo,
        screenWidth: Int,
        headerBottomY: Int
    ): HeaderInfo {
        val headerTexts = mutableListOf<NodeInfo>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0

        while (stack.isNotEmpty() && visited < MAX_NODES) {
            val node = stack.removeLast()
            visited++
            if (!node.isVisibleToUser) continue

            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.top > headerBottomY + 12) continue

            val text = node.text?.toString()?.trim().orEmpty()
            val viewId = shortViewId(node.viewIdResourceName)
            if (text.isNotBlank() &&
                rect.top >= 0 &&
                rect.bottom <= headerBottomY + 16 &&
                rect.left >= 0 &&
                rect.right <= screenWidth + 12
            ) {
                headerTexts.add(
                    NodeInfo(
                        text = text,
                        contentDesc = node.contentDescription?.toString()?.trim().orEmpty(),
                        viewId = viewId,
                        className = node.className?.toString().orEmpty(),
                        rect = rect,
                        isImage = false
                    )
                )
            }

            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }

        val valid = headerTexts
            .filter { item ->
                item.text.length in 1..60 &&
                    !isTimestampOrDate(item.text) &&
                    !isBatteryOrClock(item.text) &&
                    !isNoiseLabel(item.text)
            }
            .distinctBy { it.text }

        // Prefer explicit title view IDs
        val explicitTitle = valid.firstOrNull { item ->
            HEADER_TITLE_IDS.any { key -> item.viewId.contains(key) } &&
                !isStatusSubtitle(item.text, item.viewId)
        }?.text

        val fallbackTitle = valid
            .filter { !isStatusSubtitle(it.text, it.viewId) }
            .sortedWith(compareBy<NodeInfo> { it.rect.top }.thenBy { it.rect.left })
            .firstOrNull()
            ?.text

        val title = explicitTitle ?: fallbackTitle

        val isGroup = valid.any { item ->
            val lower = item.text.lowercase()
            (item.viewId.contains("status") || item.viewId.contains("subtitle")) &&
                (lower.contains(",") || lower.contains("member") || lower.contains("participant") || lower.contains("you"))
        }

        return HeaderInfo(title = title, isGroup = isGroup)
    }

    // -------------------------------------------------------------------------
    // 3. Structured row-by-row message parsing
    // -------------------------------------------------------------------------

    private fun parseMessagesFromChatList(
        chatList: AccessibilityNodeInfo,
        chatListRect: Rect,
        maxBodyY: Int,
        screenWidth: Int,
        density: Float,
        contactName: String?
    ): List<ChatMessage> {
        val result = mutableListOf<ChatMessage>()
        var pendingSpeaker: String? = null // Supports Snapchat/Discord separate speaker-header rows

        // Collect direct children and sort top-to-bottom (some RecyclerViews lay out in reverse order)
        val rows = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
        for (i in 0 until chatList.childCount) {
            val child = chatList.getChild(i) ?: continue
            if (!child.isVisibleToUser) continue
            val rect = Rect()
            child.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) continue
            if (rect.bottom <= chatListRect.top + 4 || rect.top >= maxBodyY - 4) continue
            rows.add(child to rect)
        }
        rows.sortBy { it.second.top }

        for ((rowNode, rowRect) in rows) {
            val parsed = parseSingleRow(
                rowNode = rowNode,
                rowRect = rowRect,
                screenWidth = screenWidth,
                density = density,
                contactName = contactName,
                pendingSpeaker = pendingSpeaker,
                previousSender = result.lastOrNull()?.sender
            )
            when (parsed) {
                is RowParseResult.Message -> {
                    result.add(parsed.message)
                    // Keep pendingSpeaker only if the row didn't reset it via explicit alignment
                    if (parsed.consumedPendingSpeaker) {
                        // In Snapchat/Discord consecutive bubbles under one header keep same speaker
                    } else {
                        pendingSpeaker = null
                    }
                }
                is RowParseResult.SpeakerHeaderOnly -> {
                    pendingSpeaker = parsed.speaker
                }
                RowParseResult.Ignore -> {
                    // Date banner / divider resets Snapchat-style speaker carryover
                }
            }
        }

        return result
    }

    private sealed class RowParseResult {
        data class Message(val message: ChatMessage, val consumedPendingSpeaker: Boolean = false) : RowParseResult()
        data class SpeakerHeaderOnly(val speaker: String) : RowParseResult()
        data object Ignore : RowParseResult()
    }

    private fun parseSingleRow(
        rowNode: AccessibilityNodeInfo,
        rowRect: Rect,
        screenWidth: Int,
        density: Float,
        contactName: String?,
        pendingSpeaker: String?,
        previousSender: String?
    ): RowParseResult {
        val textNodes = mutableListOf<NodeInfo>()
        val imageNodes = mutableListOf<NodeInfo>()
        val allDescs = mutableListOf<String>()
        var hasDeliveryStatus = false
        var bubbleContainerRect: Rect? = null

        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(rowNode)
        var visited = 0

        while (stack.isNotEmpty() && visited < 120) {
            val node = stack.removeLast()
            visited++
            if (!node.isVisibleToUser) continue

            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) continue

            val viewId = shortViewId(node.viewIdResourceName)
            val cls = node.className?.toString().orEmpty()
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()

            if (desc.isNotBlank()) {
                allDescs.add(desc)
                val lowerDesc = desc.lowercase()
                if (lowerDesc in DELIVERY_STATUS_DESCS ||
                    lowerDesc.startsWith("message sent") ||
                    lowerDesc.startsWith("message delivered") ||
                    lowerDesc.startsWith("message read")
                ) {
                    hasDeliveryStatus = true
                }
            }

            if (DELIVERY_STATUS_IDS.any { viewId == it || viewId.endsWith("_$it") || viewId.contains("read_receipt") }) {
                hasDeliveryStatus = true
            }

            // Track bubble container bounds (non-full-width container inside the row)
            val isContainer = node !== rowNode &&
                node.childCount > 0 &&
                rect.width() < screenWidth * 0.88f &&
                rect.width() > screenWidth * 0.12f
            if (isContainer && (BUBBLE_CONTAINER_IDS.any { viewId.contains(it) } || bubbleContainerRect == null)) {
                // Prefer explicit bubble container IDs or the widest bounded sub-container
                if (BUBBLE_CONTAINER_IDS.any { viewId.contains(it) }) {
                    bubbleContainerRect = rect
                } else if (bubbleContainerRect == null || rect.width() > bubbleContainerRect.width()) {
                    bubbleContainerRect = rect
                }
            }

            val isImage = cls.contains("ImageView", ignoreCase = true) ||
                cls.contains("Avatar", ignoreCase = true) ||
                AVATAR_IDS.any { viewId.contains(it) }
            if (isImage) {
                imageNodes.add(
                    NodeInfo(
                        text = "",
                        contentDesc = desc,
                        viewId = viewId,
                        className = cls,
                        rect = rect,
                        isImage = true
                    )
                )
            }

            if (text.isNotBlank() && !node.isEditable) {
                textNodes.add(
                    NodeInfo(
                        text = text,
                        contentDesc = desc,
                        viewId = viewId,
                        className = cls,
                        rect = rect,
                        isImage = false
                    )
                )
            }

            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }

        if (textNodes.isEmpty()) return RowParseResult.Ignore

        // Deduplicate parent/child identical text inside the same row
        val uniqueTexts = mutableListOf<NodeInfo>()
        for (item in textNodes.sortedWith(compareBy<NodeInfo> { it.rect.top }.thenBy { it.rect.left })) {
            val dup = uniqueTexts.any { existing ->
                existing.text == item.text &&
                    abs(existing.rect.top - item.rect.top) < 30 &&
                    abs(existing.rect.left - item.rect.left) < 30
            }
            if (!dup) uniqueTexts.add(item)
        }

        // Separate text nodes by semantic role
        var senderLabel: String? = null
        val quotedParts = mutableListOf<String>()
        val explicitBodyNodes = mutableListOf<NodeInfo>()
        val candidateBodyNodes = mutableListOf<NodeInfo>()

        for (item in uniqueTexts) {
            val t = item.text
            val id = item.viewId

            // 1. Skip pure timestamps, dates, reactions, system labels, metadata
            if (isMetadataViewId(id) ||
                isTimestampOrDate(t) ||
                isNoiseLabel(t) ||
                isReactionOnly(t) ||
                isSystemBanner(t) ||
                isStatusSubtitle(t, id)
            ) {
                continue
            }

            // 2. Quoted / replied-to message snippet
            if (QUOTED_IDS.any { id.contains(it) }) {
                if (!id.contains("title") && !id.contains("name") && !id.contains("author")) {
                    quotedParts.add(t)
                }
                continue
            }

            // 3. Sender name inside bubble / above bubble
            if (SENDER_NAME_IDS.any { id.contains(it) }) {
                if (senderLabel == null) senderLabel = cleanSenderName(t)
                continue
            }

            // 4. Explicit message body view ID
            if (MESSAGE_BODY_IDS.any { id.contains(it) }) {
                explicitBodyNodes.add(item)
                continue
            }

            candidateBodyNodes.add(item)
        }

        val bodyNodes = if (explicitBodyNodes.isNotEmpty()) {
            explicitBodyNodes
        } else {
            // Heuristic: if first candidate is a short sender header (e.g., Snapchat "ME" / "PRIYA"
            // or a name matching contactName) right above another text node, treat it as senderLabel
            if (senderLabel == null && candidateBodyNodes.size >= 2) {
                val first = candidateBodyNodes.first()
                val second = candidateBodyNodes[1]
                if (looksLikeInlineSenderHeader(first, second, contactName)) {
                    senderLabel = cleanSenderName(first.text)
                    candidateBodyNodes.drop(1)
                } else {
                    candidateBodyNodes
                }
            } else {
                candidateBodyNodes
            }
        }

        // Handle Snapchat/Discord separate speaker-header-only row (e.g. a row containing just "ME" or "Rahul")
        if (bodyNodes.isEmpty()) {
            val loneSpeaker = senderLabel ?: uniqueTexts.singleOrNull()?.let { node ->
                if (isStandaloneSpeakerHeader(node, screenWidth, contactName)) {
                    cleanSenderName(node.text)
                } else {
                    null
                }
            }
            if (loneSpeaker != null) {
                return RowParseResult.SpeakerHeaderOnly(normalizeSpeaker(loneSpeaker))
            }
            return RowParseResult.Ignore
        }

        // Skip centered system/date banners that survived viewId checks
        if (bodyNodes.size == 1 && isCenteredBanner(bodyNodes.first(), screenWidth)) {
            return RowParseResult.Ignore
        }

        val messageText = bodyNodes
            .joinToString(" ") { it.text.replace(Regex("\\s+"), " ").trim() }
            .trim()
        if (messageText.isEmpty()) return RowParseResult.Ignore

        // Skip if the message text accidentally equals the contact title alone at the top edge
        if (contactName != null &&
            messageText.equals(contactName, ignoreCase = true) &&
            rowRect.top < (service.resources.displayMetrics.heightPixels * 0.16f)
        ) {
            return RowParseResult.Ignore
        }

        // Compute tight union rect of the message text nodes (and bubble container if available)
        val textUnionRect = Rect(bodyNodes.first().rect)
        bodyNodes.drop(1).forEach { textUnionRect.union(it.rect) }
        val alignmentRect = bubbleContainerRect ?: textUnionRect

        // Check for left-side avatar image (strong signal for "Them" on IG/Messenger/Discord/Hinge/etc.)
        val hasLeftAvatar = imageNodes.any { img ->
            val maxAvatarPx = (64 * density).toInt()
            val minAvatarPx = (16 * density).toInt()
            img.rect.left < screenWidth * 0.16f &&
                img.rect.width() in minAvatarPx..maxAvatarPx &&
                img.rect.height() in minAvatarPx..maxAvatarPx &&
                (AVATAR_IDS.any { img.viewId.contains(it) } ||
                    img.contentDesc.contains("profile", ignoreCase = true) ||
                    img.contentDesc.contains("avatar", ignoreCase = true) ||
                    img.rect.right <= textUnionRect.left + (12 * density).toInt())
        }

        // Determine speaker using priority hierarchy
        val (sender, usedPending) = resolveSpeaker(
            hasDeliveryStatus = hasDeliveryStatus,
            hasLeftAvatar = hasLeftAvatar,
            senderLabel = senderLabel,
            rowDescriptions = allDescs,
            alignmentRect = alignmentRect,
            textUnionRect = textUnionRect,
            screenWidth = screenWidth,
            contactName = contactName,
            pendingSpeaker = pendingSpeaker,
            previousSender = previousSender
        )

        val quoted = quotedParts
            .joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .takeIf { it.isNotBlank() && it != messageText }

        return RowParseResult.Message(
            message = ChatMessage(
                sender = sender,
                text = messageText,
                quotedText = quoted,
                top = textUnionRect.top,
                left = textUnionRect.left
            ),
            consumedPendingSpeaker = usedPending
        )
    }

    private fun resolveSpeaker(
        hasDeliveryStatus: Boolean,
        hasLeftAvatar: Boolean,
        senderLabel: String?,
        rowDescriptions: List<String>,
        alignmentRect: Rect,
        textUnionRect: Rect,
        screenWidth: Int,
        contactName: String?,
        pendingSpeaker: String?,
        previousSender: String?
    ): Pair<String, Boolean> {
        // Priority 1: Explicit delivery/read receipt icon inside the row -> 100% Me
        if (hasDeliveryStatus) {
            return "Me" to false
        }

        // Priority 2: Explicit sender name label inside/above the bubble
        if (!senderLabel.isNullOrBlank()) {
            return normalizeSpeaker(senderLabel) to false
        }

        // Priority 3: Accessibility contentDescription cues ("You sent ...", "Sent by you")
        for (desc in rowDescriptions) {
            val lower = desc.lowercase()
            if (lower.startsWith("you sent") ||
                lower.startsWith("you replied") ||
                lower.startsWith("you:") ||
                lower.contains("sent by you")
            ) {
                return "Me" to false
            }
            if (!contactName.isNullOrBlank() && lower.startsWith(contactName.lowercase())) {
                return "Them" to false
            }
        }

        // Priority 4: Left-side profile avatar -> definitely Them
        if (hasLeftAvatar) {
            return "Them" to false
        }

        // Priority 5: Left/Right bubble alignment geometry
        val leftGap = alignmentRect.left.coerceAtLeast(0)
        val rightGap = (screenWidth - alignmentRect.right).coerceAtLeast(0)
        val textLeftGap = textUnionRect.left.coerceAtLeast(0)
        val textRightGap = (screenWidth - textUnionRect.right).coerceAtLeast(0)
        val marginDelta = (screenWidth * 0.035f).toInt()

        // Strong right-aligned bubble -> Me
        if (rightGap + marginDelta < leftGap && alignmentRect.left > screenWidth * 0.14f) {
            return "Me" to false
        }
        // Strong left-aligned bubble -> Them (unless Snapchat-style pendingSpeaker is active)
        if (leftGap + marginDelta < rightGap && alignmentRect.right < screenWidth * 0.88f) {
            if (pendingSpeaker != null) {
                return pendingSpeaker to true
            }
            return "Them" to false
        }

        // Fallback to text union alignment if container was wide
        if (textRightGap + marginDelta < textLeftGap && textUnionRect.left > screenWidth * 0.16f) {
            return "Me" to false
        }
        if (textLeftGap + marginDelta < textRightGap && textUnionRect.right < screenWidth * 0.86f) {
            if (pendingSpeaker != null) {
                return pendingSpeaker to true
            }
            return "Them" to false
        }

        // If Snapchat/Discord speaker header was seen above a wide text block
        if (pendingSpeaker != null) {
            return pendingSpeaker to true
        }

        // Last resort: center of bubble vs screen midpoint, or inherit previous speaker
        val centerX = (alignmentRect.left + alignmentRect.right) / 2f
        return when {
            centerX > screenWidth * 0.53f -> "Me" to false
            centerX < screenWidth * 0.47f -> "Them" to false
            previousSender != null -> previousSender to false
            else -> "Them" to false
        }
    }

    // -------------------------------------------------------------------------
    // 4. Fallback parser when no scrollable chat list is detected
    // -------------------------------------------------------------------------

    private fun parseMessagesFallback(
        root: AccessibilityNodeInfo,
        minBodyY: Int,
        maxBodyY: Int,
        screenWidth: Int,
        contactName: String?
    ): List<ChatMessage> {
        val rawNodes = mutableListOf<NodeInfo>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0

        while (stack.isNotEmpty() && visited < MAX_NODES) {
            val node = stack.removeLast()
            visited++
            if (!node.isVisibleToUser || node.isEditable) continue

            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) continue

            val text = node.text?.toString()?.trim().orEmpty()
            val id = shortViewId(node.viewIdResourceName)

            if (text.isNotBlank() &&
                rect.top >= minBodyY &&
                rect.bottom <= maxBodyY + 8 &&
                rect.left >= 0 &&
                rect.right <= screenWidth + 12 &&
                !isMetadataViewId(id) &&
                !QUOTED_IDS.any { id.contains(it) } &&
                !SENDER_NAME_IDS.any { id.contains(it) } &&
                !isTimestampOrDate(text) &&
                !isNoiseLabel(text) &&
                !isReactionOnly(text) &&
                !isSystemBanner(text) &&
                !isStatusSubtitle(text, id) &&
                !(contactName != null && text.equals(contactName, ignoreCase = true))
            ) {
                rawNodes.add(
                    NodeInfo(
                        text = text,
                        contentDesc = node.contentDescription?.toString()?.trim().orEmpty(),
                        viewId = id,
                        className = node.className?.toString().orEmpty(),
                        rect = rect,
                        isImage = false
                    )
                )
            }

            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }

        val sorted = rawNodes.sortedWith(compareBy<NodeInfo> { it.rect.top }.thenBy { it.rect.left })
        val deduped = mutableListOf<NodeInfo>()
        for (item in sorted) {
            val dup = deduped.any { existing ->
                existing.text == item.text &&
                    abs(existing.rect.top - item.rect.top) < 40 &&
                    abs(existing.rect.left - item.rect.left) < 40
            }
            if (!dup && !isCenteredBanner(item, screenWidth)) {
                deduped.add(item)
            }
        }

        return deduped.map { node ->
            val leftGap = node.rect.left.coerceAtLeast(0)
            val rightGap = (screenWidth - node.rect.right).coerceAtLeast(0)
            val delta = (screenWidth * 0.035f).toInt()
            val sender = when {
                rightGap + delta < leftGap && node.rect.left > screenWidth * 0.16f -> "Me"
                leftGap + delta < rightGap && node.rect.right < screenWidth * 0.86f -> "Them"
                (node.rect.left + node.rect.right) / 2f > screenWidth * 0.52f -> "Me"
                else -> "Them"
            }
            ChatMessage(
                sender = sender,
                text = node.text.replace(Regex("\\s+"), " ").trim(),
                top = node.rect.top,
                left = node.rect.left
            )
        }
    }

    // -------------------------------------------------------------------------
    // Helpers & Filters
    // -------------------------------------------------------------------------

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

    private fun shortViewId(fullId: String?): String {
        if (fullId.isNullOrBlank()) return ""
        return fullId.substringAfter(":id/", fullId).lowercase()
    }

    private fun cleanSenderName(raw: String): String {
        return raw.trim().trimEnd(':').trim()
    }

    private fun normalizeSpeaker(name: String): String {
        val lower = name.trim().lowercase()
        return when {
            lower == "me" || lower == "you" -> "Me"
            else -> "Them (${name.trim()})"
        }
    }

    private fun looksLikeInlineSenderHeader(
        first: NodeInfo,
        second: NodeInfo,
        contactName: String?
    ): Boolean {
        val t = first.text.trim()
        if (t.length !in 2..32 || t.contains('\n')) return false
        if (first.rect.bottom > second.rect.top + 8) return false

        val lower = t.lowercase()
        if (lower == "me" || lower == "you") return true
        if (!contactName.isNullOrBlank() && lower == contactName.lowercase()) return true

        // Short name-like label (1-3 words, no sentence punctuation) sitting directly above message
        val words = t.split(Regex("\\s+"))
        val hasSentencePunct = t.any { it in "?!.,;" }
        val startsWithUpperOrAt = t[0].isUpperCase() || t[0] == '@' || t[0] == '~'
        return words.size in 1..3 &&
            !hasSentencePunct &&
            startsWithUpperOrAt &&
            first.rect.height() < second.rect.height()
    }

    private fun isStandaloneSpeakerHeader(
        node: NodeInfo,
        screenWidth: Int,
        contactName: String?
    ): Boolean {
        val t = node.text.trim()
        val lower = t.lowercase()
        if (lower == "me" || lower == "you") return node.rect.left < screenWidth * 0.25f
        if (!contactName.isNullOrBlank() && lower == contactName.lowercase()) {
            return node.rect.left < screenWidth * 0.25f
        }
        return false
    }

    private fun isCenteredBanner(node: NodeInfo, screenWidth: Int): Boolean {
        val center = (node.rect.left + node.rect.right) / 2f
        val isCentered = abs(center - screenWidth / 2f) < screenWidth * 0.05f
        if (!isCentered) return false
        val t = node.text.trim()
        return t.length <= 45 && (
            isTimestampOrDate(t) ||
                isSystemBanner(t) ||
                t.matches(Regex("^\\d+\\s+unread\\s+messages?$", RegexOption.IGNORE_CASE))
            )
    }

    private fun isMetadataViewId(id: String): Boolean {
        if (id.isBlank()) return false
        return METADATA_IDS.any { key ->
            id == key || id.endsWith("_$key") || id.startsWith("${key}_")
        }
    }

    private fun isStatusSubtitle(text: String, viewId: String): Boolean {
        if (viewId.contains("status") || viewId.contains("subtitle") || viewId.contains("presence")) {
            return true
        }
        val lower = text.trim().lowercase()
        return lower.startsWith("last seen") ||
            lower.startsWith("active ") ||
            lower.startsWith("seen ") ||
            lower.startsWith("sent ") ||
            lower.startsWith("delivered") ||
            lower.startsWith("tap here for") ||
            lower.startsWith("typing") ||
            lower == "online" ||
            lower == "offline" ||
            lower == "active now"
    }

    private fun isSystemBanner(text: String): Boolean {
        val lower = text.trim().lowercase()
        return lower.contains("end-to-end encrypted") ||
            lower.contains("messages and calls are") ||
            lower.contains("missed voice call") ||
            lower.contains("missed video call") ||
            lower.contains("unread message") ||
            lower.contains("you matched") ||
            lower.contains("started a video") ||
            lower.contains("pinned a message") ||
            lower.contains("security code changed") ||
            lower.contains("this message was deleted") ||
            lower.contains("you deleted this message") ||
            lower == "forwarded" ||
            lower == "forwarded many times"
    }

    private fun isReactionOnly(text: String): Boolean {
        val cleaned = text.replace(Regex("[\\s\\d+]"), "")
        if (cleaned.isEmpty()) return true
        return cleaned.none { it.isLetterOrDigit() }
    }

    private fun isTimestampOrDate(text: String): Boolean {
        val t = text.trim()
        return TIME_REGEX.matches(t) ||
            RELATIVE_TIME_REGEX.matches(t) ||
            SHORT_DATE_REGEX.matches(t) ||
            DAY_TIME_REGEX.matches(t)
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

    private data class NodeInfo(
        val text: String,
        val contentDesc: String,
        val viewId: String,
        val className: String,
        val rect: Rect,
        val isImage: Boolean
    )

    companion object {
        private const val MAX_NODES = 700
        private const val MAX_MESSAGES = 14

        private val HEADER_TITLE_IDS = listOf(
            "conversation_contact_name", "header_title", "thread_title",
            "toolbar_title", "contact_name", "chat_title", "title", "username"
        )

        private val MESSAGE_BODY_IDS = listOf(
            "message_text", "direct_text_message", "msg_text", "message_body",
            "text_message", "chat_message", "bubble_text", "caption"
        )

        private val SENDER_NAME_IDS = listOf(
            "name_in_group", "sender_name", "author_name", "author",
            "from_name", "push_name", "member_name", "display_name", "sender_username"
        )

        private val QUOTED_IDS = listOf(
            "quoted", "reply_preview", "reply_text", "reply_title", "replied", "quote_"
        )

        private val BUBBLE_CONTAINER_IDS = listOf(
            "bubble", "message_container", "main_layout", "content_container",
            "message_content", "chat_bubble", "msg_container"
        )

        private val DELIVERY_STATUS_IDS = listOf(
            "status", "delivery_status", "read_receipt", "message_status", "check_mark", "tick"
        )

        private val DELIVERY_STATUS_DESCS = setOf(
            "sent", "delivered", "read", "seen", "pending", "sending", "waiting"
        )

        private val AVATAR_IDS = listOf(
            "avatar", "profile_pic", "profile_photo", "profile_image", "contact_photo", "sender_avatar"
        )

        private val METADATA_IDS = listOf(
            "date", "time", "timestamp", "status", "badge", "reaction", "reactions",
            "emoji_count", "counter", "divider", "unread", "footer", "forwarded",
            "edited", "seen", "delivery", "duration", "file_size", "date_wrapper",
            "date_divider", "header_text"
        )

        private val TIME_REGEX = Regex("^\\d{1,2}:\\d{2}(\\s?[AaPp][Mm])?$")
        private val RELATIVE_TIME_REGEX = Regex(
            "^(\\d+\\s?[smhdw]|just now|yesterday|today|mon|tue|wed|thu|fri|sat|sun)$",
            RegexOption.IGNORE_CASE
        )
        private val SHORT_DATE_REGEX = Regex(
            "^((jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\s+\\d{1,2}(,?\\s+\\d{2,4})?|\\d{1,2}\\s+(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*(\\s+\\d{2,4})?|\\d{1,2}/\\d{1,2}(/\\d{2,4})?)$",
            RegexOption.IGNORE_CASE
        )
        private val DAY_TIME_REGEX = Regex(
            "^(mon|tue|wed|thu|fri|sat|sun|today|yesterday)[a-z]*,?\\s+(at\\s+)?\\d{1,2}:\\d{2}(\\s?[AaPp][Mm])?$",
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
            "tap to view", "tap to load", "photo", "video", "audio", "edited",
            "forwarded", "view once", "media", "voice note"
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
