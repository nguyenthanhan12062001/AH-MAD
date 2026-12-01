package com.androidharness.appp.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.androidharness.appp.AppContainer
import com.androidharness.appp.R
import com.androidharness.appp.agent.mads.MadsAgentId
import com.androidharness.appp.agent.mads.MadsMultiAgentSettings
import com.androidharness.appp.agent.mads.MadsResourceMode
import com.androidharness.appp.agent.mads.MadsTokenBudgetMode
import com.androidharness.appp.data.AppSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * One additive Multi-Agent Settings group inside the existing SettingsScreen.
 * Provider/model pickers reuse the normal ModelOverrideSection, so no second
 * model picker or provider registry exists.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MadsMultiAgentSettingsSection(container: AppContainer, settings: AppSettings) {
    val scope = rememberCoroutineScope()
    val mads = settings.madsMultiAgentSettings

    fun update(transform: (MadsMultiAgentSettings) -> MadsMultiAgentSettings) {
        scope.launch {
            // Re-read inside the coroutine: two fast toggles must not overwrite
            // each other with the same stale composition snapshot.
            val current = container.settings.settings.first().madsMultiAgentSettings
            container.settings.setMadsMultiAgentSettings(transform(current))
        }
    }

    SettingsAnchor(R.string.settings_anchor_mads_multi_agent) {
        SettingsPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.settings_mads_title), style = MaterialTheme.typography.titleMedium)
                        Text(
                            stringResource(R.string.settings_mads_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = mads.enabled,
                        onCheckedChange = { enabled -> update { it.copy(enabled = enabled) } },
                    )
                }

                MadsAgentId.all.forEach { agent ->
                    val config = mads.configFor(agent)
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(agent.displayName, style = MaterialTheme.typography.titleSmall)
                            Text(
                                agent.responsibilities.joinToString(" · ").take(160),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = config.enabled,
                            enabled = mads.enabled,
                            onCheckedChange = { enabled ->
                                update { it.withAgent(agent, it.configFor(agent).copy(enabled = enabled)) }
                            },
                        )
                    }
                    if (mads.enabled && config.enabled) {
                        val binding = config.binding
                        ModelOverrideSection(
                            container = container,
                            settings = settings,
                            title = stringResource(R.string.settings_mads_agent_model, agent.displayName),
                            followLabel = R.string.settings_subagent_use_main,
                            description = stringResource(R.string.settings_mads_model_description, agent.displayName),
                            chooseLabel = R.string.settings_subagent_choose_model,
                            providerId = binding.providerId,
                            model = binding.modelId,
                            onSet = { providerId, model ->
                                container.settings.setMadsAgentModelBinding(agent, providerId, model)
                            },
                        )
                    }
                }

                Text(stringResource(R.string.settings_mads_token_budget), style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(R.string.settings_mads_token_budget_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MadsTokenBudgetMode.entries.forEach { mode ->
                        FilterChip(
                            selected = mads.tokenBudget.mode == mode,
                            onClick = { update { it.copy(tokenBudget = it.tokenBudget.copy(mode = mode)) } },
                            label = { Text(mode.name) },
                        )
                    }
                }

                if (mads.tokenBudget.mode == MadsTokenBudgetMode.CUSTOM) {
                    val budget = mads.tokenBudget
                    MadsLongField(stringResource(R.string.settings_mads_total_tokens), budget.totalTaskMaxTokens) { value ->
                        update { it.copy(tokenBudget = budget.copy(totalTaskMaxTokens = value)) }
                    }
                    MadsLongField(stringResource(R.string.settings_mads_per_agent_tokens), budget.perAgentMaxTokens) { value ->
                        update { it.copy(tokenBudget = budget.copy(perAgentMaxTokens = value)) }
                    }
                    MadsIntField(stringResource(R.string.settings_mads_model_calls), budget.maxModelCalls) { value ->
                        update { it.copy(tokenBudget = budget.copy(maxModelCalls = value)) }
                    }
                    MadsIntField(stringResource(R.string.settings_mads_internal_rounds), budget.maxInternalRounds) { value ->
                        update { it.copy(tokenBudget = budget.copy(maxInternalRounds = value)) }
                    }
                    MadsIntField(stringResource(R.string.settings_mads_revision_rounds), budget.maxRevisionRounds) { value ->
                        update { it.copy(tokenBudget = budget.copy(maxRevisionRounds = value)) }
                    }
                }

                Text(stringResource(R.string.settings_mads_resources), style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MadsResourceMode.entries.forEach { mode ->
                        FilterChip(
                            selected = mads.resourceMode == mode,
                            onClick = { update { it.copy(resourceMode = mode) } },
                            label = { Text(mode.name) },
                        )
                    }
                }
                MadsIntField(
                    stringResource(R.string.settings_mads_concurrency),
                    mads.maxConcurrentAgents,
                ) { value ->
                    update { it.copy(maxConcurrentAgents = value.coerceIn(1, 5)) }
                }
            }
        }
    }
}

@Composable
private fun MadsLongField(label: String, value: Long, onChange: (Long) -> Unit) {
    OutlinedTextField(
        value = value.toString(),
        onValueChange = { text -> onChange(text.toLongOrNull()?.coerceAtLeast(0) ?: value) },
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
    )
}

@Composable
private fun MadsIntField(label: String, value: Int, onChange: (Int) -> Unit) {
    OutlinedTextField(
        value = value.toString(),
        onValueChange = { text -> onChange(text.toIntOrNull()?.coerceAtLeast(0) ?: value) },
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
    )
}
