package com.example.openrouteragent.ui.swarm

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.AgentStorage
import com.example.openrouteragent.data.swarm.*
import kotlinx.coroutines.*

/**
 * Settings > Swarm (Dev): the user's swarm server address and dev secret. Save stores them, then checks the server once
 * with the saved secret; when it answers, [onSaved] takes the user to the swarm screen. A refused secret or no answer
 * keeps them here with the reason.
 */
@Composable internal fun SwarmSettings(onSaved: (() -> Unit)? = null) {
    val context = LocalContext.current
    val storage = remember(context) { AgentStorage(context) }
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var note by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(true) }
    LaunchedEffect(storage) {
        try {
            val saved = withContext(Dispatchers.IO) { storage.loadSwarmServer() }
            url = saved.baseUrl; secret = saved.secret
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { note = "Could not read swarm configuration." }
        finally { busy = false }
    }
    Text("Swarm Server (Dev)", style = MaterialTheme.typography.titleLarge)
    Text("Use only your own trusted HTTPS server. Starting a swarm sends the API key of the selected model's provider (OpenRouter, or the other provider you chose) to that server; it can spend against your account.")
    OutlinedTextField(url, { url = it }, label = { Text("Swarm Base URL") }, singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(secret, { secret = it }, label = { Text("Swarm Dev Secret") }, singleLine = true, enabled = !busy,
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                try {
                    val health = SwarmApiClient(SwarmServer(url.trim(), secret)).health()
                    note = "${health.status.take(40)} · ${health.activeRuns} active runs"
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { note = "Connection failed. Check HTTPS URL and dev secret." }
                finally { busy = false }
            }
        }) { Text("Test connection") }
        Button(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                try {
                    val server = SwarmServer(url.trim(), secret)
                    val client = SwarmApiClient(server)
                    withContext(Dispatchers.IO) { storage.saveSwarmServer(server) }
                    val problem = savedServerProblem(client)
                    note = problem ?: "Swarm settings saved."
                    if (problem == null) onSaved?.invoke()
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { note = "Could not save. Use a valid HTTPS URL and secret." }
                finally { busy = false }
            }
        }) { Text("Save swarm") }
    }
    note?.let { Text(it) }
}

private const val SAVED_NO_ANSWER = "Saved, but the swarm server didn't answer. Check the address, then save again."

/**
 * One signed GET (the agent library) against the server just saved. It runs and spends nothing. Null means the server
 * took the secret: any answer but 401/403 shows that, including 404 from an older server without the library.
 */
internal suspend fun savedServerProblem(client: SwarmApiClient): String? = try {
    client.library()
    null
} catch (e: CancellationException) { throw e }
catch (e: SwarmHttpException) {
    when (e.code) {
        401, 403 -> "Saved, but the swarm server refused the dev secret (HTTP ${e.code}). Check it, then save again."
        in 400..499 -> null
        else -> SAVED_NO_ANSWER
    }
} catch (_: Exception) { SAVED_NO_ANSWER }
