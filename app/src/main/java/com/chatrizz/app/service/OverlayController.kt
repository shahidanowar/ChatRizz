package com.chatrizz.app.service

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.PixelFormat
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.chatrizz.app.R
import com.chatrizz.app.data.PrefsManager
import com.chatrizz.app.data.ReplyTheme
import com.chatrizz.app.data.ReplyThemes
import com.chatrizz.app.network.GroqClient
import com.chatrizz.app.network.GroqResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot

class OverlayController(
    private val serviceContext: Context,
    private val prefs: PrefsManager,
    private val reader: ScreenChatReader,
    private val groqClient: GroqClient,
    private val scope: CoroutineScope,
    private val onBubbleDismissed: () -> Unit
) {
    private val windowManager =
        serviceContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val themedContext = ContextThemeWrapper(serviceContext, R.style.Theme_ChatRizz)
    private val inflater = LayoutInflater.from(themedContext)

    private var bubbleView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var dismissZoneView: View? = null
    private var isHoveringDismiss: Boolean = false

    private var panelView: View? = null
    private var panelOpenedAtMs: Long = 0L
    private var activeJob: Job? = null
    private var lastSnapshot: ChatSnapshot? = null

    private val density: Float
        get() = serviceContext.resources.displayMetrics.density

    private fun dp(value: Int): Int = (value * density).toInt()

    @SuppressLint("ClickableViewAccessibility")
    fun showBubble() {
        if (bubbleView != null) return

        val dm = serviceContext.resources.displayMetrics
        val bubbleSize = dp(50)
        val defaultX = (dm.widthPixels - bubbleSize - dp(10)).coerceAtLeast(0)
        val defaultY = (dm.heightPixels * 0.42f).toInt()

        val savedX = prefs.bubbleX.takeIf { it >= 0 } ?: defaultX
        val savedY = prefs.bubbleY.takeIf { it >= 0 } ?: defaultY

        val params = WindowManager.LayoutParams(
            bubbleSize,
            bubbleSize,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX.coerceIn(0, (dm.widthPixels - bubbleSize).coerceAtLeast(0))
            y = savedY.coerceIn(dp(40), (dm.heightPixels - bubbleSize - dp(40)).coerceAtLeast(dp(40)))
        }

        val view = inflater.inflate(R.layout.overlay_bubble, null)
        val touchSlop = ViewConfiguration.get(serviceContext).scaledTouchSlop

        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var dragging = false

        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragging = false
                    v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                        showDismissZone()
                    }
                    if (dragging) {
                        val metrics = serviceContext.resources.displayMetrics
                        params.x = (initialX + dx).coerceIn(0, (metrics.widthPixels - bubbleSize).coerceAtLeast(0))
                        params.y = (initialY + dy).coerceIn(dp(36), (metrics.heightPixels - bubbleSize - dp(24)).coerceAtLeast(dp(36)))
                        safeUpdateView(view, params)

                        val bubbleCenterX = params.x + bubbleSize / 2f
                        val bubbleCenterY = params.y + bubbleSize / 2f
                        updateDismissHover(bubbleCenterX, bubbleCenterY, metrics.widthPixels, metrics.heightPixels)
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                    if (dragging) {
                        val shouldDismiss = isHoveringDismiss && event.actionMasked == MotionEvent.ACTION_UP
                        hideDismissZone()
                        if (shouldDismiss) {
                            dismissBubbleTemporarily()
                        } else {
                            // Snap to nearest horizontal screen edge
                            val metrics = serviceContext.resources.displayMetrics
                            val mid = metrics.widthPixels / 2
                            params.x = if (params.x + bubbleSize / 2 < mid) {
                                dp(8)
                            } else {
                                (metrics.widthPixels - bubbleSize - dp(8)).coerceAtLeast(0)
                            }
                            safeUpdateView(view, params)
                            prefs.bubbleX = params.x
                            prefs.bubbleY = params.y
                        }
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        onBubbleTapped()
                    }
                    true
                }

                else -> false
            }
        }

        try {
            windowManager.addView(view, params)
            bubbleView = view
            bubbleParams = params
        } catch (_: Exception) {
            bubbleView = null
            bubbleParams = null
        }
    }

    fun hideBubble() {
        hideDismissZone()
        bubbleView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        bubbleView = null
        bubbleParams = null
    }

    private fun showDismissZone() {
        if (dismissZoneView != null) return
        val size = dp(58)
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }

        val view = inflater.inflate(R.layout.overlay_dismiss_zone, null)
        view.alpha = 0f
        view.scaleX = 0.7f
        view.scaleY = 0.7f
        try {
            windowManager.addView(view, params)
            dismissZoneView = view
            isHoveringDismiss = false
            view.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(140).start()
        } catch (_: Exception) {
            dismissZoneView = null
        }
    }

    private fun updateDismissHover(
        bubbleCenterX: Float,
        bubbleCenterY: Float,
        screenWidth: Int,
        screenHeight: Int
    ) {
        val zone = dismissZoneView ?: return
        val targetX = screenWidth / 2f
        val targetY = screenHeight - dp(48 + 29).toFloat()
        val dist = hypot((bubbleCenterX - targetX).toDouble(), (bubbleCenterY - targetY).toDouble())
        val hovering = dist <= dp(78)
        if (hovering != isHoveringDismiss) {
            isHoveringDismiss = hovering
            zone.setBackgroundResource(
                if (hovering) R.drawable.bg_dismiss_zone_active else R.drawable.bg_dismiss_zone
            )
            val scale = if (hovering) 1.18f else 1f
            zone.animate().scaleX(scale).scaleY(scale).setDuration(100).start()
        }
    }

    private fun hideDismissZone() {
        isHoveringDismiss = false
        dismissZoneView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        dismissZoneView = null
    }

    private fun dismissBubbleTemporarily() {
        hidePanel()
        hideBubble()
        onBubbleDismissed()
        Toast.makeText(
            serviceContext,
            "ChatRizz hidden · Open ChatRizz app to bring it back",
            Toast.LENGTH_SHORT
        ).show()
    }

    fun hidePanel() {
        activeJob?.cancel()
        activeJob = null
        panelView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        panelView = null
    }

    fun destroy() {
        hidePanel()
        hideBubble()
    }

    private fun onBubbleTapped() {
        if (panelView != null) {
            hidePanel()
            return
        }

        // Capture chat BEFORE adding our panel so the active chat window is clean
        val snapshot = reader.captureCurrentChat()
        lastSnapshot = snapshot
        openPanel(snapshot)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun openPanel(snapshot: ChatSnapshot?) {
        hidePanel()

        val dm = serviceContext.resources.displayMetrics
        val panelWidth = (dm.widthPixels - dp(24)).coerceAtMost(dp(420))

        val params = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(64)
        }

        val view = inflater.inflate(R.layout.overlay_panel, null)
        view.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE &&
                System.currentTimeMillis() - panelOpenedAtMs > 350L
            ) {
                hidePanel()
                true
            } else {
                false
            }
        }

        val btnRefresh = view.findViewById<ImageButton>(R.id.btnRefresh)
        val btnClose = view.findViewById<ImageButton>(R.id.btnClose)
        val btnRetry = view.findViewById<TextView>(R.id.btnRetry)
        val tvSubtitle = view.findViewById<TextView>(R.id.tvPanelSubtitle)
        val contextPreviewScroll = view.findViewById<View>(R.id.contextPreviewScroll)
        val tvFooterHint = view.findViewById<TextView>(R.id.tvFooterHint)
        val btnHideBubble = view.findViewById<TextView>(R.id.btnHideBubble)

        btnHideBubble.setOnClickListener {
            dismissBubbleTemporarily()
        }

        tvSubtitle.setOnClickListener {
            if (lastSnapshot != null) {
                contextPreviewScroll.visibility =
                    if (contextPreviewScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }

        tvFooterHint.text = if (prefs.autoPasteEnabled) {
            "Tap reply to insert · Long-press to copy"
        } else {
            "Tap any reply to copy to clipboard"
        }

        btnClose.setOnClickListener { hidePanel() }
        btnRefresh.setOnClickListener {
            // Re-capture fresh screen state on manual refresh
            val fresh = reader.captureCurrentChat() ?: lastSnapshot
            lastSnapshot = fresh
            requestSuggestions(view, fresh, prefs.getActiveTheme())
        }
        btnRetry.setOnClickListener {
            val fresh = reader.captureCurrentChat() ?: lastSnapshot
            lastSnapshot = fresh
            requestSuggestions(view, fresh, prefs.getActiveTheme())
        }

        renderThemeChips(view)

        try {
            windowManager.addView(view, params)
            panelView = view
            panelOpenedAtMs = System.currentTimeMillis()
        } catch (_: Exception) {
            panelView = null
            return
        }

        requestSuggestions(view, snapshot, prefs.getActiveTheme())
    }

    private fun renderThemeChips(panel: View) {
        val container = panel.findViewById<LinearLayout>(R.id.themeChipsContainer)
        val scrollParent = container.parent as? View
        val overrideOnly = prefs.toneOverridesTheme && prefs.globalTonePrompt.isNotBlank()
        scrollParent?.visibility = if (overrideOnly) View.GONE else View.VISIBLE
        if (overrideOnly) return

        container.removeAllViews()
        val activeId = prefs.selectedThemeId

        ReplyThemes.presets.forEach { theme ->
            val selected = theme.id == activeId
            val chip = TextView(themedContext).apply {
                text = theme.shortLabel
                textSize = 12f
                setTextColor(
                    themedContext.getColor(
                        if (selected) R.color.text_primary else R.color.text_secondary
                    )
                )
                setBackgroundResource(
                    if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected
                )
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(6)
                }
                setOnClickListener {
                    if (prefs.selectedThemeId != theme.id) {
                        prefs.selectedThemeId = theme.id
                        renderThemeChips(panel)
                        val snap = lastSnapshot ?: reader.captureCurrentChat()
                        lastSnapshot = snap
                        requestSuggestions(panel, snap, theme)
                    }
                }
            }
            container.addView(chip)
        }
    }

    private fun requestSuggestions(panel: View, snapshot: ChatSnapshot?, theme: ReplyTheme) {
        activeJob?.cancel()

        val tvSubtitle = panel.findViewById<TextView>(R.id.tvPanelSubtitle)
        val tvContextPreview = panel.findViewById<TextView>(R.id.tvContextPreview)
        val contextPreviewScroll = panel.findViewById<View>(R.id.contextPreviewScroll)
        val loadingContainer = panel.findViewById<View>(R.id.loadingContainer)
        val errorContainer = panel.findViewById<View>(R.id.errorContainer)
        val tvErrorMessage = panel.findViewById<TextView>(R.id.tvErrorMessage)
        val repliesContainer = panel.findViewById<LinearLayout>(R.id.repliesContainer)

        if (snapshot == null || snapshot.messages.isEmpty()) {
            tvSubtitle.text = "No chat detected"
            contextPreviewScroll.visibility = View.GONE
            loadingContainer.visibility = View.GONE
            repliesContainer.removeAllViews()
            errorContainer.visibility = View.VISIBLE
            tvErrorMessage.text = "Open a chat conversation first, then tap Try again."
            return
        }

        tvContextPreview.text = formatContextPreview(snapshot)

        val headerDetail = buildString {
            append(snapshot.appName)
            if (!snapshot.contactName.isNullOrBlank()) {
                append(" · ")
                append(snapshot.contactName.take(18))
            }
            append(" · ")
            append(snapshot.messages.size)
            append(" msgs")
        }
        val activeModeLabel = when {
            prefs.globalTonePrompt.isNotBlank() && prefs.toneOverridesTheme -> "System Tone"
            prefs.globalTonePrompt.isNotBlank() -> "Tone + ${theme.shortLabel}"
            else -> theme.shortLabel
        }
        tvSubtitle.text = "$headerDetail · $activeModeLabel (tap to inspect)"

        loadingContainer.visibility = View.VISIBLE
        errorContainer.visibility = View.GONE
        repliesContainer.removeAllViews()

        activeJob = scope.launch {
            when (val result = groqClient.generateReplies(snapshot, prefs, theme)) {
                is GroqResult.Error -> {
                    if (panelView !== panel) return@launch
                    loadingContainer.visibility = View.GONE
                    errorContainer.visibility = View.VISIBLE
                    tvErrorMessage.text = result.message
                }

                is GroqResult.Success -> {
                    if (panelView !== panel) return@launch
                    loadingContainer.visibility = View.GONE
                    errorContainer.visibility = View.GONE
                    tvSubtitle.text = "$headerDetail · ${result.latencyMs}ms · inspect"
                    renderReplies(repliesContainer, result.replies)
                }
            }
        }
    }

    private fun renderReplies(container: LinearLayout, replies: List<String>) {
        container.removeAllViews()
        replies.forEach { reply ->
            val card = inflater.inflate(R.layout.item_reply_card, container, false) as TextView
            card.text = reply

            card.setOnClickListener {
                copyToClipboard(reply)
                hidePanel()
                if (prefs.autoPasteEnabled) {
                    val inserted = reader.insertReplyIntoActiveChat(reply)
                    val msg = if (inserted) "Reply inserted" else "Copied to clipboard"
                    Toast.makeText(serviceContext, msg, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(serviceContext, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                }
            }

            card.setOnLongClickListener {
                copyToClipboard(reply)
                hidePanel()
                Toast.makeText(serviceContext, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                true
            }

            container.addView(card)
        }
    }

    private fun formatContextPreview(snapshot: ChatSnapshot): String {
        val sb = StringBuilder()
        if (!snapshot.contactName.isNullOrBlank()) {
            sb.appendLine("Title: ${snapshot.contactName}${if (snapshot.isGroupChat) " (Group)" else ""}")
        }
        snapshot.messages.takeLast(8).forEach { msg ->
            if (!msg.quotedText.isNullOrBlank()) {
                sb.appendLine("${msg.sender} [↩ ${msg.quotedText.take(28)}]: ${msg.text}")
            } else {
                sb.appendLine("${msg.sender}: ${msg.text}")
            }
        }
        return sb.toString().trim()
    }

    private fun copyToClipboard(text: String) {
        val clipboard = serviceContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("ChatRizz reply", text))
    }

    private fun safeUpdateView(view: View, params: WindowManager.LayoutParams) {
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }
}
