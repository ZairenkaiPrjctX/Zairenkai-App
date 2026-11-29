// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 ZairenkaiPrjctX contributors
package com.zairenkaiprjctx.integration.ai

import com.zairenkaiprjctx.integration.model.Availability
import com.zairenkaiprjctx.integration.model.AvailabilityState.INITIALIZATION_FAILED
import com.zairenkaiprjctx.integration.model.AvailabilityState.NOT_VERIFIED
import com.zairenkaiprjctx.integration.model.Privilege
import com.zairenkaiprjctx.integration.model.Provider
import com.zairenkaiprjctx.integration.registry.CapabilityRecord
import com.zairenkaiprjctx.integration.registry.ZairenkaiSubsystem

/** Everything the native Local AI needs, or why it could not be loaded from the App's assets. */
data class LocalAiAssets(
    val registry: AiToolRegistry,
    val intents: NativeIntentCatalog,
    val resolver: NativeIntentResolver,
)

/** What the AI screen shows about the App-owned engine; counts come from the assets, not a claim. */
data class AiEngineInfo(val intents: Int, val tools: Int, val revision: String?)

/**
 * `intelligence.analysis`: usable when the App's own intent catalog and closed tool registry load.
 * No model, native runner or user import is involved. It remains NOT_VERIFIED until exercised on
 * hardware: a successful asset load is not device validation.
 */
class IntelligenceSubsystem(
    private val assets: () -> Result<LocalAiAssets>,
    revision: String?,
) : ZairenkaiSubsystem {
    override val id = "intelligence"
    override val displayName = "Zairenkai Local AI"
    override val provider = Provider("ZairenkaiPrjctX/Zairenkai-App", revision, "App-owned intent catalog, native resolver, closed tool registry")

    override fun probe(): List<CapabilityRecord> {
        val availability = assets().fold(
            onSuccess = { ai ->
                Availability(
                    NOT_VERIFIED,
                    "Native resolver ready: ${ai.intents.intents.size} intents, ${ai.registry.tools.size} closed tools. No external model is used. Not validated on hardware yet.",
                )
            },
            onFailure = { Availability(INITIALIZATION_FAILED, "Local AI assets could not be loaded: ${it.message}") },
        )
        return listOf(
            CapabilityRecord(
                "intelligence.analysis", "Zairenkai Local AI",
                "Native offline intent engine over the App's closed tool registry; reads use live data, changes need Core and your approval",
                provider, Privilege.STANDARD, availability, listOf("ask", "inspect_tools"),
            ),
        )
    }
}
