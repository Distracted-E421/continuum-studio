package com.example.continuumstudio.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.continuumstudio.data.AgentChat
import com.example.continuumstudio.data.AgentEvent
import com.example.continuumstudio.data.ChatMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

data class AgentUiState(
    val messages: List<ChatMessage> = emptyList(),
    val slider: Int = 50,
    val tools: Boolean = true,
    val busy: Boolean = false,
    val gatewayUrl: String = AgentChat.DEFAULT_URL,
    val token: String = "",
)

/**
 * Chat with the local model through the gateway on the framework laptop.
 *
 * Its own OkHttp client: the stream stays quiet for a long time while a deep answer "thinks",
 * and the gateway sends keep-alive comments, so the read timeout is generous but finite; it
 * must not share the dialog WebSocket client (infinite timeout) or the short-timeout usage one.
 *
 * Settings live in the `local_agent` SharedPreferences, which the backup rules exclude: the
 * token is a credential.
 */
class AgentChatViewModel : ViewModel() {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    private var appContext: Context? = null
    private var job: Job? = null
    private val _state = MutableStateFlow(AgentUiState())
    val state: StateFlow<AgentUiState> = _state.asStateFlow()

    fun bind(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val p = appContext!!.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _state.update {
            it.copy(
                gatewayUrl = p.getString(KEY_URL, null) ?: AgentChat.DEFAULT_URL,
                token = p.getString(KEY_TOKEN, "").orEmpty(),
                slider = p.getInt(KEY_SLIDER, 50).coerceIn(0, 100),
            )
        }
    }

    fun setSlider(v: Int) {
        _state.update { it.copy(slider = v.coerceIn(0, 100)) }
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putInt(KEY_SLIDER, v.coerceIn(0, 100))?.apply()
    }

    fun setTools(on: Boolean) = _state.update { it.copy(tools = on) }

    /** Returns an error message, or null when saved. */
    fun saveGateway(url: String, token: String): String? {
        val norm = AgentChat.normalizeUrl(url) ?: return "That is not a usable address."
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
            ?.putString(KEY_URL, norm)?.putString(KEY_TOKEN, token.trim())?.apply()
        _state.update { it.copy(gatewayUrl = norm, token = token.trim()) }
        return null
    }

    fun clear() {
        stop()
        _state.update { it.copy(messages = emptyList()) }
    }

    fun stop() {
        job?.cancel()
        job = null
        _state.update { it.copy(busy = false) }
    }

    fun send(text: String) {
        val t = text.trim()
        if (t.isEmpty() || _state.value.busy) return
        _state.update {
            it.copy(messages = it.messages + ChatMessage("user", t) + ChatMessage("assistant", ""), busy = true)
        }
        val snap = _state.value
        job = viewModelScope.launch {
            val body = AgentChat.requestBody(snap.messages, snap.slider, snap.tools)
            try {
                withContext(Dispatchers.IO) { stream(snap.gatewayUrl, snap.token, body) }
            } catch (e: Exception) {
                if (isActive) emit(AgentEvent.Error("cannot reach the local agent (${e.javaClass.simpleName})"))
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun emit(ev: AgentEvent) = _state.update { it.copy(messages = AgentChat.reduce(it.messages, ev)) }

    private suspend fun stream(url: String, token: String, body: String) {
        val req = Request.Builder()
            .url("$url/v1/agent/chat")
            .post(body.toRequestBody("application/json".toMediaType()))
            .apply { if (token.isNotEmpty()) header("Authorization", "Bearer $token") }
            .build()
        val call = client.newCall(req)
        // Cancelling the coroutine (Stop, leaving the screen) must abort the socket read too.
        coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
        call.execute().use { r ->
            if (!r.isSuccessful) {
                emit(AgentEvent.Error(if (r.code == 401) "the gateway rejected the token" else "gateway answered HTTP ${r.code}"))
                return
            }
            val src = r.body?.source() ?: return
            while (coroutineContext.isActive) {
                val line = src.readUtf8Line() ?: break
                AgentChat.parseLine(line)?.let { emit(it) }
            }
        }
    }

    override fun onCleared() {
        job?.cancel()
        super.onCleared()
    }

    private companion object {
        const val PREFS = "local_agent"
        const val KEY_URL = "gateway_url"
        const val KEY_TOKEN = "gateway_token"
        const val KEY_SLIDER = "slider"
    }
}
