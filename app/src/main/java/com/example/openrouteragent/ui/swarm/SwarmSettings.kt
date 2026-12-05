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

@Composable internal fun SwarmSettings() {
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
                    SwarmApiClient(server)
                    withContext(Dispatchers.IO) { storage.saveSwarmServer(server) }
                    note = "Swarm settings saved."
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { note = "Could not save. Use a valid HTTPS URL and secret." }
                finally { busy = false }
            }
        }) { Text("Save swarm") }
    }
    note?.let { Text(it) }
}
