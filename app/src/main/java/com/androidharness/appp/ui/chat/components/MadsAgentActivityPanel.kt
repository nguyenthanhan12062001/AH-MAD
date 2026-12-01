package com.androidharness.appp.ui.chat.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.androidharness.appp.agent.mads.MadsActivityStatus

/** Rendered inside the existing chat activity; no separate multi-agent screen. */
@Composable
internal fun MadsAgentActivityPanel(state: MadsAgentActivityUi?, modifier: Modifier = Modifier) {
    if (state == null) return
    Card(
        modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Multi-Agent (AH-MADS)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            state.overall.workspaceDisplayPath?.takeIf { it.isNotBlank() }?.let { path ->
                Text(
                    "Workspace: $path",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
            Text(
                state.overall.summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            state.overall.reviewerStatus?.let { Text("Reviewer: $it", style = MaterialTheme.typography.labelMedium) }
            if (state.overall.revisionRequested) {
                Text("request_revision: Reviewer -> Developer", style = MaterialTheme.typography.labelMedium)
            }

            if (state.overall.totalInputTokens > 0 || state.overall.totalOutputTokens > 0) {
                Text("Total tokens in=${state.overall.totalInputTokens} out=${state.overall.totalOutputTokens}",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            state.agents.forEach { agent ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(agent.displayName, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                        Text(agent.status.name, style = MaterialTheme.typography.labelSmall, color = colorFor(agent.status))
                    }
                    agent.currentTaskTitle?.takeIf { it.isNotBlank() }?.let {
                        Text("Task: $it", style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    agent.currentTaskId?.takeIf { it.isNotBlank() }?.let {
                        Text("task=$it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    agent.toolName?.takeIf { it.isNotBlank() }?.let {
                        Text("tool=$it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    agent.message?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    agent.resultForPm?.takeIf { it.isNotBlank() }?.let {
                        Text("Result -> PM: $it", style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    // Per-agent attribution: real model + usage, counted once per result.
                    if (agent.model.isNotBlank()) {
                        Text("model=${agent.model}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (agent.inputTokens > 0 || agent.outputTokens > 0) {
                        Text("tokens in=${agent.inputTokens} out=${agent.outputTokens} · calls=${agent.modelCalls}",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            if (state.communications.isNotEmpty()) {
                Text("Internal communication", style = MaterialTheme.typography.labelMedium)
                state.communications.forEach { comm ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("${comm.actionName}: ${comm.from} -> ${comm.to}", style = MaterialTheme.typography.labelSmall)
                        comm.taskId?.let {
                            Text("task=$it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(comm.content, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun colorFor(status: MadsActivityStatus): Color = when (status) {
    MadsActivityStatus.WAITING -> MaterialTheme.colorScheme.onSurfaceVariant
    MadsActivityStatus.QUEUED -> MaterialTheme.colorScheme.tertiary
    MadsActivityStatus.RUNNING -> MaterialTheme.colorScheme.primary
    MadsActivityStatus.COMPLETED -> MaterialTheme.colorScheme.secondary
    MadsActivityStatus.FAILED, MadsActivityStatus.CANCELLED -> MaterialTheme.colorScheme.error
}
