package dev.continuumlogic.continuumstudio.ui.localagent

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.continuumlogic.continuumstudio.data.FleetCatalog
import dev.continuumlogic.continuumstudio.network.LocalAgentApiClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Everything the local-agent screen renders. */
data class LocalAgentUiState(
    val loading: Boolean = false,
    val sending: Boolean = false,
    val catalog: FleetCatalog? = null,
    val selectedDeviceId: String? = null,
    val selectedModelId: String? = null,
    val slider: Int = 50,
    val prompt: String = "",
    val reply: String = "",
    val error: String? = null,
    val toast: String? = null,
    val baseUrl: String = LocalAgentApiClient.DEFAULT_GATEWAY_URL
) {
    /**
     * The profile band the slider selects, mirroring the gateway's own boundaries.
     *
     * Kept in step with `profile.rs`: thinking only engages at 90+, because a slider resting in
     * the middle must not silently buy half a minute of invisible work before the first token.
     */
    fun profileLabel(): String = when (slider.coerceIn(0, 100)) {
        in 0..24 -> "Fast - short lookups, no thinking"
        in 25..59 -> "Balanced - the default"
        in 60..89 -> "Thorough - several files, no thinking"
        else -> "Reason - thinks first, expect 30-60 s of silence"
    }
}

class LocalAgentViewModel(
    private var client: LocalAgentApiClient = LocalAgentApiClient()
) : ViewModel() {

    private val _state = MutableStateFlow(LocalAgentUiState())
    val state: StateFlow<LocalAgentUiState> = _state.asStateFlow()

    /**
     * Point at a different gateway and reload.
     *
     * Selections are cleared rather than carried across: device and model ids are only
     * meaningful within one gateway's catalogue, and a stale id makes the next send fail.
     */
    fun setGateway(url: String) {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return
        if (trimmed == _state.value.baseUrl) {
            // Same address: still refresh if nothing has loaded yet. Otherwise the screen sits
            // empty forever when the default already matches (which it does out of the box),
            // because the only caller that sets it is a LaunchedEffect that runs once.
            if (_state.value.catalog == null && !_state.value.loading) refreshCatalog()
            return
        }
        client = client.updateConfig(newBaseUrl = trimmed)
        _state.update {
            it.copy(
                baseUrl = trimmed,
                catalog = null,
                selectedDeviceId = null,
                selectedModelId = null,
                error = null
            )
        }
        refreshCatalog()
    }

    /** Fetch the catalogue and keep the current selection if it still exists. */
    fun refreshCatalog() {
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            client.catalog()
                .onSuccess { catalog ->
                    _state.update { s ->
                        // A selection survives a refresh only if the device is still listed.
                        // Silently keeping a stale id would make the next send fail with a 400.
                        val deviceStillThere = catalog.devices.any { it.id == s.selectedDeviceId }
                        val modelStillThere = catalog.models.any { it.id == s.selectedModelId }
                        s.copy(
                            loading = false,
                            catalog = catalog,
                            error = null,
                            selectedDeviceId = if (deviceStillThere) {
                                s.selectedDeviceId
                            } else {
                                catalog.defaultDevice ?: catalog.devices.firstOrNull()?.id
                            },
                            selectedModelId = if (modelStillThere) s.selectedModelId else null
                        )
                    }
                }
                .onFailure { e ->
                    _state.update {
                        it.copy(loading = false, error = e.message ?: "unknown error")
                    }
                }
        }
    }

    fun selectDevice(id: String) = _state.update {
        // Switching host clears the model: the new host may not have the same weights, and a
        // stale model id is the kind of mismatch that looks like a broken server.
        it.copy(selectedDeviceId = id, selectedModelId = null)
    }

    fun selectModel(id: String) = _state.update {
        // Tapping the selected model again deselects it, meaning "whatever is loaded".
        it.copy(selectedModelId = if (it.selectedModelId == id) null else id)
    }

    fun setSlider(v: Int) = _state.update { it.copy(slider = v.coerceIn(0, 100)) }

    fun setPrompt(p: String) = _state.update { it.copy(prompt = p) }

    fun dismissToast() = _state.update { it.copy(toast = null) }

    fun send() {
        val s = _state.value
        val text = s.prompt.trim()
        if (text.isEmpty() || s.sending) return

        _state.update { it.copy(sending = true, reply = "", error = null) }
        viewModelScope.launch {
            val result = client.chat(
                messages = listOf("user" to text),
                deviceId = s.selectedDeviceId,
                modelId = s.selectedModelId,
                slider = s.slider,
                onToken = { token ->
                    // Append as it streams so a two-minute answer is legible while it arrives
                    // rather than appearing all at once at the end.
                    _state.update { it.copy(reply = it.reply + token) }
                }
            )
            result
                .onSuccess { full ->
                    _state.update { st ->
                        // If no tokens streamed (some servers answer in one frame), use the
                        // assembled text so the box is never silently empty.
                        st.copy(
                            sending = false,
                            reply = if (st.reply.isEmpty()) full else st.reply,
                            prompt = ""
                        )
                    }
                }
                .onFailure { e ->
                    _state.update {
                        it.copy(
                            sending = false,
                            error = e.message ?: "request failed",
                            toast = "Send failed: ${e.message}"
                        )
                    }
                }
        }
    }
}
