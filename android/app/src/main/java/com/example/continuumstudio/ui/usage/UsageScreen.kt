package com.example.continuumstudio.ui.usage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.example.continuumstudio.data.UsageMeter
import com.example.continuumstudio.viewmodel.UsageViewModel

/** Green below 70, amber below 90, red above: the colour is the only thing a glance needs. */
fun usageSeverityColor(percent: Double): Color = when {
    percent >= 90.0 -> Color(0xFFDB4242)
    percent >= 70.0 -> Color(0xFFF2A900)
    else -> Color(0xFF2E9E4F)
}

@Composable
fun UsageScreen(viewModel: UsageViewModel) {
    val state by viewModel.state.collectAsState()

    // Poll only while this screen is on screen.
    DisposableEffect(Unit) {
        viewModel.startPolling()
        onDispose { viewModel.stopPolling() }
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Usage", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            IconButton(onClick = { viewModel.refresh() }) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh usage")
            }
        }
        state.error?.let {
            Text(
                it + if (state.view != null) ". Showing the last good numbers." else "",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        val view = state.view
        if (view == null) {
            Text(
                if (state.loading) "Loading..." else "No data yet.",
                style = MaterialTheme.typography.bodyMedium,
            )
            return@Column
        }
        view.context?.let { (name, pct) ->
            Meter(UsageMeter("Agent context", name, pct, "${pct.toInt()}% of the context window", null, false))
            Spacer(Modifier.height(8.dp))
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val grouped = view.meters.groupBy { it.group }
            grouped.forEach { (group, ms) ->
                item(key = "h-$group") {
                    Text(group, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
                }
                items(ms, key = { "$group/${it.label}" }) { Meter(it) }
            }
            if (view.meters.isEmpty()) {
                item { Text("The dashboard has no measured windows yet.", style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}

@Composable
private fun Meter(m: UsageMeter) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(Modifier.fillMaxWidth()) {
                Text(m.label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Text("${m.percent.toInt()}%", style = MaterialTheme.typography.bodyLarge)
            }
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { (m.percent / 100.0).toFloat() },
                modifier = Modifier.fillMaxWidth(),
                color = usageSeverityColor(m.percent),
            )
            Spacer(Modifier.height(6.dp))
            Text(m.detail, style = MaterialTheme.typography.bodySmall)
            m.resets?.let { Text("Resets $it", style = MaterialTheme.typography.bodySmall) }
            if (m.stale) {
                Text(
                    "Stale: the collector has not refreshed this recently",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}
