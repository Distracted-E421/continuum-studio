package dev.continuumlogic.continuumstudio.network

import dev.continuumlogic.continuumstudio.data.FleetCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Client for the Continuum local-agent gateway (`crates/local-agent`).
 *
 * Two endpoints matter: `/v1/agent/catalog` says what can be run and where, and
 * `/v1/agent/chat` streams a reply as Server-Sent Events.
 *
 * The gateway is backwards compatible with clients that send no device or model, so both are
 * optional here. Naming a device the gateway does not know is a 400 rather than a silent
 * fallback: a question answered by the wrong machine is worse than an error.
 */
class LocalAgentApiClient(
    private var baseUrl: String = DEFAULT_GATEWAY_URL,
    private var token: String? = null
) {
    companion object {
        /**
         * framework's tailnet address. It is the gateway that can reach both model hosts, so it
         * is the right default even when the user is closer to Obsidian.
         */
        const val DEFAULT_GATEWAY_URL = "http://100.125.140.107:8090"

        private const val CATALOG_PATH = "/v1/agent/catalog"
        private const val CHAT_PATH = "/v1/agent/chat"
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        // A cold model load is about two minutes on framework's iGPU, and the gateway holds the
        // request open while llama-server warms up. A short read timeout turns a working request
        // into a spurious failure, so this is generous on purpose.
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json".toMediaType()

    fun updateConfig(newBaseUrl: String? = null, newToken: String? = null): LocalAgentApiClient =
        LocalAgentApiClient(
            baseUrl = (newBaseUrl ?: baseUrl).trimEnd('/'),
            token = newToken ?: token
        )

    private fun request(url: String): Request.Builder {
        val b = Request.Builder().url(url)
        token?.takeIf { it.isNotBlank() }?.let { b.header("Authorization", "Bearer $it") }
        return b
    }

    /** Fetch what can be run and where. */
    suspend fun catalog(): Result<FleetCatalog> = withContext(Dispatchers.IO) {
        try {
            val resp = client.newCall(request("$baseUrl$CATALOG_PATH").get().build()).execute()
            resp.use {
                val body = it.body?.string().orEmpty()
                if (!it.isSuccessful) {
                    return@withContext Result.failure(
                        IOException("catalog failed: HTTP ${it.code} ${body.take(200)}")
                    )
                }
                Result.success(json.decodeFromString<FleetCatalog>(body))
            }
        } catch (e: Exception) {
            Result.failure(IOException("catalog unreachable at $baseUrl: ${e.message}", e))
        }
    }

    /**
     * Send a chat turn and return the assistant's text.
     *
     * SSE is read line by line rather than through a streaming library: the gateway emits
     * `data: {...}` frames, and the only fields this needs are `type` and `text`. Keeping it
     * manual avoids a dependency and makes the failure modes visible.
     *
     * @param deviceId which host to run on; null means the gateway's default.
     * @param modelId which catalogue model; null means whatever that host has loaded.
     * @param slider 0-100 speed/depth, matching the gateway's profile bands.
     */
    suspend fun chat(
        messages: List<Pair<String, String>>,
        deviceId: String? = null,
        modelId: String? = null,
        slider: Int = 50,
        useTools: Boolean = false,
        onToken: (String) -> Unit = {}
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val payload = buildJsonObject {
                putJsonArray("messages") {
                    messages.forEach { (role, content) ->
                        addJsonObject {
                            put("role", role)
                            put("content", content)
                        }
                    }
                }
                put("slider", slider)
                put("tools", useTools)
                deviceId?.takeIf { it.isNotBlank() }?.let { put("device", it) }
                modelId?.takeIf { it.isNotBlank() }?.let { put("model", it) }
            }
            val req = request("$baseUrl$CHAT_PATH")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty()
                    return@withContext Result.failure(
                        IOException("chat failed: HTTP ${resp.code} ${err.take(200)}")
                    )
                }
                val source = resp.body?.source()
                    ?: return@withContext Result.failure(IOException("empty response body"))

                val sb = StringBuilder()
                var lastError: String? = null
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data.isEmpty()) continue
                    val obj = runCatching {
                        json.decodeFromString<JsonObject>(data)
                    }.getOrNull() ?: continue

                    when (obj["type"]?.toString()?.trim('"')) {
                        "token" -> {
                            val t = obj["text"]?.toString()?.trim('"')?.let { unescape(it) }
                            if (!t.isNullOrEmpty()) {
                                sb.append(t)
                                onToken(t)
                            }
                        }
                        "error" -> lastError = obj["message"]?.toString()?.trim('"')
                        "done" -> return@withContext if (sb.isEmpty() && lastError != null) {
                            Result.failure(IOException(lastError))
                        } else {
                            Result.success(sb.toString())
                        }
                    }
                }
                // Stream ended without a `done` frame: report what arrived, plus why if known.
                if (sb.isEmpty() && lastError != null) {
                    Result.failure(IOException(lastError))
                } else {
                    Result.success(sb.toString())
                }
            }
        } catch (e: Exception) {
            Result.failure(IOException("chat unreachable at $baseUrl: ${e.message}", e))
        }
    }

    /**
     * Undo JSON string escaping in a token.
     *
     * The gateway sends tokens as JSON string values, so a newline arrives as a literal `\n` and
     * a quote as `\"`. Without this the reply renders as one line of escape codes.
     */
    private fun unescape(s: String): String = buildString {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n' -> { append('\n'); i += 2 }
                    't' -> { append('\t'); i += 2 }
                    'r' -> { append('\r'); i += 2 }
                    '"' -> { append('"'); i += 2 }
                    '\\' -> { append('\\'); i += 2 }
                    'u' -> {
                        if (i + 5 < s.length) {
                            val hex = s.substring(i + 2, i + 6)
                            val cp = hex.toIntOrNull(16)
                            if (cp != null) { append(cp.toChar()); i += 6 } else { append(n); i += 2 }
                        } else { append(n); i += 2 }
                    }
                    else -> { append(n); i += 2 }
                }
            } else {
                append(c); i++
            }
        }
    }
}
