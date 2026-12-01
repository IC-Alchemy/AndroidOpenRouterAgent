package com.example.openrouteragent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CustomProviderSettings(
    providers: List<ModelProvider>,
    onChange: (List<ModelProvider>) -> Unit,
    openRouterKey: String,
    openAiKey: String,
    enabled: Boolean,
    onTest: suspend (ModelProvider) -> String,
) {
    var editing by remember { mutableStateOf<ModelProvider?>(null) }
    OutlinedSection(title = "Custom providers") {
        Text(
            "Add OpenAI-compatible providers. A provider saves on its own once its name, address and key are in, " +
                "then its models and prices load.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        providers.forEach { provider ->
            key(provider.id) {
                HorizontalDivider()
                Text(provider.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                Text(provider.baseUrl, style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = enabled, onClick = { editing = provider }) { Text("Edit ${provider.name}") }
                    TextButton(enabled = enabled, onClick = {
                        onChange(providers.filterNot { it.id == provider.id })
                    }) { Text("Remove ${provider.name}") }
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PROVIDER_PRESETS.filterNot { preset -> providers.any { it.id == preset.id } }.forEach { preset ->
                OutlinedButton(enabled = enabled, onClick = { editing = preset }) { Text("Add ${preset.name}") }
            }
            OutlinedButton(enabled = enabled, onClick = {
                val id = UUID.randomUUID().toString().replace("-", "").take(24)
                editing = ModelProvider(id = id, name = "", baseUrl = "")
            }) { Text("Add custom provider") }
        }
    }
    editing?.let { provider ->
        val existing = providers.any { it.id == provider.id }
        ProviderEditor(
            initial = provider,
            existing = existing,
            openRouterKey = openRouterKey,
            openAiKey = openAiKey,
            onTest = onTest,
            onDismiss = { editing = null },
            onSave = { updated ->
                onChange(if (existing) providers.map { if (it.id == updated.id) updated else it } else providers + updated)
                editing = null
            },
            onAutoSave = { updated ->
                onChange(if (existing) providers.map { if (it.id == updated.id) updated else it } else providers + updated)
            },
        )
    }
}

@Composable
private fun ProviderEditor(
    initial: ModelProvider,
    existing: Boolean,
    openRouterKey: String,
    openAiKey: String,
    onTest: suspend (ModelProvider) -> String,
    onDismiss: () -> Unit,
    onSave: (ModelProvider) -> Unit,
    /** Keeps the editor open; called a moment after a change once the provider is complete. */
    onAutoSave: (ModelProvider) -> Unit,
) {
    var draft by remember { mutableStateOf(initial) }
    var pasted by remember { mutableStateOf(false) }
    var autoSaved by remember { mutableStateOf<ModelProvider?>(null) }
    val autoSave by rememberUpdatedState(onAutoSave)
    var showKey by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var testResult by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val fixedUrl = initial.baseUrl.isNotBlank()

    fun update(provider: ModelProvider) {
        if (looksLikePaste(draft.apiKey, provider.apiKey) || looksLikePaste(draft.baseUrl, provider.baseUrl)) pasted = true
        draft = if (pasted) provider.copy(apiKey = cleanKey(provider.apiKey)) else provider
        error = null
        testResult = null
    }

    /** The provider to save on its own, or null while anything is missing or looks half-typed. Shows no error. */
    fun completeProvider(): ModelProvider? {
        val baseUrl = normalizeBaseUrl(draft.baseUrl) ?: return null
        val provider = draft.copy(name = draft.name.trim(), apiKey = cleanKey(draft.apiKey), baseUrl = baseUrl)
        if (provider.settingsError() != null || !keyLooksComplete(provider.apiKey, KeyKind.Other)) return null
        if (provider.apiKey in listOf(cleanKey(openRouterKey), cleanKey(openAiKey))) return null
        return provider
    }

    // Saves a moment after a paste or the last keystroke, so there's no button to press.
    LaunchedEffect(draft) {
        val provider = completeProvider() ?: return@LaunchedEffect
        if (provider == (autoSaved ?: initial.takeIf { existing })) return@LaunchedEffect
        delay(if (pasted) AUTO_SAVE_PASTE_DELAY_MS else AUTO_SAVE_DELAY_MS)
        pasted = false
        autoSave(provider)
        autoSaved = provider
    }

    fun checkedProvider(requireKey: Boolean): ModelProvider? {
        val provider = draft.copy(name = draft.name.trim(), apiKey = draft.apiKey.trim(),
            baseUrl = normalizeBaseUrl(draft.baseUrl) ?: draft.baseUrl)
        error = provider.settingsError() ?: when {
            requireKey && provider.apiKey.isEmpty() -> "Enter a provider API key."
            provider.apiKey.isNotEmpty() && provider.apiKey in listOf(openRouterKey.trim(), openAiKey.trim()) ->
                "A provider key must differ from the OpenRouter and OpenAI keys."
            else -> null
        }
        return provider.takeIf { error == null }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing) "Edit provider" else "New provider") },
        text = {
            val focus = LocalFocusManager.current
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = draft.name,
                    onValueChange = { update(draft.copy(name = it)) },
                    label = { Text("Provider name") },
                    enabled = !testing,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = draft.baseUrl,
                    onValueChange = { update(draft.copy(baseUrl = it)) },
                    label = { Text("HTTPS base URL") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    enabled = !testing,
                    readOnly = fixedUrl,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = draft.apiKey,
                    onValueChange = { update(draft.copy(apiKey = it)) },
                    label = { Text("Provider API key") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    enabled = !testing,
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showKey = !showKey }) {
                            Text(if (showKey) "Hide key" else "Show key", style = MaterialTheme.typography.labelSmall)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(enabled = !testing, onClick = {
                    focus.clearFocus()
                    testResult = null
                    checkedProvider(requireKey = true)?.let { provider ->
                        testing = true
                        showKey = false
                        scope.launch {
                            try {
                                testResult = onTest(provider)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                error = (e.message ?: "The provider key test failed.")
                                    .redact(provider.apiKey).redact(openRouterKey).redact(openAiKey)
                            } finally {
                                testing = false
                            }
                        }
                    }
                }) { Text(if (testing) "Testing provider key…" else "Test provider key") }
                error?.let {
                    Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.error)
                }
                testResult?.let {
                    Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.primary)
                }
                if (autoSaved != null && autoSaved == completeProvider()) {
                    Text("Saved", Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !testing, onClick = {
                checkedProvider(requireKey = !existing && autoSaved == null)?.let(onSave)
            }) { Text("Done") }
        },
        // Once the provider has saved itself, closing keeps it, so the button says Close rather than Cancel.
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (autoSaved != null) "Close" else "Cancel") } },
    )
}
