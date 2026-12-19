package com.example.continuumstudio.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.roundToLong

/**
 * Usage tab model: how much of each AI subscription is spent.
 *
 * The numbers come from the usage dashboard service (`corix/tools/usage-dash`, port 8777), whose
 * `GET /api/snapshot` is already the merged, verified picture of Cursor, z.ai, Gemini and the
 * live context window. This file recomputes nothing: it turns that one JSON document into a flat
 * list of meters. It mirrors `ui-iced/src/usage.rs` on the desktop so both clients agree.
 *
 * Parsing is deliberately tolerant: every field is optional, because the dashboard omits a
 * provider's block when its collector has nothing, and a missing block must read as "no data",
 * never as a crash or as zero usage.
 *
 * Pure Kotlin (kotlinx.serialization only, no android.* and no org.json) so it is unit-testable
 * on the JVM against a payload captured from the live service.
 */
data class UsageMeter(
    val group: String,
    val label: String,
    /** 0..100, clamped. Meters without a verified cap are not created at all. */
    val percent: Double,
    /** "158 / 1,000 requests". */
    val detail: String,
    /** When it resets, in the dashboard's own words, if it says. */
    val resets: String?,
    /** The collector has not refreshed this block recently; the number may be old. */
    val stale: Boolean,
)

data class UsageView(
    val meters: List<UsageMeter> = emptyList(),
    /** The agent session currently filling its context window, if one is known: name to percent. */
    val context: Pair<String, Double>? = null,
    val serverTime: String? = null,
)

object UsageParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** `22280.0` -> `"22,280"`. */
    fun thousands(n: Double): String {
        val v = n.roundToLong()
        val digits = kotlin.math.abs(v).toString()
        val sb = StringBuilder()
        digits.forEachIndexed { i, c ->
            if (i > 0 && (digits.length - i) % 3 == 0) sb.append(',')
            sb.append(c)
        }
        return (if (v < 0) "-" else "") + sb
    }

    private fun pct(used: Double, cap: Double): Double =
        if (cap <= 0.0) 0.0 else (used / cap * 100.0).coerceIn(0.0, 100.0)

    private fun JsonObject.num(key: String): Double? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

    private fun JsonElement?.obj(): JsonObject? = this as? JsonObject

    /** Turn the dashboard's snapshot document into meters. */
    fun parse(body: String): Result<UsageView> {
        val root = try {
            json.parseToJsonElement(body)
        } catch (e: Exception) {
            return Result.failure(IllegalArgumentException("not JSON: ${e.message}"))
        }
        if (root !is JsonObject) return Result.failure(IllegalArgumentException("unexpected reply (not an object)"))

        val meters = mutableListOf<UsageMeter>()

        // Cursor: used / limit, with a cycle reset date.
        root["cursor"].obj()?.let { c ->
            val used = c.num("used")
            val limit = c.num("limit")
            if (used != null && limit != null) {
                val statusStale = root["cursor_status"].obj()?.str("state")?.let { it != "ok" } ?: false
                meters += UsageMeter(
                    group = "Cursor",
                    label = "Requests this cycle",
                    percent = pct(used, limit),
                    detail = "${thousands(used)} / ${thousands(limit)} requests",
                    resets = c.str("resets_at")?.take(10),
                    stale = statusStale,
                )
            }
        }

        // Cursor never silently disappears: a failed read is a stale row saying so, because a
        // missing meter reads as "no Cursor data exists" rather than "the reader is down".
        if (root["cursor"].obj()?.let { it.num("used") != null && it.num("limit") != null } != true) {
            root["cursor_status"].obj()?.str("state")?.takeIf { it != "ok" }?.let { st ->
                meters += UsageMeter(
                    group = "Cursor",
                    label = "Requests this cycle",
                    percent = 0.0,
                    detail = "No reading (dashboard reader: $st)",
                    resets = null,
                    stale = true,
                )
            }
        }

        // Cursor pace, from the tracker's own maths in the provider list. The headline meter says
        // how much is spent; this one says whether the rate will finish the cycle.
        (root["providers"].obj()?.get("list") as? kotlinx.serialization.json.JsonArray)
            ?.firstNotNullOfOrNull { pe -> pe.obj()?.takeIf { it.str("provider") == "cursor" } }
            ?.get("pace").obj()?.let { pace ->
                val limit = pace.num("limit")
                val projected = pace.num("projected_total")
                val perDay = pace.num("daily_budget_left")
                if (limit != null && limit > 0.0 && projected != null) {
                    val over = projected > limit
                    val tail = if (perDay != null) " Budget left: ${thousands(perDay)} requests per day." else ""
                    meters += UsageMeter(
                        group = "Cursor",
                        label = "Pace",
                        percent = pct(projected, limit),
                        detail = (if (over) "On pace for ${thousands(projected)} of ${thousands(limit)}, over by ${thousands(projected - limit)}."
                        else "On pace for ${thousands(projected)} of ${thousands(limit)}.") + tail,
                        resets = null,
                        stale = false,
                    )
                }
            }

        // z.ai: the live block is fresher than the provider list's windows, so prefer it.
        root["zai"].obj()?.let { z ->
            val ok = z.bool("ok") ?: true
            for ((key, label) in listOf("five_hour" to "5 hour window", "weekly" to "Weekly")) {
                val w = z[key].obj() ?: continue
                val used = w.num("used") ?: continue
                val cap = w.num("cap") ?: continue
                meters += UsageMeter(
                    group = "z.ai (GLM)",
                    label = label,
                    percent = pct(used, cap),
                    detail = "${thousands(used)} / ${thousands(cap)} credits",
                    resets = w.str("resets"),
                    stale = !ok,
                )
            }
        }

        // Everything else in the provider list that has measured windows (Gemini today). Cursor
        // and z.ai are skipped here: they are drawn above from their fresher blocks.
        val list = (root["providers"].obj()?.get("list") as? kotlinx.serialization.json.JsonArray)
        list?.forEach { pe ->
            val p = pe.obj() ?: return@forEach
            val name = p.str("provider") ?: ""
            if (name == "cursor" || name == "zai") return@forEach
            val providerStale = p.bool("stale") ?: false
            val windows = p["windows"] as? kotlinx.serialization.json.JsonArray ?: return@forEach
            for (we in windows) {
                val w = we.obj() ?: continue
                if (w.bool("measured") != true) continue
                val used = w.num("used") ?: continue
                val cap = w.num("cap") ?: continue
                // The tracker judges each window by its own reading time; a provider can look
                // fresh overall while one window is days old.
                val stale = providerStale || (w.bool("stale") ?: false)
                val unit = w.str("unit") ?: ""
                val detail = if (unit == "percent") "${thousands(used)}%"
                else "${thousands(used)} / ${thousands(cap)} $unit".trim()
                meters += UsageMeter(
                    group = name.replaceFirstChar { it.uppercase() },
                    label = w.str("label") ?: "window",
                    percent = pct(used, cap),
                    detail = detail,
                    resets = w.str("resets_at"),
                    stale = stale,
                )
            }
        }

        // The machine the dashboard runs on.
        root["host"].obj()?.let { h ->
            val used = h["mem"].obj()?.num("used_pct")
            val name = h.str("hostname")
            if (used != null && name != null) {
                meters += UsageMeter(
                    group = "Fleet: $name",
                    label = "Memory",
                    percent = used.coerceIn(0.0, 100.0),
                    detail = "${used.roundToLong()}% of RAM in use",
                    resets = null,
                    stale = false,
                )
            }
        }

        val context = root["context"].obj()?.let { c ->
            val n = c.str("name")
            val p = c.num("percent")
            if (n != null && p != null) n to p.coerceIn(0.0, 100.0) else null
        }

        return Result.success(UsageView(meters, context, (root["server_time"] as? JsonPrimitive)?.takeIf { it.isString }?.content))
    }

    /**
     * The dashboard listens on :8777 of the same host as the dialog daemon (:8080). Derive it from
     * the active dialog endpoint so there is one place to configure the host.
     */
    fun usageBaseUrl(dialogBaseUrl: String, port: Int = 8777): String {
        val m = Regex("^(https?://)([^/:]+)(?::\\d+)?").find(dialogBaseUrl.trim())
            ?: return "http://127.0.0.1:$port"
        return "${m.groupValues[1]}${m.groupValues[2]}:$port"
    }
}
