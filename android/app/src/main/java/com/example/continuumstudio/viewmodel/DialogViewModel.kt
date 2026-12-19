package com.example.continuumstudio.viewmodel

import android.app.Application
import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.continuumstudio.data.*
import com.example.continuumstudio.data.DialogDetails
import com.example.continuumstudio.network.DialogEvent
import com.example.continuumstudio.network.DialogWebSocketClient
import com.example.continuumstudio.network.CoordinatorWebSocketClient
import com.example.continuumstudio.network.CoordinatorEvent
import com.example.continuumstudio.network.CoordinatorDialog
import com.example.continuumstudio.network.NetworkMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.util.Locale
import java.util.UUID
import android.net.Uri
import android.provider.OpenableColumns
import com.example.continuumstudio.service.DialogTTSHelper
import com.example.continuumstudio.network.composeComment
import com.example.continuumstudio.speech.SpeechTrace

// DataStore extension
val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

// TTS state
data class TtsState(
    val isReady: Boolean = false,
    val isSpeaking: Boolean = false,
)

class DialogViewModel(application: Application) : AndroidViewModel(application) {
    
    private val dataStore = application.dataStore
    private val wsClient = DialogWebSocketClient(viewModelScope)
    private val coordinatorClient = CoordinatorWebSocketClient(viewModelScope)
    private val networkMonitor = NetworkMonitor(application)
    
    // TTS engine
    //
    // This ViewModel used to own its own bare TextToSpeech, which meant dialog
    // audio could take a completely different path (no EasyVoice, no media
    // session, no car routing) depending on which surface triggered it.
    // DialogTTSHelper is now the single pipeline: EasyVoice -> media session ->
    // Android TTS fallback.
    private val ttsHelper = DialogTTSHelper(application)
    private var ttsReady = true
    private var lastSpokenDialogId: String? = null

    /**
     * Dialogs already read, so a reconnect cannot restart one.
     *
     * A transient disconnect clears `activeDialog`, which would otherwise reset
     * the dedupe guard and cause the same dialog to be read again from the top
     * when the connection returns. Bounded because it only needs to cover the
     * handful of dialogs in flight during a reconnect.
     */
    private val readDialogIds = ArrayDeque<String>()
    
    private val _ttsState = MutableStateFlow(TtsState())
    val ttsState: StateFlow<TtsState> = _ttsState.asStateFlow()
    
    // TTS Settings - loaded from DataStore
    // Reading preferences arrive from DataStore a moment after the ViewModel exists. A dialog that
    // lands in that gap used to be judged against the defaults (reading off) and then marked as
    // handled, so it was never spoken. The dialog collector waits for this instead.
    private val _prefsLoaded = MutableStateFlow(false)

    private val _ttsEnabled = MutableStateFlow(false)
    val ttsEnabled: StateFlow<Boolean> = _ttsEnabled.asStateFlow()
    
    private val _ttsAutoRead = MutableStateFlow(true)
    val ttsAutoRead: StateFlow<Boolean> = _ttsAutoRead.asStateFlow()
    
    private val _ttsSpeed = MutableStateFlow(1.0f)
    val ttsSpeed: StateFlow<Float> = _ttsSpeed.asStateFlow()

    /**
     * Live playback state from the shared audio engine.
     *
     * Exposed so the dialog screen can render transport controls. Because
     * `AudioHub` owns a single player, this reflects audio started from anywhere
     * - this screen, a notification, or Android Auto.
     */
    val playbackState: StateFlow<com.example.continuumstudio.service.tts.PlaybackState?> =
        ttsHelper.playback

    /**
     * Compiled script for the active dialog.
     *
     * Built the moment a dialog arrives, before any audio is requested, so the
     * annotated read is inspectable even when muted or offline.
     */
    private val _currentScript = MutableStateFlow<com.example.continuumstudio.speech.SpeechScript?>(null)
    val currentScript: StateFlow<com.example.continuumstudio.speech.SpeechScript?> =
        _currentScript.asStateFlow()

    /**
     * One-shot mute for the dialog that is currently showing.
     *
     * Distinct from [setTtsEnabled]: muting one dialog should not silently
     * disable reading for the next, which would be a surprising state to end up
     * in while driving.
     */
    private val _mutedDialogId = MutableStateFlow<String?>(null)
    val mutedDialogId: StateFlow<String?> = _mutedDialogId.asStateFlow()

    /** How long one segment may take before the voice falls back. */
    private val _audioWaitMs = MutableStateFlow(
        com.example.continuumstudio.service.tts.DialogAudioPlayer.DEFAULT_WAIT_MS
    )
    val audioWaitMs: StateFlow<Long> = _audioWaitMs.asStateFlow()

    /** Synthesis voice id, e.g. "af_heart". */
    private val _voice = MutableStateFlow(
        com.example.continuumstudio.service.tts.EasyVoiceClient.DEFAULT_VOICE
    )
    val voice: StateFlow<String> = _voice.asStateFlow()

    /**
     * How dialog speech relates to other apps' audio.
     *
     * Owned by the ViewModel (like the other audio settings) but applied to the
     * shared player, so the notification and car paths obey the same choice.
     */
    private val _focusPolicy = MutableStateFlow(
        com.example.continuumstudio.service.tts.FocusPolicy.DEFAULT
    )
    val focusPolicy: StateFlow<com.example.continuumstudio.service.tts.FocusPolicy> =
        _focusPolicy.asStateFlow()

    /**
     * Queue for answers that could not be delivered.
     *
     * Shared with AutoReplyService's design but owned here for in-app submits, so
     * tapping Submit in an app with no signal does not silently lose the
     * decision.
     */
    private val offlineQueue = com.example.continuumstudio.service.OfflineReplyQueue(application)

    /** Set the synthesis voice and persist it. */
    fun setVoice(id: String) {
        val valid = com.example.continuumstudio.service.tts.EasyVoiceClient.VOICES
            .any { it.id == id }
        val chosen = if (valid) id
        else com.example.continuumstudio.service.tts.EasyVoiceClient.DEFAULT_VOICE
        _voice.value = chosen
        ttsHelper.audioPlayer.voice = chosen
        viewModelScope.launch {
            dataStore.edit { prefs -> prefs[PrefsKeys.TTS_VOICE] = chosen }
        }
        // Re-read the active dialog in the new voice so the change is audible
        // immediately rather than at the next dialog.
        if (!isCurrentDialogMuted()) {
            dialogState.value.activeDialog?.let { speakDialog(it) }
        }
    }

    // Exposed state
    val connectionState = wsClient.connectionState
    val dialogState = wsClient.dialogState
    val events = wsClient.events
    
    // History and latency
    val history = wsClient.history
    val historyLoading = wsClient.historyLoading
    val latency = wsClient.latency
    
    // Queue items
    val queueItems = wsClient.queueItems
    val queueLoading = wsClient.queueLoading
    
    // Network connectivity status
    val isOnline: StateFlow<Boolean> = networkMonitor.isOnline
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    
    // Network type for display
    val networkType: NetworkMonitor.NetworkType
        get() = networkMonitor.getNetworkType()
    
    // Snackbar/Toast message state
    private val _snackbarMessage = MutableStateFlow<String?>(null)
    
    // Image attachment state
    private val _attachedImageUrl = MutableStateFlow<String?>(null)
    val attachedImageUrl: StateFlow<String?> = _attachedImageUrl.asStateFlow()
    
    private val _isUploadingImage = MutableStateFlow(false)
    val isUploadingImage: StateFlow<Boolean> = _isUploadingImage.asStateFlow()
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()
    
    fun showToast(message: String) {
        _snackbarMessage.value = message
    }
    
    fun dismissToast() {
        _snackbarMessage.value = null
    }

    // Settings keys
    private object PrefsKeys {
        val SERVER_URL = stringPreferencesKey("server_url")
        val AUTO_RECONNECT = booleanPreferencesKey("auto_reconnect")
        val NOTIFICATIONS_ENABLED = booleanPreferencesKey("notifications_enabled")
        val VIBRATION_ENABLED = booleanPreferencesKey("vibration_enabled")
        val CF_ACCESS_CLIENT_ID = stringPreferencesKey("cf_access_client_id")
        val CF_ACCESS_CLIENT_SECRET = stringPreferencesKey("cf_access_client_secret")
        val ENDPOINTS_JSON = stringPreferencesKey("endpoints_json")
        val ACTIVE_ENDPOINT_INDEX = stringPreferencesKey("active_endpoint_index")
        val ENDPOINTS_SEED_VERSION = stringPreferencesKey("endpoints_seed_version")
        val ENDPOINT_FALLBACK_ENABLED = booleanPreferencesKey("endpoint_fallback_enabled")
        val TTS_ENABLED = booleanPreferencesKey("tts_enabled")
        val TTS_AUTO_READ = booleanPreferencesKey("tts_auto_read")
        val TTS_SPEED = floatPreferencesKey("tts_speed")
        val AUDIO_WAIT_MS = androidx.datastore.preferences.core.longPreferencesKey("audio_wait_ms")
        val TTS_VOICE = stringPreferencesKey("tts_voice")
        val AUDIO_FOCUS_POLICY = stringPreferencesKey("audio_focus_policy")
        val USE_COORDINATOR_V2 = booleanPreferencesKey("use_coordinator_v2")
    }
    
    // ========================================================================
    // Coordinator (v2 API) Support
    // ========================================================================
    
    // v2 mode setting - when enabled, uses CoordinatorWebSocketClient for multi-surface support
    val useCoordinatorV2: StateFlow<Boolean> = dataStore.data.map { prefs ->
        prefs[PrefsKeys.USE_COORDINATOR_V2] ?: false
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    
    // Coordinator state
    val coordinatorConnectionState = coordinatorClient.connectionState
    val coordinatorDialogs = coordinatorClient.dialogs
    val coordinatorSurfaces = coordinatorClient.surfaces
    val coordinatorEvents = coordinatorClient.events
    val coordinatorSurfaceId: String get() = coordinatorClient.surfaceId
    
    fun setUseCoordinatorV2(enabled: Boolean) {
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[PrefsKeys.USE_COORDINATOR_V2] = enabled
            }
        }
    }
    
    fun connectCoordinator(serverUrl: String, clientId: String = "", clientSecret: String = "") {
        coordinatorClient.connect(serverUrl, clientId, clientSecret)
    }
    
    fun disconnectCoordinator() {
        coordinatorClient.disconnect()
    }
    
    fun answerDialogV2(dialogId: String, selection: kotlinx.serialization.json.JsonElement, comment: String? = null) {
        coordinatorClient.answerDialog(dialogId, selection, comment)
    }
    
    fun claimDialog(dialogId: String) {
        coordinatorClient.claimDialog(dialogId)
    }
    
    fun releaseClaimDialog(dialogId: String) {
        coordinatorClient.releaseClaimDialog(dialogId)
    }

    // Default endpoints - ordered by preference for failover
    // zen1 is primary since Framework is offline (March 2026)
    private val defaultEndpoints = listOf(
        ServerEndpoint(
            name = "zen1 (Primary)",
            url = "100.102.101.72:8082",
            type = EndpointType.TAILSCALE
        ),
        ServerEndpoint(
            name = "Obsidian (Direct)",
            url = "100.109.236.61:8080",
            type = EndpointType.TAILSCALE
        ),
        ServerEndpoint(
            name = "zen1 Proxy",
            url = "100.102.101.72:8081",
            type = EndpointType.TAILSCALE
        ),
        ServerEndpoint(
            name = "Cloudflare",
            url = "dialog.datapunk.dev",
            type = EndpointType.CLOUDFLARE
        )
    )

    // Multi-endpoint support
    private val _endpoints = MutableStateFlow<List<ServerEndpoint>>(defaultEndpoints)
    val endpoints: StateFlow<List<ServerEndpoint>> = _endpoints.asStateFlow()
    
    private val _activeEndpointIndex = MutableStateFlow(0)
    val activeEndpointIndex: StateFlow<Int> = _activeEndpointIndex.asStateFlow()
    
    private val _endpointFallbackEnabled = MutableStateFlow(true)
    val endpointFallbackEnabled: StateFlow<Boolean> = _endpointFallbackEnabled.asStateFlow()
    
    private val _endpointStatus = MutableStateFlow<Map<String, EndpointStatus>>(emptyMap())
    val endpointStatus: StateFlow<Map<String, EndpointStatus>> = _endpointStatus.asStateFlow()
    
    // Orchestrator mode state
    private val _orchestratorMode = MutableStateFlow(OrchestratorPresenceMode.USER_ACTIVE)
    val orchestratorMode: StateFlow<OrchestratorPresenceMode> = _orchestratorMode.asStateFlow()
    
    // Track failed endpoints for fallback
    private val failedEndpoints = mutableSetOf<Int>()

    // What every enabled endpoint (not just the connected one) is holding, keyed by endpoint url.
    // The app still has ONE live connection; this is a light status poll so a dialog waiting on
    // another machine is visible, and so each machine can report its own name and colour.
    private val _remoteSummaries = MutableStateFlow<Map<String, RemoteSummary>>(emptyMap())
    val remoteSummaries: StateFlow<Map<String, RemoteSummary>> = _remoteSummaries.asStateFlow()

    private val statusPollClient = okhttp3.OkHttpClient.Builder()
        .connectTimeout(2500, java.util.concurrent.TimeUnit.MILLISECONDS)
        .readTimeout(2500, java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()

    private suspend fun pollEndpointStatus(endpoint: ServerEndpoint): RemoteSummary =
        withContext(Dispatchers.IO) {
            val unreachable = RemoteSummary(endpoint.name, endpoint.url, reachable = false)
            try {
                val request = okhttp3.Request.Builder()
                    .url("${wsClient.buildHttpUrlForTest(endpoint.url)}/api/status")
                    .apply {
                        if (endpoint.cfAccessClientId.isNotBlank()) {
                            header("CF-Access-Client-Id", endpoint.cfAccessClientId)
                            header("CF-Access-Client-Secret", endpoint.cfAccessClientSecret)
                        }
                    }
                    .build()
                statusPollClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return@use unreachable
                    StatusParsing.parse(resp.body?.string().orEmpty(), endpoint.name, endpoint.url)
                        ?: unreachable
                }
            } catch (e: Exception) {
                unreachable
            }
        }

    private fun startEndpointStatusPolling() {
        viewModelScope.launch {
            delay(3_000) // let the saved endpoint list load first
            while (true) {
                val targets = _endpoints.value.filter { it.enabled && it.url.isNotBlank() }
                val results = kotlinx.coroutines.coroutineScope {
                    targets.map { ep -> async { pollEndpointStatus(ep) } }.awaitAll()
                }
                _remoteSummaries.value = results.associateBy { it.url }
                delay(10_000)
            }
        }
    }

    // Saved server URL - defaults to public Cloudflare tunnel for mobile access
    val savedServerUrl: StateFlow<String> = dataStore.data.map { prefs ->
        prefs[PrefsKeys.SERVER_URL] ?: "dialog.datapunk.dev"
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "dialog.datapunk.dev")

    // Auto-reconnect setting
    val autoReconnect: StateFlow<Boolean> = dataStore.data.map { prefs ->
        prefs[PrefsKeys.AUTO_RECONNECT] ?: true
    }.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    // Notifications enabled setting
    val notificationsEnabled: StateFlow<Boolean> = dataStore.data.map { prefs ->
        prefs[PrefsKeys.NOTIFICATIONS_ENABLED] ?: true
    }.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    // Vibration (haptic feedback) enabled setting
    val vibrationEnabled: StateFlow<Boolean> = dataStore.data.map { prefs ->
        prefs[PrefsKeys.VIBRATION_ENABLED] ?: true
    }.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    // Cloudflare Access Service Token credentials
    val cfAccessClientId: StateFlow<String> = dataStore.data.map { prefs ->
        prefs[PrefsKeys.CF_ACCESS_CLIENT_ID] ?: ""
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    val cfAccessClientSecret: StateFlow<String> = dataStore.data.map { prefs ->
        prefs[PrefsKeys.CF_ACCESS_CLIENT_SECRET] ?: ""
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    init {
        // Housekeeping for the audio cache. pruneCache was defined but never
        // called, so every dialog ever spoken stayed on disk indefinitely. Runs
        // off the main thread because it stats every cached clip.
        viewModelScope.launch(Dispatchers.IO) {
            try {
                com.example.continuumstudio.service.tts.EasyVoiceClient(application).pruneCache()
            } catch (e: Exception) {
                Log.d(TAG, "cache prune skipped: ${e.message}")
            }
        }
        // Load saved endpoints and TTS settings
        viewModelScope.launch {
            dataStore.data.first().let { prefs ->
                prefs[PrefsKeys.ENDPOINTS_JSON]?.let { json ->
                    try {
                        val saved = kotlinx.serialization.json.Json.decodeFromString<List<ServerEndpoint>>(json)
                        if (saved.isNotEmpty()) {
                            _endpoints.value = saved
                        }
                    } catch (e: Exception) {
                        // Keep defaults
                    }
                }
                // Native fleet endpoints (framework, neon): a one-time, versioned top-up so an
                // installed app learns about new machines without the user typing URLs.
                val recordedSeed = prefs[PrefsKeys.ENDPOINTS_SEED_VERSION]?.toIntOrNull() ?: 0
                val (seeded, seedVersion) = EndpointSeeds.topUp(_endpoints.value, recordedSeed)
                if (seedVersion != recordedSeed) {
                    _endpoints.value = seeded
                    dataStore.edit { p ->
                        p[PrefsKeys.ENDPOINTS_JSON] =
                            kotlinx.serialization.json.Json.encodeToString(seeded)
                        p[PrefsKeys.ENDPOINTS_SEED_VERSION] = seedVersion.toString()
                    }
                }
                prefs[PrefsKeys.ACTIVE_ENDPOINT_INDEX]?.let {
                    _activeEndpointIndex.value = it.toIntOrNull() ?: 0
                }
                prefs[PrefsKeys.ENDPOINT_FALLBACK_ENABLED]?.let {
                    _endpointFallbackEnabled.value = it
                }
                // Load TTS settings
                _ttsEnabled.value = prefs[PrefsKeys.TTS_ENABLED] ?: false
                _ttsAutoRead.value = prefs[PrefsKeys.TTS_AUTO_READ] ?: true
                _prefsLoaded.value = true
                _ttsSpeed.value = prefs[PrefsKeys.TTS_SPEED] ?: 1.0f
                _audioWaitMs.value = prefs[PrefsKeys.AUDIO_WAIT_MS]
                    ?: com.example.continuumstudio.service.tts.DialogAudioPlayer.DEFAULT_WAIT_MS
                ttsHelper.setGenerationTimeout(_audioWaitMs.value)
                _voice.value = prefs[PrefsKeys.TTS_VOICE]
                    ?: com.example.continuumstudio.service.tts.EasyVoiceClient.DEFAULT_VOICE
                ttsHelper.audioPlayer.voice = _voice.value
                _focusPolicy.value =
                    com.example.continuumstudio.service.tts.FocusPolicy.parse(
                        prefs[PrefsKeys.AUDIO_FOCUS_POLICY]
                    )
                applyFocusPolicy(_focusPolicy.value)
            }
        }
        
        // Initialize TTS engine
        initTts()

        startEndpointStatusPolling()
        
        // Auto-connect on startup to active endpoint
        // Delay gives time for:
        // 1. Endpoints to load from DataStore
        // 2. Network stack to initialize
        // 3. Tailscale routes to establish (can take 1-3s on mobile)
        viewModelScope.launch {
            kotlinx.coroutines.delay(1500) // 1.5s startup delay for network stability
            connectToActiveEndpoint()
        }

        // Watch for network recovery and auto-reconnect
        // Only reconnects if we were previously connected and lost connection
        viewModelScope.launch {
            var wasOffline = false
            isOnline.collect { online ->
                if (online && wasOffline) {
                    // Network recovered - check if auto-reconnect is enabled
                    // Also check isReconnecting to avoid duplicate attempts
                    val state = connectionState.value
                    if (autoReconnect.value && 
                        !state.isConnected && 
                        !state.isConnecting && 
                        !state.isReconnecting) {
                        showToast("Network restored, reconnecting...")
                        connectToActiveEndpoint()
                    }
                }
                wasOffline = !online
            }
        }
        
        // Compile the script the moment a dialog arrives, and read it aloud if
        // reading is enabled.
        //
        // Compilation is separated from playback on purpose: the script is
        // wanted even when muted (it is shown in the app), and it must exist
        // before the first audio request so playback can start on segment one
        // instead of waiting for the whole dialog.
        viewModelScope.launch {
            dialogState.collect { state ->
                val dialog = state.activeDialog
                if (dialog == null) {
                    // A dialog going away must silence its audio.
                    //
                    // Without this, answering a dialog left it being read aloud,
                    // and the next dialog's read then competed with the ghost of
                    // the previous one. Submitting an answer is the clearest
                    // possible signal that the user is done listening.
                    if (lastSpokenDialogId != null) {
                        SpeechTrace.info("dialog", "cleared; stopping audio")
                        ttsHelper.stop()
                    }
                    _currentScript.value = null
                    // Deliberately NOT clearing lastSpokenDialogId or the read
                    // set: a reconnect nulls the dialog for a moment, and
                    // forgetting what was read would restart it from the top.
                    return@collect
                }
                _prefsLoaded.first { it }
                if (dialog.id == lastSpokenDialogId) return@collect
                if (dialog.id in readDialogIds) {
                    // Reconnected to a dialog that was already read; show it but
                    // stay quiet.
                    SpeechTrace.info("dialog", "${dialog.id.take(8)} already read; not repeating")
                    lastSpokenDialogId = dialog.id
                    return@collect
                }
                lastSpokenDialogId = dialog.id

                val script = ttsHelper.compileScript(
                    title = dialog.title,
                    prompt = dialog.prompt,
                    dialogType = dialog.dialogType.type,
                    optionsJson = optionsJsonOf(dialog),
                )
                _currentScript.value = script

                val muted = _mutedDialogId.value == dialog.id
                if (_ttsEnabled.value && _ttsAutoRead.value && !muted) {
                    markRead(dialog.id)
                    // The notification service can already be reading this very dialog; a second
                    // read would cut it off and restart it, so only the first surface speaks.
                    if (com.example.continuumstudio.service.tts.AutoReadLedger.claim(dialog.id)) {
                        speakDialog(dialog)
                    } else {
                        SpeechTrace.info("dialog", "${dialog.id.take(8)} is already being read by another surface")
                    }
                } else {
                    Log.d(TAG, "dialog ${dialog.id} arrived; not speaking (enabled=${_ttsEnabled.value} auto=${_ttsAutoRead.value} muted=$muted)")
                }
            }
        }
    }

    private fun markRead(dialogId: String) {
        if (dialogId in readDialogIds) return
        readDialogIds.addLast(dialogId)
        while (readDialogIds.size > MAX_READ_TRACKED) readDialogIds.removeFirst()
    }

    /**
     * Serialize a dialog's options to JSON for the speech and notification
     * paths, which take the same shape as the daemon's WebSocket payload.
     */
    private fun optionsJsonOf(dialog: DialogDetails): String? {
        val options = dialog.dialogType.options ?: return null
        if (options.isEmpty()) return null
        return options.joinToString(",", "[", "]") { o ->
            org.json.JSONObject()
                .put("value", o.value)
                .put("label", o.label)
                .toString()
        }
    }
    
    /**
     * TTS engine initialisation now lives in DialogTTSHelper.
     *
     * Keeping a second TextToSpeech here meant dialog audio could bypass
     * EasyVoice and the media session entirely, which is why behaviour differed
     * between surfaces. This is intentionally a no-op kept for the call site.
     */
    private fun initTts() {
        _ttsState.value = _ttsState.value.copy(isReady = true)
    }

    /**
     * Clean text for TTS (remove markdown, code blocks, etc.)
     */
    private fun cleanTextForTts(text: String): String {
        return text
            .replace(Regex("```[\\s\\S]*?```"), " code block ")
            .replace(Regex("`[^`]+`"), " code ")
            .replace(Regex("\\*\\*([^*]+)\\*\\*"), "$1")
            .replace(Regex("\\*([^*]+)\\*"), "$1")
            .replace(Regex("__([^_]+)__"), "$1")
            .replace(Regex("_([^_]+)_"), "$1")
            .replace(Regex("#+\\s*"), "")
            .replace(Regex("\\[([^]]+)]\\([^)]+\\)"), "$1")
            .replace(Regex("https?://\\S+"), " link ")
            .replace(Regex("/[\\w/.-]+"), " path ")
            .replace(Regex("[a-f0-9]{8,}"), " identifier ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
    
    /**
     * Speak text using TTS.
     *
     * Routed through DialogTTSHelper so this path gets EasyVoice audio and the
     * media session (and therefore Android Auto routing) rather than a bare
     * on-device voice.
     */
    fun speak(text: String) {
        if (!_ttsEnabled.value) return
        val cleanText = cleanTextForTts(text)
        if (cleanText.isBlank()) return
        ttsHelper.speakDialog(
            title = "",
            prompt = cleanText,
            dialogType = "text",
            optionsJson = null,
            priority = "normal",
        )
    }

    /**
     * Speak a dialog's content, with the same audio path as the notification
     * service so in-app and car playback sound and behave identically.
     */
    fun speakDialog(dialog: DialogDetails) {
        if (!_ttsEnabled.value) return
        ttsHelper.speakDialog(
            title = dialog.title,
            prompt = dialog.prompt,
            dialogType = dialog.dialogType.type,
            optionsJson = optionsJsonOf(dialog),
            priority = "normal",
            dialogId = dialog.id,
        )
    }

    /**
     * Stop TTS playback
     */
    fun stopSpeaking() {
        ttsHelper.stop()
        _ttsState.value = _ttsState.value.copy(isSpeaking = false)
    }

    // --- Audio transport (used by the dialog screen's action dock) --------

    fun togglePlaybackPause() = ttsHelper.togglePauseAudio()

    fun pausePlayback() = ttsHelper.pauseAudio()

    fun resumePlayback() = ttsHelper.resumeAudio()

    fun seekPlayback(fraction: Float) = ttsHelper.seekAudio(fraction)

    /**
     * Jump playback to the options.
     *
     * The default read is prompt-first by the owner's choice, and a realistic
     * dialog puts the options ~17s in. When the context is already known, this
     * skips the body rather than making the listener sit through it.
     */
    fun skipToOptions() {
        val dialog = dialogState.value.activeDialog ?: return
        val script = _currentScript.value ?: return
        val index = script.firstOptionIndex()
        if (index <= 0) return
        SpeechTrace.info("play", "skipping to option at segment ${index + 1}")
        ttsHelper.audioPlayer.playScript(script, dialogId = dialog.id, startAtSegment = index)
    }

    /**
     * Mute just the dialog that is on screen right now.
     *
     * The id is remembered so a re-render or a reconnect cannot restart the
     * read the user just silenced. Advancing to a different dialog clears it,
     * which is what makes this "mute this one" rather than "stop reading".
     */
    fun muteCurrentDialog() {
        val dialog = dialogState.value.activeDialog
        if (dialog == null) {
            stopSpeaking()
            return
        }
        _mutedDialogId.value = dialog.id
        stopSpeaking()
    }

    /** Undo [muteCurrentDialog] for the dialog on screen. */
    fun unmuteCurrentDialog() {
        _mutedDialogId.value = null
        dialogState.value.activeDialog?.let { speakDialog(it) }
    }

    /**
     * Speak an arbitrary compiled script, used by the script preview in
     * settings.
     *
     * Goes through the shared player so pacing, pauses and the media session
     * behave exactly as they will for a real dialog.
     */
    fun speakScriptPreview(script: com.example.continuumstudio.speech.SpeechScript) {
        SpeechTrace.scriptDetail(script)
        ttsHelper.audioPlayer.playScript(script, dialogId = null)
    }

    /**
     * Speak a short sample in [voiceId] without changing the saved voice.
     *
     * Uses the same player and dictionary as real dialogs, so the sample is a
     * genuine preview: if a voice mispronounces "Synapsix" here, it will there.
     */
    fun previewVoice(voiceId: String) {
        val script = com.example.continuumstudio.speech.SpeechScriptCompiler.compile(
            title = "",
            prompt = "Synapsix says: this is how Continuum Studio will read your dialogs.",
            dialogType = "text",
            includeInstructions = false,
        )
        val player = ttsHelper.audioPlayer
        val previous = player.voice
        player.voice = voiceId
        player.playScript(script, dialogId = null) {
            // Restore only if the user did not commit this voice while it played.
            if (player.voice == voiceId && _voice.value != voiceId) player.voice = previous
        }
    }

    fun isCurrentDialogMuted(): Boolean {
        val id = dialogState.value.activeDialog?.id ?: return false
        return _mutedDialogId.value == id
    }

    /**
     * Set how long a segment may take to generate before falling back.
     *
     * Exposed as a preference because the right value depends on the link: wifi
     * at home is fast, a car on Tailscale is not.
     */
    fun setAudioWaitMs(ms: Long) {
        val clamped = ms.coerceIn(5_000L, 120_000L)
        _audioWaitMs.value = clamped
        ttsHelper.setGenerationTimeout(clamped)
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[PrefsKeys.AUDIO_WAIT_MS] = clamped
            }
        }
    }
    
    /**
     * Set how speech relates to other apps' audio.
     *
     * Applies immediately to the shared player and to the media session, so
     * changing it mid-dialog takes effect on the next segment.
     */
    fun setFocusPolicy(policy: com.example.continuumstudio.service.tts.FocusPolicy) {
        _focusPolicy.value = policy
        applyFocusPolicy(policy)
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[PrefsKeys.AUDIO_FOCUS_POLICY] = policy.storedValue
            }
        }
    }

    private fun applyFocusPolicy(policy: com.example.continuumstudio.service.tts.FocusPolicy) {
        ttsHelper.audioPlayer.focusPolicy = policy
        com.example.continuumstudio.service.tts.MediaSessionBridge.applyFocusPolicy(policy)
    }

    /**
     * Set TTS enabled state
     */
    fun setTtsEnabled(enabled: Boolean) {
        _ttsEnabled.value = enabled
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[PrefsKeys.TTS_ENABLED] = enabled
            }
        }
        if (!enabled) {
            stopSpeaking()
        }
    }
    
    /**
     * Set TTS auto-read state
     */
    fun setTtsAutoRead(enabled: Boolean) {
        _ttsAutoRead.value = enabled
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[PrefsKeys.TTS_AUTO_READ] = enabled
            }
        }
    }
    
    /**
     * Set TTS speed (0.5 - 2.0)
     */
    fun setTtsSpeed(speed: Float) {
        val clampedSpeed = speed.coerceIn(0.5f, 2.0f)
        _ttsSpeed.value = clampedSpeed
        ttsHelper.speechRate = clampedSpeed
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[PrefsKeys.TTS_SPEED] = clampedSpeed
            }
        }
    }
    
    /**
     * Manually trigger speaking the current dialog
     */
    fun speakCurrentDialog() {
        val dialog = dialogState.value.activeDialog ?: return
        speakDialog(dialog)
    }
    
    /**
     * Get the currently active endpoint
     */
    fun getActiveEndpoint(): ServerEndpoint? {
        val index = _activeEndpointIndex.value
        val eps = _endpoints.value
        if (index < eps.size && eps[index].enabled) {
            return eps[index]
        }
        return eps.firstOrNull { it.enabled }
    }
    
    /**
     * Get the base URL of the active endpoint (for use by other ViewModels)
     * Returns the URL in HTTP format (not WebSocket)
     */
    fun getActiveEndpointBaseUrl(): String {
        val endpoint = getActiveEndpoint()
        return if (endpoint != null) {
            wsClient.buildHttpUrlForTest(endpoint.url)
        } else {
            "http://100.102.101.72:8082" // zen1 fallback
        }
    }
    
    /**
     * Get the WebSocket URL of the active endpoint (for use by other ViewModels)
     */
    fun getActiveEndpointWsUrl(): String {
        val endpoint = getActiveEndpoint()
        if (endpoint == null) return "ws://100.102.101.72:8082"
        val url = endpoint.url
            .removePrefix("https://").removePrefix("http://")
            .removePrefix("wss://").removePrefix("ws://")
        val secure = url.contains("datapunk.dev") || url.contains("cloudflare")
        return if (secure) "wss://$url" else "ws://$url"
    }
    
    /**
     * Connect to the active endpoint
     */
    fun connectToActiveEndpoint() {
        val endpoint = getActiveEndpoint()
        if (endpoint != null) {
            connect(endpoint.url, endpoint.cfAccessClientId, endpoint.cfAccessClientSecret)
        }
    }
    
    /**
     * Add a new endpoint
     */
    fun addEndpoint(name: String, url: String, type: EndpointType = EndpointType.REMOTE) {
        val newEndpoint = ServerEndpoint(name = name, url = url, type = type)
        _endpoints.value = _endpoints.value + newEndpoint
        saveEndpoints()
    }
    
    /**
     * Remove an endpoint by index
     */
    fun removeEndpoint(index: Int) {
        if (index > 0 && index < _endpoints.value.size) {
            _endpoints.value = _endpoints.value.toMutableList().apply { removeAt(index) }
            if (_activeEndpointIndex.value >= _endpoints.value.size) {
                _activeEndpointIndex.value = 0
            }
            saveEndpoints()
        }
    }
    
    /**
     * Toggle an endpoint's enabled state
     */
    fun toggleEndpoint(index: Int) {
        _endpoints.value = _endpoints.value.toMutableList().apply {
            this[index] = this[index].copy(enabled = !this[index].enabled)
        }
        saveEndpoints()
    }
    
    /**
     * Set the active endpoint and connect to it
     */
    fun setActiveEndpoint(index: Int) {
        if (index < _endpoints.value.size && _endpoints.value[index].enabled) {
            _activeEndpointIndex.value = index
            saveEndpoints()
            failedEndpoints.clear()
            wsClient.disconnect()
            connectToActiveEndpoint()
        }
    }
    
    /**
     * Toggle endpoint fallback
     */
    fun setEndpointFallbackEnabled(enabled: Boolean) {
        _endpointFallbackEnabled.value = enabled
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[PrefsKeys.ENDPOINT_FALLBACK_ENABLED] = enabled
            }
        }
    }
    
    /**
     * Set orchestrator presence mode
     */
    fun setOrchestratorMode(mode: OrchestratorPresenceMode) {
        _orchestratorMode.value = mode
        viewModelScope.launch {
            try {
                val endpoint = getActiveEndpoint() ?: return@launch
                val httpUrl = wsClient.buildHttpUrlForTest(endpoint.url)
                val client = okhttp3.OkHttpClient.Builder()
                    .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                
                val modeValue = when (mode) {
                    OrchestratorPresenceMode.USER_ACTIVE -> "user_active"
                    OrchestratorPresenceMode.USER_DELEGATE -> "user_delegate"
                    OrchestratorPresenceMode.SPECTATOR -> "spectator"
                    OrchestratorPresenceMode.AUTONOMOUS -> "autonomous"
                }
                
                val body = """{"mode":"$modeValue"}"""
                    .toRequestBody("application/json".toMediaType())
                
                val request = okhttp3.Request.Builder()
                    .url("$httpUrl/api/orchestrator/mode")
                    .post(body)
                    .build()
                
                withContext(Dispatchers.IO) {
                    client.newCall(request).execute().close()
                }
            } catch (e: Exception) {
                // Mode set locally even if API fails
            }
        }
    }
    
    /**
     * Quick respond to a dialog by ID and option value
     */
    fun quickRespond(dialogId: String, optionValue: String) {
        viewModelScope.launch {
            try {
                val endpoint = getActiveEndpoint() ?: return@launch
                val httpUrl = wsClient.buildHttpUrlForTest(endpoint.url)
                val client = okhttp3.OkHttpClient.Builder()
                    .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                
                val body = """{"selection":"$optionValue"}"""
                    .toRequestBody("application/json".toMediaType())
                
                val request = okhttp3.Request.Builder()
                    .url("$httpUrl/api/dialogs/$dialogId/respond")
                    .post(body)
                    .build()
                
                val response = withContext(Dispatchers.IO) {
                    client.newCall(request).execute()
                }
                
                if (response.isSuccessful) {
                    showToast("Response sent")
                } else {
                    showToast("Failed to respond: ${response.code}")
                }
                response.close()
            } catch (e: Exception) {
                showToast("Error: ${e.message}")
            }
        }
    }
    
    /**
     * Test an endpoint's connectivity
     */
    fun testEndpoint(index: Int) {
        val endpoint = _endpoints.value.getOrNull(index) ?: return
        val url = endpoint.url
        
        _endpointStatus.value = _endpointStatus.value + (url to EndpointStatus(testing = true))
        
        viewModelScope.launch {
            val startTime = System.currentTimeMillis()
            try {
                val httpUrl = wsClient.buildHttpUrlForTest(endpoint.url)
                val client = okhttp3.OkHttpClient.Builder()
                    .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                
                val request = okhttp3.Request.Builder()
                    .url("$httpUrl/api/status")
                    .apply {
                        if (endpoint.cfAccessClientId.isNotBlank()) {
                            header("CF-Access-Client-Id", endpoint.cfAccessClientId)
                            header("CF-Access-Client-Secret", endpoint.cfAccessClientSecret)
                        }
                    }
                    .build()
                
                val response = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    client.newCall(request).execute()
                }
                
                val latency = System.currentTimeMillis() - startTime
                
                if (response.isSuccessful) {
                    _endpointStatus.value = _endpointStatus.value + (url to EndpointStatus(
                        connected = true,
                        latency = latency,
                        lastTest = System.currentTimeMillis()
                    ))
                } else {
                    _endpointStatus.value = _endpointStatus.value + (url to EndpointStatus(
                        connected = false,
                        error = "HTTP ${response.code}",
                        lastTest = System.currentTimeMillis()
                    ))
                }
            } catch (e: Exception) {
                _endpointStatus.value = _endpointStatus.value + (url to EndpointStatus(
                    connected = false,
                    error = e.message ?: "Connection failed",
                    lastTest = System.currentTimeMillis()
                ))
            }
        }
    }
    
    /**
     * Test all enabled endpoints
     */
    fun testAllEndpoints() {
        _endpoints.value.forEachIndexed { index, endpoint ->
            if (endpoint.enabled) {
                testEndpoint(index)
            }
        }
    }
    
    /**
     * Try fallback to another endpoint on connection failure
     */
    fun tryFallbackEndpoint(): Boolean {
        if (!_endpointFallbackEnabled.value) return false
        
        failedEndpoints.add(_activeEndpointIndex.value)
        
        for (i in _endpoints.value.indices) {
            if (!failedEndpoints.contains(i) && _endpoints.value[i].enabled) {
                _activeEndpointIndex.value = i
                showToast("Falling back to ${_endpoints.value[i].name}")
                connectToActiveEndpoint()
                return true
            }
        }
        
        // All endpoints failed - reset for next attempt
        failedEndpoints.clear()
        return false
    }
    
    private fun saveEndpoints() {
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[PrefsKeys.ENDPOINTS_JSON] = kotlinx.serialization.json.Json.encodeToString(_endpoints.value)
                prefs[PrefsKeys.ACTIVE_ENDPOINT_INDEX] = _activeEndpointIndex.value.toString()
            }
        }
    }

    /**
     * Connect to the dialog daemon
     */
    fun connect(serverUrl: String, clientId: String = "", clientSecret: String = "") {
        viewModelScope.launch {
            // Save the URL
            dataStore.edit { prefs ->
                prefs[PrefsKeys.SERVER_URL] = serverUrl
            }
            // Use provided credentials or fall back to stored ones
            val effectiveClientId = clientId.ifBlank { cfAccessClientId.value }
            val effectiveClientSecret = clientSecret.ifBlank { cfAccessClientSecret.value }
            wsClient.connect(serverUrl, effectiveClientId, effectiveClientSecret)
        }
    }

    /**
     * Disconnect from the daemon
     */
    fun disconnect() {
        wsClient.disconnect()
    }

    /**
     * Update auto-reconnect setting
     */
    fun setAutoReconnect(enabled: Boolean) {
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[PrefsKeys.AUTO_RECONNECT] = enabled
            }
        }
    }

    /**
     * Update notifications enabled setting
     */
    fun setNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[PrefsKeys.NOTIFICATIONS_ENABLED] = enabled
            }
        }
    }

    /**
     * Update vibration (haptic feedback) enabled setting
     */
    fun setVibrationEnabled(enabled: Boolean) {
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[PrefsKeys.VIBRATION_ENABLED] = enabled
            }
        }
    }

    /**
     * Update Cloudflare Access Service Token Client ID
     */
    fun setCfAccessClientId(clientId: String) {
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[PrefsKeys.CF_ACCESS_CLIENT_ID] = clientId
            }
        }
    }

    /**
     * Update Cloudflare Access Service Token Client Secret
     */
    fun setCfAccessClientSecret(clientSecret: String) {
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[PrefsKeys.CF_ACCESS_CLIENT_SECRET] = clientSecret
            }
        }
    }

    /**
     * Refresh current dialog
     */
    fun refreshDialog() {
        viewModelScope.launch {
            connectionState.value.serverUrl.takeIf { it.isNotBlank() }?.let {
                wsClient.fetchCurrentDialog(it)
            }
        }
    }

    /**
     * Submit the current dialog answer.
     */
    fun submitAnswer() {
        // Stop reading the moment an answer is committed rather than waiting
        // for the server to confirm. The user has decided; continuing to talk
        // over their decision is what made submitted dialogs feel unresponsive.
        ttsHelper.stop()
        viewModelScope.launch {
            val state = dialogState.value
            val dialog = state.activeDialog ?: return@launch
            val serverUrl = connectionState.value.serverUrl

            val selection: Any = when (dialog.dialogType.type) {
                "choice" -> {
                    if (dialog.dialogType.allowMultiple == true) {
                        state.selectedOptions.toList()
                    } else {
                        state.selectedValue
                    }
                }
                "text" -> state.selectedValue
                "confirm" -> state.selectedValue == "true"
                "slider" -> state.sliderValue
                else -> state.selectedValue
            }
            val comment = state.comment.takeIf { it.isNotBlank() }

            // An attached image has no dedicated field in the daemon's answer
            // payload (it is `{id, selection, comment}`), so the URL goes into
            // the comment. Before this, uploadImage stored a URL that nothing
            // ever read and nothing ever sent - the feature was dead end-to-end.
            val imageUrl = _attachedImageUrl.value
            val commentWithImage = composeComment(comment, imageUrl)

            // One retry, because the common failure on a moving connection is a
            // transient timeout rather than a refused answer. Reporting the
            // failure matters more than the retry: previously the result was
            // discarded entirely, so a tap could vanish with no indication.
            var result = wsClient.submitAnswer(serverUrl, dialog.id, selection, commentWithImage)
            if (result is com.example.continuumstudio.network.AnswerOutcome.Failed) {
                SpeechTrace.warn("answer", "retrying after: ${result.reason}")
                delay(900)
                result = wsClient.submitAnswer(serverUrl, dialog.id, selection, commentWithImage)
            }

            when (result) {
                is com.example.continuumstudio.network.AnswerOutcome.Sent -> {
                    SpeechTrace.info("answer", "sent for ${dialog.id.take(8)}")
                    // The attachment belongs to this dialog; leaving it set would
                    // silently attach it to the next answer.
                    _attachedImageUrl.value = null
                }
                is com.example.continuumstudio.network.AnswerOutcome.Failed -> {
                    // The answer could not be delivered. Queue it rather than
                    // dropping it: the tap already happened, and losing a
                    // deliberate decision because signal dropped is worse than
                    // delivering it late. The queue retries on reconnect.
                    SpeechTrace.warn("answer", "queuing after: ${result.reason}")
                    val queued = offlineQueue.queueReply(
                        dialogId = dialog.id,
                        selection = selection,
                        comment = commentWithImage ?: "Answered in app while offline",
                    )
                    if (queued) {
                        showToast("Offline - answer queued")
                        // The dialog is as good as answered from the user's
                        // point of view; clear it so it does not look pending.
                        wsClient.clearActiveDialogLocally()
                    } else {
                        SpeechTrace.error("answer", "not sent and not queued: ${result.reason}")
                        showToast("Could not send answer: ${result.reason}")
                    }
                }
                is com.example.continuumstudio.network.AnswerOutcome.Rejected -> {
                    // Not an error the user caused: the dialog expired or was
                    // answered elsewhere. Say so plainly and resync rather than
                    // showing a failure they might try to "fix".
                    SpeechTrace.info("answer", "too late: ${result.reason}")
                    showToast("That dialog was already handled")
                    refreshDialog()
                }
            }
        }
    }

    /**
     * Select a single option (for single-choice dialogs)
     */
    fun selectOption(value: String) {
        wsClient.updateSelectedValue(value)
    }

    /**
     * Toggle an option (for multi-select dialogs)
     */
    fun toggleOption(value: String) {
        wsClient.toggleOption(value)
    }

    /**
     * Update text input value
     */
    fun updateTextInput(value: String) {
        wsClient.updateSelectedValue(value)
    }

    /**
     * Update comment
     */
    fun updateComment(comment: String) {
        wsClient.updateComment(comment)
    }

    /**
     * Upload an image from camera/gallery
     * Returns the server path to include in the dialog response
     */
    fun uploadImage(uri: Uri) {
        viewModelScope.launch {
            _isUploadingImage.value = true
            try {
                val serverUrl = connectionState.value.serverUrl
                val httpUrl = serverUrl.replace("ws://", "http://").replace("wss://", "https://")
                
                // Get file details from content resolver
                val contentResolver = getApplication<Application>().contentResolver
                val mimeType = contentResolver.getType(uri) ?: "image/jpeg"
                
                // Get filename
                val filename = contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    cursor.moveToFirst()
                    if (nameIndex >= 0) cursor.getString(nameIndex) else "image.jpg"
                } ?: "image.jpg"
                
                // Read file bytes
                val inputStream = contentResolver.openInputStream(uri)
                    ?: throw Exception("Could not open file")
                val bytes = inputStream.readBytes()
                inputStream.close()
                
                // Create multipart request
                val requestBody = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart(
                        "file",
                        filename,
                        bytes.toRequestBody(mimeType.toMediaType())
                    )
                    .build()
                
                val request = okhttp3.Request.Builder()
                    .url("$httpUrl/api/images/upload")
                    .post(requestBody)
                    .build()
                
                val response = withContext(Dispatchers.IO) {
                    wsClient.getUploadClient().newCall(request).execute()
                }
                
                if (response.isSuccessful) {
                    val body = response.body?.string() ?: ""
                    // Parse response to get path
                    val json = Json.parseToJsonElement(body)
                    val data = json.jsonObject["data"]?.jsonObject
                    val imagePath = data?.get("path")?.jsonPrimitive?.content
                    
                    if (imagePath != null) {
                        _attachedImageUrl.value = "$httpUrl$imagePath"
                        showToast("Image attached")
                    } else {
                        showToast("Upload failed: no path returned")
                    }
                } else {
                    showToast("Upload failed: ${response.code}")
                }
            } catch (e: Exception) {
                showToast("Upload error: ${e.message}")
            } finally {
                _isUploadingImage.value = false
            }
        }
    }
    
    /**
     * Clear attached image
     */
    fun clearAttachedImage() {
        _attachedImageUrl.value = null
    }

    /**
     * Update slider value
     */
    fun updateSliderValue(value: Float) {
        wsClient.updateSliderValue(value)
    }

    /**
     * Set confirmation answer
     */
    fun setConfirmation(confirmed: Boolean) {
        wsClient.updateSelectedValue(confirmed.toString())
    }


    // === Away Mode ===

    private val _awayError = MutableStateFlow<String?>(null)
    /** The daemon's refusal (or transport error) from the last Away Mode action; null when fine. */
    val awayError = _awayError.asStateFlow()

    /** Relay an Away Mode request to the daemon and surface any refusal. */
    fun onAwayAction(action: com.example.continuumstudio.ui.dialog.AwayAction) {
        val url = connectionState.value.serverUrl.takeIf { it.isNotBlank() } ?: run {
            _awayError.value = "Not connected to a dialog daemon"
            return
        }
        viewModelScope.launch {
            val refusal = when (action) {
                is com.example.continuumstudio.ui.dialog.AwayAction.Refresh -> {
                    if (wsClient.fetchAway(url) == null) "Could not read Away Mode from the daemon" else null
                }
                is com.example.continuumstudio.ui.dialog.AwayAction.SetActive ->
                    if (action.on) {
                        wsClient.updateAway(url, active = true, message = action.message, minutes = action.minutes)
                    } else {
                        wsClient.updateAway(url, active = false)
                    }
                is com.example.continuumstudio.ui.dialog.AwayAction.ApplyMessage ->
                    wsClient.updateAway(url, message = action.message)
                is com.example.continuumstudio.ui.dialog.AwayAction.SavePreset ->
                    wsClient.saveAwayPreset(url, action.name, action.message)
                is com.example.continuumstudio.ui.dialog.AwayAction.DeletePreset ->
                    wsClient.deleteAwayPreset(url, action.id)
            }
            _awayError.value = refusal
        }
    }

    /**
     * Toggle hold mode on the server
     */
    fun toggleHoldMode() {
        viewModelScope.launch {
            connectionState.value.serverUrl.takeIf { it.isNotBlank() }?.let {
                wsClient.toggleHoldMode(it)
            }
        }
    }
    
    /**
     * Fetch dialog history
     */
    fun fetchHistory(limit: Int = 50) {
        viewModelScope.launch {
            connectionState.value.serverUrl.takeIf { it.isNotBlank() }?.let {
                wsClient.fetchHistory(it, limit)
            }
        }
    }
    
    /**
     * Reinvoke a historical dialog
     */
    fun reinvokeDialog(historyItem: com.example.continuumstudio.data.HistoryItem) {
        viewModelScope.launch {
            connectionState.value.serverUrl.takeIf { it.isNotBlank() }?.let {
                wsClient.reinvokeDialog(it, historyItem)
            }
        }
    }
    
    /**
     * Fetch the dialog queue
     */
    fun fetchQueue() {
        viewModelScope.launch {
            connectionState.value.serverUrl.takeIf { it.isNotBlank() }?.let {
                wsClient.fetchQueue(it)
            }
        }
    }
    
    /**
     * Switch to a specific queued dialog by index
     */
    fun switchToQueuedDialog(queueIndex: Int) {
        viewModelScope.launch {
            connectionState.value.serverUrl.takeIf { it.isNotBlank() }?.let { serverUrl ->
                val success = wsClient.switchToQueuedDialog(serverUrl, queueIndex)
                if (success) {
                    showToast("Switched to queued dialog")
                } else {
                    showToast("Failed to switch dialog")
                }
            }
        }
    }
    
    /**
     * Toggle the queue drawer open/closed
     */
    fun setQueueDrawerOpen(open: Boolean) {
        wsClient.setQueueDrawerOpen(open)
    }
    
    /**
     * Toggle queue drawer
     */
    fun toggleQueueDrawer() {
        val currentState = dialogState.value.isQueueDrawerOpen
        wsClient.setQueueDrawerOpen(!currentState)
    }
    
    /**
     * Manually trigger a ping to measure latency
     */
    fun pingServer() {
        wsClient.sendPing()
    }

    /**
     * Send a test notification to verify notifications work
     */
    fun testNotification() {
        showToast("Test notification sent!")
        // This will be implemented in MainActivity to call the notification service
    }

    /**
     * Execute a quick action on the Synapsix daemon
     * @param action The action name (e.g., "start_cursor", "start_android", "start_godot")
     * @param args Optional arguments for the action
     * @param onResult Callback with the result
     */
    fun executeAction(
        action: String,
        args: List<String> = emptyList(),
        onResult: (com.example.continuumstudio.network.ActionResult) -> Unit = {}
    ) {
        viewModelScope.launch {
            connectionState.value.serverUrl.takeIf { it.isNotBlank() }?.let { serverUrl ->
                val result = wsClient.executeAction(serverUrl, action, args)
                onResult(result)
                if (result.success) {
                    showToast("Action '$action' executed")
                } else {
                    showToast("Action failed: ${result.error ?: "Unknown error"}")
                }
            } ?: run {
                showToast("Not connected to server")
                onResult(com.example.continuumstudio.network.ActionResult(
                    success = false,
                    error = "Not connected to server"
                ))
            }
        }
    }

    /**
     * Render a diagram (Mermaid or D2) to SVG
     * @param diagramType "mermaid" or "d2"
     * @param content The diagram source code
     * @param theme "dark" or "light"
     * @param onResult Callback with the SVG result or error
     */
    fun renderDiagram(
        diagramType: String,
        content: String,
        theme: String = "dark",
        onResult: (com.example.continuumstudio.network.DiagramRenderResult) -> Unit
    ) {
        viewModelScope.launch {
            connectionState.value.serverUrl.takeIf { it.isNotBlank() }?.let { serverUrl ->
                val result = wsClient.renderDiagram(serverUrl, diagramType, content, theme)
                onResult(result)
            } ?: run {
                onResult(com.example.continuumstudio.network.DiagramRenderResult(
                    success = false,
                    error = "Not connected to server"
                ))
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        // Stops this surface's speech but leaves the shared player alone: the
        // notification service may still be speaking to the car.
        ttsHelper.shutdown()
        wsClient.disconnect()
    }

    companion object {
        private const val TAG = "DialogViewModel"

        /**
         * How many dialog ids to remember as read.
         *
         * Only needs to cover dialogs in flight across a reconnect, so this is
         * small on purpose.
         */
        private const val MAX_READ_TRACKED = 24
    }
}

