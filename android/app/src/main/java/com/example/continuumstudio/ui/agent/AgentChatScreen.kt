package com.example.continuumstudio.ui.agent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.continuumstudio.data.AgentChat
import com.example.continuumstudio.data.ChatMessage
import com.example.continuumstudio.viewmodel.AgentChatViewModel

@Composable
fun AgentChatScreen(viewModel: AgentChatViewModel) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { viewModel.bind(ctx) }
    val state by viewModel.state.collectAsState()
    var draft by remember { mutableStateOf("") }
    var showSettings by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    // Follow the stream, not the history: scroll when the last message grows.
    val tail = state.messages.lastOrNull()
    LaunchedEffect(state.messages.size, tail?.content?.length, tail?.thinking?.length) {
        if (state.messages.isNotEmpty()) listState.scrollToItem(state.messages.lastIndex)
    }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Local agent", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            IconButton(onClick = { viewModel.clear() }) { Icon(Icons.Default.Delete, "Clear conversation") }
            IconButton(onClick = { showSettings = !showSettings }) { Icon(Icons.Default.Settings, "Gateway settings") }
        }

        if (showSettings) GatewaySettings(state.gatewayUrl, state.token, viewModel) { showSettings = false }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(AgentChat.profileLabel(state.slider), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(end = 8.dp))
            Slider(
                value = state.slider.toFloat(),
                onValueChange = { viewModel.setSlider(it.toInt()) },
                valueRange = 0f..100f,
                modifier = Modifier.weight(1f),
            )
            Text("Tools", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 6.dp))
            Switch(checked = state.tools, onCheckedChange = { viewModel.setTools(it) })
        }
        Text(
            "Fast answers directly. Deep thinks first, which is slower but better on hard questions.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().padding(vertical = 8.dp),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(state.messages) { MessageCard(it, streaming = state.busy && it === tail) }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("Ask about the fleet, the repos, usage...") },
                maxLines = 4,
            )
            if (state.busy) {
                IconButton(onClick = { viewModel.stop() }) { Icon(Icons.Default.Stop, "Stop") }
            } else {
                IconButton(onClick = { viewModel.send(draft); draft = "" }, enabled = draft.isNotBlank()) {
                    Icon(Icons.AutoMirrored.Filled.Send, "Send")
                }
            }
        }
    }
}

@Composable
private fun MessageCard(m: ChatMessage, streaming: Boolean) {
    val mine = m.role == "user"
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (mine) MaterialTheme.colorScheme.primaryContainer
            else if (m.failed) MaterialTheme.colorScheme.errorContainer
            else MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(Modifier.padding(10.dp)) {
            if (m.thinking.isNotBlank()) {
                Text(
                    "Thinking: " + m.thinking.takeLast(280),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }
            m.tools.forEach { AssistChip(onClick = {}, label = { Text(it, maxLines = 1) }, modifier = Modifier.padding(bottom = 4.dp)) }
            val shown = if (m.content.isBlank() && streaming) "..." else m.content
            Text(shown, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun GatewaySettings(url: String, token: String, vm: AgentChatViewModel, onClose: () -> Unit) {
    var u by remember(url) { mutableStateOf(url) }
    var t by remember(token) { mutableStateOf(token) }
    var err by remember { mutableStateOf<String?>(null) }
    Card(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(u, { u = it }, label = { Text("Gateway address") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                t, { t = it }, label = { Text("Token (optional)") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
            )
            err?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Button(onClick = { err = vm.saveGateway(u, t); if (err == null) onClose() }) { Text("Save") }
        }
    }
}
