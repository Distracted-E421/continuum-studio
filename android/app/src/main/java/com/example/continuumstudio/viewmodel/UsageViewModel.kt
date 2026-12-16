package com.example.continuumstudio.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.continuumstudio.data.UsageParser
import com.example.continuumstudio.data.UsageView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class UsageUiState(
    /** Last good snapshot. Kept on failure so a blip does not blank the screen. */
    val view: UsageView? = null,
    val error: String? = null,
    val loading: Boolean = false,
    /** Epoch millis of the last good read, for "updated 2m ago". */
    val lastGoodAt: Long? = null,
)

/**
 * Reads the usage dashboard (`corix/tools/usage-dash`, :8777) and exposes it as meters.
 *
 * Polls only while the Usage screen is visible ([startPolling] / [stopPolling]), because the
 * numbers move slowly and the phone should not keep a connection open for them in the
 * background. The host is derived from the active dialog endpoint ([setDialogBaseUrl]).
 */
class UsageViewModel : ViewModel() {
    companion object {
        private const val POLL_INTERVAL_MS = 30_000L
    }

    // Separate client: short timeouts, and never the WebSocket client with its infinite read timeout.
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private var baseUrl: String = UsageParser.usageBaseUrl("http://127.0.0.1:8080")
    private var pollingJob: Job? = null

    private val _state = MutableStateFlow(UsageUiState())
    val state: StateFlow<UsageUiState> = _state.asStateFlow()

    fun setDialogBaseUrl(dialogBaseUrl: String) {
        baseUrl = UsageParser.usageBaseUrl(dialogBaseUrl)
    }

    fun startPolling() {
        if (pollingJob?.isActive == true) return
        pollingJob = viewModelScope.launch {
            while (true) {
                refreshOnce()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    fun refresh() {
        viewModelScope.launch { refreshOnce() }
    }

    private suspend fun refreshOnce() {
        _state.update { it.copy(loading = true) }
        val result = withContext(Dispatchers.IO) {
            try {
                client.newCall(Request.Builder().url("$baseUrl/api/snapshot").get().build()).execute().use { r ->
                    if (!r.isSuccessful) Result.failure(IllegalStateException("dashboard answered HTTP ${r.code}"))
                    else UsageParser.parse(r.body?.string().orEmpty())
                }
            } catch (e: Exception) {
                Result.failure(IllegalStateException("cannot reach the usage dashboard at $baseUrl (${e.javaClass.simpleName})"))
            }
        }
        _state.update { cur ->
            result.fold(
                onSuccess = { cur.copy(view = it, error = null, loading = false, lastGoodAt = System.currentTimeMillis()) },
                // Keep the last good view; mark the failure.
                onFailure = { cur.copy(error = it.message, loading = false) },
            )
        }
    }

    override fun onCleared() {
        stopPolling()
        super.onCleared()
    }
}
