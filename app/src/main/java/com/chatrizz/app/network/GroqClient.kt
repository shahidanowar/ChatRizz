package com.chatrizz.app.network

import com.chatrizz.app.data.PrefsManager
import com.chatrizz.app.data.ReplyTheme
import com.chatrizz.app.data.ReplyThemes
import com.chatrizz.app.service.ChatSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

sealed class GroqResult {
    data class Success(val replies: List<String>, val latencyMs: Long) : GroqResult()
    data class Error(val message: String) : GroqResult()
}

class GroqClient {

    suspend fun generateReplies(
        snapshot: ChatSnapshot,
        prefs: PrefsManager,
        overrideTheme: ReplyTheme? = null
    ): GroqResult = withContext(Dispatchers.IO) {
        val apiKey = prefs.groqApiKey
        if (apiKey.isBlank()) {
            return@withContext GroqResult.Error("Add your Groq API key in ChatRizz settings first.")
        }

        val theme = overrideTheme ?: prefs.getActiveTheme()
        val count = prefs.replyCount
        val systemPrompt = buildSystemPrompt(theme, prefs, count)
        val userPrompt = buildUserPrompt(snapshot, count)

        val requestBody = JSONObject().apply {
            put("model", prefs.model)
            put("temperature", 0.85)
            put("max_completion_tokens", 1024)
            put("response_format", JSONObject().put("type", "json_object"))
            put(
                "messages",
                JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", systemPrompt))
                    put(JSONObject().put("role", "user").put("content", userPrompt))
                }
            )
        }

        val startTime = System.currentTimeMillis()
        when (val response = postChatCompletion(apiKey, requestBody)) {
            is RawResponse.Failure -> GroqResult.Error(response.message)
            is RawResponse.Success -> {
                val elapsed = System.currentTimeMillis() - startTime
                val replies = parseReplies(response.content, count)
                if (replies.isEmpty()) {
                    GroqResult.Error("Groq returned an unexpected format. Tap refresh to retry.")
                } else {
                    GroqResult.Success(replies, elapsed)
                }
            }
        }
    }

    suspend fun testConnection(apiKey: String, model: String): GroqResult = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isBlank()) {
            return@withContext GroqResult.Error("Please enter a Groq API key first.")
        }

        val requestBody = JSONObject().apply {
            put("model", model.ifBlank { PrefsManager.DEFAULT_MODEL })
            put("temperature", 0.2)
            put("max_completion_tokens", 256)
            put(
                "messages",
                JSONArray().apply {
                    put(JSONObject().put("role", "user").put("content", "Reply with the single word OK."))
                }
            )
        }

        val startTime = System.currentTimeMillis()
        when (val response = postChatCompletion(trimmedKey, requestBody, allowReasoningFallback = true)) {
            is RawResponse.Failure -> GroqResult.Error(response.message)
            is RawResponse.Success -> {
                val elapsed = System.currentTimeMillis() - startTime
                GroqResult.Success(listOf(response.content.trim()), elapsed)
            }
        }
    }

    private fun buildSystemPrompt(theme: ReplyTheme, prefs: PrefsManager, count: Int): String {
        val globalTone = prefs.globalTonePrompt
        val themeDirection = when {
            theme.id == ReplyThemes.CUSTOM_ID -> {
                prefs.customThemePrompt.ifBlank {
                    "Be natural, engaging, and match the energy of the conversation."
                }
            }
            prefs.customThemePrompt.isNotBlank() -> {
                "${theme.promptGuidance} Extra theme details: ${prefs.customThemePrompt}"
            }
            else -> theme.promptGuidance
        }

        val toneBlock = when {
            globalTone.isNotBlank() && prefs.toneOverridesTheme -> {
                """
                Mandatory Chat Tone / System Prompt (follow this strictly for every reply):
                $globalTone
                """.trimIndent()
            }
            globalTone.isNotBlank() -> {
                """
                Global Chat Tone / System Prompt (MUST be followed in every reply):
                $globalTone

                Current Reply Theme (${theme.label}) to blend with the global tone:
                $themeDirection
                """.trimIndent()
            }
            else -> {
                """
                Target vibe/theme (${theme.label}):
                $themeDirection
                """.trimIndent()
            }
        }

        val styleRules = buildList {
            if (prefs.shortReplies) {
                add("Keep each reply concise and natural like a real text message (usually 4 to 18 words).")
            } else {
                add("Keep each reply conversational and authentic (1 to 2 short sentences max).")
            }
            if (prefs.useLowercase) {
                add("Write replies in casual lowercase.")
            }
            if (prefs.useEmojis) {
                add("You may include at most one subtle, natural emoji when it fits.")
            } else {
                add("Do not use emojis unless the other person is heavily using them.")
            }
            add("Match the language or slang of the conversation unless the user's global tone prompt specifies otherwise.")
            add("Give $count genuinely distinct options (different angles, not rewordings of the same line).")
            add("Never include explanations, numbering, speaker prefixes, or quotation marks around the reply text.")
        }.joinToString("\n- ", prefix = "- ")

        return """
            You are a personal texting assistant writing the NEXT reply as "Me" in a live chat.
            Understanding speaker labels:
            - Lines starting with "Me:" are messages the user ALREADY sent.
            - Lines starting with "Them:" or "Them (Name):" are messages sent by the other person(s).
            - Never confuse "Me" and "Them", and focus primarily on replying naturally to the latest message(s) from "Them".

            $toneBlock

            Rules:
            $styleRules

            Return ONLY valid JSON in this exact shape:
            {"replies": ["option 1", "option 2", "option 3"]}
        """.trimIndent()
    }

    private fun buildUserPrompt(snapshot: ChatSnapshot, count: Int): String {
        val sb = StringBuilder()
        sb.appendLine("App: ${snapshot.appName}")
        sb.appendLine("Chat type: ${if (snapshot.isGroupChat) "Group chat" else "1-on-1 direct chat"}")
        if (!snapshot.contactName.isNullOrBlank()) {
            sb.appendLine("Chat title (person/group Me is talking to): ${snapshot.contactName}")
        }
        sb.appendLine("Recent conversation (oldest to newest):")
        snapshot.messages.forEach { msg ->
            if (!msg.quotedText.isNullOrBlank()) {
                sb.appendLine("${msg.sender} [replying to \"${msg.quotedText}\"]: ${msg.text}")
            } else {
                sb.appendLine("${msg.sender}: ${msg.text}")
            }
        }
        if (!snapshot.currentDraft.isNullOrBlank()) {
            sb.appendLine()
            sb.appendLine("User's unfinished draft in the input box: ${snapshot.currentDraft}")
            sb.appendLine("Consider improving or building on this draft in at least one option.")
        }
        sb.appendLine()
        sb.append("Suggest $count replies for Me to send next as JSON.")
        return sb.toString()
    }

    private sealed class RawResponse {
        data class Success(val content: String) : RawResponse()
        data class Failure(val message: String) : RawResponse()
    }

    private fun postChatCompletion(
        apiKey: String,
        payload: JSONObject,
        allowReasoningFallback: Boolean = false
    ): RawResponse {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(GROQ_ENDPOINT)
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 25_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "ChatRizz-Android/1.0")
            }

            OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader -> reader.readText() }
            }.orEmpty()

            if (code !in 200..299) {
                val apiError = extractErrorMessage(body)
                return RawResponse.Failure(
                    when (code) {
                        401 -> "Invalid Groq API key (401). Check your key in settings."
                        429 -> "Groq rate limit reached (429). Wait a moment and retry."
                        else -> "Groq API error ($code): ${apiError ?: "Request failed"}"
                    }
                )
            }

            val json = JSONObject(body)
            val choice = json.optJSONArray("choices")?.optJSONObject(0)
            val message = choice?.optJSONObject("message")
            val finishReason = choice?.optString("finish_reason").orEmpty()

            val rawContent = if (message != null && !message.isNull("content")) {
                message.optString("content").orEmpty()
            } else {
                ""
            }
            val cleanedContent = stripThinkingTags(rawContent)

            if (cleanedContent.isNotBlank()) {
                return RawResponse.Success(cleanedContent)
            }

            // Reasoning models (e.g. gpt-oss / qwen3) may put tokens in `reasoning`
            val reasoning = if (message != null && !message.isNull("reasoning")) {
                message.optString("reasoning").orEmpty()
            } else {
                ""
            }
            if (allowReasoningFallback && reasoning.isNotBlank()) {
                return RawResponse.Success("OK")
            }

            val hint = if (reasoning.isNotBlank() || finishReason == "length") {
                "Model used all tokens on reasoning (finish=$finishReason). Try llama-3.3-70b-versatile or llama-3.1-8b-instant."
            } else {
                "Empty response from Groq (finish=${finishReason.ifBlank { "unknown" }})."
            }
            RawResponse.Failure(hint)
        } catch (e: Exception) {
            RawResponse.Failure("Network error: ${e.localizedMessage ?: e.javaClass.simpleName}")
        } finally {
            connection?.disconnect()
        }
    }

    private fun stripThinkingTags(text: String): String {
        return text
            .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun extractErrorMessage(errorBody: String): String? {
        return try {
            JSONObject(errorBody).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            errorBody.take(160).takeIf { it.isNotBlank() }
        }
    }

    private fun parseReplies(rawContent: String, maxCount: Int): List<String> {
        val cleaned = rawContent
            .trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        // Primary JSON parse
        try {
            val obj = JSONObject(cleaned)
            val arr = obj.optJSONArray("replies")
                ?: obj.optJSONArray("suggestions")
                ?: obj.optJSONArray("options")
            if (arr != null) {
                val results = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i).trim().trim('"')
                    if (item.isNotBlank()) results.add(item)
                }
                if (results.isNotEmpty()) return results.take(maxCount)
            }
        } catch (_: Exception) {
            // Fall through to line-based parsing
        }

        // Fallback if model ignored json_object formatting
        return cleaned.lines()
            .map { line ->
                line.trim()
                    .replace(Regex("^(\\d+[.):-]|[-*•])\\s*"), "")
                    .trim('"')
                    .trim()
            }
            .filter { it.length >= 2 && !it.startsWith("{") && !it.startsWith("}") }
            .distinct()
            .take(maxCount)
    }

    companion object {
        private const val GROQ_ENDPOINT = "https://api.groq.com/openai/v1/chat/completions"
    }
}
