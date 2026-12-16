package com.example.continuumstudio.ui.dialog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.example.continuumstudio.data.AwayDuration
import com.example.continuumstudio.data.AwaySnapshot
import com.example.continuumstudio.data.formatAwayRemaining

/** What the Away Mode panel asks of the app. The daemon decides; the app only relays. */
sealed class AwayAction {
    /** Re-read the daemon's state (used when the panel opens). */
    data object Refresh : AwayAction()
    data class SetActive(val on: Boolean, val message: String, val minutes: Int) : AwayAction()
    /** Send an edited message while Away Mode is already on. */
    data class ApplyMessage(val message: String) : AwayAction()
    data class SavePreset(val name: String, val message: String) : AwayAction()
    data class DeletePreset(val id: String) : AwayAction()
}

/**
 * The Away Mode panel: pick or edit the message agents receive while you cannot answer, choose
 * when it should switch itself off, and turn it on or off.
 *
 * Away Mode overrides hold mode: every dialog is answered with the message instead of waiting.
 */
@Composable
fun AwayDialog(
    away: AwaySnapshot?,
    error: String?,
    onAction: (AwayAction) -> Unit,
    onDismiss: () -> Unit,
) {
    val active = away?.active == true
    // The text being edited. Seeded from the daemon once, then owned by the owner's typing so
    // a refresh from the daemon cannot replace words half-written.
    var message by remember(away == null) { mutableStateOf(away?.message.orEmpty()) }
    // Default to 8 hours, not "until I switch it off": an unattended switch that forgets to end
    // itself is the worse failure.
    var duration by remember { mutableStateOf(AwayDuration.HOUR_8) }
    var presetName by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (active) "Away mode is ON" else "Away mode",
                color = if (active) Color(0xFFFF9800) else Color.Unspecified,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "While on, agents get this message instead of waiting for you, and keep " +
                        "working. It overrides hold mode.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (error != null) {
                    Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }

                // Saved messages. Wrapping rows rather than a horizontal scroller: a phone held
                // in one hand in the dark should show every choice at once.
                val presets = away?.presets.orEmpty()
                if (presets.isNotEmpty()) {
                    Text("Saved messages", style = MaterialTheme.typography.labelMedium)
                    presets.chunked(2).forEach { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            pair.forEach { p ->
                                FilterChip(
                                    selected = message == p.message,
                                    onClick = { message = p.message },
                                    label = { Text(p.name) },
                                )
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = message,
                    onValueChange = { message = it },
                    label = { Text("Message to agents") },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )

                // Save the current text as a reusable preset.
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = presetName,
                        onValueChange = { presetName = it },
                        label = { Text("Save as") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        enabled = presetName.isNotBlank() && message.isNotBlank(),
                        onClick = {
                            onAction(AwayAction.SavePreset(presetName.trim(), message))
                            presetName = ""
                        },
                    ) { Text("Save") }
                }
                val selected = presets.firstOrNull { it.message == message }
                if (selected != null) {
                    TextButton(onClick = { onAction(AwayAction.DeletePreset(selected.id)) }) {
                        Text("Delete \"${selected.name}\"", color = MaterialTheme.colorScheme.error)
                    }
                }

                if (!active) {
                    Text("Switch itself off after", style = MaterialTheme.typography.labelMedium)
                    AwayDuration.entries.chunked(3).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { d ->
                                FilterChip(
                                    selected = duration == d,
                                    onClick = { duration = d },
                                    label = { Text(d.label) },
                                )
                            }
                        }
                    }
                }

                // Status.
                if (away != null) {
                    val bits = buildList {
                        if (away.active) {
                            val cap = away.maxReplies?.let { " of $it" }.orEmpty()
                            add("${away.replies} auto-replies$cap")
                            away.secondsLeft?.let { add("ends in ${formatAwayRemaining(it)}") }
                            if (away.holdMode) add("hold mode is on (Away overrides it)")
                        } else if (away.stoppedReason != null) {
                            add("switched itself off: ${away.stoppedReason} (${away.replies} auto-replies)")
                        }
                    }
                    if (bits.isNotEmpty()) {
                        Text(bits.joinToString("  |  "), style = MaterialTheme.typography.bodySmall)
                    }
                    away.recent.take(5).forEach {
                        Text("replied: ${it.title}", style = MaterialTheme.typography.labelSmall)
                    }
                } else if (error == null) {
                    Text("Contacting the dialog daemon...", style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(2.dp))
            }
        },
        confirmButton = {
            if (active) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (away?.message != message && message.isNotBlank()) {
                        OutlinedButton(onClick = { onAction(AwayAction.ApplyMessage(message)) }) {
                            Text("Apply message")
                        }
                    }
                    Button(
                        onClick = { onAction(AwayAction.SetActive(false, message, 0)) },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    ) { Text("Turn off") }
                }
            } else {
                Button(
                    enabled = message.isNotBlank() && away != null,
                    onClick = { onAction(AwayAction.SetActive(true, message, duration.minutes)) },
                ) { Text("Turn on") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
