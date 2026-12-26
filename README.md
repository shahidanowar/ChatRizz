# ChatRizz

A lightweight, personal native Android app (Kotlin) that reads on-screen chats **on demand** via `AccessibilityService` and suggests replies powered by the **Groq API** based on your chosen theme.

## Why it's lightweight
- Pure Kotlin + Android Views (no Compose, Retrofit, OkHttp, Room, or Hilt bloat).
- Uses Android's built-in `HttpURLConnection` + `org.json` + `SharedPreferences`.
- Uses `TYPE_ACCESSIBILITY_OVERLAY` for the floating bubble & suggestion sheet — no extra overlay permission or persistent foreground notification required.
- Only reads the screen when you explicitly tap the floating bubble (zero continuous background scanning).

## Features
- **Floating Bubble:** Drag anywhere on screen; snaps cleanly to the left/right edge and hides automatically inside ChatRizz itself.
- **Smart Chat Parsing:** Extracts the last ~14 visible messages, filters timestamps/UI clutter, and infers `Them` vs `Me` using bubble alignment on screen.
- **Quick Theme Switcher:** Switch between *Flirty*, *Witty*, *Chill*, *Warm*, *Bold*, *Pro*, or your own *Custom* persona right inside the floating panel.
- **One-Tap Insert:** Tapping a suggested reply auto-inserts it into the active chat input box (and copies to clipboard as backup). Long-press to copy only.
- **Fast Groq Models:** Supports `llama-3.3-70b-versatile`, `llama-3.1-8b-instant`, `meta-llama/llama-4-scout-17b-16e-instruct`, or any custom Groq model ID.

## How to Build the APK

### Option 1: Android Studio (Local)
1. Open the `ChatRizz` folder in **Android Studio** (JDK 17+).
2. Let Gradle sync finish.
3. Run on your phone via USB debugging or build an APK via **Build → Build Bundle(s) / APK(s) → Build APK(s)**.

### Option 2: GitHub Actions (No Android Studio Needed)
1. Push this repository to GitHub (a private repo is recommended).
2. Open the **Actions** tab → **Build ChatRizz APK** → download the `ChatRizz-APK` artifact (`app-release.apk`).
3. Transfer and install `app-release.apk` on your Android phone.

## First-Time Phone Setup (Android 13 / 14 / 15)
1. Open **ChatRizz** and paste your Groq API key (`gsk_...`), then tap **Test Key**.
2. Pick your default **Reply Theme** (or write custom instructions).
3. Tap **Enable Accessibility** and turn on **ChatRizz**.
   - **Important for sideloaded APKs on Android 13+:** If the Accessibility toggle is grayed out ("Restricted setting"), tap **App Info** inside ChatRizz → tap the **⋮ (3-dots)** menu in the top-right → **Allow restricted settings** → go back and enable ChatRizz.
4. Open WhatsApp, Instagram, Telegram, Hinge, Tinder, etc., and tap the floating purple sparkle bubble!
