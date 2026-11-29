package com.example.openrouteragent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CrashLogTest {

    @Test
    fun reportNamesTheErrorAndWhereItWasThrown() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val error = IllegalStateException("Boom", IllegalArgumentException("Root cause"))
        val report = CrashLog.report(app, Thread.currentThread(), error)
        assertTrue(report.contains("IllegalStateException: Boom"))
        assertTrue(report.contains("Caused by: java.lang.IllegalArgumentException: Root cause"))
        assertTrue(report.contains("CrashLogTest"))
    }

    @Test
    fun savedReportIsReadOnceThenCleared() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        CrashLog.clear(app)
        assertNull(CrashLog.read(app))
        File(app.filesDir, "last_crash.txt").writeText("Saved report")
        assertEquals("Saved report", CrashLog.read(app))
        CrashLog.clear(app)
        assertNull(CrashLog.read(app))
    }
}
