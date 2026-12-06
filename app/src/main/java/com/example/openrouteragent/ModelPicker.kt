package com.example.openrouteragent

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.text.NumberFormat

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ModelPicker(
    models: List<CatalogModel>,
    selected: CatalogModel?,
    requireTools: Boolean,
    loading: Boolean,
    error: String?,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    allowManual: Boolean = false,
    title: String = "OpenRouter models",
    requireImage: Boolean = false,
    imagePricing: Map<String, String?>? = null,
    onLoadImagePrice: (suspend (String) -> Unit)? = null,
    recentModels: List<String>? = null,
    disabledModels: Set<String> = emptySet(),
    onToggleDisabled: ((String, Boolean) -> Unit)? = null,
    canEdit: Boolean = true,
    /** Loads the routed price line for a model ID; null hides it. */
    routedPrice: (suspend (String) -> String?)? = null,
    /** The workspace whose provider and model rules filter the list, if any. */
    workspaceName: String? = null,
    /** Opens the API keys page, so a key can be added or changed from where models are chosen; null hides it. */
    onOpenKeys: (() -> Unit)? = null,
    onSelect: (CatalogModel) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var manage by rememberSaveable { mutableStateOf(false) }
    fun disabled(model: CatalogModel) = model.id in disabledModels || model.id.substringBefore(':') in disabledModels
    fun eligible(model: CatalogModel) =
        (!requireTools || model.supportsTools) && (!requireImage || model.supportsImageInput)
    var visionOnly by rememberSaveable { mutableStateOf(false) }
    var imagesOnly by rememberSaveable { mutableStateOf(false) }
    val visible = (recentModels?.let(models::recentFirst) ?: models).filter { model ->
        (manage || (!disabled(model) && eligible(model) && (!visionOnly || model.readsImages) && (!imagesOnly || model.makesImages))) &&

            (model.name.contains(query.trim(), ignoreCase = true) || model.id.contains(query.trim(), ignoreCase = true))
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f))
                onOpenKeys?.let { SymbolAction("API key", StudioSymbols.Key, it) }
            }
        },

        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CopyableOutlinedTextField(query, { query = it }, label = { Text("Search models") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                if (requireImage && !manage) {
                    Text("Showing models that accept images.", style = MaterialTheme.typography.bodySmall)
                } else if (requireTools && !manage) {
                    Text("Showing models that support your enabled tools.", style = MaterialTheme.typography.bodySmall)
                }
                if (onToggleDisabled != null) {
                    FilterChip(selected = manage, onClick = { manage = !manage }, label = { Text("Manage models") })
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(visionOnly, { visionOnly = !visionOnly }, label = { Text("Reads images") })
                    FilterChip(imagesOnly, { imagesOnly = !imagesOnly }, label = { Text("Makes images") })
                }
                if (workspaceName != null) {
                    Text("OpenRouter models are filtered by $workspaceName.", style = MaterialTheme.typography.bodySmall)
                }
                if (selected != null && routedPrice != null) {
                    RoutedPriceLine(selected) { routedPrice(selected.id) }

                }
                val typed = query.trim()
                if (allowManual && typed.length in 1..256 && typed.none(Char::isWhitespace) &&
                    models.none { it.id == typed } && typed !in disabledModels &&
                    typed.substringBefore(':') !in disabledModels) {
                    TextButton(onClick = { onSelect(CatalogModel(typed, typed, 0, emptySet())) }) {
                        Text("Use as a model ID")
                    }
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error != null) CopyableText(error, color = MaterialTheme.colorScheme.error)
                if (!loading && error == null && visible.isEmpty()) {
                    Text(if (query.isNotBlank()) "No matches." else "No eligible models.")
                }
                LazyColumn(Modifier.heightIn(max = 330.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(visible, key = { it.id }) { model ->
                        val current = selected?.id == model.id
                        val disabled = disabled(model)
                        if (onLoadImagePrice != null && !loading) {
                            LaunchedEffect(model.id) { onLoadImagePrice(model.id) }
                        }
                        // The whole card is the tap target. Its text is plain, not selectable, because selectable
                        // text takes the tap for itself and the model was only picked from the name line.
                        OutlinedSection(
                            modifier = Modifier.modelCardTap(current, canEdit && !disabled && eligible(model)) { onSelect(model) },
                            highlighted = current,
                        ) {
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp),

                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(model.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                                if (current) Icon(Icons.Default.Check, "Selected model")
                            }
                            Text(model.id, style = MaterialTheme.typography.bodySmall)
                            val details = listOfNotNull(
                                model.contextLength.takeIf { it > 0 }?.let {
                                    NumberFormat.getIntegerInstance().format(it) + " context tokens"
                                },
                                priceLabel(model.pricing),
                            )
                            if (details.isNotEmpty()) {
                                Text(details.joinToString(" · "), style = MaterialTheme.typography.labelSmall)
                            }
                            val labels = capabilityLabels(model)
                            if (labels.isNotEmpty()) {
                                Text(labels.joinToString(" · "), style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary)
                            }
                            retirementLabel(model)?.let {
                                Text(it, style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error)
                            }
                            if (imagePricing != null) {
                                Text(when {
                                    model.id !in imagePricing -> "Loading price…"
                                    else -> imagePricing[model.id] ?: "Image pricing unavailable"
                                }, style = MaterialTheme.typography.bodySmall)
                            }
                            if (manage && onToggleDisabled != null) {
                                val id = model.id.substringBefore(':').takeIf { it in disabledModels } ?: model.id
                                TextButton(enabled = canEdit, onClick = { onToggleDisabled(id, !disabled) }) {
                                    Text(if (disabled) "Enable" else "Disable")
                                }

                            }
                        }
                    }
                }
            }
        },
        confirmButton = { SymbolAction("Done", Icons.Default.Check, onDismiss) },
        dismissButton = { SymbolAction("Refresh", Icons.Default.Refresh, onRefresh, enabled = !loading) },
    )
}

/** Makes a model card one button: rounded ripple, picked on a single tap anywhere on it. */
@Composable
private fun Modifier.modelCardTap(current: Boolean, enabled: Boolean = true, onTap: () -> Unit): Modifier =
    clip(MaterialTheme.shapes.medium)
        .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Select model", onClick = onTap)
        .semantics { selected = current }

/**
 * One line with the price OpenRouter would charge for the chosen provider, model and routing mode, loaded
 * from the model's endpoint list. [key] reloads it when the model or the routing settings change.
 */
@Composable
internal fun RoutedPriceLine(key: Any?, load: suspend () -> String?) {
    val text by produceState<String?>("Checking the price…", key) {
        value = "Checking the price…"
        value = try {
            load()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            "Price unavailable. ${e.message?.take(160).orEmpty()}".trim()
        }
    }
    text?.let {
        Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
    }
}
