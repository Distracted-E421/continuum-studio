package com.example.continuumstudio.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Dialog data models matching the desktop daemon's WebSocket API
 */

// === Incoming Messages from Server ===

@Serializable
sealed class ServerMessage {
    @Serializable
    @SerialName("initial")
    data class Initial(
        @SerialName("has_active") val hasActive: Boolean,
        @SerialName("active_id") val activeId: String? = null,
        @SerialName("queue_count") val queueCount: Int,
        @SerialName("hold_mode") val holdMode: Boolean,
    ) : ServerMessage()

    @Serializable
    @SerialName("NewDialog")
    data class NewDialog(
        val id: String,
        val title: String,
        val prompt: String,
        @SerialName("dialog_type") val dialogType: String,
        @SerialName("timeout_ms") val timeoutMs: Int? = null,
    ) : ServerMessage()

    @Serializable
    @SerialName("DialogCompleted")
    data class DialogCompleted(
        val id: String,
        val selection: JsonElement,
        val cancelled: Boolean,
    ) : ServerMessage()

    @Serializable
    @SerialName("QueueUpdate")
    data class QueueUpdate(
        @SerialName("active_id") val activeId: String?,
        @SerialName("queue_count") val queueCount: Int,
    ) : ServerMessage()

    @Serializable
    @SerialName("HoldModeChanged")
    data class HoldModeChanged(
        val enabled: Boolean,
    ) : ServerMessage()

    @Serializable
    @SerialName("AwayModeChanged")
    data class AwayModeChanged(
        val active: Boolean,
        val replies: Int = 0,
        val message: String = "",
        @SerialName("stopped_reason") val stoppedReason: String? = null,
    ) : ServerMessage()
}

// === API Responses ===

@Serializable
data class ApiResponse<T>(
    val success: Boolean,
    val data: T? = null,
    val error: String? = null,
)

@Serializable
data class StatusResponse(
    @SerialName("has_active") val hasActive: Boolean,
    @SerialName("queue_length") val queueLength: Int,
    @SerialName("hold_mode") val holdMode: Boolean,
    @SerialName("toast_count") val toastCount: Int,
)

@Serializable
data class DialogDetails(
    val id: String,
    val title: String,
    val prompt: String,
    @SerialName("dialog_type") val dialogType: DialogTypeInfo,
    @SerialName("timeout_ms") val timeoutMs: Int? = null,
    @SerialName("time_remaining_ratio") val timeRemainingRatio: Float = 1.0f,
    @SerialName("is_paused") val isPaused: Boolean = false,
    val context: JsonElement? = null,
    /** The agent session that asked. Absent for dialogs raised without an agent identity. */
    val agent: AgentBadge? = null,
    /** The machine whose daemon holds this dialog. Absent from daemons older than 2026-12-16. */
    val machine: MachineBadge? = null,
)

@Serializable
data class DialogTypeInfo(
    val type: String,
    val options: List<ChoiceOption>? = null,
    @SerialName("allow_multiple") val allowMultiple: Boolean? = null,
    val placeholder: String? = null,
    val multiline: Boolean? = null,
    @SerialName("yes_label") val yesLabel: String? = null,
    @SerialName("no_label") val noLabel: String? = null,
    val min: Float? = null,
    val max: Float? = null,
    val step: Float? = null,
    val unit: String? = null,
)

@Serializable
data class ChoiceOption(
    val value: String,
    val label: String,
    val description: String? = null,
)

@Serializable
data class QueueItem(
    val index: Int,
    val id: String,
    val title: String,
    val type: String,
)

/**
 * History item from /api/history endpoint
 */
@Serializable
data class HistoryItem(
    val id: String,
    val title: String,
    val prompt: String,
    @SerialName("dialog_type") val dialogType: String,
    val selection: JsonElement? = null,
    val comment: String? = null,
    val cancelled: Boolean = false,
    @SerialName("created_at") val createdAt: String? = null,
    /**
     * When the dialog was answered.
     *
     * The daemon's field is `answered_at`. This class previously expected
     * `completed_at`, which the daemon never sends, so the value was always null
     * and the History list silently showed no timestamps at all. Verified against
     * a live daemon on 2026-11-17.
     */
    @SerialName("answered_at") val answeredAt: String? = null,
    val timeout: Int? = null,
    val options: List<ChoiceOption>? = null,
)

// === Outgoing Messages to Server ===

@Serializable
data class DialogAnswerRequest(
    val id: String,
    val selection: JsonElement,
    val comment: String? = null,
)

// === UI State ===

/**
 * Represents a server endpoint configuration
 */
@Serializable
data class ServerEndpoint(
    val name: String,
    val url: String,
    val type: EndpointType = EndpointType.REMOTE,
    val enabled: Boolean = true,
    val cfAccessClientId: String = "",
    val cfAccessClientSecret: String = "",
)

@Serializable
enum class EndpointType {
    @SerialName("local") LOCAL,
    @SerialName("tailscale") TAILSCALE,
    @SerialName("cloudflare") CLOUDFLARE,
    @SerialName("remote") REMOTE
}

/**
 * Status of an endpoint test
 */
data class EndpointStatus(
    val connected: Boolean = false,
    val latency: Long? = null,
    val error: String? = null,
    val testing: Boolean = false,
    val lastTest: Long = 0,
)

data class ConnectionState(
    val isConnected: Boolean = false,
    val isConnecting: Boolean = false,
    val isReconnecting: Boolean = false,
    val reconnectAttempts: Int = 0,
    val serverUrl: String = "",
    val connectedEndpoint: String? = null, // Name of connected endpoint
    val errorMessage: String? = null,
)

data class DialogUiState(
    val activeDialog: DialogDetails? = null,
    val queueItems: List<QueueItem> = emptyList(),
    val queueCount: Int = 0,
    val holdMode: Boolean = false,
    /** Away Mode as last reported by the daemon; null until first fetched. */
    val away: AwaySnapshot? = null,
    val selectedValue: String = "",
    val comment: String = "",
    val selectedOptions: Set<String> = emptySet(),
    val sliderValue: Float = 0f,
    val isQueueDrawerOpen: Boolean = false,
)


// === Away Mode ===
//
// Away Mode is a switch in the dialog daemon that overrides hold mode: while it is on, every
// agent dialog is answered automatically with a saved message saying the owner cannot answer
// and the agent should keep working. The daemon is the source of truth; the app sends the
// owner's wishes and shows what the daemon reports back.

@Serializable
data class AwayPreset(
    val id: String,
    val name: String,
    val message: String,
)

@Serializable
data class AwayReply(
    @SerialName("dialog_id") val dialogId: String = "",
    val title: String = "",
    @SerialName("at_unix") val atUnix: Long = 0,
)

@Serializable
data class AwaySnapshot(
    val active: Boolean = false,
    val message: String = "",
    @SerialName("preset_id") val presetId: String? = null,
    @SerialName("seconds_left") val secondsLeft: Long? = null,
    @SerialName("max_replies") val maxReplies: Int? = null,
    val replies: Int = 0,
    @SerialName("stopped_reason") val stoppedReason: String? = null,
    @SerialName("hold_mode") val holdMode: Boolean = false,
    val presets: List<AwayPreset> = emptyList(),
    val recent: List<AwayReply> = emptyList(),
)

/** End-time choices offered when switching Away Mode on. Zero minutes means no end time. */
enum class AwayDuration(val label: String, val minutes: Int) {
    UNTIL_OFF("Until I switch it off", 0),
    MIN_30("30 min", 30),
    HOUR_1("1 h", 60),
    HOUR_2("2 h", 120),
    HOUR_4("4 h", 240),
    HOUR_8("8 h", 480),
    HOUR_12("12 h", 720),
}

/** "2h 05m", "9m 30s", "45s". */
fun formatAwayRemaining(secs: Long): String {
    val h = secs / 3600
    val m = (secs % 3600) / 60
    val s = secs % 60
    return when {
        h > 0 -> "%dh %02dm".format(h, m)
        m > 0 -> "%dm %02ds".format(m, s)
        else -> "${s}s"
    }
}

/**
 * The daemon's own refusal text for an Away Mode request, or null when the reply was a success.
 * A reply that is not the expected envelope counts as a refusal: acting as if it worked would
 * tell the owner Away Mode is on when it may not be.
 */
fun awayRefusal(body: String): String? {
    return try {
        val obj = kotlinx.serialization.json.Json.parseToJsonElement(body)
            .let { it as? kotlinx.serialization.json.JsonObject }
            ?: return "Unexpected reply from the daemon"
        val ok = (obj["success"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"
        if (ok) null
        else (obj["error"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            ?.takeIf { it != "null" }
            ?: "The daemon refused the request"
    } catch (e: Exception) {
        "Unexpected reply from the daemon"
    }
}
