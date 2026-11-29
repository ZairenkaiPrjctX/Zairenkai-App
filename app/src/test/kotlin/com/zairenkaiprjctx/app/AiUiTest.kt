// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 ZairenkaiPrjctX contributors
package com.zairenkaiprjctx.app

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.zairenkaiprjctx.app.design.ThemeMode
import com.zairenkaiprjctx.app.design.ThemeSettings
import com.zairenkaiprjctx.app.design.ZairenkaiTheme
import com.zairenkaiprjctx.app.ui.ai.AI_CAPABILITY
import com.zairenkaiprjctx.app.ui.ai.AiScreen
import com.zairenkaiprjctx.app.ui.ai.AiTurn
import com.zairenkaiprjctx.app.ui.ai.AiViewModel
import com.zairenkaiprjctx.app.ui.ai.ApprovalState
import com.zairenkaiprjctx.integration.core.CoreOperation
import com.zairenkaiprjctx.integration.core.FasProfileName
import com.zairenkaiprjctx.integration.model.Availability
import com.zairenkaiprjctx.integration.model.AvailabilityState
import com.zairenkaiprjctx.integration.model.Privilege
import com.zairenkaiprjctx.integration.model.Provider
import com.zairenkaiprjctx.integration.registry.CapabilityRecord
import com.zairenkaiprjctx.integration.registry.RegistrySnapshot
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * The AI screen over the real native resolver, the App's own AI fixtures and a stand-in device:
 * there is no model or runtime to stand in for. Every recorded Core submit is asserted directly.
 */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = ZairenkaiApplication::class)
class AiUiTest {
    @get:Rule
    val compose = createComposeRule()

    private fun host() = CapturedAiHost()

    private fun snapshot(state: AvailabilityState) = RegistrySnapshot(
        listOf(CapabilityRecord(AI_CAPABILITY, "Zairenkai Local AI", "", Provider("ZairenkaiPrjctX/Zairenkai-App", null, "App-owned intent engine"), Privilege.STANDARD, Availability(state, "probe reason"))),
        refreshing = false, refreshedAtMs = 0,
    )

    private fun show(vm: AiViewModel, state: AvailabilityState) = compose.setContent {
        ZairenkaiTheme(ThemeSettings(ThemeMode.LIGHT, dynamicColor = false)) { AiScreen(vm, snapshot(state), PaddingValues(0.dp)) {} }
    }

    @Test
    fun aQuestionBecomesACoreDryRunThatOnlyTheUserCanApply() {
        val host = host()
        val vm = AiViewModel(host = host, io = Dispatchers.Unconfined)
        show(vm, AvailabilityState.NOT_VERIFIED)
        compose.onNodeWithText("Ask Zairenkai…").performTextInput("Ubah profil FAS ke performance")
        compose.onNodeWithContentDescription("Send").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        val turns = vm.transcript.value
        assertEquals(listOf("User", "Assistant", "Approval"), turns.map { it::class.simpleName })
        val approval = turns.last() as AiTurn.Approval
        assertEquals("fas.set_profile", approval.title)
        assertEquals("profile: performance", approval.summary)
        assertEquals(listOf(CoreOperation.FasSetProfile(FasProfileName.PERFORMANCE) to true), host.device.submits)
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Needs your approval"))
        compose.onNodeWithText("Approve").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(ApprovalState.APPLIED, (vm.transcript.value.last() as AiTurn.Approval).state)
        assertEquals(CoreOperation.FasSetProfile(FasProfileName.PERFORMANCE) to false, host.device.submits.last())
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Applied and verified by Core."))
    }

    @Test
    fun aReadOnlyToolShowsWhatItFound() {
        val vm = AiViewModel(host = host(), io = Dispatchers.Unconfined)
        show(vm, AvailabilityState.NOT_VERIFIED)
        vm.send("Kenapa HP saya panas?")
        compose.waitForIdle()
        val tool = vm.transcript.value.filterIsInstance<AiTurn.Tool>().single()
        assertEquals("thermal.snapshot", tool.name)
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Hottest sensor"))
        compose.onNodeWithText("41.0 °C (cpu-0)").assertExists()
    }

    @Test
    fun anUnknownQuestionRunsNoToolAndChangesNothing() {
        val host = host()
        val vm = AiViewModel(host = host, io = Dispatchers.Unconfined)
        show(vm, AvailabilityState.NOT_VERIFIED)
        vm.send("Apa kabar ibu kota?")
        compose.waitForIdle()
        assertTrue(vm.transcript.value.any { it is AiTurn.Assistant && it.clarification.isNotBlank() })
        assertFalse(vm.transcript.value.any { it is AiTurn.Tool })
        assertTrue(host.device.submits.isEmpty())
    }

    @Test
    fun withoutTheAppAssetsNothingIsAskedAndNoDownloadExists() {
        val vm = AiViewModel(host = CapturedAiHost(engineUnavailable = true), io = Dispatchers.Unconfined)
        show(vm, AvailabilityState.INITIALIZATION_FAILED)
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("The App-owned intelligence assets could not be loaded", substring = true))
        compose.onNodeWithText("The local engine is not ready. The quick questions above open the relevant screen.").assertExists()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Why is my phone hot?"))
        compose.onNodeWithText("Why is my phone hot?").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertTrue(vm.transcript.value.isEmpty())
    }
}
