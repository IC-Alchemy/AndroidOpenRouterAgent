package com.example.openrouteragent.data.swarm

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.example.openrouteragent.MainActivity
import com.example.openrouteragent.R
import com.example.openrouteragent.RUN_CEILING_MILLIS
import kotlinx.coroutines.*
import java.util.Locale

private const val TAG = "SwarmRun"

/** Keeps the process (and the swarm stream) alive while a run is live, like AgentRunService does for chat runs. */
class SwarmRunService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private fun holdLocks() {
        if (wakeLock == null) wakeLock = runCatching {
            getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenRouterAgent:swarm")
                ?.apply { setReferenceCounted(false); acquire(RUN_CEILING_MILLIS) }
        }.getOrNull()
        if (wifiLock == null) wifiLock = runCatching {
            @Suppress("DEPRECATION")
            applicationContext.getSystemService(WifiManager::class.java)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "OpenRouterAgent:swarm")?.apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null; wifiLock = null
    }

    override fun onDestroy() { releaseLocks(); super.onDestroy() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always go foreground first: an unanswered startForegroundService crashes the app, even if the run ended.
        val promoted = runCatching {
            val notification = SwarmNotifications.ongoing(this, SwarmNotifications.current)
            if (Build.VERSION.SDK_INT >= 29) startForeground(SwarmNotifications.ONGOING_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(SwarmNotifications.ONGOING_ID, notification)
        }.onFailure { Log.w(TAG, "Could not start the swarm service: ${it.message}") }.isSuccess
        val wanted = onStarted()
        if (wanted && promoted) holdLocks()
        if (!wanted || !promoted) stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) { releaseLocks(); stopSelf() }

    companion object {
        private var wanted = false
        private var pendingStarts = 0

        fun start(context: Context) = synchronized(this) {
            wanted = true
            runCatching { context.startForegroundService(Intent(context, SwarmRunService::class.java)) }
                .onSuccess { pendingStarts++ }.onFailure { Log.w(TAG, "Could not start the swarm service: ${it.message}") }
            Unit
        }

        fun stop(context: Context) = synchronized(this) {
            wanted = false
            if (pendingStarts == 0) runCatching { context.stopService(Intent(context, SwarmRunService::class.java)) }
            Unit
        }

        private fun onStarted(): Boolean = synchronized(this) { pendingStarts = (pendingStarts - 1).coerceAtLeast(0); wanted }
    }
}

/** Swarm notifications: one ongoing run notice and one notice per open question, on a channel per urgency. */
internal object SwarmNotifications {
    const val ONGOING_ID = 51
    const val KEY_REPLY = "swarm_reply"
    const val EXTRA_NODE = "node"
    const val EXTRA_REQUEST = "request"
    const val EXTRA_TEXT = "text"
    /** Marks an "Answer not sent" notice, which outlives the run it belongs to. */
    const val EXTRA_FAILED = "failed"
    private const val RUN = "swarm_run"
    private const val FYI = "swarm_fyi"
    private const val IMPORTANT = "swarm_important"
    private const val CRITICAL = "swarm_critical"

    data class Ongoing(val title: String, val text: String)
    @Volatile var current = Ongoing("Swarm running", "Connecting…")

    fun ongoingText(spent: Double, budget: Double, waiting: Int) =
        String.format(Locale.US, "$%.2f of $%.2f · %d waiting", spent, budget, waiting)

    fun questionId(requestId: String?) = 1000 + ((requestId?.toLongOrNull() ?: requestId.hashCode().toLong()).mod(100_000L)).toInt()

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannels(listOf(
            NotificationChannel(RUN, "Swarm runs", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows a live swarm's status and spend."; setShowBadge(false) },
            NotificationChannel(FYI, "Swarm notes", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Questions an agent asked without waiting, and ones it went ahead on." },
            NotificationChannel(IMPORTANT, "Swarm questions", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "An agent is waiting a few minutes for your answer." },
            NotificationChannel(CRITICAL, "Swarm paused", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "The whole swarm stopped until you answer." },
        ))
    }

    private fun canPost(context: Context) = Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)
    private fun openApp(context: Context) = PendingIntent.getActivity(context.applicationContext, 0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun ongoing(context: Context, notice: Ongoing): Notification = Notification.Builder(context, RUN)
        .setSmallIcon(R.drawable.ic_sandbox).setContentTitle(notice.title).setContentText(notice.text)
        .setContentIntent(openApp(context)).setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_PROGRESS)
        .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
        .build()

    fun showOngoing(context: Context, notice: Ongoing) {
        if (canPost(context)) runCatching { manager(context)?.notify(ONGOING_ID, ongoing(context, notice)) }
    }

    fun postQuestion(context: Context, q: HumanInput, node: String) {
        if (!canPost(context)) return
        val assumption = q.assumption ?: "its best guess"
        val (channel, title, text) = when {
            q.urgency == "critical" -> Triple(CRITICAL, "Swarm paused — needs you", "$node: ${q.question}")
            q.urgency == "important" && q.expired -> Triple(FYI, "$node went ahead", "Went with: $assumption. You can still answer.")
            q.urgency == "important" -> Triple(IMPORTANT, "$node needs an answer", "${q.question}\nIf no answer, it goes with: $assumption")
            else -> Triple(FYI, "$node asks (no rush)", "${q.question}\nGoing with: $assumption")
        }
        val id = questionId(q.requestId)
        val builder = Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_sandbox).setContentTitle(title)
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(openApp(context))
            .setCategory(Notification.CATEGORY_MESSAGE).setOnlyAlertOnce(q.expired)
            .setOngoing(q.urgency == "critical").setAutoCancel(q.urgency != "critical")
            .addExtras(android.os.Bundle().apply { putString(EXTRA_REQUEST, q.requestId); putString(EXTRA_NODE, q.nodeId) })
        if (q.urgency == "important" && !q.expired && q.expiresAt != null)
            builder.setWhen(q.expiresAt).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
        val input = RemoteInput.Builder(KEY_REPLY).setLabel("Answer ${node}").build()
        val reply = Notification.Action.Builder(null, "Reply", answerIntent(context, q, id * 4, null)).addRemoteInput(input)
            .setAllowGeneratedReplies(false)
        if (Build.VERSION.SDK_INT >= 28) reply.setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
        builder.addAction(reply.build())
        q.options.take(3).forEachIndexed { i, option ->
            builder.addAction(Notification.Action.Builder(null, option, answerIntent(context, q, id * 4 + i + 1, option)).build())
        }
        runCatching { manager(context)?.notify(id, builder.build()) }
    }

    private fun answerIntent(context: Context, q: HumanInput, code: Int, option: String?): PendingIntent {
        val intent = Intent(context, SwarmAnswerReceiver::class.java).putExtra(EXTRA_NODE, q.nodeId).putExtra(EXTRA_REQUEST, q.requestId)
        if (option != null) intent.putExtra(EXTRA_TEXT, option)
        // A typed reply is written into the intent by the system, so the reply action must be mutable; options are not.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (option == null) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context.applicationContext, code, intent, flags)
    }

    fun answerFailed(context: Context, requestId: String, result: AnswerResult) {
        if (!canPost(context)) return
        val reason = when (result) {
            AnswerResult.RUN_FINISHED -> "Run already finished"
            AnswerResult.NOT_CONFIGURED -> "Swarm server not set up"
            AnswerResult.TIMED_OUT -> "No reply from the swarm server; it may still arrive. Check the swarm screen."
            else -> "Couldn't reach the swarm server"
        }
        val n = Notification.Builder(context, IMPORTANT).setSmallIcon(R.drawable.ic_sandbox).setContentTitle("Answer not sent")
            .setContentText(reason).setContentIntent(openApp(context)).setAutoCancel(true).setOnlyAlertOnce(true)
            .addExtras(android.os.Bundle().apply { putString(EXTRA_REQUEST, requestId); putBoolean(EXTRA_FAILED, true) }).build()
        runCatching { manager(context)?.notify(questionId(requestId), n) }
    }

    fun clearQuestion(context: Context, requestId: String) { runCatching { manager(context)?.cancel(questionId(requestId)) } }

    /** Removes the run notice and every question notice of this app's swarm channels. */
    fun clearAll(context: Context) {
        val m = manager(context) ?: return
        runCatching {
            m.cancel(ONGOING_ID)
            m.activeNotifications.filter { it.notification.channelId in setOf(FYI, IMPORTANT, CRITICAL) &&
                !it.notification.extras.getBoolean(EXTRA_FAILED) }.forEach { m.cancel(it.id) }
        }
    }
}

/** Answers from a notification. Works after the process was restarted: the session builds its own client from storage. */
class SwarmAnswerReceiver : BroadcastReceiver() {
    companion object { @Volatile internal var timeoutMs = 8_000L }

    override fun onReceive(context: Context, intent: Intent) {
        val node = intent.getStringExtra(SwarmNotifications.EXTRA_NODE) ?: return
        val request = intent.getStringExtra(SwarmNotifications.EXTRA_REQUEST) ?: return
        val text = intent.getStringExtra(SwarmNotifications.EXTRA_TEXT)
            ?: RemoteInput.getResultsFromIntent(intent)?.getCharSequence(SwarmNotifications.KEY_REPLY)?.toString().orEmpty()
        val app = context.applicationContext
        val pending: PendingResult? = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                // A broadcast gets about 10 s; answer within that so a slow network still ends with a word to the owner.
                val result = withTimeoutOrNull(timeoutMs) { SwarmSession.answer(app, node, request, text) } ?: AnswerResult.TIMED_OUT
                // Never lost without a word: a failed answer always replaces the question with the reason.
                if (result == AnswerResult.SENT || result == AnswerResult.ALREADY_ANSWERED) SwarmNotifications.clearQuestion(app, request)
                else SwarmNotifications.answerFailed(app, request, result)
            } finally { pending?.finish() }
        }
    }
}
