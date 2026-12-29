package dev.continuumlogic.continuumstudio.ui.localagent

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.continuumlogic.continuumstudio.data.ChatConversation
import dev.continuumlogic.continuumstudio.data.ChatStore
import dev.continuumlogic.continuumstudio.data.ChatTurn
import dev.continuumlogic.continuumstudio.data.FleetCatalog
import dev.continuumlogic.continuumstudio.data.SavedDoc
import dev.continuumlogic.continuumstudio.network.LocalAgentApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/** Everything the local-agent screen renders. */
data class LocalAgentUiState(
    val loading: Boolean = false,
    val sending: Boolean = false,
    val catalog: FleetCatalog? = null,
    val selectedDeviceId: String? = null,
    val selectedModelId: String? = null,
    val slider: Int = 50,
    val prompt: String = "",
    val error: String? = null,
    val toast: String? = null,
    val baseUrl: String = LocalAgentApiClient.DEFAULT_GATEWAY_URL,
    /** The open conversation. Null until the first prompt of a new chat. */
    val conversation: ChatConversation? = null,
    /** Saved conversations, newest first. */
    val conversations: List<ChatConversation> = emptyList(),
    /** Saved documents. */
    val docs: List<SavedDoc> = emptyList(),
    /** Text arriving for the in-flight assistant turn. */
    val streaming: String = ""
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

    /** Turns to draw, with the in-flight reply appended while it streams. */
    fun visibleTurns(): List<ChatTurn> {
        val saved = conversation?.turns.orEmpty()
        if (streaming.isEmpty() && !sending) return saved
        return saved + ChatTurn(role = "assistant", text = streaming)
    }
}

class LocalAgentViewModel(
    private var client: LocalAgentApiClient = LocalAgentApiClient(),
    private var store: ChatStore? = null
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

    // ---- persistence ----

    /** Load saved conversations and documents. Safe to call more than once. */
    fun attachStore(chatStore: ChatStore) {
        if (store != null) return
        store = chatStore
    }

    fun loadHistory() {
        val s = store ?: return
        viewModelScope.launch {
            val chats = withContext(Dispatchers.IO) { s.list() }
            val docs = withContext(Dispatchers.IO) { s.listDocs() }
            _state.update { it.copy(conversations = chats, docs = docs) }
        }
    }

    fun openConversation(id: String) {
        val s = store ?: return
        viewModelScope.launch {
            val chat = withContext(Dispatchers.IO) { s.load(id) } ?: return@launch
            _state.update {
                it.copy(
                    conversation = chat,
                    streaming = "",
                    prompt = ""
                )
            }
        }
    }

    /** Start a fresh conversation without deleting the open one. */
    fun newConversation() = _state.update {
        it.copy(conversation = null, streaming = "", prompt = "", error = null)
    }

    fun deleteConversation(id: String) {
        val s = store ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { s.delete(id) }
            _state.update { st ->
                st.copy(
                    conversations = st.conversations.filterNot { it.id == id },
                    conversation = if (st.conversation?.id == id) null else st.conversation
                )
            }
        }
    }

    /**
     * Keep the open conversation's text as a document.
     *
     * The whole transcript is written, not just the last answer: a doc the user asked to keep is
     * usually kept for the reasoning around the answer as much as the answer itself.
     */
    fun saveCurrentAsDoc() {
        val s = store ?: return
        val chat = _state.value.conversation ?: return
        val body = chat.turns.joinToString("\n\n") { turn ->
            val who = if (turn.isUser) "You" else (turn.model ?: "Assistant")
            "$who:\n${turn.text}"
        }
        val doc = SavedDoc(
            id = UUID.randomUUID().toString(),
            name = s.titleFor(chat),
            content = body,
            fromConversation = chat.id
        )
        viewModelScope.launch {
            withContext(Dispatchers.IO) { s.saveDoc(doc) }
            val docs = withContext(Dispatchers.IO) { s.listDocs() }
            _state.update { it.copy(docs = docs, toast = "Saved \"${doc.name}\"") }
        }
    }

    fun saveTurnAsDoc(turn: ChatTurn) {
        val s = store ?: return
        if (turn.text.isBlank()) return
        val doc = SavedDoc(
            id = UUID.randomUUID().toString(),
            name = turn.text.lineSequence().firstOrNull()?.take(60) ?: "Note",
            content = turn.text,
            fromConversation = _state.value.conversation?.id
        )
        viewModelScope.launch {
            withContext(Dispatchers.IO) { s.saveDoc(doc) }
            val docs = withContext(Dispatchers.IO) { s.listDocs() }
            _state.update { it.copy(docs = docs, toast = "Saved \"${doc.name}\"") }
        }
    }

    fun deleteDoc(id: String) {
        val s = store ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { s.deleteDoc(id) }
            val docs = withContext(Dispatchers.IO) { s.listDocs() }
            _state.update { it.copy(docs = docs) }
        }
    }

    // ---- sending ----

    fun send() {
        val s = _state.value
        val text = s.prompt.trim()
        if (text.isEmpty() || s.sending) return

        // The conversation is created on the first prompt rather than on screen entry, so an
        // abandoned screen does not leave an empty chat in the history.
        val existing = s.conversation
        val chat = existing ?: ChatConversation(
            id = UUID.randomUUID().toString(),
            title = text.replace(Regex("\\s+"), " ").take(60),
            gateway = s.baseUrl,
            modelId = s.selectedModelId
        )

        val userTurn = ChatTurn(role = "user", text = text, slider = s.slider)
        val withPrompt = chat.copy(turns = chat.turns + userTurn)

        _state.update {
            it.copy(
                sending = true,
                streaming = "",
                error = null,
                prompt = "",
                conversation = withPrompt
            )
        }

        viewModelScope.launch {
            // Prior turns go back to the model so a follow-up question has its context. Capped:
            // a long chat would otherwise overflow a 32K window and silently truncate the newest
            // turn, which looks like the model ignoring the question.
            val history = withPrompt.turns.dropLast(1).takeLast(MAX_CONTEXT_TURNS)
                .map { it.role to it.text }

            val result = client.chat(
                messages = history + ("user" to text),
                deviceId = s.selectedDeviceId,
                modelId = s.selectedModelId,
                slider = s.slider,
                onToken = { token ->
                    // Append as it streams so a two-minute answer is legible while it arrives
                    // rather than appearing all at once at the end.
                    _state.update { it.copy(streaming = it.streaming + token) }
                }
            )

            result
                .onSuccess { full ->
                    val answer = _state.value.streaming.ifEmpty { full }
                    val done = _state.value.conversation ?: withPrompt
                    val withAnswer = done.copy(
                        turns = done.turns + ChatTurn(
                            role = "assistant",
                            text = answer,
                            model = _state.value.selectedModelId ?: "local",
                            slider = s.slider
                        )
                    )
                    _state.update {
                        it.copy(sending = false, streaming = "", conversation = withAnswer)
                    }
                    persist(withAnswer)
                }
                .onFailure { e ->
                    _state.update {
                        it.copy(
                            sending = false,
                            streaming = "",
                            error = e.message ?: "request failed",
                            toast = "Send failed: ${e.message}"
                        )
                    }
                    // The prompt is still worth keeping even when the send failed: retyping it is
                    // the worst part of a failed request.
                    persist(withPrompt)
                }
        }
    }

    private fun persist(chat: ChatConversation) {
        val s = store ?: return
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) { s.save(chat) }
            val list = withContext(Dispatchers.IO) { s.list() }
            _state.update { it.copy(conversation = saved, conversations = list) }
        }
    }

    companion object {
        /**
         * How many prior turns are replayed as context.
         *
         * Eight turns is a few thousand tokens on a typical answer and leaves room in a 32K
         * window for a long reply. Raising it risks truncation, which fails quietly.
         */
        const val MAX_CONTEXT_TURNS = 8
    }
}
