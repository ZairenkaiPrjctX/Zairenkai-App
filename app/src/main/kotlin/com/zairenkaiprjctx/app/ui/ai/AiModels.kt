// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 ZairenkaiPrjctX contributors
package com.zairenkaiprjctx.app.ui.ai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zairenkaiprjctx.integration.ai.AgentReply
import com.zairenkaiprjctx.integration.ai.AiAnswerComposer
import com.zairenkaiprjctx.integration.ai.AiEngineInfo
import com.zairenkaiprjctx.integration.ai.ChangeResult
import com.zairenkaiprjctx.integration.ai.Fact
import com.zairenkaiprjctx.integration.ai.LocalAgent
import com.zairenkaiprjctx.integration.ai.ProposedChange
import com.zairenkaiprjctx.integration.ai.ToolOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * One entry of a Zairenkai AI conversation, shaped after the Local-AI contracts in Zairenkai-Sdk
 * (`IntentPlan`, `ToolInvocation`, `ActionPreview`, `UserApproval`): the App's native resolver only
 * ever produces typed tool requests from a closed registry; anything that changes the device is a
 * preview that Core checks and the user approves.
 */
sealed interface AiTurn {
    val id: String

    data class User(override val id: String, val text: String) : AiTurn

    /** The answer assembled from real tool output, plus the resolver's note when it could not act. */
    data class Assistant(override val id: String, val text: String, val clarification: String = "") : AiTurn

    /** A read-only tool the resolver asked for and what it found. */
    data class Tool(
        override val id: String,
        val name: String,
        val arguments: Map<String, String>,
        val status: ToolStatus,
        val facts: List<Fact> = emptyList(),
        val detail: String? = null,
    ) : AiTurn

    /** A device change the resolver proposed, with Core's dry-run decision, waiting for the user. */
    data class Approval(
        override val id: String,
        val title: String,
        val summary: String,
        val coreVerdict: String?,
        val rules: List<String>,
        val state: ApprovalState,
        val result: String? = null,
    ) : AiTurn

    /** The request could not be resolved safely: nothing was done. */
    data class Refusal(override val id: String, val reason: String) : AiTurn
}

enum class ToolStatus { RUNNING, COMPLETED, FAILED, REJECTED }

/** APPROVED means the user said yes; only Core's verified result may later say APPLIED. */
enum class ApprovalState { PENDING, APPROVED, REJECTED, APPLIED, FAILED }

/** What the AI screen needs from the app; [com.zairenkaiprjctx.app.AppContainer] provides it. */
interface LocalAiHost {
    val engine: AiEngineInfo?

    /** The native agent, or null when the App-owned assets could not be loaded. */
    fun agent(): LocalAgent?

    /** Re-probes `intelligence.analysis`, e.g. after the registry refreshes. */
    suspend fun refreshAvailability()
}

/**
 * The conversation with the App's native Local AI. Every turn comes from a checked plan, a tool's
 * real output or Core's decision; nothing is invented. No model file, download or import exists.
 */
class AiViewModel(
    initial: List<AiTurn> = emptyList(),
    private val host: LocalAiHost? = null,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val turns = MutableStateFlow(initial)
    val transcript: StateFlow<List<AiTurn>> = turns.asStateFlow()
    private val working = MutableStateFlow(false)

    /** True while the resolver is answering; one question at a time. */
    val busy: StateFlow<Boolean> = working.asStateFlow()
    val engine: AiEngineInfo? get() = host?.engine

    /** Each pending change with the agent that proposed it (applying needs Core, not the resolver). */
    private val changes = mutableMapOf<String, Pair<LocalAgent, ProposedChange>>()
    private var seq = 0
    private fun nextId(kind: String) = "$kind-${++seq}"

    fun send(text: String) {
        val agent = host?.agent() ?: return
        val question = text.trim()
        if (question.isEmpty() || working.value) return
        working.value = true
        turns.update { it + AiTurn.User(nextId("u"), question) }
        viewModelScope.launch(io) {
            try {
                val added: List<AiTurn> = try {
                    when (val r = agent.handle(question)) {
                        is AgentReply.Rejected -> listOf(AiTurn.Refusal(nextId("x"), r.reason))
                        is AgentReply.Planned -> buildList<AiTurn> {
                            add(AiTurn.Assistant(nextId("a"), AiAnswerComposer.compose(question, r), r.plan.clarification))
                            r.reads.forEach { (call, outcome) ->
                                add(
                                    when (outcome) {
                                        is ToolOutcome.Completed -> AiTurn.Tool(nextId("t"), call.tool, call.arguments, ToolStatus.COMPLETED, outcome.facts)
                                        is ToolOutcome.Failed -> AiTurn.Tool(nextId("t"), call.tool, call.arguments, ToolStatus.FAILED, detail = outcome.detail)
                                    },
                                )
                            }
                            r.refused.forEach { (call, why) -> add(AiTurn.Tool(nextId("t"), call.tool, call.arguments, ToolStatus.REJECTED, detail = why)) }
                            r.changes.forEach { c ->
                                val id = nextId("c")
                                changes[id] = agent to c
                                add(
                                    AiTurn.Approval(
                                        id, c.call.tool, c.call.arguments.entries.joinToString(", ") { "${it.key}: ${it.value}" },
                                        c.verdict, c.rules + listOfNotNull(c.detail.takeIf { it.isNotBlank() && it != "ok" }), ApprovalState.PENDING,
                                    ),
                                )
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    val indonesian = listOf("saya", "tolong", "hp", "suhu", "panas", "cek", "periksa", "ubah", "bisa", "kenapa", "berapa", "gimana")
                            .any { Regex("\\b$it\\b", RegexOption.IGNORE_CASE).containsMatchIn(question) }
                    val message = if (indonesian) "AI lokal mengalami kendala saat memproses permintaan. Coba lagi; tidak ada perubahan yang diterapkan."
                                  else "The local AI could not complete this request. Please try again; no change was applied."
                    listOf(AiTurn.Refusal(nextId("x"), message))
                }
                turns.update { it + added }
            } finally {
                working.value = false
            }
        }
    }

    /** Records the user's answer to a pending preview; an approval goes to Core, which applies and verifies it. */
    fun decide(id: String, approve: Boolean) {
        val pending = turns.value.firstOrNull { it.id == id } as? AiTurn.Approval ?: return
        if (pending.state != ApprovalState.PENDING) return
        setApproval(id) { it.copy(state = if (approve) ApprovalState.APPROVED else ApprovalState.REJECTED) }
        val (agent, change) = changes.remove(id) ?: return
        if (!approve) return
        viewModelScope.launch(io) {
            val r = try {
                agent.apply(change)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ChangeResult.Failed("Core could not verify this change. No success is reported; try again.")
            }
            setApproval(id) {
                when (r) {
                    is ChangeResult.Applied -> it.copy(state = ApprovalState.APPLIED, result = r.message)
                    is ChangeResult.Failed -> it.copy(state = ApprovalState.FAILED, result = r.detail)
                }
            }
        }
    }

    private fun setApproval(id: String, f: (AiTurn.Approval) -> AiTurn.Approval) {
        turns.update { list -> list.map { t -> if (t is AiTurn.Approval && t.id == id) f(t) else t } }
    }
}
