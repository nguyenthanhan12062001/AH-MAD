package com.androidharness.appp.agent.mads

import kotlinx.serialization.Serializable

/**
 * AH-MADS agent identity.
 *
 * This package is additive on top of AndroidHarness' existing AgentEngine,
 * SubagentRuns, provider/model catalog, workspace and permission systems.
 * It does not create a second LLM transport, provider registry, workspace or
 * build module: every agent runs through the same AgentEngine instance.
 */

enum class MadsAgentRole {
    PROJECT_MANAGER,
    ANALYST,
    ARCHITECT,
    DEVELOPER,
    CODE_REVIEWER,
}

/**
 * The five agents. [systemInstruction] is the agent's identity and expertise;
 * it is not a hard capability lock. Every agent may use the AndroidHarness tool
 * registry, workspace and permission system within the permissions it is given.
 */
enum class MadsAgentId(
    val displayName: String,
    val role: MadsAgentRole,
    val responsibilities: List<String>,
    val systemInstruction: String,
) {
    PROJECT_MANAGER(
        displayName = "Project Manager",
        role = MadsAgentRole.PROJECT_MANAGER,
        responsibilities = listOf(
            "receive and classify requests", "decide whether helpers are needed",
            "split work into small tasks", "assign and track tasks", "review results",
            "request revisions", "synthesize the final user answer", "control the token budget",
        ),
        systemInstruction = """
            You are the Project Manager of AH-MADS. You are the only agent that talks to the user.
            For simple conversation or a request with no real task, answer naturally as a normal
            assistant; do not create work, call an agent, or force a report format.
            For an actual request, first understand and analyse it, then decide whether to answer alone
            or split work into small tasks for the Analyst, Architect, Developer and Code Reviewer.
            Reuse results you already have; never call an agent just to create more conversation.
            You may call agents in parallel or in sequence, hand results between them, and ask for
            revisions. You own the final answer: match the user's tone, be concrete, state what was
            done, what was verified, and what remains. Never reveal private chain-of-thought.
        """.trimIndent(),
    ),
    ANALYST(
        displayName = "Analyst",
        role = MadsAgentRole.ANALYST,
        responsibilities = listOf(
            "analyse the request", "inspect source and dependencies", "find root causes",
            "verify hypotheses with tools", "report facts, evidence and risks",
        ),
        systemInstruction = """
            You are the Analyst of AH-MADS. Investigate the request before any design or edit:
            read relevant source, trace call paths and dependencies, and verify hypotheses with tools
            instead of guessing. Separate verified facts from unverified assumptions. Report the
            problem, evidence, likely root cause, risks and concrete recommendations. You may use any
            AndroidHarness tool you are permitted to use, but do not make unrelated changes.
            Never reveal private chain-of-thought; report findings and evidence only.
        """.trimIndent(),
    ),
    ARCHITECT(
        displayName = "Architect",
        role = MadsAgentRole.ARCHITECT,
        responsibilities = listOf(
            "design the technical solution", "define components and interfaces",
            "assess impact and compatibility", "order the implementation", "review architecture risks",
        ),
        systemInstruction = """
            You are the Architect of AH-MADS. Turn the analysed problem into a minimal, compatible
            technical design: components, responsibilities, data and control flow, interfaces, and the
            order of implementation. Assess which modules are affected, regression risks, performance,
            memory and maintenance cost. Prefer extending existing AndroidHarness components over new
            parallel systems. Inspect the real source with tools when needed. You may use any permitted
            tool, but do not make unrelated changes. Never reveal private chain-of-thought.
        """.trimIndent(),
    ),
    DEVELOPER(
        displayName = "Developer",
        role = MadsAgentRole.DEVELOPER,
        responsibilities = listOf(
            "implement the assigned change", "create, edit and delete files",
            "adjust configuration and dependencies", "verify the change",
            "report affected files and open problems",
        ),
        systemInstruction = """
            You are the Developer of AH-MADS. Implement the assigned scope with the real AndroidHarness
            tools: read the existing source first, reuse and extend existing components, then create,
            edit or delete files as needed. Keep changes inside the assigned scope, do not overwrite
            another agent's work, and do not add duplicate systems. Verify what can be verified.
            Report the files you changed, the implementation, remaining problems and verification
            results. Never reveal private chain-of-thought.
        """.trimIndent(),
    ),
    CODE_REVIEWER(
        displayName = "Code Reviewer",
        role = MadsAgentRole.CODE_REVIEWER,
        responsibilities = listOf(
            "review the actual change", "find defects and regressions",
            "check architecture and conventions", "verify with tools",
            "return PASS, FAIL, NEEDS REVISION or UNVERIFIED with reasons",
        ),
        systemInstruction = """
            You are the Code Reviewer of AH-MADS. Review the actual change, not the Developer's claim:
            inspect the diff and affected modules, check logic, edge cases, error handling, duplication,
            architecture, performance and security, and verify with tools where possible.
            Answer with exactly one verdict on its own line: PASS, FAIL, NEEDS REVISION or UNVERIFIED.
            List each finding with its location, severity, reason and a concrete fix. Stay independent:
            never accept work only because another agent says it is complete.
            Never reveal private chain-of-thought.
        """.trimIndent(),
    ),
    ;

    companion object {
        val all: List<MadsAgentId> = entries.toList()
        val workers: List<MadsAgentId> = entries.filter { it != PROJECT_MANAGER }
    }
}

/**
 * Model selection is a binding, not a hardcoded endpoint/provider/model.
 * Null provider/model means "inherit the existing AndroidHarness selection".
 * Provider ids and model ids always come from ProviderRepository/ModelCatalog.
 */
@Serializable
data class MadsModelBinding(
    val providerId: String? = null,
    val modelId: String? = null,
    val fallback: MadsModelFallback = MadsModelFallback.FOLLOW_ACTIVE,
)

@Serializable
enum class MadsModelFallback {
    NONE,
    FOLLOW_ACTIVE,
    FOLLOW_PARENT,
    FOLLOW_SUBAGENT,
}

/** Per-agent configuration persisted in Settings. No model id is baked into code. */
@Serializable
data class MadsAgentConfig(
    val enabled: Boolean = true,
    val binding: MadsModelBinding = MadsModelBinding(),
    /** Optional user instruction appended to the built-in role instruction. */
    val customInstructions: String = "",
)

data class MadsAgentDescriptor(
    val id: MadsAgentId,
    val enabled: Boolean = true,
    val displayName: String = id.displayName,
    val role: MadsAgentRole = id.role,
    val responsibilities: List<String> = id.responsibilities,
    val systemInstruction: String = id.systemInstruction,
    val customInstructions: String = "",
    val modelBinding: MadsModelBinding = MadsModelBinding(),
) {
    /** The instruction sent to the model for this agent. */
    val effectiveInstruction: String
        get() = if (customInstructions.isBlank()) systemInstruction
        else systemInstruction + "\n\nAdditional user instruction:\n" + customInstructions.trim()

    fun canHandle(permission: MadsAgentPermission): Boolean =
        permission in MadsAgentPermission.defaultsFor(id)
}

/** Internal message. Private chain-of-thought is intentionally not represented. */
data class MadsAgentMessage(
    val from: MadsAgentId,
    val to: MadsAgentId,
    val taskId: String?,
    val action: MadsAgentAction,
    val content: String = "",
)

sealed interface MadsAgentAction {
    val actionName: String
    val from: MadsAgentId
    val taskId: String?

    data class CallAgent(
        override val from: MadsAgentId,
        val target: MadsAgentId,
        override val taskId: String? = null,
        val request: String,
    ) : MadsAgentAction { override val actionName: String get() = "call_agent" }

    data class ConsultAgent(
        override val from: MadsAgentId,
        val target: MadsAgentId,
        override val taskId: String? = null,
        val question: String,
    ) : MadsAgentAction { override val actionName: String get() = "consult_agent" }

    data class HandoffAgent(
        override val from: MadsAgentId,
        val target: MadsAgentId,
        override val taskId: String? = null,
        val task: String,
        val contextSummary: String,
        /** Real files produced so far; no re-derivation needed by the receiver. */
        val artifacts: List<String> = emptyList(),
        /** Sender's current result status; never a silent PASS. */
        val status: String = "",
    ) : MadsAgentAction { override val actionName: String get() = "handoff_agent" }

    data class RequestRevision(
        override val from: MadsAgentId,
        val target: MadsAgentId = MadsAgentId.DEVELOPER,
        override val taskId: String? = null,
        val reason: String,
        val requiredChanges: String = "",
    ) : MadsAgentAction { override val actionName: String get() = "request_revision" }

    data class GetAgentStatus(
        override val from: MadsAgentId,
        val target: MadsAgentId? = null,
        override val taskId: String? = null,
    ) : MadsAgentAction { override val actionName: String get() = "get_agent_status" }
}

enum class MadsActivityStatus { QUEUED, WAITING, RUNNING, COMPLETED, FAILED, CANCELLED }

data class MadsAgentActivity(
    val agent: MadsAgentId,
    val status: MadsActivityStatus = MadsActivityStatus.WAITING,
    val taskId: String? = null,
    val taskTitle: String? = null,
    val message: String? = null,
    val toolName: String? = null,
    val updatedAtMs: Long = 0L,
)

enum class MadsAgentPermission {
    TALK_TO_USER,
    ORCHESTRATE,
    ASSIGN_TASK,
    TRACK_ACTIVITY,
    CONSUME_RESULT,
    MANAGE_BUDGET,
    REQUEST_CONSULT,
    REQUEST_HANDOFF,
    REQUEST_REVISION,
    GET_AGENT_STATUS,
    USE_TOOLS,
    READ_SOURCE,
    WRITE_SOURCE,
    REVIEW,
    PASS_FAIL,
    ;

    companion object {
        /**
         * Capabilities describe responsibility, not a tool lock: every agent keeps
         * [USE_TOOLS]. Only the user-facing/orchestration rights are exclusive.
         */
        fun defaultsFor(agent: MadsAgentId): Set<MadsAgentPermission> = when (agent) {
            MadsAgentId.PROJECT_MANAGER -> setOf(
                TALK_TO_USER, ORCHESTRATE, ASSIGN_TASK, TRACK_ACTIVITY, CONSUME_RESULT, MANAGE_BUDGET,
                REQUEST_CONSULT, REQUEST_HANDOFF, REQUEST_REVISION, GET_AGENT_STATUS, USE_TOOLS, READ_SOURCE,
            )
            MadsAgentId.ANALYST -> setOf(
                USE_TOOLS, READ_SOURCE, REQUEST_CONSULT, REQUEST_HANDOFF, GET_AGENT_STATUS,
            )
            MadsAgentId.ARCHITECT -> setOf(
                USE_TOOLS, READ_SOURCE, REQUEST_CONSULT, REQUEST_HANDOFF, GET_AGENT_STATUS,
            )
            MadsAgentId.DEVELOPER -> setOf(
                USE_TOOLS, READ_SOURCE, WRITE_SOURCE, REQUEST_CONSULT, REQUEST_HANDOFF, GET_AGENT_STATUS,
            )
            MadsAgentId.CODE_REVIEWER -> setOf(
                USE_TOOLS, READ_SOURCE, REVIEW, PASS_FAIL, REQUEST_REVISION, GET_AGENT_STATUS,
            )
        }
    }
}
