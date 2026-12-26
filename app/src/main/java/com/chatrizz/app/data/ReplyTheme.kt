package com.chatrizz.app.data

data class ReplyTheme(
    val id: String,
    val label: String,
    val shortLabel: String,
    val description: String,
    val promptGuidance: String
)

object ReplyThemes {
    const val CUSTOM_ID = "custom"

    val presets: List<ReplyTheme> = listOf(
        ReplyTheme(
            id = "flirty",
            label = "Smooth & Flirty",
            shortLabel = "Flirty",
            description = "Playful, charming, confident banter without being cheesy",
            promptGuidance = "Be playfully charming, subtly flirty, confident, and natural. Avoid cheesy pickup lines or sounding try-hard. Keep tension light and engaging."
        ),
        ReplyTheme(
            id = "witty",
            label = "Witty & Funny",
            shortLabel = "Witty",
            description = "Clever humor, light teasing, sharp comedic timing",
            promptGuidance = "Be clever, humorous, and lightly teasing in a warm way. Use sharp wit and natural comedic timing without forcing jokes."
        ),
        ReplyTheme(
            id = "chill",
            label = "Chill & Casual",
            shortLabel = "Chill",
            description = "Relaxed, natural everyday texting vibe",
            promptGuidance = "Sound relaxed, friendly, effortless, and grounded like a normal person texting. Low-pressure and easy to reply to."
        ),
        ReplyTheme(
            id = "warm",
            label = "Warm & Caring",
            shortLabel = "Warm",
            description = "Genuine, attentive, emotionally intelligent",
            promptGuidance = "Be thoughtful, empathetic, attentive, and genuinely warm. Show interest in what the other person said without sounding scripted or therapeutic."
        ),
        ReplyTheme(
            id = "bold",
            label = "Bold & Direct",
            shortLabel = "Bold",
            description = "Confident, decisive, concise",
            promptGuidance = "Be clear, assertive, self-assured, and straight to the point while staying respectful and socially smooth."
        ),
        ReplyTheme(
            id = "professional",
            label = "Professional",
            shortLabel = "Pro",
            description = "Polite, crisp, articulate workplace tone",
            promptGuidance = "Be polite, crisp, articulate, and professional while remaining approachable and concise."
        ),
        ReplyTheme(
            id = CUSTOM_ID,
            label = "Custom Theme",
            shortLabel = "Custom",
            description = "Follows your custom instructions below",
            promptGuidance = ""
        )
    )

    val groqModels: List<Pair<String, String>> = listOf(
        "llama-3.3-70b-versatile" to "Llama 3.3 70B (Best wit & nuance)",
        "llama-3.1-8b-instant" to "Llama 3.1 8B Instant (Ultra fast)",
        "meta-llama/llama-4-scout-17b-16e-instruct" to "Llama 4 Scout 17B (Balanced)"
    )

    fun findById(id: String): ReplyTheme =
        presets.firstOrNull { it.id == id } ?: presets.first()
}
