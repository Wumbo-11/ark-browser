package dev.vis.ark.browser

import dev.vis.ark.data.Prefs
import dev.vis.ark.data.Secrets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * The AI behind Summarize and Browse for me. Free Pollinations by default (no account, no key); or the user's
 * own OpenAI, Gemini, Claude, OpenRouter or any OpenAI-compatible service, with their key kept encrypted on
 * the phone. Pages are only ever sent when the user asks, and never from private tabs.
 */
object Ai {
    data class Provider(val id: String, val name: String, val defaultModel: String, val needsKey: Boolean, val keyHint: String = "")

    val providers = listOf(
        Provider("pollinations", "Free (Pollinations)", "openai", needsKey = false),
        Provider("openai", "OpenAI", "gpt-5-mini", needsKey = true, keyHint = "sk-…"),
        Provider("gemini", "Google Gemini", "gemini-2.5-flash", needsKey = true, keyHint = "AIza…"),
        Provider("anthropic", "Claude (Anthropic)", "claude-opus-5-5", needsKey = true, keyHint = "sk-ant-…"),
        Provider("openrouter", "OpenRouter", "openrouter/auto", needsKey = true, keyHint = "sk-or-…"),
        Provider("custom", "Other (OpenAI-compatible)", "", needsKey = false, keyHint = "Optional"),
    )

    val provider: Provider get() = providers.firstOrNull { it.id == Prefs.aiProvider } ?: providers[0]
    val model: String get() = Prefs.aiModel.trim().ifBlank { provider.defaultModel }
    val isFree get() = provider.id == "pollinations"

    /** Whether the chosen provider is set up enough to be called. */
    fun ready(): Boolean = when (provider.id) {
        "pollinations" -> true
        "custom" -> Prefs.aiBaseUrl.startsWith("http") && model.isNotBlank()
        else -> Secrets.has(keyName())
    }

    /** Each provider has its own saved key, so one is never sent to another. */
    fun keyName(id: String = provider.id) = "aiKey.$id"

    /** "gpt-5-mini via OpenAI", for the small print under an answer. */
    fun label(model: String) = if (isFree) "$model via Pollinations" else "$model via ${provider.name}"

    class Reply(val text: String, val model: String)

    /** One request: a system prompt, one user message, the model's text back. Call off the main thread. */
    suspend fun chat(system: String, user: String, maxTokens: Int = 1800): Reply = withContext(Dispatchers.IO) {
        if (!ready()) error("Set up your AI provider in Settings › AI")
        when (provider.id) {
            "anthropic" -> anthropic(system, user, maxTokens)
            else -> openAiStyle(system, user, maxTokens)
        }
    }

    private fun base(): String = when (provider.id) {
        "pollinations" -> "https://text.pollinations.ai/openai"
        "openai" -> "https://api.openai.com/v1/chat/completions"
        "gemini" -> "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
        "openrouter" -> "https://openrouter.ai/api/v1/chat/completions"
        else -> Prefs.aiBaseUrl.trim().trimEnd('/').let { if (it.endsWith("/chat/completions")) it else "$it/chat/completions" }
    }

    private fun openAiStyle(system: String, user: String, maxTokens: Int): Reply {
        val body = JSONObject()
            .put("model", model)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", user)))
        // Reasoning models count their thinking against the limit, so leave room for it.
        when {
            isFree -> body.put("referrer", "ark-browser").put("private", true)
            provider.id == "openai" -> body.put("max_completion_tokens", maxTokens.coerceAtLeast(8000))
            else -> body.put("max_tokens", maxTokens.coerceAtLeast(8000))
        }
        val headers = buildMap {
            val key = Secrets.get(keyName())
            if (key.isNotBlank() && !isFree) put("Authorization", "Bearer $key")
            if (provider.id == "openrouter") { put("HTTP-Referer", "https://github.com/visiuun/ark-browser"); put("X-Title", "Ark") }
        }
        val json = post(base(), body, headers)
        val msg = json.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        return Reply(msg.optString("content"), json.optString("model", model).ifBlank { model })
    }

    private fun anthropic(system: String, user: String, maxTokens: Int): Reply {
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", maxTokens.coerceAtLeast(4000))
            .put("system", system)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
            .put("fallbacks", "default")
        val json = post(
            "https://api.anthropic.com/v1/messages", body,
            mapOf(
                "x-api-key" to Secrets.get(keyName()),
                "anthropic-version" to "2026-10-21",
                "anthropic-beta" to "server-side-fallback-2026-07-01",
            ),
        )
        if (json.optString("stop_reason") == "refusal") error("The AI declined to answer this one")
        val content = json.optJSONArray("content") ?: JSONArray()
        val text = (0 until content.length()).map { content.getJSONObject(it) }
            .filter { it.optString("type") == "text" }.joinToString("") { it.optString("text") }
        return Reply(text, json.optString("model", model))
    }

    private fun post(url: String, body: JSONObject, headers: Map<String, String>): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true
            connectTimeout = 15_000; readTimeout = 90_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "Ark/${dev.vis.ark.BuildConfig.VERSION_NAME}")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code == 429) error(if (isFree) "The free AI service is busy. Try again in a few seconds" else "Rate limited by ${provider.name}. Try again shortly")
            if (code == 401 || code == 403) error("${provider.name} didn't accept your API key")
            if (code !in 200..299) {
                val detail = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull()
                    ?.let { runCatching { JSONObject(it).optJSONObject("error")?.optString("message") }.getOrNull() }
                error("AI service error (HTTP $code)" + (detail?.takeIf { it.isNotBlank() }?.let { ": ${it.take(120)}" } ?: ""))
            }
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }
}
