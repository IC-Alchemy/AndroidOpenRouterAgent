package com.example.openrouteragent.ui.swarm

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.*
import com.example.openrouteragent.data.swarm.*
import kotlinx.coroutines.delay
import java.util.Locale

/** Why a run ended, in plain words, from the server's reason code. */
/** [retried]: the server retried provider errors before giving up (true for runs that can be continued). */
internal fun plainReason(reason: String?, retried: Boolean = true): String {
    val r = reason ?: return "The run ended."
    val http = Regex("""upstream_http_(\d+)""").matchEntire(r)?.groupValues?.get(1)?.toIntOrNull()
    return when {
        http == 429 -> if (retried) "The provider rate-limited an agent and retries ran out." else "The provider rate-limited an agent."
        http != null && http >= 500 -> if (retried) "The provider kept failing (HTTP $http) and retries ran out." else "The provider failed (HTTP $http)."
        http != null -> "The provider refused a request (HTTP $http)."
        r == "upstream_connection_failed" -> if (retried) "Couldn't reach the provider, and retries ran out." else "Couldn't reach the provider."
        r.startsWith("upstream_") -> "The provider's reply broke off (${r.removePrefix("upstream_").replace('_', ' ')})."
        r == "budget_finalized" -> "Budget reserve used for final delivery. Check the completion summary for limitations."
        r == "owner_finalized" -> "Finished with the current work at your request."
        r == "finalization_failed" -> "Final synthesis failed. The current-state delivery and saved work remain on the board."
        r == "budget_exhausted" -> "The budget ran out. Check the board for saved work."
        r == "turn_limit" -> "An agent used all its turns."
        r == "user_stop" -> "You stopped the run."
        r == "server_shutdown" || r == "server_restarted_key_not_retained" -> "The server restarted, which stopped the run."
        r == "quiescent" -> "Every agent finished."
        r == "peer_wait_deadlock" -> "Agents were all waiting on each other."
        r == "usage_cost_unknown" -> "The provider didn't report a cost, so the run stopped to be safe."
        r == "provider_incomplete" -> "The provider cut a reply short."
        r == "cancelled_request_cost_unknown" -> "An agent was stopped mid-reply, so its cost is unknown."
        r == "wall_clock_timeout" -> "The run hit its time limit."
        else -> "An agent hit an error (${r.replace('_', ' ')})."
    }
}

/** "Rate limited — retrying in 23s", counting down to the server's next attempt; null when no retry is pending. */
@Composable internal fun retryLabel(retry: RetryInfo?): String? {
    retry ?: return null
    var now by remember(retry) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(retry) { while (now < retry.retryAt) { delay(1000); now = System.currentTimeMillis() } }
    val left = ((retry.retryAt - now + 999) / 1000).coerceAtLeast(0)
    val what = if (retry.status == 429) "Rate limited" else "Provider error"
    return if (left > 0) "$what — retrying in ${if (left >= 60) "%d:%02d".format(left / 60, left % 60) else "${left}s"}" else "$what — retrying now"
}

/** Continue an ended run: limits (raised when they were the reason), backup model, and an optional note to the lead. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun ContinueSheet(agent: AgentViewModel, run: SwarmRun, busy: Boolean, onDismiss: () -> Unit, onSubmit: (ContinueRequest) -> Unit) {
    val models = agent.availableModels.filterNot { isOpenAiModel(it.id) || isCustomModel(it.id) }
    val default = models.firstOrNull { it.id == agent.config.model && it.supportsTools }?.id ?: models.firstOrNull { it.supportsTools }?.id.orEmpty()
    // Start from the run's own backup model (none stays none), not the app default.
    var backup by rememberSaveable { mutableStateOf(run.backupModel.orEmpty()) }
    var picking by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        ContinueContent(run, backup, busy, onPickBackup = { picking = true }, onClearBackup = { backup = "" }, onSubmit = onSubmit)
    }
    if (picking) ModelPicker(models, models.find { it.id == backup }, true, agent.catalogLoading, null, { agent.refreshModels() },
        { picking = false }, allowManual = true, title = "Backup model") { backup = it.id; picking = false }
}

@Composable internal fun ContinueContent(run: SwarmRun, defaultBackup: String, busy: Boolean, onPickBackup: () -> Unit,
    onClearBackup: () -> Unit = {}, onSubmit: (ContinueRequest) -> Unit) {
    val raiseBudget = run.reason == "budget_exhausted"
    val raiseTurns = run.reason == "turn_limit"
    var budget by rememberSaveable { mutableStateOf(String.format(Locale.US, "%.2f", if (raiseBudget) run.maxBudget * 2 else run.maxBudget)) }
    var turns by rememberSaveable { mutableStateOf((if (raiseTurns) run.maxTurns * 2 else run.maxTurns).toString()) }
    var note by rememberSaveable { mutableStateOf("") }
    // A completed run has nothing left to pick up, so the owner says what to do next.
    val needsNote = run.status == "COMPLETED"
    val amount = budget.toDoubleOrNull()?.takeIf { it.isFinite() && it > run.spent }
    val limit = turns.toIntOrNull()?.takeIf { it > 0 }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 16.dp)
        .navigationBarsPadding().imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Continue this run", style = MaterialTheme.typography.headlineSmall)
        Text("${plainReason(run.reason, run.resumable)} " + (if (run.status == "COMPLETED") "Agents keep their history and act on your note; "
            else "Agents with unfinished work pick up from their saved history; ") + "${usd(run.spent)} already spent stays counted.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(budget, { budget = it }, label = { Text("Budget") }, prefix = { Text("$") }, singleLine = true,
                supportingText = { Text(if (amount == null) "Must be above ${usd(run.spent)}" else if (raiseBudget) "Raised: the budget ran out" else "Total for the run") },
                isError = amount == null, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
            OutlinedTextField(turns, { turns = it }, label = { Text("Turns per agent") }, singleLine = true,
                supportingText = { Text(if (raiseTurns) "Raised: an agent used all its turns" else "Limit per agent") }, isError = limit == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Backup model", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            AssistChip(onClick = onPickBackup, label = { Text(defaultBackup.ifBlank { "None" }, fontFamily = FontFamily.Monospace, maxLines = 1,
                overflow = TextOverflow.Ellipsis) }, modifier = Modifier.widthIn(max = 220.dp).heightIn(min = 40.dp))
            if (defaultBackup.isNotBlank()) IconButton(onClick = onClearBackup) { Icon(Icons.Default.Close, "No backup model") }
        }
        OutlinedTextField(note, { note = it }, label = { Text("Note to the lead (optional)") }, minLines = 2, maxLines = 5,
            supportingText = { Text(if (needsNote) "Required: every agent finished, so tell the lead what to do next." else "With a note, finished agents also wake up and see it.") },
            isError = needsNote && note.isBlank(), modifier = Modifier.fillMaxWidth())
        Button(onClick = { onSubmit(ContinueRequest(amount, limit, defaultBackup, note.trim().ifBlank { null })) },
            enabled = amount != null && limit != null && !busy && (!needsNote || note.isNotBlank()), modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            if (busy) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)); Text("Continuing…") }
            else Text("Continue run")
        }
    }
}
