package com.example.continuumstudio.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Local agent chat: the wire format and the transcript rules, with no android.* dependency so
 * they run on the JVM. The gateway is `continuum-studio/crates/local-agent` (SSE over POST).
 */
sealed interface AgentEvent {
    data class Token(val text: String) : AgentEvent
    data class Thinking(val text: String) : AgentEvent
    data class ToolCall(val name: String, val args: String) : AgentEvent
    data class ToolResult(val name: String, val preview: String) : AgentEvent
    data class Done(val profile: String) : AgentEvent
    data class Error(val message: String) : AgentEvent
}

data class ChatMessage(
    val role: String,
    val content: String,
    val thinking: String = "",
    /** One line per tool the assistant used, shown as chips under the answer. */
    val tools: List<String> = emptyList(),
    val failed: Boolean = false,
)

object AgentChat {
    private val json = Json { ignoreUnknownKeys = true }

    /** Messages kept in the request. The model has a finite window and the phone is not an archive. */
    const val MAX_HISTORY = 20

    /**
     * One SSE line to an event. Comments (`: keep-alive`), blank lines, unknown event types and
     * malformed JSON all return null: a stream must survive a frame it does not understand.
     */
    fun parseLine(line: String): AgentEvent? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("data:")) return null
        val data = trimmed.removePrefix("data:").trim()
        if (data.isEmpty()) return null
        val obj = try { json.parseToJsonElement(data).jsonObject } catch (_: Exception) { return null }
        fun s(k: String) = obj[k]?.jsonPrimitive?.contentOrNull.orEmpty()
        return when (obj["type"]?.jsonPrimitive?.contentOrNull) {
            "token" -> AgentEvent.Token(s("text"))
            "thinking" -> AgentEvent.Thinking(s("text"))
            "tool_call" -> AgentEvent.ToolCall(s("name"), s("args"))
            "tool_result" -> AgentEvent.ToolResult(s("name"), s("preview"))
            "done" -> AgentEvent.Done(s("profile"))
            "error" -> AgentEvent.Error(s("message"))
            else -> null
        }
    }

    /** Apply one event to the transcript. The last message must be the assistant's placeholder. */
    fun reduce(messages: List<ChatMessage>, event: AgentEvent): List<ChatMessage> {
        val last = messages.lastOrNull()
        if (last == null || last.role != "assistant") return messages
        val updated = when (event) {
            is AgentEvent.Token -> last.copy(content = last.content + event.text)
            is AgentEvent.Thinking -> last.copy(thinking = last.thinking + event.text)
            is AgentEvent.ToolCall -> last.copy(tools = last.tools + "${event.name}(${event.args.take(60)})")
            is AgentEvent.ToolResult -> last
            is AgentEvent.Done -> last
            is AgentEvent.Error -> last.copy(
                content = if (last.content.isBlank()) event.message else last.content + "\n[${event.message}]",
                failed = true,
            )
        }
        return messages.dropLast(1) + updated
    }

    /**
     * The POST body. Only user/assistant turns with text go out (the placeholder and failed
     * turns would poison the next prompt), newest [MAX_HISTORY] kept, and thinking is never
     * sent back: it is the model's scratchpad, not conversation.
     */
    fun requestBody(messages: List<ChatMessage>, slider: Int, tools: Boolean): String {
        val usable = messages
            .filter { (it.role == "user" || it.role == "assistant") && it.content.isNotBlank() && !it.failed }
            .takeLast(MAX_HISTORY)
        return buildJsonObject {
            put("messages", buildJsonArray {
                usable.forEach { m ->
                    add(buildJsonObject { put("role", m.role); put("content", m.content) })
                }
            })
            put("slider", slider.coerceIn(0, 100))
            put("tools", tools)
        }.toString()
    }

    /** Same cut points as the gateway's `profile::from_slider`, for the label only. */
    fun profileLabel(slider: Int): String = when (slider.coerceIn(0, 100)) {
        in 0..33 -> "Fast"
        in 34..66 -> "Balanced"
        else -> "Deep"
    }

    /** Accepts "host:8090" or a full URL; returns a trimmed http(s) base URL, or null if unusable. */
    fun normalizeUrl(input: String): String? {
        val raw = input.trim()
        if (raw.isEmpty() || raw.any { it.isWhitespace() }) return null
        val withScheme = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "http://$raw"
        // Trim slashes from the part after the scheme only: trimming first turns "http://" into "http:".
        val scheme = withScheme.substringBefore("://") + "://"
        val t = scheme + withScheme.substringAfter("://").trimEnd('/')
        val host = t.substringAfter("://").substringBefore('/')
        return if (host.isBlank() || host.startsWith(":")) null else t
    }

    const val DEFAULT_URL = "http://100.125.140.107:8090"
}
