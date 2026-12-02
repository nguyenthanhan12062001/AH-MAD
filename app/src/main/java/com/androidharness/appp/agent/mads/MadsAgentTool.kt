package com.androidharness.appp.agent.mads

import com.androidharness.appp.tools.Schema
import com.androidharness.appp.tools.Tool
import com.androidharness.appp.tools.ToolContext
import com.androidharness.appp.tools.ToolResult
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/** One worker call requested by the PM model, not by a deterministic planner. */
data class MadsDelegateRequest(
    val agent: MadsAgentId,
    val task: String,
    val context: String = "",
    val files: List<String> = emptyList(),
    val revisionRound: Int = 0,
)

typealias MadsDelegateHandler = suspend (MadsDelegateRequest) -> MadsAgentResult

/**
 * Tool exposed only to the PM run. The PM model decides whether to call it,
 * which role to call, and what to hand off. Worker execution still goes through
 * the existing AgentEngine via [MadsDelegateHandler].
 */
class MadsAgentTool(
    private val delegate: MadsDelegateHandler,
) : Tool {
    override val name = "mads_delegate"
    override val description =
        "Delegate a bounded task to one AH-MADS worker. Call this only after analysing the request; " +
        "for simple chat answer directly and do not call it. Available agents: ANALYST, ARCHITECT, " +
        "DEVELOPER, CODE_REVIEWER. The worker gets only the task and context you pass, never the full " +
        "chat history. Return exactly one verdict from CODE_REVIEWER (PASS, FAIL, NEEDS REVISION or " +
        "UNVERIFIED); if the verdict blocks the work, delegate a focused revision to DEVELOPER and " +
        "re-review. You are the only agent that answers the user."
    override val parametersSchema = Schema.obj(
        mapOf(
            "agent" to Schema.string("One of ANALYST, ARCHITECT, DEVELOPER, CODE_REVIEWER."),
            "task" to Schema.string("The concrete, self-contained worker task."),
            "context" to Schema.string("Pruned facts the worker needs; no full transcript."),
            "files" to Schema.array(Schema.string("File path in scope."), "Optional files this task may edit."),
            "revision_round" to Schema.integer("1 for a revision after a blocking review, else 0."),
        ),
        required = listOf("agent", "task"),
    )
    // Orchestration itself is read-only; worker writes keep their own permission gates.
    override val isReadOnly = true

    override suspend fun execute(args: kotlinx.serialization.json.JsonObject, ctx: ToolContext): ToolResult {
        val rawAgent = args["agent"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val agent = parseAgent(rawAgent)
        if (agent == null) {
            return ToolResult(false, "Unknown MADS agent: $rawAgent. Use ANALYST, ARCHITECT, DEVELOPER or CODE_REVIEWER.")
        }
        if (agent == MadsAgentId.PROJECT_MANAGER) {
            return ToolResult(false, "PM cannot delegate to itself. Answer the user directly.")
        }
        val task = args["task"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (task.isBlank()) return ToolResult(false, "mads_delegate requires a task.")
        val context = args["context"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val files = args["files"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotBlank) }
            .orEmpty()
        val revisionRound = args["revision_round"]?.jsonPrimitive?.intOrNull ?: 0

        val result = delegate(
            MadsDelegateRequest(
                agent = agent,
                task = task,
                context = context,
                files = files,
                revisionRound = revisionRound,
            ),
        )
        val output = buildString {
            appendLine("${agent.displayName}: ${result.status.name}")
            if (result.artifacts.isNotEmpty()) appendLine("Files: ${result.artifacts.distinct().joinToString()}")
            appendLine("Result: ${result.summaryForPm}")
            if (result.conflicts.isNotEmpty()) appendLine("Conflicts: ${result.conflicts.joinToString { it.path }}")
        }.trim()
        return ToolResult(ok = result.status != MadsAgentResultStatus.FAILED, output = output)
    }

    private fun parseAgent(raw: String): MadsAgentId? {
        if (raw.isBlank()) return null
        val normalized = raw.uppercase().trim().replace('-', '_').replace(' ', '_')
        return MadsAgentId.entries.firstOrNull { it.name == normalized } ?: when (normalized) {
            "ANALYST" -> MadsAgentId.ANALYST
            "ARCHITECT" -> MadsAgentId.ARCHITECT
            "DEVELOPER", "DEV" -> MadsAgentId.DEVELOPER
            "CODE_REVIEWER", "REVIEWER", "REVIEW" -> MadsAgentId.CODE_REVIEWER
            else -> null
        }
    }
}
