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
    private var inSensitiveApp: Boolean = false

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
            scope = serviceScope,
            onBubbleDismissed = {
                prefs.bubbleDismissedUntilAppOpen = true
                syncOverlayVisibility()
            }
        )

        syncOverlayVisibility()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen reading is strictly on-demand when the user taps the floating bubble.
        // We only check foreground package changes to auto-hide the bubble over payment
        // and banking apps (never reacting to our own package so overlays can't self-hide).
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.lowercase() ?: return
        if (pkg == packageName.lowercase() ||
            pkg == "com.android.systemui" ||
            pkg.contains("inputmethod") ||
            pkg.contains("gboard") ||
            pkg.contains("swiftkey")
        ) {
            return
        }

        val sensitive = isPaymentOrBankingApp(pkg)
        if (sensitive != inSensitiveApp) {
            inSensitiveApp = sensitive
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
        val shouldShow = prefs.overlayEnabled &&
            !prefs.bubbleDismissedUntilAppOpen &&
            !isMainActivityForeground &&
            !inSensitiveApp
        if (shouldShow) {
            overlayController.showBubble()
        } else {
            overlayController.hidePanel()
            overlayController.hideBubble()
        }
    }

    private fun isPaymentOrBankingApp(pkg: String): Boolean {
        if (pkg in PAYMENT_PACKAGES) return true
        return PAYMENT_KEYWORDS.any { pkg.contains(it) }
    }

    companion object {
        @Volatile
        private var instanceRef: WeakReference<ChatRizzAccessibilityService>? = null

        @Volatile
        private var isMainActivityForeground: Boolean = false

        private val PAYMENT_PACKAGES = setOf(
            "com.google.android.apps.nbu.paisa.user", // Google Pay
            "com.phonepe.app",                       // PhonePe
            "com.phonepe.app.business",              // PhonePe Business
            "net.one97.paytm",                       // Paytm
            "com.paytm.business",                    // Paytm Business
            "in.org.npci.upiapp",                    // BHIM
            "com.dreamplug.androidapp",              // CRED
            "com.mobikwik_new",                      // MobiKwik
            "com.freecharge.android",                // Freecharge
            "com.naviapp",                           // Navi
            "com.bharatpe.app",                      // BharatPe
            "indwin.c3.shareapp",                    // Slice
            "money.jupiter",                         // Jupiter
            "com.epifi.paisa",                       // Fi Money
            "com.csam.icici.bank.imobile",           // ICICI iMobile
            "com.snapwork.hdfc",                     // HDFC Bank
            "com.sbi.lotusintouch",                  // SBI YONO
            "com.sbi.sbifreedomplus",                // SBI YONO Lite
            "com.axis.mobile",                       // Axis Mobile
            "com.msf.kbank.mobile",                  // Kotak
            "com.paypal.android.p2pmobile",          // PayPal
            "com.venmo",                             // Venmo
            "com.squareup.cash",                     // Cash App
            "com.revolut.revolut",                   // Revolut
            "com.transferwise.android",              // Wise
            "com.nextbillion.groww",                 // Groww
            "com.zerodha.kite3"                      // Zerodha Kite
        )

        private val PAYMENT_KEYWORDS = listOf(
            "upi", "paytm", "phonepe", "paisa", "payzapp",
            "imobile", "yono", "netbanking", "mobilebanking",
            "bank", "wallet", "bhim"
        )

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
