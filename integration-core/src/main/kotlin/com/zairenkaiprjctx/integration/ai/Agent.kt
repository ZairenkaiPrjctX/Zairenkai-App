// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 ZairenkaiPrjctX contributors
package com.zairenkaiprjctx.integration.ai

import com.zairenkaiprjctx.integration.afid.AfidCatalog
import com.zairenkaiprjctx.integration.core.ActionResult
import com.zairenkaiprjctx.integration.core.CoreCall
import com.zairenkaiprjctx.integration.core.CoreClient
import com.zairenkaiprjctx.integration.core.CoreOperation
import com.zairenkaiprjctx.integration.core.FasProfileName
import com.zairenkaiprjctx.integration.core.TuningGpuGovernor
import com.zairenkaiprjctx.integration.core.TuningIoScheduler
import com.zairenkaiprjctx.integration.core.TuningReading
import com.zairenkaiprjctx.integration.ecosystem.OrganizationInventory
import com.zairenkaiprjctx.integration.fas.FasCall
import com.zairenkaiprjctx.integration.fas.FasClient
import com.zairenkaiprjctx.integration.registry.RegistrySnapshot
import com.zairenkaiprjctx.integration.thermaltools.ThermalToolsClient
import com.zairenkaiprjctx.integration.thermaltools.ThermalToolsResult
import com.zairenkaiprjctx.integration.zart.Obs
import com.zairenkaiprjctx.integration.zart.ZartClient
import com.zairenkaiprjctx.integration.zart.ZartResult
import kotlinx.serialization.json.JsonArray
import java.util.Locale

/** What a read-only tool found, keyed so the UI can label each value in the user's language. */
enum class FactKey {
    STATE, VERSION, CORE_API, REASONS, CAPABILITIES, AVAILABLE, OWNERS, MODULES, MODULE_HEALTH, AUDIT,
    HOTTEST, FRAMEWORK_STATUS, BATTERY, ZONES, RUNNING, ENABLED, PROFILE, FPS,
    TUNING_SOC, TUNING_CPU, TUNING_GPU, TUNING_MEMORY, TUNING_STORAGE,
    ART_VERSION, ART_MODULE, ART_ISA, PLATFORM, DEXOPT, CANDIDATES, VERIFIED,
    UPDATE_VERSION, UPDATE_STATE, SOC, SDK, ABI, CAPABILITY_IDS, PROVIDERS,
    REPOSITORIES, DETAIL, SETTINGS, STORAGE,
}

data class Fact(val key: FactKey, val value: String)

sealed interface ToolOutcome {
    data class Completed(val facts: List<Fact>) : ToolOutcome
    data class Failed(val detail: String) : ToolOutcome
}

/** Live App facts the native resolver may read. All lambdas are called at answer time, never cached. */
data class AiBuildFacts(val revisions: Map<String, String> = emptyMap())

data class AiUpdateFacts(val state: String, val version: String? = null)

data class AiPlatformFacts(
    val device: String, val soc: String, val sdk: String, val abi: String, val freeStorage: String,
)

data class DeviceContext(
    val registry: () -> RegistrySnapshot? = { null },
    val inventory: () -> OrganizationInventory? = { null },
    val build: () -> AiBuildFacts = { AiBuildFacts() },
    val afid: () -> AfidCatalog? = { null },
    val modules: () -> List<String> = { emptyList() },
    val updates: () -> AiUpdateFacts? = { null },
    val settings: () -> Map<String, String> = { emptyMap() },
    val platform: () -> AiPlatformFacts? = { null },
)

/** The device behind the registry's tools. Reads only; changes go to Core's submit. */
interface AiDevice {
    fun read(toolId: String): ToolOutcome
    fun submit(op: CoreOperation, dryRun: Boolean): CoreCall<ActionResult>
}

/** A system tool turned into a Core operation, with Core's dry-run decision (null if Core did not answer). */
data class ProposedChange(val call: AiCall, val op: CoreOperation, val verdict: String?, val rules: List<String>, val detail: String)

sealed interface AgentReply {
    data class Planned(val plan: AiPlan, val reads: List<Pair<AiCall, ToolOutcome>>, val changes: List<ProposedChange>, val refused: List<Pair<AiCall, String>>) : AgentReply
    data class Rejected(val reason: String) : AgentReply
}

sealed interface ChangeResult {
    data class Applied(val message: String) : ChangeResult
    data class Failed(val detail: String) : ChangeResult
}

/**
 * The Local AI turn owned by Zairenkai-App: a native resolver maps the request to typed calls from
 * the closed registry, read-only tools run, and system tools become Core dry runs. Nothing changes
 * until [apply] is called for a change the user approved, and only Core applies it.
 */
class LocalAgent(
    private val registry: AiToolRegistry,
    private val resolver: NativeIntentResolver,
    private val device: AiDevice,
) {
    fun handle(utterance: String): AgentReply {
        val resolution = resolver.resolve(registry, utterance)
        val plan = when (resolution) {
            is NativeResolution.Understood -> resolution.plan
            is NativeResolution.Unknown -> AiPlan(
                language = resolution.language, goal = "", confidencePercent = 0,
                calls = emptyList(), clarification = resolution.clarification,
            )
        }
        val reads = mutableListOf<Pair<AiCall, ToolOutcome>>()
        val changes = mutableListOf<ProposedChange>()
        val refused = mutableListOf<Pair<AiCall, String>>()
        for (call in plan.calls) {
            val tool = registry.get(call.tool) ?: continue
            when (tool.risk) {
                "read_only" -> reads += call to device.read(call.tool)
                "system" -> when (val op = operation(tool, call)) {
                    null -> refused += call to "no Core operation for ${tool.id}"
                    else -> changes += when (val d = device.submit(op, dryRun = true)) {
                        is CoreCall.Ok -> ProposedChange(
                            call, op, d.value.decision?.verdict,
                            d.value.decision?.rules.orEmpty().map { "${it.rule}: ${it.verdict} (${it.explanation})" }, d.value.message,
                        )
                        else -> ProposedChange(call, op, null, emptyList(), describe(d))
                    }
                }
                else -> refused += call to "${tool.id} is prohibited for the assistant"
            }
        }
        return AgentReply.Planned(plan, reads, changes, refused)
    }

    /** Applies a change the user approved, only if Core's dry run allowed it; Core verifies the result. */
    fun apply(change: ProposedChange): ChangeResult {
        if (change.verdict != "allow") return ChangeResult.Failed("Core did not allow this change")
        return when (val r = device.submit(change.op, dryRun = false)) {
            is CoreCall.Ok ->
                if (r.value.outcome in setOf("applied", "already_applied")) ChangeResult.Applied("${r.value.outcome}: ${r.value.message}")
                else ChangeResult.Failed("${r.value.outcome}: ${r.value.message}")
            else -> ChangeResult.Failed(describe(r))
        }
    }

    private fun operation(tool: AiTool, call: AiCall): CoreOperation? = when (tool.coreOperation) {
        "fas_set_profile" -> FasProfileName.fromWire(call.arguments["profile"])?.let { CoreOperation.FasSetProfile(it) }
        "fas_set_enabled" -> call.arguments["enabled"]?.toBooleanStrictOrNull()?.let { CoreOperation.FasSetEnabled(it) }
        "set_low_power_mode" -> call.arguments["enabled"]?.toBooleanStrictOrNull()?.let { CoreOperation.SetLowPowerMode(it) }
        "tuning_set_io_scheduler" -> TuningIoScheduler.fromWire(call.arguments["scheduler"])?.let { CoreOperation.TuningSetIoScheduler(it) }
        "tuning_set_gpu_governor" -> TuningGpuGovernor.fromWire(call.arguments["governor"])?.let { CoreOperation.TuningSetGpuGovernor(it) }
        else -> null
    }

    companion object {
        fun describe(c: CoreCall<*>): String = when (c) {
            is CoreCall.Ok -> "ok"
            is CoreCall.Error -> "Core error ${c.code}: ${c.message}"
            CoreCall.NotInstalled -> "Core (zcored) is not installed"
            is CoreCall.Unreachable -> "Core is not answering: ${c.detail}"
            is CoreCall.NoRoot -> c.detail
            is CoreCall.Failed -> c.detail
        }
    }
}

/**
 * The App's closed read tools on real sources: Core, zfasd, zthermal and zart through the existing
 * root gate, plus facts the App already holds in memory (registry, AFID, modules, settings).
 */
class DeviceTools(
    private val core: CoreClient,
    private val fas: FasClient,
    private val zthermal: ThermalToolsClient,
    private val zart: ZartClient? = null,
    private val context: DeviceContext = DeviceContext(),
    private val packageName: String = "",
) : AiDevice {
    override fun read(toolId: String): ToolOutcome = when (toolId) {
        "core.health" -> when (val h = core.health()) {
            is CoreCall.Ok -> ToolOutcome.Completed(
                listOf(Fact(FactKey.STATE, h.value.state), Fact(FactKey.VERSION, h.value.version), Fact(FactKey.CORE_API, h.value.coreApi)) +
                    h.value.reasons.takeIf { it.isNotEmpty() }?.let { listOf(Fact(FactKey.REASONS, it.joinToString("; "))) }.orEmpty(),
            )
            else -> ToolOutcome.Failed(LocalAgent.describe(h))
        }
        "core.capabilities" -> when (val c = core.capabilities()) {
            is CoreCall.Ok -> {
                val available = c.value.filter { it.status == "read_write" || it.status == "read_only" }.map { "${it.id} (${it.status})" }
                ToolOutcome.Completed(listOf(
                    Fact(FactKey.CAPABILITIES, c.value.size.toString()),
                    Fact(FactKey.AVAILABLE, available.joinToString(", ").ifEmpty { "-" }),
                    Fact(FactKey.OWNERS, c.value.map { "${it.id}: ${it.owner}" }.distinct().joinToString("; ").take(500).ifEmpty { "-" }),
                ))
            }
            else -> ToolOutcome.Failed(LocalAgent.describe(c))
        }
        "core.modules" -> when (val m = core.modules()) {
            is CoreCall.Ok -> ToolOutcome.Completed(listOf(
                Fact(FactKey.MODULES, m.value.size.toString()),
                Fact(FactKey.MODULE_HEALTH, m.value.joinToString("; ") { "${it.id}: ${it.health}${if (it.compatible) "" else " (incompatible)"}" }.take(500).ifEmpty { "-" }),
            ))
            else -> ToolOutcome.Failed(LocalAgent.describe(m))
        }
        "core.audit" -> when (val a = core.audit(25)) {
            is CoreCall.Ok -> ToolOutcome.Completed(listOf(Fact(
                FactKey.AUDIT,
                when (val value = a.value) {
                    is JsonArray -> "${value.size} records; " + value.take(5).joinToString("; ")
                    else -> value.toString()
                }.take(600).ifEmpty { "no audit records" },
            )))
            else -> ToolOutcome.Failed(LocalAgent.describe(a))
        }
        "fas.status" -> when (val f = fas.status()) {
            is FasCall.Ok -> ToolOutcome.Completed(
                listOfNotNull(
                    Fact(FactKey.RUNNING, f.value.running.toString()),
                    f.value.enabled?.let { Fact(FactKey.ENABLED, it.toString()) },
                    f.value.profile?.let { Fact(FactKey.PROFILE, it) },
                    f.value.displayableFps?.let { Fact(FactKey.FPS, "%.1f".format(Locale.ROOT, it)) },
                ),
            )
            FasCall.NotInstalled -> ToolOutcome.Failed("zfasd is not installed")
            is FasCall.Unreachable -> ToolOutcome.Failed("zfasd is not answering: ${f.detail}")
            is FasCall.Rejected -> ToolOutcome.Failed(f.message)
            is FasCall.NoRoot -> ToolOutcome.Failed(f.detail)
            is FasCall.Failed -> ToolOutcome.Failed(f.detail)
        }
        "thermal.snapshot" -> when (val t = zthermal.snapshot()) {
            is ThermalToolsResult.Ok -> {
                val s = t.value.summary
                ToolOutcome.Completed(
                    listOfNotNull(
                        s.hottest?.let { Fact(FactKey.HOTTEST, "%.1f °C (%s)".format(Locale.ROOT, it.millicelsius / 1000.0, it.name ?: it.source)) },
                        s.frameworkStatus?.let { Fact(FactKey.FRAMEWORK_STATUS, it) },
                        s.batteryMillicelsius?.let { Fact(FactKey.BATTERY, "%.1f °C".format(Locale.ROOT, it / 1000.0)) },
                        Fact(FactKey.ZONES, "${s.zonesValid}/${s.zones}"),
                    ),
                )
            }
            is ThermalToolsResult.Failed -> ToolOutcome.Failed(t.detail)
        }
        "tuning.telemetry" -> when (val t = core.tuning()) {
            is CoreCall.Ok -> {
                val v = t.value
                ToolOutcome.Completed(listOf(
                    Fact(FactKey.TUNING_SOC, "${v.soc.family}${v.soc.platformId?.let { " · $it" } ?: ""}; ${v.platform.vendor}"),
                    Fact(FactKey.TUNING_CPU, buildString {
                        append("load ").append(v.cpu.load.display())
                        append("; cores ").append(v.cpu.present.ids?.size?.toString() ?: v.cpu.present.display())
                        v.cpu.cores.firstOrNull()?.let { core ->
                            append("; core ").append(core.id).append(" ").append(core.curFreq.number?.let { "%.0f MHz".format(Locale.ROOT, it / 1000.0) } ?: core.curFreq.display())
                            append("; governor ").append(core.governor.display())
                        }
                    }),
                    Fact(FactKey.TUNING_GPU, "frequency ${v.gpu.curFreq.number?.let { "%.0f MHz".format(Locale.ROOT, it / 1_000_000.0) } ?: v.gpu.curFreq.display()}; governor ${v.gpu.governor.display()}; GPU thermal ${v.thermal.gpu.display()}"),
                    Fact(FactKey.TUNING_MEMORY, "used ${v.memory.used.bytesMiB()} MiB / total ${v.memory.total.bytesMiB()} MiB; available ${v.memory.available.bytesMiB()} MiB; swap used ${v.memory.swapUsed.bytesMiB()} MiB"),
                    Fact(FactKey.TUNING_STORAGE, v.storage.joinToString("; ") { "${it.device}: ${it.scheduler.display()}" }.ifBlank { "No storage scheduler readings were reported" }),
                ))
            }
            else -> ToolOutcome.Failed(LocalAgent.describe(t))
        }
        "art.inspect" -> {
            val client = zart ?: return ToolOutcome.Failed("zart is not packaged for this ABI")
            when (val r = client.inspect()) {
                is ZartResult.Ok -> {
                    val v = r.value
                    ToolOutcome.Completed(listOfNotNull(
                        Fact(FactKey.ART_VERSION, v.zartVersion),
                        v.selinuxContext.let { Fact(FactKey.PLATFORM, it.display()) },
                        Fact(FactKey.ART_MODULE, v.artModule.display { modules ->
                            modules.joinToString("; ") { it.versionName ?: it.modulePath ?: it.partition ?: "module" }
                        }),
                        Fact(FactKey.ART_ISA, v.isa.joinToString("; ") { "${it.abi} ${it.variant.display()}" }.ifEmpty { "-" }),
                    ))
                }
                is ZartResult.Failed -> ToolOutcome.Failed(r.detail)
            }
        }
        "art.dexopt_app" -> {
            val client = zart ?: return ToolOutcome.Failed("zart is not packaged for this ABI")
            if (packageName.isEmpty()) return ToolOutcome.Failed("no app package is available to inspect")
            when (val r = client.dexoptStatus(packageName)) {
                is ZartResult.Ok -> ToolOutcome.Completed(listOf(Fact(FactKey.DEXOPT, r.value.dexoptDisplay())))
                is ZartResult.Failed -> ToolOutcome.Failed(r.detail)
            }
        }
        "devicedb.candidates" -> {
            val catalog = context.afid()
            if (catalog == null) ToolOutcome.Failed("the AFID device catalog is not packaged")
            else ToolOutcome.Completed(listOf(
                Fact(FactKey.CANDIDATES, catalog.devices.size.toString()),
                Fact(FactKey.VERIFIED, catalog.devices.count { it.sourceUrl.startsWith("https://github.com/") }.toString() +
                    " (AFID labels every entry ${catalog.verification}; a candidate is not device support)"),
            ))
        }
        "system.modules" -> {
            val modules = context.modules()
            if (modules.isEmpty()) ToolOutcome.Failed("no system module catalog is available")
            else ToolOutcome.Completed(listOf(
                Fact(FactKey.MODULES, modules.size.toString()),
                Fact(FactKey.MODULE_HEALTH, modules.joinToString("; ").take(600)),
            ))
        }
        "updates.status" -> {
            val u = context.updates()
            if (u == null) ToolOutcome.Failed("update state is not available")
            else ToolOutcome.Completed(listOfNotNull(
                Fact(FactKey.UPDATE_STATE, u.state),
                u.version?.let { Fact(FactKey.UPDATE_VERSION, it) },
            ))
        }
        "platform.info" -> {
            val p = context.platform()
            if (p == null) ToolOutcome.Failed("platform facts are not available")
            else ToolOutcome.Completed(listOf(
                Fact(FactKey.PLATFORM, p.device), Fact(FactKey.SOC, p.soc),
                Fact(FactKey.SDK, p.sdk), Fact(FactKey.ABI, p.abi), Fact(FactKey.STORAGE, p.freeStorage),
            ))
        }
        "ecosystem.capabilities" -> {
            val snapshot = context.registry()
            if (snapshot == null || snapshot.records.isEmpty()) ToolOutcome.Failed("the capability registry is not loaded yet")
            else ToolOutcome.Completed(listOf(
                Fact(FactKey.CAPABILITY_IDS, snapshot.records.joinToString(", ") { it.id }.take(600)),
                Fact(FactKey.AVAILABLE, snapshot.records.count { it.availability.usable }.toString() + "/" + snapshot.records.size),
                Fact(FactKey.PROVIDERS, snapshot.records.map { it.provider.repository }.distinct().joinToString(", ").take(400)),
            ))
        }
        "ecosystem.inventory" -> {
            val inventory = context.inventory()
            if (inventory == null) ToolOutcome.Failed("the organization inventory is not packaged")
            else ToolOutcome.Completed(listOf(
                Fact(FactKey.REPOSITORIES, inventory.repositories.size.toString()),
                Fact(FactKey.DETAIL, inventory.repositories.joinToString("; ") { "${it.name}: ${it.integrationStatus}" }.take(600)),
                Fact(FactKey.VERSION, context.build().revisions.entries.joinToString("; ") { "${it.key}=${it.value}" }.take(400).ifEmpty { "-" }),
            ))
        }
        "settings.overview" -> {
            val settings = context.settings()
            if (settings.isEmpty()) ToolOutcome.Failed("no app preferences are available")
            else ToolOutcome.Completed(listOf(Fact(FactKey.SETTINGS, settings.entries.joinToString("; ") { "${it.key}: ${it.value}" }.take(600))))
        }
        else -> ToolOutcome.Failed("no executor for $toolId")
    }

    override fun submit(op: CoreOperation, dryRun: Boolean): CoreCall<ActionResult> = core.submit(op, dryRun)
}

/** An zart observation is shown from its own status; a missing value is never replaced by a guess. */
private fun <T> Obs<T>.display(): String = when (this) {
    is Obs.Value -> value.toString()
    is Obs.Missing -> "$status ($source)${detail.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""}"
}

private fun <T> Obs<T>.display(render: (T) -> String): String = when (this) {
    is Obs.Value -> render(value)
    is Obs.Missing -> "$status ($source)${detail.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""}"
}

private fun PackageDexoptDisplay(value: com.zairenkaiprjctx.integration.zart.PackageDexopt): String =
    value.primary.joinToString("; ") { file ->
        file.path + " [" + file.statuses.joinToString(", ") { "${it.isa}: ${it.status}" } + "]"
    }.ifEmpty { "no dexopt observations" }

private fun com.zairenkaiprjctx.integration.zart.Obs<com.zairenkaiprjctx.integration.zart.PackageDexopt>.dexoptDisplay(): String =
    when (this) {
        is Obs.Value -> PackageDexoptDisplay(value)
        is Obs.Missing -> "$status ($source)${detail.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""}"
    }

/** A failed reading is shown as a status, never as a guessed or stale numeric value. */
private fun TuningReading.display(): String = if (!ok) {
    status + detail?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
} else {
    text ?: number?.let { n -> if (unit == "percent" || unit == "celsius") "%.1f %s".format(Locale.ROOT, n, if (unit == "celsius") "°C" else "%") else "%.0f %s".format(Locale.ROOT, n, unit) }
        ?: long?.let { "$it $unit" } ?: ids?.joinToString(",") ?: "available"
}

private fun TuningReading.bytesMiB(): String = long?.let { "%.0f".format(Locale.ROOT, it / 1048576.0) }
    ?: number?.let { "%.0f".format(Locale.ROOT, it / 1048576.0) }
    ?: display()
