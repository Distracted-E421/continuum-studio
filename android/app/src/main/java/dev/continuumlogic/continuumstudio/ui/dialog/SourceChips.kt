package dev.continuumlogic.continuumstudio.ui.dialog

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.continuumlogic.continuumstudio.data.AgentBadge
import dev.continuumlogic.continuumstudio.data.BadgeColors
import dev.continuumlogic.continuumstudio.data.MachineChip
import dev.continuumlogic.continuumstudio.data.RemoteSummary
import dev.continuumlogic.continuumstudio.data.ServerEndpoint

private val NeutralChip = Color(0xFF616161)

private fun colorOf(hex: String?): Color =
    BadgeColors.parseHexArgb(hex)?.let { Color(it) } ?: NeutralChip

/**
 * Where a dialog came from, in two differently coloured chips:
 *  - a solid MACHINE chip (which computer's daemon holds it), and
 *  - an outlined AGENT chip with a colour dot (which session asked).
 *
 * Different shapes as well as different colours, so the two are never confused when the colours
 * happen to be similar.
 */
@Composable
fun SourceChipsRow(machine: MachineChip?, agent: AgentBadge?, modifier: Modifier = Modifier) {
    if (machine == null && agent == null) return
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (machine != null) {
            val bg = colorOf(machine.colorHex)
            val fg = if (BadgeColors.prefersDarkText(bg.toArgb())) Color.Black else Color.White
            Text(
                text = machine.label.uppercase(),
                color = fg,
                fontSize = 12.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.8.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(bg)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
        val agentName = agent?.displayName?.takeIf { it.isNotBlank() } ?: agent?.id?.takeIf { it.isNotBlank() }
        if (agent != null && agentName != null) {
            val c = colorOf(agent.color)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .border(BorderStroke(1.5.dp, c), RoundedCornerShape(50))
                    .padding(horizontal = 10.dp, vertical = 3.dp),
            ) {
                Box(modifier = Modifier.size(10.dp).clip(CircleShape).background(c))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = agentName,
                    color = c,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

/**
 * Other machines that have a dialog waiting right now. Tapping one switches the app's single live
 * connection to it. Hidden when nothing is waiting elsewhere, so it costs no space normally.
 */
@Composable
fun OtherMachinesStrip(
    endpoints: List<ServerEndpoint>,
    activeIndex: Int,
    summaries: Map<String, RemoteSummary>,
    onSwitch: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val waiting = endpoints.withIndex()
        .filter { (i, ep) -> i != activeIndex && ep.enabled && (summaries[ep.url]?.waiting ?: 0) > 0 }
    if (waiting.isEmpty()) return
    Column(modifier = modifier.fillMaxWidth().background(Color(0xFF1C1C1C))) {
        waiting.forEach { (index, ep) ->
            val summary = summaries[ep.url] ?: return@forEach
            val chipColor = colorOf(
                summary.machine?.color ?: BadgeColors.machineColorHex(summary.machine?.name ?: ep.name)
            )
            val label = summary.machine?.name?.takeIf { it.isNotBlank() } ?: ep.name
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSwitch(index) }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(modifier = Modifier.size(10.dp).clip(CircleShape).background(chipColor))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "${label.uppercase()} has ${summary.waiting} waiting",
                    color = chipColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Text("Switch", color = Color(0xFFBDBDBD), fontSize = 12.sp)
            }
        }
    }
}
