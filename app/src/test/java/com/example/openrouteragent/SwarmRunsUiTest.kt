package com.example.openrouteragent

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.example.openrouteragent.data.swarm.*
import com.example.openrouteragent.ui.swarm.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Locale

/** The Runs library: runs on the server and replays saved on the phone (docs/superpowers/specs/2026-12-02-swarm-run-replay-design.md §4). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h1000dp")
class SwarmRunsUiTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val utc = ZoneOffset.UTC
    private var server: MockWebServer? = null

    @Before fun forgetOtherTestsViewModels() = forgetAndroidViewModelFactory()

    @After fun tearDown() {
        server?.shutdown()
        SwarmSession.resetForTests()
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "replays").deleteRecursively()
    }

    private fun at(day: Int, hour: Int, minute: Int) = ZonedDateTime.of(2026, 12, day, hour, minute, 0, 0, utc).toInstant().toEpochMilli()
    private fun item(id: String, goal: String, status: String = "COMPLETED", spent: Double = .512, agents: Int = 5,
        created: Long = at(3, 14, 5), updated: Long = created + 60_000) = RunListItem(id, goal, status, null, spent, created, updated, agents)

    private fun show(server: RunsSection, saved: RunsSection, onOpen: (RunSource) -> Unit = {}, onRetry: () -> Unit = {},
        onRefresh: () -> Unit = {}, onBack: () -> Unit = {}) = compose.setContent {
        OpenRouterAgentTheme { SwarmRunsContent(server, saved, onOpen, onRetry, onRefresh, onBack, zone = utc, locale = Locale.US) }
    }

    @Test fun runsScreenShowsBothSectionsAndStates() {
        val opened = mutableListOf<RunSource>()
        show(
            server = RunsSection.Ready(listOf(
                item("s1", "Design an oscillator", "RUNNING", spent = .1234, agents = 3),
                item("s2", "Write the manual", "ERROR", spent = 2.0, agents = 1, created = at(2, 9, 30)))),
            saved = RunsSection.Ready(listOf(
                item("p1", "Saved finished goal", spent = .75, agents = 4, created = at(1, 7, 0)),
                // Saved while it was still going: it keeps its old status, so the row says "as of", not "running".
                item("p2", "Saved live goal", "RUNNING", spent = .25, agents = 2, created = at(1, 8, 0), updated = at(1, 8, 45)))),
            onOpen = { opened += it })
        compose.onNodeWithText("On server").assertExists()
        compose.onNodeWithText("Saved on phone").assertExists()
        // Server rows: goal, status chip, date, spend and agent count.
        compose.onNodeWithText("Design an oscillator").assertExists()
        compose.onNodeWithText("Running").assertExists()
        compose.onNodeWithText("Dec 3, 2026 14:05 · $0.123 · 3 agents").assertExists()
        compose.onNodeWithText("Failed").assertExists()
        compose.onNodeWithText("Dec 2, 2026 09:30 · $2.000 · 1 agent").assertExists()
        // Saved rows.
        compose.onNodeWithText("Saved finished goal").assertExists()
        compose.onNodeWithText("Completed").assertExists()
        compose.onNodeWithText("Dec 1, 2026 07:00 · $0.750 · 4 agents").assertExists()
        compose.onNodeWithText("Unfinished").assertExists()
        compose.onNodeWithText("as of Dec 1, 2026 08:45 · $0.250 · 2 agents").assertExists()
        // Nothing is invented: no empty or error state on a loaded list.
        compose.onNodeWithText("No runs yet").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText("Design an oscillator").performClick()
        compose.onNodeWithText("Saved live goal").performClick()
        assertEquals(listOf(RunSource.Server("s1"), RunSource.Saved("p2")), opened)
    }

    @Test fun rowsAndRetryAreAtLeastAFingerTall() {
        show(RunsSection.Ready(listOf(item("s1", "Design an oscillator"))), RunsSection.Failed("Couldn't read the phone's replays."))
        compose.onNodeWithText("Design an oscillator").assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("Retry").assertHeightIsAtLeast(48.dp)
    }

    @Test fun loadingShowsPlaceholdersOnlyForTheSectionStillLoading() {
        show(RunsSection.Loading, RunsSection.Ready(listOf(item("p1", "Saved finished goal"))))
        compose.onNodeWithContentDescription("Loading runs from the server").assertExists()
        compose.onNodeWithText("Saved finished goal").assertExists()
        compose.onNodeWithText("No runs yet").assertDoesNotExist()
    }

    @Test fun emptyEverywhereSaysNoRunsYet() {
        show(RunsSection.Ready(emptyList()), RunsSection.Ready(emptyList()))
        compose.onNodeWithText("No runs yet").assertExists()
        compose.onNodeWithContentDescription("Loading runs from the server").assertDoesNotExist()
    }

    @Test fun anEmptySectionSaysSoWhileTheOtherOneHasRuns() {
        show(RunsSection.Ready(emptyList()), RunsSection.Ready(listOf(item("p1", "Saved finished goal"))))
        compose.onNodeWithText("No runs yet").assertDoesNotExist()
        compose.onNodeWithText("No runs on the server yet.").assertExists()
        compose.onNodeWithText("Saved finished goal").assertExists()
    }

    @Test fun aServerErrorKeepsSavedRunsAndOffersRetry() {
        var retries = 0
        show(RunsSection.Failed("Couldn't reach the swarm server. Check the connection, then try again."),
            RunsSection.Ready(listOf(item("p1", "Saved finished goal"))), onRetry = { retries++ })
        compose.onNodeWithText("Couldn't reach the swarm server. Check the connection, then try again.").assertExists()
        compose.onNodeWithText("Saved finished goal").assertExists()
        compose.onNodeWithText("No runs yet").assertDoesNotExist()
        compose.onNodeWithText("Retry").performClick()
        assertEquals(1, retries)
    }

    @Test fun anUnconfiguredServerSaysWhatToDoAndHasNothingToRetry() {
        show(RunsSection.NotConfigured, RunsSection.Ready(emptyList()))
        compose.onNodeWithText("Add your swarm dev secret in Swarm settings to see its runs here.").assertExists()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText("No runs yet").assertDoesNotExist()
    }

    @Test fun theSwarmTopBarHasARunsButtonAndAnExportReplayMenu() {
        var runs = 0; var exported = 0
        compose.setContent { OpenRouterAgentTheme { androidx.compose.foundation.layout.Row { SwarmReplayEntries(hasRun = true, onRuns = { runs++ }, onExport = { exported++ }) } } }
        compose.onNodeWithContentDescription("Runs").assertTouchHeightIsEqualTo(48.dp).performClick()
        assertEquals(1, runs)
        compose.onNodeWithText("Export replay").assertDoesNotExist()
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Export replay").assertIsEnabled().performClick()
        assertEquals(1, exported)
    }

    @Test fun exportReplayIsOffWithoutAnAttachedRun() {
        compose.setContent { OpenRouterAgentTheme { androidx.compose.foundation.layout.Row { SwarmReplayEntries(hasRun = false, onRuns = {}, onExport = {}) } } }
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Export replay").assertIsNotEnabled()
    }

    @Test fun backAndRefreshAreButtons() {
        var back = 0; var refresh = 0
        show(RunsSection.Ready(emptyList()), RunsSection.Ready(emptyList()), onBack = { back++ }, onRefresh = { refresh++ })
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Refresh runs").performClick()
        assertEquals(1, back); assertEquals(1, refresh)
    }

    @Test fun refreshIsOffWhileTheServerListIsLoading() {
        show(RunsSection.Loading, RunsSection.Ready(emptyList()))
        compose.onNodeWithContentDescription("Refresh runs").assertIsNotEnabled()
    }

    @Test fun dateAndCountsAreReadableAndExact() {
        assertEquals("Dec 3, 2026 14:05", formatRunTime(at(3, 14, 5), utc, Locale.US))
        assertEquals("Dec 3, 2026 09:07", formatRunTime(at(3, 9, 7), utc, Locale.US))
        assertEquals("1 agent", agentsLabel(1))
        assertEquals("0 agents", agentsLabel(0))
        assertEquals("12 agents", agentsLabel(12))
    }

    // --- loading the two lists ---

    @Test fun theLibraryKeepsSavedRunsWhenTheServerFails() = runBlocking {
        val library = RunsLibrary(fetchServer = { throw SwarmHttpException(503) }, readSaved = { listOf(item("p1", "Saved")) }, io = Dispatchers.Unconfined)
        library.loadAll()
        assertEquals(listOf("p1"), (library.saved.value as RunsSection.Ready).items.map { it.id })
        val failed = library.server.value as RunsSection.Failed
        assertTrue(failed.message, "503" in failed.message)
        assertTrue(failed.message, "try again" in failed.message.lowercase())
    }

    @Test fun theLibrarySaysWhenNoServerIsSetUp() = runBlocking {
        val library = RunsLibrary(fetchServer = { null }, readSaved = { emptyList() }, io = Dispatchers.Unconfined)
        library.loadAll()
        assertEquals(RunsSection.NotConfigured, library.server.value)
        assertEquals(RunsSection.Ready(emptyList()), library.saved.value)
    }

    @Test fun theLibraryIsLoadingExactlyWhileTheRequestIsInFlight() = runBlocking {
        val gate = CompletableDeferred<List<RunListItem>?>()
        val library = RunsLibrary(fetchServer = { gate.await() }, readSaved = { emptyList() }, io = Dispatchers.Unconfined)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { library.loadServer() }
        assertEquals(RunsSection.Loading, library.server.value)
        gate.complete(listOf(item("s1", "Server goal")))
        job.join()
        assertEquals(RunsSection.Ready(listOf(item("s1", "Server goal"))), library.server.value)
        // A refresh goes back to loading, and a failure ends it.
        val again = CompletableDeferred<List<RunListItem>?>()
        val failing = RunsLibrary(fetchServer = { again.await() }, readSaved = { emptyList() }, io = Dispatchers.Unconfined)
        val second = launch(start = CoroutineStart.UNDISPATCHED) { failing.loadServer() }
        assertEquals(RunsSection.Loading, failing.server.value)
        again.completeExceptionally(IOException("down"))
        second.join()
        assertTrue(failing.server.value is RunsSection.Failed)
    }

    @Test fun failureTextsNameTheNextStep() {
        assertTrue("dev secret" in runsFailureText(SwarmHttpException(401)))
        assertTrue("401" in runsFailureText(SwarmHttpException(401)))
        assertTrue("503" in runsFailureText(SwarmHttpException(503)))
        assertTrue("reach" in runsFailureText(IOException("Failed to connect")))
        assertTrue("replays" in runsFailureText(kotlinx.serialization.SerializationException("bad")))
    }

    // --- the real screen over the real loaders ---

    /** A saved replay on the phone and a swarm server (plain HTTP, for the test) that lists one run. */
    private fun prepareStores(): Pair<Application, MockWebServer> {
        val app = ApplicationProvider.getApplicationContext<Application>()
        SwarmSession.resetForTests()
        SwarmSession.storageFactory = { testAgentStorage(it as Application) }
        val mock = MockWebServer().also { server = it }
        mock.enqueue(MockResponse().setBody("""[{"id":"s1","goal":"Server goal","status":"COMPLETED","reason":null,"spent":0.5,"createdAt":1796259998568,"updatedAt":1796261727210,"agents":4}]"""))
        mock.start()
        // The app always talks to its own service; the test points that client at the mock instead.
        SwarmSession.clientFactory = { SwarmApiClient(SwarmServer(mock.url("/").toString(), it.secret)) }
        testAgentStorage(app).saveSwarmServer(SwarmServer(secret = "test-secret"))
        ReplayStore(File(app.filesDir, "replays")).save("p1", """{"format":"swarm-run-bundle"}""", item("p1", "Saved goal"))
        return app to mock
    }

    @Test fun theViewModelTheFrameworkBuildsReadsTheSavedReplaysAndTheServer() {
        val (_, mock) = prepareStores()
        val vm = androidx.lifecycle.ViewModelProvider(compose.activity)[RunsViewModel::class.java]
        val deadline = System.currentTimeMillis() + 10_000
        while (vm.server.value !is RunsSection.Ready || vm.saved.value !is RunsSection.Ready) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            Thread.sleep(10)
            if (System.currentTimeMillis() > deadline) throw AssertionError("The lists never loaded after ${mock.requestCount} request(s): server=${vm.server.value} saved=${vm.saved.value}")
        }
        assertEquals(listOf("s1"), (vm.server.value as RunsSection.Ready).items.map { it.id })
        assertEquals(listOf("p1"), (vm.saved.value as RunsSection.Ready).items.map { it.id })
    }

    @Test fun theScreenLoadsServerRunsAndSavedRuns() {
        val (app, mock) = prepareStores()
        var opened: RunSource? = null
        compose.setContent { OpenRouterAgentTheme { SwarmRunsScreen(onOpen = { opened = it }, onBack = {}) } }
        // The lists load on background threads and report back on the main looper, which a paused test only runs when told to.
        val deadline = System.currentTimeMillis() + 10_000
        while (compose.onAllNodesWithText("Server goal").fetchSemanticsNodes().isEmpty()) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            compose.mainClock.advanceTimeByFrame()
            Thread.sleep(10)
            if (System.currentTimeMillis() > deadline) throw AssertionError("The server run never appeared after ${mock.requestCount} request(s); saved=${File(app.filesDir, "replays").list()?.toList()}")
        }
        compose.onNodeWithText("Saved goal").assertExists()
        val request = mock.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals("GET", request.method)
        assertEquals("/v1/swarms", request.path)
        assertEquals("test-secret", request.getHeader("X-Swarm-Dev-Secret"))
        assertNull("opening the library must not ask for anything else", mock.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS))
        compose.onNodeWithText("Server goal").performClick()
        assertEquals(RunSource.Server("s1"), opened)
    }
}
