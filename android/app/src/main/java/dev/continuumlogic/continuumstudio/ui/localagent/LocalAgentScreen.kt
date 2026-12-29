package dev.continuumlogic.continuumstudio.ui.localagent

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.continuumlogic.continuumstudio.viewmodel.appSettingsDataStore
import dev.continuumlogic.continuumstudio.viewmodel.SettingsViewModel
import kotlinx.coroutines.flow.first
import dev.continuumlogic.continuumstudio.data.ChatConversation
import dev.continuumlogic.continuumstudio.data.ChatStore
import dev.continuumlogic.continuumstudio.data.ChatTurn
import dev.continuumlogic.continuumstudio.data.FleetDevice
import dev.continuumlogic.continuumstudio.data.FleetModel
import dev.continuumlogic.continuumstudio.data.SavedDoc
import java.io.File

/**
 * Where a local chat runs: which host, which model, how hard it thinks.
 *
 * The screen is organised around one idea: a **device** is a machine already serving a model, and
 * a **model** is weights with the flags they need. They are chosen separately because they fail
 * differently - a device can be offline while its model is fine, and a model can be absent from
 * one host and present on another.
 *
 * Models are grouped by base so a stock build and its obliterated counterpart sit side by side.
 * That pairing is the reason `lineage` exists, and showing them apart would hide the choice the
 * user actually wants to make.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalAgentScreen(
    viewModel: LocalAgentViewModel = viewModel(),
    modifier: Modifier = Modifier
) {
    val state by viewModel.state.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    var showHistory by remember { mutableStateOf(false) }
    var showDocs by remember { mutableStateOf(false) }

    // Give the ViewModel a place to persist conversations. Built here rather than injected
    // through a factory because the files dir needs a Context, and this is the only screen
    // that stores anything.
    LaunchedEffect(Unit) {
        viewModel.attachStore(
            ChatStore(File(context.filesDir, ChatStore.DIR_NAME))
        )
        viewModel.loadHistory()
    }

    // The gateway address is owned by Settings, so read it from the same DataStore rather than
    // threading it through navigation. Pointing the app at a different host must not need a
    // rebuild, and this screen is often where a wrong address first becomes obvious.
    //
    // Fall back to the shared default when the preference is absent OR blank. The ViewModel's own
    // default and SettingsViewModel.DEFAULT_LOCAL_AGENT_GATEWAY_URL are the same value today, but
    // relying on two copies drifting together is how this screen silently pointed at nothing:
    // an empty stored value used to skip setGateway entirely.
    LaunchedEffect(Unit) {
        val prefs = context.appSettingsDataStore.data.first()
        val configured = prefs[stringPreferencesKey("local_agent_gateway_url")]
        viewModel.setGateway(
            configured?.takeIf { it.isNotBlank() }
                ?: SettingsViewModel.DEFAULT_LOCAL_AGENT_GATEWAY_URL
        )
    }

    LaunchedEffect(state.toast) {
        state.toast?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.dismissToast()
        }
    }

    LaunchedEffect(Unit) { viewModel.refreshCatalog() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Local Agent") },
                actions = {
                    IconButton(onClick = { viewModel.refreshCatalog() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh catalogue")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = modifier
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (state.loading) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    }
                }
            }

            state.error?.let { err ->
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        )
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text("Cannot reach the gateway", fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(4.dp))
                            Text(err, fontSize = 12.sp)
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "The gateway is ${state.baseUrl}. It must be running on a host " +
                                    "your phone can reach over the tailnet.",
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }

            // Where to run
            item { SectionHeader("Run on", Icons.Default.Computer) }

            if (state.catalog?.devices.isNullOrEmpty() && !state.loading) {
                item {
                    Text(
                        "No devices are serving a model. Start a lane on a host, then refresh.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            items(state.catalog?.devices ?: emptyList(), key = { it.id }) { device ->
                DeviceRow(
                    device = device,
                    selected = state.selectedDeviceId == device.id,
                    onClick = { viewModel.selectDevice(device.id) }
                )
            }

            // Which model
            item { SectionHeader("Model", Icons.Default.SmartToy) }

            val groups = state.catalog?.byBase() ?: emptyMap()
            if (groups.isEmpty() && !state.loading) {
                item {
                    Text(
                        "No models in the catalogue. Set LOCAL_AGENT_MODELS on the gateway.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            groups.forEach { (base, models) ->
                item {
                    Text(
                        base,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
                items(models, key = { it.id }) { model ->
                    ModelRow(
                        model = model,
                        selected = state.selectedModelId == model.id,
                        onClick = { viewModel.selectModel(model.id) }
                    )
                }
            }

            // How hard it thinks
            item { SectionHeader("Depth", Icons.Default.Tune) }

            item {
                Column {
                    Text(
                        state.profileLabel(),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Slider(
                        value = state.slider.toFloat(),
                        onValueChange = { viewModel.setSlider(it.toInt()) },
                        valueRange = 0f..100f,
                        steps = 99
                    )
                    Text(
                        "Thinking only switches on at the very top. Below that it is invisible " +
                            "work that costs 30-60 s before the first word.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Ask
            item { SectionHeader("Ask", Icons.Default.Chat) }

            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = state.prompt,
                        onValueChange = { viewModel.setPrompt(it) },
                        placeholder = { Text("Ask the local model...", fontSize = 13.sp) },
                        modifier = Modifier.weight(1f),
                        maxLines = 4
                    )
                    Spacer(Modifier.width(8.dp))
                    FilledIconButton(
                        onClick = { viewModel.send() },
                        enabled = state.prompt.isNotBlank() && !state.sending
                    ) {
                        if (state.sending) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(Icons.Default.Send, contentDescription = "Send")
                        }
                    }
                }
            }

            // ---- conversation ----
            //
            // The prompt is drawn as a turn of its own. A history that shows only answers is
            // unreadable after two exchanges: you cannot tell what was asked, and re-asking a
            // useful question means retyping it.
            val turns = state.visibleTurns()
            if (turns.isNotEmpty()) {
                item {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        SectionHeader("Conversation", Icons.Default.Forum)
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { viewModel.saveCurrentAsDoc() }) {
                            Icon(
                                Icons.Default.BookmarkAdd,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("Save", fontSize = 12.sp)
                        }
                        TextButton(onClick = { viewModel.newConversation() }) {
                            Text("New", fontSize = 12.sp)
                        }
                    }
                }

                items(turns) { turn ->
                    ChatTurnCard(
                        turn = turn,
                        streaming = state.sending && turn == turns.last() && !turn.isUser,
                        onSave = { viewModel.saveTurnAsDoc(turn) },
                        onReuse = {
                            // Put the prompt back in the box: re-running a question against a
                            // different depth or model is the common follow-up.
                            if (turn.isUser) viewModel.setPrompt(turn.text)
                        }
                    )
                }
            }

            // ---- saved history and docs ----
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { showHistory = true }) {
                        Icon(
                            Icons.Default.History,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("History (${state.conversations.size})", fontSize = 12.sp)
                    }
                    TextButton(onClick = { showDocs = true }) {
                        Icon(
                            Icons.Default.Description,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("Docs (${state.docs.size})", fontSize = 12.sp)
                    }
                }
            }
        }
    }

    if (showHistory) {
        HistorySheet(
            conversations = state.conversations,
            onOpen = {
                viewModel.openConversation(it)
                showHistory = false
            },
            onDelete = { viewModel.deleteConversation(it) },
            onDismiss = { showHistory = false }
        )
    }

    if (showDocs) {
        DocsSheet(
            docs = state.docs,
            onDelete = { viewModel.deleteDoc(it) },
            onDismiss = { showDocs = false }
        )
    }
}

/** One turn, drawn as a chat bubble with the actions that are worth having on a phone. */
@Composable
private fun ChatTurnCard(
    turn: ChatTurn,
    streaming: Boolean,
    onSave: () -> Unit,
    onReuse: () -> Unit
) {
    val isUser = turn.isUser
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isUser) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            }
        )
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (isUser) "You" else (turn.model ?: "Assistant"),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.weight(1f))
                if (streaming) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(12.dp),
                        strokeWidth = 2.dp
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                turn.text.ifEmpty { "..." },
                fontFamily = if (isUser) FontFamily.Default else FontFamily.Monospace,
                fontSize = 13.sp
            )
            if (!streaming && turn.text.isNotBlank()) {
                Row {
                    if (isUser) {
                        TextButton(onClick = onReuse, contentPadding = PaddingValues(4.dp)) {
                            Text("Reuse", fontSize = 11.sp)
                        }
                    } else {
                        TextButton(onClick = onSave, contentPadding = PaddingValues(4.dp)) {
                            Text("Save as doc", fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}

/** Saved conversations, newest first. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistorySheet(
    conversations: List<ChatConversation>,
    onOpen: (String) -> Unit,
    onDelete: (String) -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            item {
                Text("Saved conversations", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            }
            if (conversations.isEmpty()) {
                item {
                    Text(
                        "Nothing saved yet. A conversation is kept as soon as you ask " +
                            "the first question.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            items(conversations) { chat ->
                Card(Modifier.fillMaxWidth()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(12.dp)
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                chat.title,
                                fontWeight = FontWeight.Medium,
                                fontSize = 13.sp,
                                maxLines = 2
                            )
                            Text(
                                "${chat.turns.size} turns",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = { onOpen(chat.id) }) { Text("Open") }
                        IconButton(onClick = { onDelete(chat.id) }) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "Delete",
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Documents the user asked to keep. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DocsSheet(
    docs: List<SavedDoc>,
    onDelete: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    ModalBottomSheet(onDismissRequest = onDismiss) {
        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            item {
                Text("Saved docs", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            }
            if (docs.isEmpty()) {
                item {
                    Text(
                        "Nothing saved. Use \"Save\" on a conversation or " +
                            "\"Save as doc\" on an answer.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            items(docs) { doc ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                doc.name,
                                fontWeight = FontWeight.Medium,
                                fontSize = 13.sp,
                                maxLines = 2,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = {
                                // Copy rather than share: the point is to move text into another
                                // app, and a share sheet in front of every save is friction.
                                val cm = context.getSystemService(
                                    android.content.Context.CLIPBOARD_SERVICE
                                ) as android.content.ClipboardManager
                                cm.setPrimaryClip(
                                    android.content.ClipData.newPlainText(doc.name, doc.content)
                                )
                            }) {
                                Icon(
                                    Icons.Default.ContentCopy,
                                    contentDescription = "Copy",
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            IconButton(onClick = { onDelete(doc.id) }) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = "Delete",
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                        Text(
                            doc.content,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 4,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(top = 10.dp, bottom = 2.dp)
    ) {
        Icon(
            icon,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.width(6.dp))
        Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    }
}

@Composable
private fun DeviceRow(device: FleetDevice, selected: Boolean, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            }
        )
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                if (selected) Icons.Default.CheckCircle else Icons.Default.Computer,
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(device.label, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Text(
                    device.summary,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                device.location,
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ModelRow(model: FleetModel, selected: Boolean, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            }
        )
    ) {
        Column(Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (selected) Icons.Default.CheckCircle else Icons.Default.Circle,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    model.label,
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f)
                )
                // Stock vs obliterated, stated plainly so the pair is legible at a glance.
                Badge(
                    text = if (model.isObliterated) "obliterated" else "stock",
                    color = if (model.isObliterated) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    }
                )
            }
            if (model.notes.isNotBlank()) {
                Text(
                    model.notes,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 24.dp, top = 2.dp)
                )
            }
            Row(
                modifier = Modifier.padding(start = 24.dp, top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (model.sizeGib > 0f) {
                    Badge(
                        String.format("%.1f GiB", model.sizeGib),
                        MaterialTheme.colorScheme.surfaceVariant
                    )
                }
                if (model.context > 0) {
                    Badge("${model.context / 1024}K ctx", MaterialTheme.colorScheme.surfaceVariant)
                }
                if (model.mtp) Badge("MTP", MaterialTheme.colorScheme.surfaceVariant)
                // A model that is half speed on the Arc should say so rather than look identical
                // to a fast one; the user may not know why it crawled.
                if (model.isSlowOnArc) {
                    Badge("slow on Arc", MaterialTheme.colorScheme.errorContainer)
                }
                // Only shown when the gateway actually checked its own disk.
                when (model.present) {
                    false -> Badge("not downloaded", MaterialTheme.colorScheme.errorContainer)
                    null -> Badge("remote", MaterialTheme.colorScheme.surfaceVariant)
                    true -> {}
                }
            }
        }
    }
}

@Composable
private fun Badge(text: String, color: Color) {
    Box(
        modifier = Modifier
            .background(color, RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(text, fontSize = 9.sp, fontWeight = FontWeight.Medium)
    }
}
