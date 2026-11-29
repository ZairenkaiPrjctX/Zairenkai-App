// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 ZairenkaiPrjctX contributors
package com.zairenkaiprjctx.integration.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Zairenkai's own Local AI: the App's native resolver maps a request to typed calls from its closed
 * registry (`assets/intelligence/tools.json`), then re-checks them here. The resolver's plan never
 * authorizes anything: read-only tools run, a system tool becomes a Core dry run that the user
 * approves, and anything else yields no action.
 */
class AiFormatException(message: String) : Exception(message)

/** A registered tool. Parameters are closed objects of string enums, the only shape the resolver emits. */
data class AiTool(
    val id: String,
    val description: String,
    /** `read_only`, `system` or `prohibited`, as the registry says. */
    val risk: String,
    /** The Core operation a system tool maps to (`fas_set_profile`), or null. */
    val coreOperation: String?,
    val parameters: Map<String, List<String>>,
    val required: Set<String>,
) {
    /** Problems with [arguments] against this tool's parameters; empty when they are valid. */
    fun argumentErrors(arguments: Map<String, String>): List<String> =
        arguments.keys.filter { it !in parameters }.map { "$id: unknown argument $it" } +
            required.filter { it !in arguments }.map { "$id: missing argument $it" } +
            arguments.filter { (k, v) -> k in parameters && v !in parameters.getValue(k) }.map { (k, v) -> "$id: $k=$v is not allowed" }
}

class AiToolRegistry(val tools: List<AiTool>) {
    fun get(id: String): AiTool? = tools.firstOrNull { it.id == id }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** Parses `tools.json`; a tool whose parameters are not a closed object of string enums is refused. */
        fun parse(text: String): AiToolRegistry {
            val arr = runCatching { json.parseToJsonElement(text) as JsonArray }.getOrElse { throw AiFormatException("tools.json is not a JSON array") }
            val tools = arr.map { e ->
                val o = e as? JsonObject ?: throw AiFormatException("a tool is not an object")
                val id = o.str("id")
                val p = o["parameters"] as? JsonObject ?: throw AiFormatException("$id: parameters missing")
                if (p.str("type") != "object" || (p["additionalProperties"] as? JsonPrimitive)?.content != "false") {
                    throw AiFormatException("$id: parameters must be a closed object")
                }
                val props = (p["properties"] as? JsonObject).orEmpty().mapValues { (k, v) ->
                    val values = ((v as? JsonObject)?.get("enum") as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                    if (v !is JsonObject || v.keys != setOf("enum") || values.isNullOrEmpty() || values.any { it == null }) {
                        throw AiFormatException("$id: parameter $k must be an enum of strings")
                    }
                    values.filterNotNull()
                }
                val required = (p["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet().orEmpty()
                if (!props.keys.containsAll(required)) throw AiFormatException("$id: a required parameter is not declared")
                val risk = o.str("risk")
                if (risk !in setOf("read_only", "system", "prohibited")) throw AiFormatException("$id: unknown risk $risk")
                AiTool(id, o.str("description"), risk, (o["core_operation"] as? JsonPrimitive)?.contentOrNull, props, required)
            }
            val dup = tools.groupBy { it.id }.filterValues { it.size > 1 }.keys
            if (dup.isNotEmpty()) throw AiFormatException("duplicate tool ids $dup")
            return AiToolRegistry(tools)
        }
    }
}

data class AiCall(val tool: String, val arguments: Map<String, String>)

/** The native resolver's answer once it passed every check: the engine's IntentPlan without identifiers. */
data class AiPlan(val language: String, val goal: String, val confidencePercent: Int, val calls: List<AiCall>, val clarification: String)

sealed interface PlanResult {
    data class Ok(val plan: AiPlan) : PlanResult
    data class Rejected(val reason: String) : PlanResult
}

/**
 * Re-checks the resolver's plan against the registry's closed schema (the second gate): exact
 * keys, bounded strings, registered tools, valid arguments. Anything else is rejected and
 * yields no action.
 */
object AiPlanParser {
    const val MAX_CALLS = 3
    const val MAX_TEXT = 200
    private val keys = setOf("language", "goal", "confidence_percent", "calls", "clarification")

    fun parse(registry: AiToolRegistry, raw: String): PlanResult {
        val o = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject ?: return PlanResult.Rejected("plan is not a JSON object")
        if (o.keys != keys) return PlanResult.Rejected("plan has keys ${o.keys.sorted()}")
        val language = o.string("language") ?: return PlanResult.Rejected("language is not a string")
        if (language !in setOf("id", "en", "other")) return PlanResult.Rejected("language $language is not allowed")
        val goal = o.string("goal")?.takeIf { it.codePointCount(0, it.length) <= MAX_TEXT } ?: return PlanResult.Rejected("goal is not a short string")
        val clarification = o.string("clarification")?.takeIf { it.codePointCount(0, it.length) <= MAX_TEXT }
            ?: return PlanResult.Rejected("clarification is not a short string")
        val conf = (o["confidence_percent"] as? JsonPrimitive)?.takeIf { !it.isString && it.content.all(Char::isDigit) }?.content?.toIntOrNull()
        if (conf == null || conf !in 0..100) return PlanResult.Rejected("confidence_percent is not an integer from 0 to 100")
        val calls = o["calls"] as? JsonArray ?: return PlanResult.Rejected("calls is not an array")
        if (calls.size > MAX_CALLS) return PlanResult.Rejected("more than $MAX_CALLS calls")
        val parsed = calls.map { c ->
            val co = c as? JsonObject ?: return PlanResult.Rejected("a call is not an object")
            if (co.keys != setOf("tool", "arguments")) return PlanResult.Rejected("a call has keys ${co.keys.sorted()}")
            val id = co.string("tool") ?: return PlanResult.Rejected("a call names no tool")
            val tool = registry.get(id) ?: return PlanResult.Rejected("unknown tool $id")
            val args = co["arguments"] as? JsonObject ?: return PlanResult.Rejected("$id: arguments is not an object")
            val values = args.mapValues { (_, v) -> (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return PlanResult.Rejected("$id: a non-string argument") }
            tool.argumentErrors(values).firstOrNull()?.let { return PlanResult.Rejected(it) }
            AiCall(id, values)
        }
        return PlanResult.Ok(AiPlan(language, goal.trim(), conf, parsed, clarification.trim()))
    }
}

private fun JsonObject.str(key: String): String =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw AiFormatException("missing string $key")

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
