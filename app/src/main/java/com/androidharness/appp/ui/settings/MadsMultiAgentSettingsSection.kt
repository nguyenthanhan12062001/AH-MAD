package com.androidharness.appp.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.androidharness.appp.AppContainer
import com.androidharness.appp.R
import com.androidharness.appp.agent.mads.MadsAgentId
import com.androidharness.appp.agent.mads.MadsMultiAgentSettings
import com.androidharness.appp.agent.mads.MadsTokenBudgetMode
import com.androidharness.appp.agent.mads.MadsTokenBudgetSettings
import com.androidharness.appp.data.AppSettings
import com.androidharness.appp.ui.settings.ModelOverrideSection
import kotlinx.coroutines.launch

/** Single additive Multi-Agent Settings group inside existing SettingsScreen. */
@Composable
internal fun MadsMultiAgentSettingsSection(container: AppContainer, settings: AppSettings) {
    val scope = rememberCoroutineScope()
    val mads = settings.madsMultiAgentSettings

    SettingsAnchor(R.string.settings_anchor_mads_multi_agent) {
        SettingsPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Multi-Agent Settings", style = MaterialTheme.typography.titleMedium)
                Text(
                    "5 agents; model riêng cho từng agent. Null/follow = dùng Provider System/Model Catalog hiện có; không hardcode model/endpoint/provider.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                MadsAgentId.all.forEach { agent ->
                    val binding = mads.bindingFor(agent)
                    ModelOverrideSection(
                        container = container,
                        settings = settings,
                        title = agent.displayName + " · model",
                        followLabel = R.string.settings_subagent_use_main,
                        description = "Provider + Model ID độc lập cho ${agent.displayName}. Reuse ModelPickerSheet/ModelCatalog.",
                        chooseLabel = R.string.settings_subagent_choose_model,
                        providerId = binding.providerId,
                        model = binding.modelId,
                        onSet = { providerId, model ->
                            container.settings.setMadsAgentModelBinding(agent, providerId, model)
                        },
                    )
                }

                Text("Token Budget", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MadsTokenBudgetMode.entries.forEach { mode ->
                        FilterChip(
                            selected = mads.tokenBudget.mode == mode,
                            onClick = { scope.launch { container.settings.setMadsTokenBudget(mads.tokenBudget.copy(mode = mode)) } },
                            label = { Text(mode.name) },
                        )
                    }
                }

                if (mads.tokenBudget.mode == MadsTokenBudgetMode.CUSTOM) {
                    val budget = mads.tokenBudget
                    MadsLongField("Tổng token tối đa / nhiệm vụ (0=không giới hạn)", budget.totalTaskMaxTokens) {
                        scope.launch { container.settings.setMadsTokenBudget(budget.copy(totalTaskMaxTokens = it)) }
                    }
                    MadsLongField("Token tối đa / Agent (0=không giới hạn)", budget.perAgentMaxTokens) {
                        scope.launch { container.settings.setMadsTokenBudget(budget.copy(perAgentMaxTokens = it)) }
                    }
                    MadsIntField("Số lần gọi model tối đa (0=không giới hạn)", budget.maxModelCalls) {
                        scope.launch { container.settings.setMadsTokenBudget(budget.copy(maxModelCalls = it)) }
                    }
                    MadsIntField("Số vòng trao đổi nội bộ tối đa (0=không giới hạn)", budget.maxInternalRounds) {
                        scope.launch { container.settings.setMadsTokenBudget(budget.copy(maxInternalRounds = it)) }
                    }
                    MadsIntField("Số lần sửa lại Reviewer tối đa (0=không giới hạn)", budget.maxRevisionRounds) {
                        scope.launch { container.settings.setMadsTokenBudget(budget.copy(maxRevisionRounds = it)) }
                    }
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
