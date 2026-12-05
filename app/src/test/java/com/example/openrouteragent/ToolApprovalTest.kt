package com.example.openrouteragent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolApprovalTest {
    private fun approval(name: String, asksUser: Boolean = false, savesSettings: Boolean = false) =
        ToolApproval("d1", name, "{}", "", asksUser, savesSettings)

    @Test
    fun plainToolCallsCanBeAllowedForTheRun() {
        assertTrue(approval("web_fetch").canAllowForRun)
    }

    @Test
    fun questionsSettingsChangesAndCalendarAlwaysAsk() {
        assertFalse(approval("ask_user", asksUser = true).canAllowForRun)
        assertFalse(approval("update_settings", savesSettings = true).canAllowForRun)
        assertFalse(approval("calendar").canAllowForRun)
    }
}
