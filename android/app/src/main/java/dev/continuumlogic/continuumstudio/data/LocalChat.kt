package dev.continuumlogic.continuumstudio.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One turn in a local-agent conversation.
 *
 * The prompt is stored as a turn of its own rather than being implicit in the reply, because a
 * history that shows only answers is unreadable: you cannot tell what was asked, and re-running a
 * useful question means retyping it. `role` is "user" or "assistant".
 */
@Serializable
data class ChatTurn(
    val role: String,
    val text: String,
    val at: Long = System.currentTimeMillis(),
    /** Model that produced an assistant turn; null for user turns. */
    val model: String? = null,
    /** Slider value in force when the turn was sent, so a surprising answer is explicable. */
    val slider: Int? = null
) {
    val isUser: Boolean get() = role == "user"
}

/**
 * A saved conversation.
 *
 * `title` is derived from the first prompt on save rather than asked for: a naming dialog in front
 * of every chat is friction, and a wrong title is cheap to fix by editing the first prompt.
 */
@Serializable
data class ChatConversation(
    val id: String,
    val title: String,
    val turns: List<ChatTurn> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    /** Gateway and model used, so a reopened chat does not silently change engines. */
    val gateway: String? = null,
    val modelId: String? = null
) {
    val isEmpty: Boolean get() = turns.isEmpty()

    /** The text to show in a conversation list. */
    fun preview(): String =
        turns.lastOrNull { !it.isUser }?.text
            ?: turns.lastOrNull()?.text
            ?: "(empty)"
}

/** A document the user chose to keep out of a conversation. */
@Serializable
data class SavedDoc(
    val id: String,
    val name: String,
    val content: String,
    val savedAt: Long = System.currentTimeMillis(),
    /** Conversation the text came from, when it was lifted out of one. */
    val fromConversation: String? = null
)

/**
 * Serialisation for both stores.
 *
 * `ignoreUnknownKeys` is set deliberately: an older build reading a newer file should degrade to
 * showing what it understands rather than refusing to open the history at all.
 */
internal val chatJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    prettyPrint = false
}
