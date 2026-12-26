package com.chatrizz.app.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.chatrizz.app.data.PrefsManager
import com.chatrizz.app.network.GroqClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.lang.ref.WeakReference

class ChatRizzAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var prefs: PrefsManager
    private lateinit var overlayController: OverlayController
    private var inOwnApp: Boolean = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)

        prefs = PrefsManager(this)
        val reader = ScreenChatReader(this)
        val groqClient = GroqClient()
        overlayController = OverlayController(
            serviceContext = this,
            prefs = prefs,
            reader = reader,
            groqClient = groqClient,
            scope = serviceScope
        )

        syncOverlayVisibility()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return

        // Ignore transient system UI / keyboard events
        if (pkg == "com.android.systemui" || pkg.contains("inputmethod", ignoreCase = true)) {
            return
        }

        val nowInOwnApp = (pkg == packageName)
        if (nowInOwnApp != inOwnApp) {
            inOwnApp = nowInOwnApp
            syncOverlayVisibility()
        }
    }

    override fun onInterrupt() {
        // No continuous audio/feedback streams to interrupt
    }

    override fun onDestroy() {
        if (::overlayController.isInitialized) {
            overlayController.destroy()
        }
        serviceScope.cancel()
        if (instanceRef?.get() === this) {
            instanceRef = null
        }
        super.onDestroy()
    }

    fun syncOverlayVisibility() {
        if (!::overlayController.isInitialized) return
        if (prefs.overlayEnabled && !inOwnApp) {
            overlayController.showBubble()
        } else {
            overlayController.hidePanel()
            overlayController.hideBubble()
        }
    }

    companion object {
        @Volatile
        private var instanceRef: WeakReference<ChatRizzAccessibilityService>? = null

        fun isRunning(): Boolean = instanceRef?.get() != null

        fun refreshOverlayVisibility() {
            instanceRef?.get()?.syncOverlayVisibility()
        }
    }
}
