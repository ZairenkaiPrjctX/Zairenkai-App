// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 ZairenkaiPrjctX contributors
package com.zairenkaiprjctx.integration.ai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.text.Normalizer
import java.util.Locale

/**
 * The Zairenkai-owned intent catalog. It is generated from the capabilities the App actually
 * implements; it is not a language model and it never contains arbitrary text or shell input.
 * Every intent resolves to calls in the closed [AiToolRegistry].
 */
data class NativeIntent(
    val id: String,
    val goal: Map<String, String>,
    val calls: List<AiCall>,
    val examples: List<String>,
    val keywords: List<String>,
    val clarification: Map<String, String>,
    /** Which argument values the utterance may supply; all values must exist in the tool's enum. */
    val valueHints: Map<String, Map<String, List<String>>>,
) {
    fun goal(language: String): String = goal[language] ?: goal["en"] ?: goal.values.firstOrNull() ?: id
    fun clarification(language: String): String = clarification[language] ?: clarification["en"].orEmpty()
}

/** A parsed, validated native intent catalog. Unknown tools or values are refused at load time. */
class NativeIntentCatalog(val intents: List<NativeIntent>) {
    fun byId(id: String): NativeIntent? = intents.firstOrNull { it.id == id }

    companion object {
        private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

        /** Parses `intents.json`; every call is checked against the same closed registry as the agent. */
        fun parse(text: String, registry: AiToolRegistry): NativeIntentCatalog {
            val root = runCatching { json.parseToJsonElement(text) as JsonObject }
                .getOrElse { throw AiFormatException("intents.json is not a JSON object") }
            if ((root["schema"] as? JsonPrimitive)?.longOrNull != 1L) {
                throw AiFormatException("unsupported native intent schema")
            }
            val arr = root["intents"] as? JsonArray ?: throw AiFormatException("intents missing")
            val intents = arr.map { element ->
                val o = element as? JsonObject ?: throw AiFormatException("an intent is not an object")
                val id = string(o, "id")
                if (!id.matches(Regex("[a-z0-9_]{1,64}"))) throw AiFormatException("unsafe intent id $id")
                val goals = strings(o["goal"] as? JsonObject ?: throw AiFormatException("$id: goal missing"))
                val clarifications = strings(o["clarification"] as? JsonObject ?: throw AiFormatException("$id: clarification missing"))
                if (goals.isEmpty()) throw AiFormatException("$id: goal has no language")

                val calls = (o["calls"] as? JsonArray ?: throw AiFormatException("$id: calls missing")).map { c ->
                    val co = c as? JsonObject ?: throw AiFormatException("$id: a call is not an object")
                    val toolId = string(co, "tool")
                    val tool = registry.get(toolId) ?: throw AiFormatException("$id: unknown tool $toolId")
                    val args = (co["arguments"] as? JsonObject)?.entries?.associate { (k, v) ->
                        k to ((v as? JsonPrimitive)?.takeIf { it.isString }?.content
                            ?: throw AiFormatException("$id: $toolId argument $k is not a string"))
                    }.orEmpty()
                    // A required argument may be absent here: value_hints fill it from the
                    // utterance at resolve time. Only supplied values must be closed enums.
                    for ((argument, value) in args) {
                        if (argument !in tool.parameters) {
                            throw AiFormatException("$id: $toolId argument $argument is not declared")
                        }
                        if (value !in tool.parameters.getValue(argument)) {
                            throw AiFormatException("$id: $toolId $argument=$value is not allowed")
                        }
                    }
                    AiCall(toolId, args)
                }
                if (calls.isEmpty() || calls.size > AiPlanParser.MAX_CALLS) throw AiFormatException("$id: call count out of range")

                val hints = mutableMapOf<String, Map<String, List<String>>>()
                val hintsObject = o["value_hints"] as? JsonObject
                if (hintsObject != null) {
                    for ((argument, value) in hintsObject.entries) {
                        val allowed = calls.mapNotNull { registry.get(it.tool)?.parameters?.get(argument) }.firstOrNull()
                            ?: throw AiFormatException("$id: value hints for undeclared argument $argument")
                        val synonyms = value as? JsonObject ?: throw AiFormatException("$id: value hints are not objects")
                        val parsed = synonyms.entries.associate { (canonical, aliases) ->
                            if (canonical !in allowed) throw AiFormatException("$id: $argument=$canonical is not in the tool enum")
                            canonical to ((aliases as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty())
                        }
                        if (parsed.keys != allowed.toSet()) throw AiFormatException("$id: $argument needs a hint for every enum value")
                        hints[argument] = parsed
                    }
                }
                // An enum argument with no hints has no way to be filled from free text.
                for (call in calls) {
                    val tool = registry.get(call.tool)!!
                    for (argument in tool.required) {
                        if (argument !in call.arguments && argument !in hints) throw AiFormatException("$id: $argument has no value hints")
                    }
                }

                NativeIntent(
                    id = id,
                    goal = goals,
                    calls = calls,
                    examples = strings(o["examples"] as? JsonArray ?: throw AiFormatException("$id: examples missing")),
                    keywords = strings(o["keywords"] as? JsonArray ?: throw AiFormatException("$id: keywords missing")),
                    clarification = clarifications,
                    valueHints = hints,
                )
            }
            if (intents.isEmpty()) throw AiFormatException("intents.json has no intents")
            val duplicate = intents.groupBy { it.id }.filterValues { it.size > 1 }.keys
            if (duplicate.isNotEmpty()) throw AiFormatException("duplicate intent ids $duplicate")
            return NativeIntentCatalog(intents)
        }

        private fun string(o: JsonObject, key: String): String =
            (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw AiFormatException("missing string $key")

        private fun strings(o: JsonObject): Map<String, String> =
            o.entries.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { k to it } }.toMap()

        private fun strings(a: JsonArray): List<String> =
            a.mapNotNull { (it as? JsonPrimitive)?.takeIf { v -> v.isString }?.content }
    }
}

/** The word breaking the resolver and its tiny classifier use, so training and inference agree. */
internal object NativeText {
    private val separator = Regex("[^\\p{L}\\p{N}]+")
    private val writeWords = setOf(
        "set", "switch", "change", "enable", "disable", "apply", "activate", "deactivate", "turn",
        "ubah", "ganti", "aktifkan", "nonaktifkan", "matikan", "atur", "pasang", "hapus", "jalankan", "terapkan",
    )

    fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .let { separator.replace(it, " ").trim() }
        .replace(Regex("\\s+"), " ")

    fun tokens(normalized: String): List<String> = if (normalized.isEmpty()) emptyList() else normalized.split(' ')

    internal fun features(normalized: String): Set<String> {
        val t = tokens(normalized)
        return t.toSet() + t.zipWithNext { a, b -> "b:$a $b" }
    }

    fun isWriteRequest(normalized: String): Boolean = tokens(normalized).any { it in writeWords }

    fun languageOf(normalized: String): String {
        val words = tokens(normalized).toSet()
        val id = setOf("kenapa", "mengapa", "gimana", "bagaimana", "hp", "ponsel", "panas", "suhu", "baterai", "perangkat", "tolong", "saya", "aku", "aktif", "profil", "cek", "periksa", "ubah", "ganti", "sekarang", "berapa", "apakah", "yang", "untuk", "dengan", "tidak", "bisa", "memori", "penyimpanan", "kesehatan", "sistem", "izin", "modul", "pembaruan")
        val en = setOf("why", "what", "which", "how", "when", "where", "is", "are", "my", "phone", "device", "temperature", "battery", "current", "active", "profile", "check", "show", "tell", "please", "help", "does", "do", "can", "with", "and", "the", "of", "for", "status", "health", "system", "permission", "module", "update")
        val idCount = words.count { it in id }
        val enCount = words.count { it in en }
        return when {
            idCount > enCount -> "id"
            enCount > idCount -> "en"
            else -> "en"
        }
    }
}

/** The outcome of native understanding. [Unknown] produces no calls and never changes the device. */
sealed interface NativeResolution {
    data class Understood(val plan: AiPlan, val intentId: String) : NativeResolution
    data class Unknown(val language: String, val clarification: String) : NativeResolution
}

/**
 * A tiny in-memory classifier trained only from the App's [NativeIntentCatalog]. It ranks intents;
 * the closed tool registry and [AiPlanParser] still decide which calls, if any, may run. There is
 * no generated text, no free-form arguments and no model file.
 */
class NativeIntentResolver(private val catalog: NativeIntentCatalog) {
    private val models: List<IntentModel> = catalog.intents.map(::train)

    fun resolve(registry: AiToolRegistry, utterance: String): NativeResolution {
        val normalized = NativeText.normalize(utterance)
        if (normalized.isEmpty()) return unknown("en")
        val language = NativeText.languageOf(normalized)
        val query = NativeText.features(normalized)
        val write = NativeText.isWriteRequest(normalized)
        val ranked = models.map { model ->
            val matched = query.intersect(model.counts.keys)
            val exact = model.intent.examples.any { NativeText.normalize(it) == normalized }
            Ranked(
                model = model,
                exact = exact,
                matched = matched.size,
                score = score(model, matched, exact),
            )
        }.filter { r ->
            // A change request must never quietly become a read, and a read must not become a write.
            val writes = r.model.intent.calls.any { registry.get(it.tool)?.risk == "system" }
            writes == write
        }.sortedWith(compareByDescending<Ranked> { it.exact }.thenByDescending { it.score }.thenBy { it.model.intent.id })

        val best = ranked.firstOrNull()
        if (best == null || best.matched == 0 || (!best.exact && (best.matched < 2 || margin(ranked) < 1.2))) {
            return unknown(language)
        }
        val supplied = supplyValues(best.model.intent, normalized) ?: return NativeResolution.Unknown(
            language,
            if (language == "id") "Pilih salah satu nilai yang tersedia untuk perubahan ini; tidak ada perubahan yang dijalankan."
            else "Choose one of the available values for this change; nothing was applied.",
        )
        val calls = best.model.intent.calls.map { call ->
            val args = call.arguments.toMutableMap()
            for (argument in best.model.intent.valueHints.keys) {
                if (argument !in args) args[argument] = supplied.getValue(argument)
            }
            AiCall(call.tool, args)
        }
        val gap = margin(ranked)
        val confidence = when {
            best.exact -> 100
            gap >= 7 -> 92
            gap >= 4 -> 84
            else -> 72
        }
        val plan = checkedPlan(
            registry, language, best.model.intent.goal(language), calls,
            best.model.intent.clarification(language), confidence,
        ) ?: return unknown(language)
        return NativeResolution.Understood(plan, best.model.intent.id)
    }

    private fun unknown(language: String) = NativeResolution.Unknown(
        language,
        if (language == "id") "Pertanyaan ini belum cocok dengan kemampuan Zairenkai yang dikenal. Pilih salah satu contoh pertanyaan; tidak ada perubahan yang dijalankan."
        else "This request does not match a known Zairenkai capability. Try one of the example questions; nothing was changed.",
    )

    private fun checkedPlan(
        registry: AiToolRegistry, language: String, goal: String, calls: List<AiCall>, clarification: String, confidence: Int,
    ): AiPlan? {
        val raw = buildJsonObject {
            put("language", language)
            put("goal", goal.take(200))
            put("confidence_percent", confidence)
            put("calls", JsonArray(calls.map { call ->
                buildJsonObject {
                    put("tool", call.tool)
                    put("arguments", buildJsonObject { call.arguments.forEach { (k, v) -> put(k, v) } })
                }
            }))
            put("clarification", clarification.take(200))
        }.toString()
        // The native resolver produces no free text: it still passes the same second gate.
        return (AiPlanParser.parse(registry, raw) as? PlanResult.Ok)?.plan
    }

    private fun supplyValues(intent: NativeIntent, normalized: String): Map<String, String>? = buildMap {
        for ((argument, synonyms) in intent.valueHints) {
            val match = synonyms.entries.flatMap { (canonical, aliases) ->
                aliases.filter { it.isNotBlank() }.map { alias -> NativeText.normalize(alias) to canonical }
            }.sortedByDescending { it.first.length }.firstOrNull { (alias, _) ->
                Regex("(^| )${Regex.escape(alias)}( |$)").containsMatchIn(normalized)
            }
            if (match == null) return null
            put(argument, match.second)
        }
    }

    /** Closed synthetic examples: a matched rare feature counts more than a common one. */
    private fun score(model: IntentModel, matched: Set<String>, exact: Boolean): Double {
        val evidence = matched.sumOf { feature ->
            val documents = models.count { feature in it.counts }
            1.0 + (models.size - documents).toDouble() / (2.0 * models.size)
        }
        return evidence + if (exact) 12.0 else 0.0
    }

    private fun margin(ranked: List<Ranked>): Double =
        (ranked.firstOrNull()?.score ?: 0.0) - (ranked.getOrNull(1)?.score ?: 0.0)

    private fun train(intent: NativeIntent): IntentModel {
        val counts = mutableMapOf<String, Int>()
        val docs = intent.examples.map { NativeText.features(NativeText.normalize(it)) }.toMutableList()
        // Keywords are two synthetic documents, so they steer without drowning the examples.
        repeat(2) { docs += NativeText.features(NativeText.normalize(intent.keywords.joinToString(" "))) }
        for (doc in docs) for (feature in doc) counts[feature] = (counts[feature] ?: 0) + 1
        return IntentModel(intent, counts)
    }

    private data class IntentModel(val intent: NativeIntent, val counts: Map<String, Int>)
    private data class Ranked(val model: IntentModel, val exact: Boolean, val matched: Int, val score: Double)
}
