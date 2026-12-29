package dev.continuumlogic.continuumstudio.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Who a dialog came from: the machine whose daemon holds it, and the agent session that asked.
 *
 * Both are optional on the wire. Older daemons send no `machine`, and a dialog raised without an
 * agent has no `agent`; the UI must degrade to the endpoint's name rather than show nothing.
 * Kept free of Android and Compose types so it is unit-testable on the JVM.
 */
@Serializable
data class MachineBadge(
    val name: String,
    val color: String? = null,
)

@Serializable
data class AgentBadge(
    val id: String = "",
    @SerialName("display_name") val displayName: String? = null,
    val color: String? = null,
)

object BadgeColors {
    /**
     * Fixed machine palette. MUST stay byte-identical to `MACHINE_COLORS` in the daemon
     * (`synapsix/dialog/src/agent_names.rs`) so a machine gets the same colour whether the daemon
     * told us or we had to derive it from the endpoint name.
     */
    val MACHINE_PALETTE = listOf(
        "#00B8D4", "#AEEA00", "#FF4081", "#FFAB00", "#7C4DFF", "#00E676", "#FF6E40", "#40C4FF",
    )

    /** FNV-1a over the lowercased name, as the daemon does. */
    fun machineColorHex(name: String): String {
        var h = 0xcbf29ce484222325UL.toLong() // FNV offset basis
        for (b in name.lowercase().toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toLong() and 0xff)
            h *= 0x100000001b3L
        }
        // unsigned modulo: the hash is a u64 on the daemon side
        val idx = java.lang.Long.remainderUnsigned(h, MACHINE_PALETTE.size.toLong()).toInt()
        return MACHINE_PALETTE[idx]
    }

    /** `#RRGGBB` to opaque ARGB, or null when malformed (callers then use a neutral colour). */
    fun parseHexArgb(hex: String?): Int? {
        val s = hex?.trim() ?: return null
        if (s.length != 7 || s[0] != '#') return null
        val rgb = s.substring(1).toIntOrNull(16) ?: return null
        return (0xFF shl 24) or rgb
    }

    /** True when dark text is more readable than white on this ARGB background (WCAG luminance). */
    fun prefersDarkText(argb: Int): Boolean {
        fun channel(c: Int): Double {
            val v = c / 255.0
            return if (v <= 0.03928) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
        }
        val r = channel((argb shr 16) and 0xff)
        val g = channel((argb shr 8) and 0xff)
        val b = channel(argb and 0xff)
        val luminance = 0.2126 * r + 0.7152 * g + 0.0722 * b
        // contrast against white (1.05 / (L + 0.05)) vs against black ((L + 0.05) / 0.05)
        return (luminance + 0.05) / 0.05 > 1.05 / (luminance + 0.05)
    }
}

/** What to show on the machine chip: the daemon's own answer, else the endpoint we are on. */
data class MachineChip(val label: String, val colorHex: String)

fun machineChipFor(machine: MachineBadge?, endpointName: String?): MachineChip? {
    val label = machine?.name?.takeIf { it.isNotBlank() } ?: endpointName?.takeIf { it.isNotBlank() }
        ?: return null
    val color = machine?.color?.takeIf { BadgeColors.parseHexArgb(it) != null }
        ?: BadgeColors.machineColorHex(label)
    return MachineChip(label, color)
}

/** One line per non-active endpoint: is it reachable, and is something waiting there? */
data class RemoteSummary(
    val endpointName: String,
    val url: String,
    val reachable: Boolean,
    val hasActive: Boolean = false,
    val queueLength: Int = 0,
    val machine: MachineBadge? = null,
) {
    /** Dialogs a human could answer there right now. */
    val waiting: Int get() = (if (hasActive) 1 else 0) + queueLength
}

object StatusParsing {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Serializable
    private data class StatusData(
        @SerialName("has_active") val hasActive: Boolean = false,
        @SerialName("queue_length") val queueLength: Int = 0,
        val machine: MachineBadge? = null,
    )

    @Serializable
    private data class StatusEnvelope(val success: Boolean = false, val data: StatusData? = null)

    /** Parses a daemon `/api/status` body. Null means "not a status response", not "no dialogs". */
    fun parse(body: String, endpointName: String, url: String): RemoteSummary? = try {
        val env = json.decodeFromString<StatusEnvelope>(body)
        val d = env.data
        if (!env.success || d == null) null
        else RemoteSummary(endpointName, url, true, d.hasActive, d.queueLength, d.machine)
    } catch (e: Exception) {
        null
    }
}

/**
 * Fleet endpoints the app should know about natively.
 *
 * Saved endpoint lists persist, so adding to a defaults list never reaches an installed app.
 * This is a one-time, versioned top-up: it adds what is missing by host:port, and never
 * re-adds something the user removed after the seed version was recorded.
 */
object EndpointSeeds {
    const val CURRENT_VERSION = 1

    val FLEET = listOf(
        ServerEndpoint(name = "framework", url = "100.125.140.107:8081", type = EndpointType.TAILSCALE),
        ServerEndpoint(name = "neon", url = "100.125.242.92:8080", type = EndpointType.TAILSCALE),
    )

    private fun key(url: String): String =
        url.trim().lowercase()
            .removePrefix("https://").removePrefix("http://")
            .removePrefix("wss://").removePrefix("ws://")
            .trimEnd('/')

    /** Returns the list to use and the seed version to record. */
    fun topUp(saved: List<ServerEndpoint>, recordedVersion: Int): Pair<List<ServerEndpoint>, Int> {
        if (recordedVersion >= CURRENT_VERSION) return saved to recordedVersion
        val have = saved.map { key(it.url) }.toSet()
        val missing = FLEET.filter { key(it.url) !in have }
        return (saved + missing) to CURRENT_VERSION
    }
}
