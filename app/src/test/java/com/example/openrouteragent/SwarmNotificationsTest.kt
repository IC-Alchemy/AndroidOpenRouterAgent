package com.example.openrouteragent

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.openrouteragent.data.swarm.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SwarmNotificationsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val notices get() = shadowOf(manager).allNotifications
    private var server: MockWebServer? = null

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        SwarmNotifications.createChannels(app)
        SwarmSession.resetForTests()
        SwarmSession.storageFactory = { testAgentStorage(it as Application) }
        // The app always talks to its own service; the test points that client at the mock instead.
        SwarmSession.clientFactory = { SwarmApiClient(SwarmServer(requireNotNull(server).url("/").toString(), it.secret)) }
    }
    @After fun tearDown() { server?.shutdown(); SwarmSession.resetForTests(); SwarmAnswerReceiver.timeoutMs = 8_000 }

    private fun idleUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.currentTimeMillis() > deadline) throw AssertionError("Timed out")
            Thread.sleep(10)
        }
    }
    private fun q(request: String, urgency: String = "important", expired: Boolean = false, node: String = "lead") =
        HumanInput(node, "Which filter?", listOf("SVF", "Ladder"), request, urgency, "use SVF", if (urgency == "important") 4_000_000_000_000 else null, expired)
    private fun notice(request: String): Notification? = notices.firstOrNull { it.extras.getString(SwarmNotifications.EXTRA_REQUEST) == request }

    @Test fun questionChangesDiffsByRequest() {
        val before = listOf(q("1"), q("2"), q("3", "fyi"))
        val after = listOf(q("2", expired = true), q("3", "fyi"), q("4", "critical"))
        val changes = questionChanges(before, after)
        assertEquals(listOf("4"), changes.post.map { it.requestId })
        assertEquals(listOf("2"), changes.update.map { it.requestId })
        assertEquals(listOf("1"), changes.clear)
    }

    @Test fun criticalPostsHighChannelWithReply() {
        SwarmNotifications.postQuestion(app, q("7", "critical"), "Lead")
        val n = notice("7")!!
        assertEquals("swarm_critical", n.channelId)
        assertEquals("Swarm paused — needs you", n.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Lead: Which filter?", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        val reply = n.actions.first { it.remoteInputs?.isNotEmpty() == true }
        assertEquals(SwarmNotifications.KEY_REPLY, reply.remoteInputs.single().resultKey)
        assertEquals(listOf("Reply", "SVF", "Ladder"), n.actions.map { it.title.toString() })
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel("swarm_critical").importance)
    }

    @Test fun expiredImportantUpdatesToFyiChannel() {
        SwarmNotifications.postQuestion(app, q("8"), "Lead")
        assertEquals("swarm_important", notice("8")!!.channelId)
        assertEquals("Lead needs an answer", notice("8")!!.extras.getString(Notification.EXTRA_TITLE))
        assertTrue(notice("8")!!.extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN))
        SwarmNotifications.postQuestion(app, q("8", expired = true), "Lead")
        val n = notice("8")!!
        assertEquals(1, notices.count { it.extras.getString(SwarmNotifications.EXTRA_REQUEST) == "8" })
        assertEquals("swarm_fyi", n.channelId)
        assertEquals("Lead went ahead", n.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Went with: use SVF. You can still answer.", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    private fun startServer(response: MockResponse): MockWebServer {
        val s = MockWebServer().also { server = it }
        s.enqueue(response)
        s.start()
        val storage = testAgentStorage(app)
        storage.saveSwarmServer(SwarmServer(secret = "test-secret"))
        storage.saveSwarmRunId("run-1")
        return s
    }
    private fun reply(request: String, text: String) {
        val intent = Intent(app, SwarmAnswerReceiver::class.java).putExtra(SwarmNotifications.EXTRA_NODE, "lead")
            .putExtra(SwarmNotifications.EXTRA_REQUEST, request)
        RemoteInput.addResultsToIntent(arrayOf(RemoteInput.Builder(SwarmNotifications.KEY_REPLY).build()), intent,
            Bundle().apply { putCharSequence(SwarmNotifications.KEY_REPLY, text) })
        app.sendBroadcast(intent)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun receiverAnswersWithoutViewModel() {
        val s = startServer(MockResponse().setBody("""{"ok":true}"""))
        SwarmNotifications.postQuestion(app, q("9"), "Lead")
        reply("9", "Use the ladder")
        val request = s.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/v1/swarms/run-1/interject", request.path)
        assertEquals("test-secret", request.getHeader("X-Swarm-Dev-Secret"))
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals(listOf("ANSWER_HUMAN_INPUT", "lead", "Use the ladder", "9"),
            listOf("action", "nodeId", "text", "requestId").map { body[it]!!.jsonPrimitive.content })
        idleUntil { notice("9") == null }
    }

    @Test fun answerAfterRunEndShowsRunFinished() {
        startServer(MockResponse().setResponseCode(409).setBody("""{"error":"run_not_active"}"""))
        SwarmNotifications.postQuestion(app, q("10"), "Lead")
        reply("10", "too late")
        idleUntil { notice("10")?.extras?.getString(Notification.EXTRA_TITLE) == "Answer not sent" }
        assertTrue(notice("10")!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("Run already finished"))
    }

    @Test fun slowServerStillReportsTheAnswerWasNotSent() {
        startServer(MockResponse().setBody("""{"ok":true}""").setHeadersDelay(5, TimeUnit.SECONDS))
        SwarmAnswerReceiver.timeoutMs = 300
        SwarmNotifications.postQuestion(app, q("13"), "Lead")
        reply("13", "slow")
        idleUntil { notice("13")?.extras?.getString(Notification.EXTRA_TITLE) == "Answer not sent" }
        assertTrue(notice("13")!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("No reply from the swarm server"))
    }

    @Test fun answeringAnAlreadyAnsweredQuestionJustClearsIt() {
        startServer(MockResponse().setResponseCode(409).setBody("""{"error":"invalid_node_or_state"}"""))
        SwarmNotifications.postQuestion(app, q("14"), "Lead")
        reply("14", "twice")
        idleUntil { notice("14") == null }
        Thread.sleep(200); shadowOf(Looper.getMainLooper()).idle()
        assertNull(notice("14"))
    }

    @Test fun finishedRunSeenAfterRestartClearsLeftoverQuestions() {
        SwarmNotifications.postQuestion(app, q("15", "critical"), "Lead")
        SwarmNotifications.answerFailed(app, "16", AnswerResult.RUN_FINISHED)
        val done = SwarmUiState(SwarmSnapshot(SwarmRun("run-1", "COMPLETED"), lastEventId = 9))
        SwarmSession.render(app, done)
        assertNull(notice("15"))
        assertEquals("Answer not sent", notice("16")!!.extras.getString(Notification.EXTRA_TITLE))
    }

    @Test fun runEndClearsQuestionNotifications() {
        val run = SwarmRun("run-1", "RUNNING", maxBudget = 2.0, spent = .25)
        val nodes = listOf(SwarmNode("lead", "Lead"), SwarmNode("peer", "Peer"))
        val asking = SwarmUiState(SwarmSnapshot(run, nodes, pending = listOf(q("11", "fyi"), q("12", "critical", node = "peer")), lastEventId = 3))
        SwarmSession.render(app, asking)
        assertEquals("swarm_fyi", notice("11")!!.channelId)
        assertEquals("Lead asks (no rush)", notice("11")!!.extras.getString(Notification.EXTRA_TITLE))
        assertNotNull(notice("12"))
        val ongoing = notices.first { it.channelId == "swarm_run" }
        assertEquals("Swarm running", ongoing.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("$0.25 of $2.00 · 2 waiting", ongoing.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        SwarmSession.render(app, asking.copy(snapshot = asking.snapshot!!.copy(run = run.copy(status = "COMPLETED"), pending = emptyList())))
        assertNull(notice("11"))
        assertNull(notice("12"))
    }
}
