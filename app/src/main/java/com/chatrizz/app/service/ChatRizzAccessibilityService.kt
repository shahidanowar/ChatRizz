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
        // Screen reading is strictly on-demand when the user taps the floating bubble.
        // Own-app visibility is tracked directly via MainActivity onResume/onPause so
        // our own overlay windows and toasts never trigger self-hiding.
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
        if (prefs.overlayEnabled && !isMainActivityForeground) {
            overlayController.showBubble()
        } else {
            overlayController.hidePanel()
            overlayController.hideBubble()
        }
    }

    companion object {
        @Volatile
        private var instanceRef: WeakReference<ChatRizzAccessibilityService>? = null

        @Volatile
        private var isMainActivityForeground: Boolean = false

        fun isRunning(): Boolean = instanceRef?.get() != null

        fun setMainActivityVisible(visible: Boolean) {
            isMainActivityForeground = visible
            refreshOverlayVisibility()
        }

        fun refreshOverlayVisibility() {
            instanceRef?.get()?.syncOverlayVisibility()
        }
    }
}
