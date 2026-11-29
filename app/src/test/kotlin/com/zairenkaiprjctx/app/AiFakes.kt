// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 ZairenkaiPrjctX contributors
package com.zairenkaiprjctx.app

import com.zairenkaiprjctx.app.ui.ai.LocalAiHost
import com.zairenkaiprjctx.integration.ai.AiDevice
import com.zairenkaiprjctx.integration.ai.AiEngineInfo
import com.zairenkaiprjctx.integration.ai.AiToolRegistry
import com.zairenkaiprjctx.integration.ai.Fact
import com.zairenkaiprjctx.integration.ai.FactKey
import com.zairenkaiprjctx.integration.ai.LocalAgent
import com.zairenkaiprjctx.integration.ai.NativeIntentCatalog
import com.zairenkaiprjctx.integration.ai.NativeIntentResolver
import com.zairenkaiprjctx.integration.ai.ToolOutcome
import com.zairenkaiprjctx.integration.core.ActionResult
import com.zairenkaiprjctx.integration.core.CoreCall
import com.zairenkaiprjctx.integration.core.CoreOperation
import com.zairenkaiprjctx.integration.core.Decision
import java.io.File

/** A stand-in device: fixed readings, and a Core that allows and applies; it records every submit. */
internal class StandInDevice : AiDevice {
    val submits = mutableListOf<Pair<CoreOperation, Boolean>>()

    override fun read(toolId: String) = ToolOutcome.Completed(listOf(Fact(FactKey.HOTTEST, "41.0 °C (cpu-0)"), Fact(FactKey.ZONES, "12/14")))

    override fun submit(op: CoreOperation, dryRun: Boolean): CoreCall<ActionResult> {
        submits += op to dryRun
        return CoreCall.Ok(ActionResult("r", if (dryRun) "planned" else "applied", Decision("allow", "user", emptyList(), "1"), message = "read back performance"))
    }
}

/**
 * The real native agent over the App-owned fixtures (byte copies of the packaged tools.json and
 * intents.json). There is no model, runtime or generated answer to stand in for.
 */
internal class CapturedAiHost(
    val device: StandInDevice = StandInDevice(),
    private val engineUnavailable: Boolean = false,
) : LocalAiHost {
    private fun copy(name: String) = File("../integration-core/src/test/resources/contracts/intelligence", name).readText()
    private val registry = AiToolRegistry.parse(copy("tools.json"))
    private val catalog = NativeIntentCatalog.parse(copy("intents.json"), registry)
    private val agent = LocalAgent(registry, NativeIntentResolver(catalog), device)

    override val engine = if (engineUnavailable) null else AiEngineInfo(catalog.intents.size, registry.tools.size, "test")
    override fun agent() = agent
    override suspend fun refreshAvailability() = Unit
}
