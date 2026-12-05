package com.example.openrouteragent

import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.data.swarm.*
import com.example.openrouteragent.ui.swarm.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SwarmHandoverTest {
    @get:Rule val compose = createComposeRule()

    private fun result(type: String? = null, miniApp: Boolean = false, zip: Boolean = false, files: Boolean = true,
        report: String? = null, summary: String? = null, status: String = "COMPLETED", acceptance: String? = null,
        checks: DeliverableCheckReport? = null, ended: Boolean = true, source: String = "files") = SwarmResult("r", status = status, ended = ended, source = source,
        primary = "index.html".takeIf { files }, files = if (files) listOf(SwarmResultFile("index.html", 10)) else emptyList(),
        download = if (files) SwarmResultDownload("x", kind = if (zip) "zip" else "file") else null,
        deliverable = type?.let { Deliverable(it, acceptance = acceptance) }, miniApp = miniApp, report = report, summary = summary,
        checks = checks)

    @Test fun theNextStepComesFromWhatIsReallyThere() {
        assertEquals("There is nothing to open. Tap Continue to try again.", nextStep(result("miniapp", files = false), false))
        assertEquals("Tap Open mini app.", nextStep(result("miniapp", miniApp = true), true))
        assertEquals("Tap Add to mini apps. It runs offline on this phone.", nextStep(result("miniapp", miniApp = true), false))
        assertEquals("This run didn't produce a working mini app page. Tap Continue and ask the team to fix it.", nextStep(result("miniapp"), false))
        assertEquals("These are website files. Save zip and unpack it on a computer.", nextStep(result("website", zip = true), false))
        assertEquals("Tap Open to view the page.", nextStep(result("website"), false))
        assertEquals("These are code files. Save them and use them on a computer.", nextStep(result("code", zip = true), false))
        assertEquals("Tap Open for the main file, or Save zip for all of them.", nextStep(result("document", zip = true), false))
        assertEquals("Tap Open to read it.", nextStep(result(), false))
    }

    @Test fun continueIsOnlySuggestedWhenTheRunCanContinue() {
        assertEquals("There is nothing to open. Start a new swarm to try again.", nextStep(result(files = false), false, canContinue = false))
        assertEquals("This run didn't produce a working mini app page. Start a new swarm to try again.",
            nextStep(result("miniapp"), false, canContinue = false))
    }

    private fun check(kind: String, status: String = "passed") = DeliverableCheckResult(kind = kind, status = status)

    @Test fun theCheckedLineSaysWhatWasAndWasNotDone() {
        assertEquals("2 files exist · page follows mini app rules · nothing was run",
            checkedLine(DeliverableCheckReport(passed = 3, results = listOf(check("exists"), check("exists"), check("miniapp")))))
        assertEquals("1 of 2 files exist · page fails mini app rules · 0 of 1 JSON files parse · nothing was run",
            checkedLine(DeliverableCheckReport(failed = 3, passed = 1, results = listOf(check("exists"), check("exists", "failed"),
                check("miniapp", "failed"), check("json", "failed")))))
        assertEquals("1 file exists · 1 JSON file parses · 1 of 2 commands passed",
            checkedLine(DeliverableCheckReport(passed = 3, failed = 1, results = listOf(check("exists"), check("json"), check("command"), check("command", "failed")))))
        assertEquals("nothing was run", checkedLine(DeliverableCheckReport(skipped = 1, results = listOf(check("command", "skipped")))))
        assertEquals("Nothing was checked", checkedLine(null))
    }

    private fun show(result: SwarmResult, ended: Boolean = true, loading: Boolean = false, error: String? = null) = compose.setContent {
        OpenRouterAgentTheme {
            SwarmResultCard(SwarmResultState("r", result, loading = loading, error = error), ended, null, null, ResultActions({}, {}, {}, {}, {}))
        }
    }

    @Test fun aResultFromBeforeTheRunEndedIsNotHandedOver() {
        show(result("miniapp", ended = false, status = "RUNNING"))
        compose.onNodeWithText("Handover").assertDoesNotExist()
        compose.onNodeWithText("The team left no report.").assertDoesNotExist()
        compose.onNodeWithText("This is the result from before the run ended.").assertExists()
        compose.onNodeWithText("Retry").assertExists()
    }

    @Test fun theFinalResultBeingFetchedSaysSo() {
        show(result("miniapp", ended = false, status = "RUNNING"), loading = true)
        compose.onNodeWithText("Getting the final result…").assertExists()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test fun aFailedFinalFetchShowsItsErrorAndRetry() {
        show(result("miniapp", ended = false, status = "RUNNING"), error = "Couldn't load the result.")
        compose.onNodeWithText("Couldn't load the result.").assertExists()
        compose.onNodeWithText("Retry").assertExists()
        compose.onNodeWithText("Handover").assertDoesNotExist()
    }

    @Test fun aRunWithNoResultFilesSaysOnlyTheAnswerCanBeOpened() {
        val only = "The team wrote no result files. Tap Open to read its final answer."
        for (type in listOf("website", "code", "document", "data")) assertEquals(only, nextStep(result(type, source = "answer"), false))
        assertEquals("This run didn't produce a working mini app page. Tap Continue and ask the team to fix it.",
            nextStep(result("miniapp", source = "answer"), false))
    }

    @Test fun aMiniAppThatFailsTheRulesListsThemUnderTheNextStep() {
        show(result("miniapp", checks = DeliverableCheckReport(failed = 1,
            results = listOf(DeliverableCheckResult(kind = "miniapp", status = "failed", detail = "loads a script from another file")))))
        compose.onNodeWithText("Failed rules: loads a script from another file").assertExists()
    }

    @Test @Config(qualifiers = "w360dp-h640dp") fun aLongHandoverKeepsTheActionsOnASmallScreen() {
        val long = (1..60).joinToString(System.lineSeparator().takeLast(1)) { "Report line $it." }
        compose.setContent {
            OpenRouterAgentTheme {
                Column(Modifier.fillMaxSize()) {
                    Spacer(Modifier.height(130.dp)) // the screen's top bar and run bar
                    SwarmResultCard(SwarmResultState("r", result("miniapp", miniApp = true, report = long, acceptance = "It works. ".repeat(100))),
                        true, null, null, ResultActions({}, {}, {}, {}, {}))
                }
            }
        }
        compose.onNodeWithText("Add to mini apps").assertIsDisplayed()
        compose.onNodeWithText("Open").assertIsDisplayed()
        compose.onNodeWithText("Next step: Tap Add to mini apps", substring = true).assertIsDisplayed()
    }

    @Test fun anEndedRunHandsOverTheReportTheNextStepAndWhatWasNotTested() {
        val report = (1..8).joinToString(System.lineSeparator().takeLast(1)) { "Report line $it." }
        show(result("miniapp", miniApp = true, report = report, summary = "Report line 1.", acceptance = "Splits a bill."))
        compose.onNodeWithText("Handover").assertExists()
        compose.onNodeWithText("Report line 8.", substring = true).assertExists()
        compose.onNodeWithText("Next step: Tap Add to mini apps. It runs offline on this phone.").assertExists()
        compose.onNodeWithText("Done meant: Splits a bill. (not tested automatically)").assertExists()
        compose.onNodeWithText("Checked: Nothing was checked").assertExists()
        compose.onNodeWithText("Handover").performClick()
        compose.onNodeWithText("Report line 8.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Next step: Tap Add to mini apps. It runs offline on this phone.").assertExists()
    }

    @Test fun aRunWithNoReportSaysSo() {
        show(result("code", status = "ERROR", summary = "an old answer"))
        compose.onNodeWithText("The team left no report.").assertExists()
        compose.onNodeWithText("an old answer").assertDoesNotExist()
        compose.onNodeWithText("Done meant", substring = true).assertDoesNotExist()
    }

    @Test fun anOlderServerShowsItsPreviewAndSaysSo() {
        show(result(summary = "Short preview."))
        compose.onNodeWithText("Preview (update the server for the full report)").assertExists()
        compose.onNodeWithText("Short preview.").assertExists()
    }

    @Test fun aLiveRunHasNoHandover() {
        show(result("miniapp"), ended = false)
        compose.onNodeWithText("Handover").assertDoesNotExist()
    }
}
