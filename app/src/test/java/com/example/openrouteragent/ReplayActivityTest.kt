package com.example.openrouteragent

import android.app.Application
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.example.openrouteragent.data.swarm.*
import com.example.openrouteragent.ui.swarm.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Duration
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

private val replayTestZone = ZoneOffset.UTC

/**
 * ViewModelProvider keeps one AndroidViewModelFactory for the whole JVM, bound to the first Application it saw. Every Robolectric test has
 * its own Application (and its own files and cache folders), so a later test would get view models that read an earlier test's folders.
 */
internal fun forgetAndroidViewModelFactory() {
    runCatching {
        ViewModelProvider.AndroidViewModelFactory::class.java.getDeclaredField("_instance").apply { isAccessible = true }.set(null, null)
    }
}
internal fun replayTestTime(day: Int, hour: Int, minute: Int) =
    ZonedDateTime.of(2026, 12, day, hour, minute, 0, 0, replayTestZone).toInstant().toEpochMilli()

/** A small run bundle (format v1) with the fields the app reads; [summaryUpto] null means no summary yet. */
internal fun replayTestBundle(id: String = "run-1", goal: String = "Make a drone synth", status: String = "COMPLETED",
    inProgress: Boolean = false, lastEventId: Long = 40, summaryUpto: Long? = null, spent: Double = .512, agents: Int = 3,
    exportedAt: Long = replayTestTime(3, 14, 5), reason: String? = null): String = buildJsonObject {
    put("format", "swarm-run-bundle"); put("version", 1); put("exportedAt", exportedAt); put("inProgress", inProgress)
    putJsonObject("run") {
        put("id", id); put("goal", goal); put("status", status); put("reason", reason); put("maxBudget", 2.0); put("maxTurns", 40)
        put("spent", spent); put("totalTokens", 1234); put("createdAt", replayTestTime(3, 13, 0)); put("updatedAt", replayTestTime(3, 14, 0))
    }
    putJsonArray("nodes") {
        repeat(agents) { i -> addJsonObject { put("id", "n$i"); put("name", "Agent $i"); put("role", "Role"); put("kind", "LOCAL_AGENT"); put("model", "m/x") } }
        addJsonObject { put("id", "sub"); put("name", "Helper"); put("kind", "OR_SUBAGENT"); put("parentId", "n0"); put("model", "m/y") }
    }
    putJsonArray("events") {
        addJsonObject { put("id", 1); put("t", replayTestTime(3, 13, 0)); put("type", "SPAWN"); put("node", "n0"); putJsonObject("p") {} }
        addJsonObject { put("id", 12); put("t", replayTestTime(3, 13, 1)); put("type", "TEXT"); put("node", "n0")
            putJsonObject("p") { put("text", "Hello </script> café"); put("tEnd", replayTestTime(3, 13, 2)) } }
        addJsonObject { put("id", lastEventId); put("t", replayTestTime(3, 14, 0)); put("type", "RUN_COMPLETE"); put("node", JsonNull); putJsonObject("p") {} }
    }
    if (summaryUpto == null) put("summary", JsonNull) else putJsonObject("summary") {
        put("model", "m/default"); put("generatedAt", replayTestTime(3, 14, 1)); put("uptoEventId", summaryUpto)
        put("title", "A title"); put("overview", "An overview"); putJsonArray("chapters") {}; putJsonArray("agents") {}
    }
}.toString()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h1000dp")
class ReplayActivityTest {
    /** Drives the viewer's composition (an activity's Compose content only advances under the compose test clock). */
    @get:Rule val compose = createEmptyComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private var server: MockWebServer? = null

    @Before fun setUp() {
        forgetAndroidViewModelFactory()
        forgetFileProviderRoots()
        SwarmSession.resetForTests()
        SwarmSession.storageFactory = { testAgentStorage(it as Application) }
        // The app always talks to its own service; the test points that client at the mock instead.
        SwarmSession.clientFactory = { SwarmApiClient(SwarmServer(requireNotNull(server).url("/").toString(), it.secret)) }
        cleanFiles()
    }
    @After fun tearDown() { server?.shutdown(); SwarmSession.resetForTests(); cleanFiles() }
    /** FileProvider keeps its folder roots in a static map; every test has its own cache folder, so a leftover map would point at the last one. */
    private fun forgetFileProviderRoots() {
        runCatching {
            val field = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
            (field.get(null) as MutableMap<*, *>).clear()
        }
    }
    private fun cleanFiles() {
        File(app.filesDir, "replays").deleteRecursively()
        File(app.cacheDir, "replay").deleteRecursively()
        File(app.cacheDir, "shared/replay").deleteRecursively()
    }

    private fun idleUntil(what: String = "condition", condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            runCatching { compose.mainClock.advanceTimeByFrame() }
            if (System.currentTimeMillis() > deadline) throw AssertionError("Timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    /** A swarm server (plain HTTP, for the test) that holds [replies] in order, with a saved dev secret, key and default model. */
    private fun startServer(vararg replies: MockResponse, key: String = "sk-or-test"): MockWebServer {
        val mock = MockWebServer().also { server = it }
        replies.forEach { mock.enqueue(it) }
        mock.start()
        val storage = testAgentStorage(app)
        storage.saveSwarmServer(SwarmServer(secret = "test-secret"))
        storage.saveConfig(AgentConfig(apiKey = key, model = "m/default"))
        return mock
    }
    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setBody(body)
    private fun summaryJson(upto: Long = 40, cost: Double = .0042) = """{"model":"m/default","generatedAt":1796313416575,"uptoEventId":$upto,"title":"A title","overview":"An overview","chapters":[],"agents":[],"costUsd":$cost}"""

    private fun viewModel(source: RunSource): ReplayViewModel = ReplayViewModel(app).also { it.zone = replayTestZone; it.start(source) }
    private fun ReplayViewModel.ready() = load.value as ReplayLoad.Ready
    private fun ReplayViewModel.notice(kind: ReplayNoticeKind) = notices.value.firstOrNull { it.kind == kind }
    private fun ReplayViewModel.awaitReady() = idleUntil("the replay to load") { load.value is ReplayLoad.Ready }
    private fun decodeEmbedded(html: String): String {
        val payload = Regex("""id="bundle">([A-Za-z0-9+/=]+)</script>""").find(html)!!.groupValues[1]
        assertTrue("the embedded bundle is not empty", payload.isNotEmpty())
        return GZIPInputStream(ByteArrayInputStream(Base64.getDecoder().decode(payload))).readBytes().toString(Charsets.UTF_8)
    }

    // --- what may load in the viewer ---

    @Test fun onlyAppAssetsAllowed() {
        assertTrue(isAllowedReplayUrl("https://appassets.androidplatform.net/replay/view.html"))
        assertTrue(isAllowedReplayUrl("https://appassets.androidplatform.net/replay/view.html?r=2#e=5"))
        assertTrue(isAllowedReplayUrl("HTTPS://AppAssets.AndroidPlatform.net/replay/view.html"))
        assertFalse(isAllowedReplayUrl("https://evil.example/x"))
        assertFalse(isAllowedReplayUrl("http://appassets.androidplatform.net/x"))
        assertFalse(isAllowedReplayUrl("http://appassets.androidplatform.net/replay/view.html"))
        // Look-alikes, credentials, other ports and paths, other schemes.
        assertFalse(isAllowedReplayUrl("https://appassets.androidplatform.net.evil.example/replay/view.html"))
        assertFalse(isAllowedReplayUrl("https://appassets.androidplatform.net@evil.example/replay/view.html"))
        assertFalse(isAllowedReplayUrl("https://user:pw@appassets.androidplatform.net/replay/view.html"))
        assertFalse(isAllowedReplayUrl("https://appassets.androidplatform.net:8443/replay/view.html"))
        assertFalse(isAllowedReplayUrl("https://appassets.androidplatform.net/other/view.html"))
        assertFalse(isAllowedReplayUrl("https://appassets.androidplatform.net/replay/../secret"))
        assertFalse(isAllowedReplayUrl("https://appassets.androidplatform.net/replay/%2e%2e/secret"))
        assertFalse(isAllowedReplayUrl("file:///data/data/x/files/replays/a.json"))
        assertFalse(isAllowedReplayUrl("content://com.example/secret"))
        assertFalse(isAllowedReplayUrl("javascript:alert(1)"))
        assertFalse(isAllowedReplayUrl("data:text/html,hi"))
        assertFalse(isAllowedReplayUrl(""))
        assertFalse(isAllowedReplayUrl("https://appassets.androidplatform.net/replay/a b"))
    }

    @Test fun linksTheUserTappedGoToTheBrowserEverythingElseIsDropped() {
        // A tapped http(s) link opens in the system browser, never in the viewer.
        assertEquals(ReplayNav.OpenExternally("https://example.com/docs?a=1"), replayNavigation("https://example.com/docs?a=1", hasGesture = true))
        assertEquals(ReplayNav.OpenExternally("http://example.com/"), replayNavigation("http://example.com/", hasGesture = true))
        // A page that navigates by itself (no tap) is dropped.
        assertEquals(ReplayNav.Drop, replayNavigation("https://example.com/docs", hasGesture = false))
        // Every other scheme is dropped, tapped or not.
        listOf("javascript:alert(1)", "file:///data/x", "content://com.example/x", "intent://x#Intent;scheme=a;end", "mailto:a@b.example",
            "data:text/html,hi", "ftp://example.com/x", "blob:https://example.com/1", "about:blank", "", "https://", "https://exa mple.com/")
            .forEach { assertEquals(it, ReplayNav.Drop, replayNavigation(it, hasGesture = true)) }
        // The viewer's own page may reload (same document); its other paths are not a link.
        assertEquals(ReplayNav.Allow, replayNavigation("https://appassets.androidplatform.net/replay/view.html#e=5", hasGesture = false))
        assertEquals(ReplayNav.Drop, replayNavigation("https://appassets.androidplatform.net/replay/other.html", hasGesture = true))
        assertEquals(ReplayNav.Drop, replayNavigation("https://appassets.androidplatform.net/x", hasGesture = true))
        assertEquals(ReplayNav.Drop, replayNavigation("https://example.com/" + "a".repeat(5000), hasGesture = true))
    }

    @Test fun theViewerClientServesOnlyTheReplayAndForbidsTheRest() {
        File(app.cacheDir, "replay").apply { mkdirs() }.resolve("view.html").writeText("<html>replay ok</html>")
        File(app.cacheDir, "replay/secret.txt").writeText("not for the page")
        val opened = mutableListOf<String>()
        val client = ReplayWebViewClient(createReplayAssetLoader(app), onLink = { opened += it }, onPageLoaded = {}, onRendererGone = {})
        val ok = client.interceptUrl("https://appassets.androidplatform.net/replay/view.html")
        assertEquals(200, ok.statusCode)
        assertEquals("text/html", ok.mimeType)
        assertTrue(ok.data.bufferedReader().readText().contains("replay ok"))
        // The app's own domain is never sent to the network: a missing file is a 404.
        assertEquals(404, client.interceptUrl("https://appassets.androidplatform.net/replay/missing.html").statusCode)
        // Everything else is a 403, not a lookup.
        listOf("https://evil.example/x.js", "http://appassets.androidplatform.net/replay/view.html",
            "https://appassets.androidplatform.net/replay/../../shared_prefs/a.xml", "file://${app.cacheDir}/replay/secret.txt",
            "content://com.example/secret", "data:text/html,hi", "https://appassets.androidplatform.net/other")
            .forEach { assertEquals(it, 403, client.interceptUrl(it).statusCode) }
        // Navigation: blocked (true) except the viewer's own page; a tapped web link is handed to the browser.
        assertTrue(client.blocks("https://evil.example/x", hasGesture = false))
        assertTrue(client.blocks("https://example.com/docs", hasGesture = true))
        assertEquals(listOf("https://example.com/docs"), opened)
        assertTrue(client.blocks("javascript:alert(1)", hasGesture = true))
        assertFalse(client.blocks("https://appassets.androidplatform.net/replay/view.html", hasGesture = false))
        assertEquals("only the tapped web link left the app", listOf("https://example.com/docs"), opened)
    }

    @Test fun theWebViewIsLockedDown() {
        val client = ReplayWebViewClient(createReplayAssetLoader(app), onLink = {}, onPageLoaded = {}, onRendererGone = {})
        val view = createReplayWebView(app, client)
        with(view.settings) {
            assertTrue(javaScriptEnabled)
            assertFalse(allowFileAccess)
            assertFalse(allowContentAccess)
            assertFalse(javaScriptCanOpenWindowsAutomatically)
            assertFalse(domStorageEnabled)
        }
        assertSame(client, view.webViewClient)
    }

    @Test fun theViewerIsOpenedForOneRunAndSource() {
        val server = ReplayActivity.intent(app, RunSource.Server("run-9"), export = true)
        assertEquals("run-9", server.getStringExtra("run_id")); assertEquals("server", server.getStringExtra("source")); assertTrue(server.getBooleanExtra("export", false))
        assertEquals(RunSource.Server("run-9"), ReplayActivity.sourceOf(server))
        val saved = ReplayActivity.intent(app, RunSource.Saved("run-8"))
        assertEquals("saved", saved.getStringExtra("source")); assertFalse(saved.getBooleanExtra("export", true))
        assertEquals(RunSource.Saved("run-8"), ReplayActivity.sourceOf(saved))
        assertNull(ReplayActivity.sourceOf(android.content.Intent(app, ReplayActivity::class.java)))
        assertNull(ReplayActivity.sourceOf(android.content.Intent().putExtra("run_id", "a").putExtra("source", "elsewhere")))
        assertEquals(ReplayActivity::class.java.name, server.component?.className)
    }

    @Test fun theViewerIsNotExported() {
        val info = app.packageManager.getActivityInfo(android.content.ComponentName(app, ReplayActivity::class.java), 0)
        assertFalse("another app must not be able to start the viewer", info.exported)
    }

    // --- the viewer opens a replay ---

    @Test fun viewerWritesEmbeddedHtml() {
        val bundle = replayTestBundle()
        ReplayStore(File(app.filesDir, "replays")).save("run-1", bundle, RunListItem("run-1", "Make a drone synth", "COMPLETED", null, .512, 1, 2, 3))
        ActivityScenario.launch<ReplayActivity>(ReplayActivity.intent(app, RunSource.Saved("run-1"))).use { scenario ->
            val view = File(app.cacheDir, "replay/view.html")
            idleUntil("view.html") { view.isFile }
            val html = view.readText()
            assertTrue(Regex("""id="bundle">[A-Za-z0-9+/=]{20,}</script>""").containsMatchIn(html))
            assertEquals("the page carries the saved bundle, gzipped and base64-encoded", bundle, decodeEmbedded(html))
            // The page is the real player, with nothing else added.
            assertEquals(1, Regex(Regex.escape("id=\"bundle\"")).findAll(html).count())
            // The viewer's actions appear once the replay is ready, and the page is shown through the app-assets domain.
            idleUntil("the viewer's actions") { compose.onAllNodesWithText("Share").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Save to phone").assertExists()
            compose.onNodeWithText("Generate summary").assertDoesNotExist()
            var url: String? = null
            scenario.onActivity { activity -> url = findWebView(activity.window.decorView)?.let { shadowOf(it).lastLoadedUrl } }
            assertEquals("https://appassets.androidplatform.net/replay/view.html", url)
        }
    }

    private fun findWebView(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findWebView(view.getChildAt(i))?.let { return it }
        return null
    }

    @Test fun exportIntoTheRealPlayerEmbedsTheBundle() {
        val player = app.assets.open("replay/player.html").bufferedReader().use { it.readText() }
        assertEquals("the shipped player has one bundle element", 1, Regex(Regex.escape("id=\"bundle\"")).findAll(player).count())
        assertTrue(Regex("""<script type="application/octet-stream" id="bundle"></script>""").containsMatchIn(player))
        val bundle = replayTestBundle()
        val html = ReplayExport.html(player, bundle)
        assertEquals(bundle, decodeEmbedded(html))
        assertEquals(1, Regex(Regex.escape("id=\"bundle\"")).findAll(html).count())
        assertFalse("nothing in the bundle can close the element", html.substringAfter("id=\"bundle\">").substringBefore("</script>").contains('<'))
    }

    @Test fun aMissingSavedReplayFailsPlainly() {
        val vm = viewModel(RunSource.Saved("gone"))
        idleUntil("the failure") { vm.load.value is ReplayLoad.Failed }
        val failed = vm.load.value as ReplayLoad.Failed
        assertTrue(failed.message, "no longer on this phone" in failed.message)
        assertFalse(File(app.cacheDir, "replay/view.html").exists())
    }

    @Test fun aDamagedBundleIsNotShown() {
        ReplayStore(File(app.filesDir, "replays")).save("bad", "this is not json", RunListItem("bad", "x", "COMPLETED"))
        val vm = viewModel(RunSource.Saved("bad"))
        idleUntil("the failure") { vm.load.value is ReplayLoad.Failed }
        assertTrue((vm.load.value as ReplayLoad.Failed).message, "damaged" in (vm.load.value as ReplayLoad.Failed).message)
    }

    @Test fun aServerRunIsLoadedFromTheBundleEndpoint() {
        val mock = startServer(json(replayTestBundle()))
        val vm = viewModel(RunSource.Server("run-1"))
        vm.awaitReady()
        val request = mock.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("GET", request.method)
        assertEquals("/v1/swarms/run-1/bundle", request.path)
        assertEquals("test-secret", request.getHeader("X-Swarm-Dev-Secret"))
        assertNull("the key is not needed to read a replay", request.getHeader("X-OpenRouter-Key"))
        assertEquals("Make a drone synth", vm.ready().info.goal)
        assertEquals("swarm-make-a-drone-synth-20261203-1405.html", vm.ready().fileName)
        assertEquals("https://appassets.androidplatform.net/replay/view.html", vm.ready().viewUrl)
        assertTrue(File(app.cacheDir, "replay/view.html").isFile)
    }

    @Test fun anUnreachableServerFailsWithARetry() {
        val mock = startServer(json("""{"error":"run_not_found"}""", 404))
        val vm = viewModel(RunSource.Server("run-1"))
        idleUntil("the failure") { vm.load.value is ReplayLoad.Failed }
        assertTrue((vm.load.value as ReplayLoad.Failed).message, "no longer has this run" in (vm.load.value as ReplayLoad.Failed).message)
        // Retry asks again; the same screen then shows the replay.
        mock.enqueue(json(replayTestBundle()))
        vm.reload()
        vm.awaitReady()
        assertEquals(2, mock.requestCount)
    }

    // --- summary: only on tap, honest about money ---

    @Test fun summaryLabelTracksProgress() {
        fun label(json: String) = parseReplayInfo(json).summaryAction().label
        assertEquals("Generate summary", label(replayTestBundle(summaryUpto = null)))
        assertEquals("Update summary", label(replayTestBundle(lastEventId = 40, summaryUpto = 30)))
        assertEquals("Summary is up to date", label(replayTestBundle(lastEventId = 40, summaryUpto = 40)))
        // The log can end in token deltas the bundle folds into an earlier text event, so the summary may point past the bundle's last id.
        assertEquals("Summary is up to date", label(replayTestBundle(lastEventId = 40, summaryUpto = 55)))
        // A run that is still going always moves on, whatever its last visible id says.
        assertEquals("Update summary", label(replayTestBundle(status = "RUNNING", inProgress = true, lastEventId = 40, summaryUpto = 40)))
        assertEquals("Generate summary", label(replayTestBundle(status = "RUNNING", inProgress = true, summaryUpto = null)))
    }

    @Test fun theBundleHeaderIsReadFromTheBundle() {
        val info = parseReplayInfo(replayTestBundle(status = "ERROR", reason = "budget_exhausted", spent = 1.25, agents = 3, lastEventId = 99, summaryUpto = 50))
        assertEquals("run-1", info.runId); assertEquals("Make a drone synth", info.goal); assertEquals("ERROR", info.status)
        assertEquals("budget_exhausted", info.reason); assertEquals(1.25, info.spent, 0.0); assertEquals(99L, info.lastEventId)
        assertEquals(3, info.agents); assertFalse(info.inProgress); assertEquals(replayTestTime(3, 14, 5), info.exportedAt)
        assertEquals(SummaryInfo("m/default", replayTestTime(3, 14, 1), 50), info.summary)
        assertThrows(IllegalArgumentException::class.java) { parseReplayInfo("{}") }
        assertThrows(IllegalArgumentException::class.java) { parseReplayInfo("not json") }
        assertThrows(IllegalArgumentException::class.java) { parseReplayInfo("""{"format":"something-else","run":{"id":"a"}}""") }
    }

    @Test fun summaryNeverStartsByItselfAndShowsTheCostAfterwards() {
        val mock = startServer(json(replayTestBundle()))
        val vm = viewModel(RunSource.Server("run-1"))
        vm.awaitReady()
        assertEquals("Generate summary", vm.ready().info.summaryAction().label)
        assertEquals("opening a replay asks for the bundle and nothing else", 1, mock.requestCount)
        assertTrue(vm.work.value.isEmpty())

        mock.enqueue(json(summaryJson(upto = 40, cost = .0042)))
        mock.enqueue(json(replayTestBundle(summaryUpto = 40)))
        vm.summarize()
        assertTrue("busy exactly while the request is in flight", ReplayWork.SUMMARY in vm.work.value)
        idleUntil("the summary and the reload") { vm.work.value.isEmpty() && vm.ready().info.summary != null }
        assertEquals("Summary is up to date", vm.ready().info.summaryAction().label)
        val text = vm.notice(ReplayNoticeKind.SUMMARY)!!.text
        assertTrue(text, "Cost: $0.004" in text)
        assertTrue(text, "m/default" in text)
        assertFalse(vm.notice(ReplayNoticeKind.SUMMARY)!!.error)

        mock.takeRequest(1, TimeUnit.SECONDS)
        val post = mock.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", post.method); assertEquals("/v1/swarms/run-1/summary", post.path)
        assertEquals("the app's default model", """{"model":"m/default"}""", post.body.readUtf8())
        assertEquals("the user's OpenRouter key, in the header only", "sk-or-test", post.getHeader("X-OpenRouter-Key"))
        val reload = mock.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("the bundle is read again so the player shows the summary", "/v1/swarms/run-1/bundle", reload.path)
        // The page on screen is the new one: the viewer reloads it under a new address.
        assertEquals("https://appassets.androidplatform.net/replay/view.html?r=1", vm.ready().viewUrl)
        assertTrue(decodeEmbedded(File(app.cacheDir, "replay/view.html").readText()).contains("A title"))
    }

    @Test fun aFailedSummaryShowsTheReasonAndWhatItCost() {
        val mock = startServer(json(replayTestBundle()))
        val vm = viewModel(RunSource.Server("run-1"))
        vm.awaitReady()
        mock.enqueue(json("""{"error":"summary_failed","reason":"upstream_http_429","costUsd":0.0031}""", 502))
        vm.summarize()
        idleUntil("the failure") { vm.notice(ReplayNoticeKind.SUMMARY)?.error == true }
        val text = vm.notice(ReplayNoticeKind.SUMMARY)!!.text
        assertTrue(text, "rate-limited" in text)
        assertTrue(text, "Cost: $0.003" in text)
        assertTrue(vm.work.value.isEmpty())
        assertNull("the replay on screen is untouched", vm.ready().info.summary)
        assertEquals("no reload after a failure", 2, mock.requestCount)
    }

    @Test fun aFailedSummaryThatWasNotBilledSaysSo() {
        val mock = startServer(json(replayTestBundle()))
        val vm = viewModel(RunSource.Server("run-1"))
        vm.awaitReady()
        mock.enqueue(json("""{"error":"summary_failed","reason":"summary_invalid_json"}""", 502))
        vm.summarize()
        idleUntil("the failure") { vm.notice(ReplayNoticeKind.SUMMARY)?.error == true }
        val text = vm.notice(ReplayNoticeKind.SUMMARY)!!.text
        assertTrue(text, "No charge was reported" in text)
        assertFalse(text, "Cost:" in text)
    }

    @Test fun aSummaryThatNeverAnswersAdmitsTheCostIsUnknown() {
        val mock = startServer(json(replayTestBundle()))
        val vm = viewModel(RunSource.Server("run-1"))
        vm.awaitReady()
        mock.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        vm.summarize()
        idleUntil("the failure") { vm.notice(ReplayNoticeKind.SUMMARY)?.error == true }
        val text = vm.notice(ReplayNoticeKind.SUMMARY)!!.text
        assertTrue(text, "cost is unknown" in text)
        assertFalse(text, "No charge" in text)
        assertTrue(vm.work.value.isEmpty())
    }

    @Test fun withoutAKeyNothingIsSent() {
        val mock = startServer(json(replayTestBundle()), key = "")
        val vm = viewModel(RunSource.Server("run-1"))
        vm.awaitReady()
        vm.summarize()
        idleUntil("the notice") { vm.notice(ReplayNoticeKind.SUMMARY) != null }
        assertTrue(vm.notice(ReplayNoticeKind.SUMMARY)!!.text, "OpenRouter API key" in vm.notice(ReplayNoticeKind.SUMMARY)!!.text)
        assertEquals("nothing was sent", 1, mock.requestCount)
        assertTrue(vm.work.value.isEmpty())
    }

    @Test fun summaryFailureTextsAreHonest() {
        val billed = summaryFailureText(SwarmHttpException(502, "summary_failed", "upstream_http_503", 0.0125))
        assertTrue(billed, "kept failing" in billed && "Cost: $0.013" in billed)
        val tiny = summaryFailureText(SwarmHttpException(502, "summary_failed", "upstream_http_429", 0.0004))
        assertTrue(tiny, "Cost: <$0.001" in tiny)
        assertTrue(summaryFailureText(SwarmHttpException(502, "summary_failed", "summary_error")).contains("No charge was reported"))
        assertTrue(summaryFailureText(SwarmHttpException(404, "run_not_found")).contains("no longer has this run"))
        assertTrue(summaryFailureText(SwarmHttpException(400, "missing_or_invalid_openrouter_key")).contains("OpenRouter key"))
        assertTrue(summaryFailureText(SwarmHttpException(400, "missing_or_invalid_provider_key")).contains("provider's API key"))
        assertTrue(summaryFailureText(SwarmHttpException(400, "invalid_provider_base_url")).contains("base URL"))
        assertTrue(summaryFailureText(SwarmHttpException(401)).contains("dev secret"))
        // Timeouts and dropped connections: the server may still have billed the call.
        assertTrue(summaryFailureText(SocketTimeoutException("timeout")).contains("cost is unknown"))
        assertTrue(summaryFailureText(IOException("Connection reset")).contains("cost is unknown"))
        assertFalse(summaryFailureText(SwarmHttpException(502, "summary_failed", "x", 0.01)).contains("unknown"))
    }

    @Test fun costsAreNeverRoundedAwayToZero() {
        assertEquals("$0.004", costLabel(.0042))
        assertEquals("<$0.001", costLabel(.0004))
        assertEquals("$0.000", costLabel(0.0))
        assertEquals("$1.500", costLabel(1.5))
    }

    // --- exports ---

    @Test fun saveOfflineKeepsALiveRunAsUnfinished() {
        val bundle = replayTestBundle(status = "RUNNING", inProgress = true, reason = null, spent = .3)
        startServer(json(bundle))
        val vm = viewModel(RunSource.Server("run-1"))
        vm.awaitReady()
        vm.saveOffline()
        idleUntil("the save") { vm.notice(ReplayNoticeKind.EXPORT) != null && vm.work.value.isEmpty() }
        val store = ReplayStore(File(app.filesDir, "replays"))
        val saved = store.list().single()
        assertEquals("run-1", saved.id); assertEquals("RUNNING", saved.status); assertEquals(3, saved.agents); assertEquals(.3, saved.spent, 0.0)
        assertEquals("the bundle is kept exactly as the server sent it", bundle, store.load("run-1"))
        val text = vm.notice(ReplayNoticeKind.EXPORT)!!.text
        assertTrue(text, "as of Dec 3, 2026 14:05" in text && "unfinished" in text.lowercase())
        assertFalse(vm.notice(ReplayNoticeKind.EXPORT)!!.error)
    }

    @Test fun shareWritesUnderTheSharedCacheFolderAndHandsOutAProviderUri() {
        startServer(json(replayTestBundle()))
        val vm = viewModel(RunSource.Server("run-1"))
        vm.awaitReady()
        val (file, shared) = vm.share()
        assertEquals("swarm-make-a-drone-synth-20261203-1405.html", file.name)
        assertEquals("shared", file.parentFile!!.parentFile!!.name)
        assertTrue(file.isFile)
        assertEquals(bundleOf(file.readText()), replayTestBundle())
        assertTrue(vm.work.value.isEmpty())
        shared?.let {
            assertEquals(file.name, it.fileName)
            assertEquals("${app.packageName}.files", it.uri.authority)
            assertEquals("content", it.uri.scheme)
            assertNull(vm.notice(ReplayNoticeKind.EXPORT))
        }
    }
    private fun bundleOf(html: String) = decodeEmbedded(html)
    /**
     * Shares once and returns the file written for it. The provider address needs FileProvider, which can't resolve Windows paths under
     * Robolectric (the mini-app share test skips it for the same reason), so the address is only demanded where paths are POSIX.
     */
    private fun ReplayViewModel.share(): Pair<File, ShareFile?> {
        val shared = runBlocking { prepareShare() }
        if (File.separatorChar == '/' && shared == null) throw AssertionError("Sharing failed: " + notice(ReplayNoticeKind.EXPORT)?.text)
        return File(app.cacheDir, "shared/replay/${ready().fileName}") to shared
    }

    @Test fun oldShareFilesAreCleanedUpButNewOnesStay() {
        startServer(json(replayTestBundle()))
        val dir = File(app.cacheDir, "shared/replay").apply { mkdirs() }
        val old = File(dir, "swarm-old-20200101-0000.html").apply { writeText("old"); setLastModified(System.currentTimeMillis() - 3L * 24 * 3600 * 1000) }
        val recent = File(dir, "swarm-recent-20261203-0000.html").apply { writeText("recent") }
        val vm = viewModel(RunSource.Server("run-1"))
        vm.awaitReady()
        runBlocking { vm.prepareShare() }
        assertFalse(old.exists())
        assertTrue("a file another app may still be reading stays", recent.exists())
    }

    @Test fun saveToPhoneWritesTheWholeFileToTheChosenDocument() {
        startServer(json(replayTestBundle()))
        val vm = viewModel(RunSource.Server("run-1"))
        vm.awaitReady()
        val out = java.io.ByteArrayOutputStream()
        var asked: Uri? = null
        vm.openOutput = { asked = it; out }
        vm.writeTo(Uri.parse("content://com.example.docs/document/1"))
        idleUntil("the file") { vm.notice(ReplayNoticeKind.EXPORT) != null && vm.work.value.isEmpty() }
        assertFalse(vm.notice(ReplayNoticeKind.EXPORT)!!.text, vm.notice(ReplayNoticeKind.EXPORT)!!.error)
        assertEquals(Uri.parse("content://com.example.docs/document/1"), asked)
        assertEquals(replayTestBundle(), decodeEmbedded(out.toString(Charsets.UTF_8)))
    }

    @Test fun aFailedWriteSaysSoAndNothingElse() {
        startServer(json(replayTestBundle()))
        val vm = viewModel(RunSource.Server("run-1"))
        vm.awaitReady()
        vm.openOutput = { throw IOException("No space left on device") }
        vm.writeTo(Uri.parse("content://com.example.nowhere/doc/1"))
        idleUntil("the failure") { vm.notice(ReplayNoticeKind.EXPORT) != null && vm.work.value.isEmpty() }
        assertTrue(vm.notice(ReplayNoticeKind.EXPORT)!!.error)
        assertTrue(vm.notice(ReplayNoticeKind.EXPORT)!!.text, "Save to phone" in vm.notice(ReplayNoticeKind.EXPORT)!!.text)
        assertTrue(vm.notice(ReplayNoticeKind.EXPORT)!!.text, "No space left" in vm.notice(ReplayNoticeKind.EXPORT)!!.text)
        // A document the system won't open for writing is a failure too, not a silent success.
        vm.openOutput = { null }
        vm.writeTo(Uri.parse("content://com.example.nowhere/doc/2"))
        idleUntil("the second failure") { vm.work.value.isEmpty() && vm.notice(ReplayNoticeKind.EXPORT)?.text?.contains("couldn't open") == true }
    }

    @Test fun aSavedReplayIsExportedWithoutTheServer() {
        val bundle = replayTestBundle(status = "RUNNING", inProgress = true)
        ReplayStore(File(app.filesDir, "replays")).save("run-1", bundle, RunListItem("run-1", "Make a drone synth", "RUNNING"))
        val vm = viewModel(RunSource.Saved("run-1"))
        vm.awaitReady()
        val (file, _) = vm.share()
        assertEquals(bundle, decodeEmbedded(file.readText()))
        assertTrue(vm.ready().info.inProgress)
    }
}

/** The viewer's chrome around the web view: what the owner sees and taps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h1000dp")
class ReplayScreenUiTest {
    @get:Rule val compose = createComposeRule()


    private fun ready(source: RunSource = RunSource.Server("run-1"), bundle: String = replayTestBundle(), fileName: String = "swarm-x.html") =
        ReplayLoad.Ready(parseReplayInfo(bundle), fileName, "https://appassets.androidplatform.net/replay/view.html")

    private fun show(load: ReplayLoad, source: RunSource = RunSource.Server("run-1"), work: Set<ReplayWork> = emptySet(),
        notices: List<ReplayNotice> = emptyList(), actions: ReplayActions = ReplayActions(), offerExport: Boolean = false,
        confirmLeave: Boolean = false, viewerProblem: String? = null) = compose.setContent {
        OpenRouterAgentTheme {
            ReplayContent(source, load, work, notices, actions, offerExport, confirmLeave, viewerProblem, zone = replayTestZone, locale = Locale.US)
        }
    }

    @Test fun loadingAndFailureStatesAreTiedToTheLoad() {
        var retries = 0
        show(ReplayLoad.Loading("Getting the replay from the server…"), actions = ReplayActions(onRetry = { retries++ }))
        compose.onNodeWithText("Getting the replay from the server…").assertExists()
        compose.onNodeWithText("Save to phone").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test fun aFailedLoadShowsTheReasonAndRetry() {
        var retries = 0
        show(ReplayLoad.Failed("The server no longer has this run."), actions = ReplayActions(onRetry = { retries++ }))
        compose.onNodeWithText("The server no longer has this run.").assertExists()
        compose.onNodeWithText("Generate summary").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, retries)
    }

    @Test fun aServerReplayOffersSummarySaveOfflineSaveToPhoneAndShare() {
        val taps = mutableListOf<String>()
        show(ready(), actions = ReplayActions(onSummary = { taps += "summary" }, onSaveOffline = { taps += "offline" },
            onSaveFile = { taps += "file" }, onShare = { taps += "share" }))
        compose.onNodeWithText("Make a drone synth").assertExists()
        compose.onNodeWithText("Completed · $0.512 · 3 agents").assertExists()
        listOf("Generate summary", "Save offline", "Save to phone", "Share").forEach { compose.onNodeWithText(it).assertHeightIsAtLeast(48.dp).assertIsEnabled() }
        compose.onNodeWithText("Generate summary").performClick()
        compose.onNodeWithText("Save offline").performClick()
        compose.onNodeWithText("Save to phone").performClick()
        compose.onNodeWithText("Share").performClick()
        assertEquals(listOf("summary", "offline", "file", "share"), taps)
    }

    @Test fun theSummaryChipFollowsTheRun() {
        show(ready(bundle = replayTestBundle(lastEventId = 40, summaryUpto = 30)))
        compose.onNodeWithText("Update summary").assertExists()
        compose.onNodeWithText("Generate summary").assertDoesNotExist()
    }

    @Test fun aUpToDateSummaryCostsNothingMoreAndSaysSo() {
        var taps = 0
        show(ready(bundle = replayTestBundle(lastEventId = 40, summaryUpto = 40)), actions = ReplayActions(onSummary = { taps++ }))
        compose.onNodeWithText("Summary is up to date").assertIsNotEnabled()
        assertEquals(0, taps)
    }

    @Test fun aLiveRunSaysUnfinishedAsOfWhenItWasExported() {
        show(ready(bundle = replayTestBundle(status = "RUNNING", inProgress = true, summaryUpto = 40)))
        compose.onNodeWithText("Unfinished · as of Dec 3, 2026 14:05 · $0.512 · 3 agents").assertExists()
        compose.onNodeWithText("Update summary").assertExists()
    }

    @Test fun busyChipsAreTiedToRealWork() {
        show(ready(), work = setOf(ReplayWork.SUMMARY))
        compose.onNodeWithText("Writing summary…").assertIsNotEnabled()
        compose.onNodeWithText("Generate summary").assertDoesNotExist()
        compose.onNodeWithText("Save to phone").assertIsEnabled()
        compose.onNodeWithText("Share").assertIsEnabled()
    }

    @Test fun nothingIsBusyWhenNothingIsRunning() {
        show(ready())
        compose.onNodeWithText("Writing summary…").assertDoesNotExist()
        compose.onNodeWithText("Saving…").assertDoesNotExist()
        compose.onNodeWithText("Preparing…").assertDoesNotExist()
        compose.onNodeWithText("Refreshing the replay…").assertDoesNotExist()
    }

    @Test fun refreshingTheReplayShowsWhileItReloads() {
        show(ready(), work = setOf(ReplayWork.REFRESH))
        compose.onNodeWithText("Refreshing the replay…").assertExists()
    }

    @Test fun aSavedReplayHasNoServerOnlyActions() {
        show(ready(source = RunSource.Saved("run-1")), source = RunSource.Saved("run-1"))
        compose.onNodeWithText("Generate summary").assertDoesNotExist()
        compose.onNodeWithText("Update summary").assertDoesNotExist()
        compose.onNodeWithText("Save offline").assertDoesNotExist()
        compose.onNodeWithText("Save to phone").assertExists()
        compose.onNodeWithText("Share").assertExists()
    }

    @Test fun noticesAreShownAndDismissed() {
        val dismissed = mutableListOf<ReplayNoticeKind>()
        show(ready(), notices = listOf(
            ReplayNotice(ReplayNoticeKind.SUMMARY, "Summary ready · m/default · Cost: $0.004", error = false),
            ReplayNotice(ReplayNoticeKind.EXPORT, "Couldn't write the file. Try Save to phone again.", error = true)),
            actions = ReplayActions(onDismissNotice = { dismissed += it }))
        compose.onNodeWithText("Summary ready · m/default · Cost: $0.004").assertExists()
        compose.onNodeWithText("Couldn't write the file. Try Save to phone again.").assertExists()
        compose.onAllNodesWithContentDescription("Dismiss")[0].assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf(ReplayNoticeKind.SUMMARY), dismissed)
    }

    @Test fun exportingALiveRunOffersSaveAndShareAtOnce() {
        val taps = mutableListOf<String>()
        var dismissed = 0
        show(ready(bundle = replayTestBundle(status = "RUNNING", inProgress = true)), offerExport = true,
            actions = ReplayActions(onSaveFile = { taps += "file" }, onShare = { taps += "share" }, onDismissOffer = { dismissed++ }))
        compose.onNodeWithText("Export this replay").assertExists()
        compose.onNodeWithText("This run is still going. The file will say Unfinished, as of Dec 3, 2026 14:05.").assertExists()
        compose.onAllNodesWithText("Save to phone")[0].performClick()
        compose.onAllNodesWithText("Share")[0].performClick()
        assertEquals(listOf("file", "share"), taps)
        compose.onNodeWithContentDescription("Dismiss export offer").performClick()
        assertEquals(1, dismissed)
    }

    @Test fun noOfferUnlessAsked() {
        show(ready(), offerExport = false)
        compose.onNodeWithText("Export this replay").assertDoesNotExist()
    }

    @Test fun leavingWhileASummaryIsRunningAsksFirst() {
        var stay = 0; var leave = 0
        show(ready(), work = setOf(ReplayWork.SUMMARY), confirmLeave = true, actions = ReplayActions(onStay = { stay++ }, onLeave = { leave++ }))
        compose.onNodeWithText("Stop waiting for the summary?").assertExists()
        compose.onNodeWithText("could still charge", substring = true).assertExists()
        compose.onNodeWithText("Keep waiting").performClick()
        compose.onNodeWithText("Leave").performClick()
        assertEquals(1, stay); assertEquals(1, leave)
    }

    @Test fun anOldWebViewIsExplainedWithANextStep() {
        show(ready(), viewerProblem = webViewTooOldText)
        compose.onNodeWithText(webViewTooOldText).assertExists()
        compose.onNodeWithText("Share").assertExists()
        assertTrue("Android System WebView" in webViewTooOldText && "Share" in webViewTooOldText)
    }

    @Test fun onlyAWorkingDecompressionStreamIsTrusted() {
        assertTrue(canDecompress("true"))
        assertFalse(canDecompress("false"))
        assertFalse(canDecompress("null"))
        assertFalse(canDecompress(null))
        assertFalse(canDecompress(""))
    }
}
