package com.example.openrouteragent

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.text.NumberFormat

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
    onSelect: (CatalogModel) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var manage by rememberSaveable { mutableStateOf(false) }
    fun disabled(model: CatalogModel) = model.id in disabledModels || model.id.substringBefore(':') in disabledModels
    fun eligible(model: CatalogModel) =
        (!requireTools || model.supportsTools) && (!requireImage || model.supportsImageInput)
    val visible = (recentModels?.let(models::recentFirst) ?: models).filter { model ->
        (manage || (!disabled(model) && eligible(model))) &&
            (model.name.contains(query.trim(), ignoreCase = true) || model.id.contains(query.trim(), ignoreCase = true))
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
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
                    Text(if (query.isNotBlank()) "No matches." else "OpenRouter returned no eligible models.")
                }
                LazyColumn(Modifier.heightIn(max = 330.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(visible, key = { it.id }) { model ->
                        val current = selected?.id == model.id
                        val disabled = disabled(model)
                        if (onLoadImagePrice != null && !loading) {
                            LaunchedEffect(model.id) { onLoadImagePrice(model.id) }
                        }
                        OutlinedSection(highlighted = current) {
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .clickable(enabled = canEdit && !disabled && eligible(model), role = Role.Button,
                                    onClickLabel = "Select model") { onSelect(model) },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(model.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                                if (current) Icon(Icons.Default.Check, "Selected model")
                            }
                            CopyableText(model.id, style = MaterialTheme.typography.bodySmall)
                            val price = when {
                                imagePricing == null -> model.tokenPriceLabel
                                model.id !in imagePricing -> "Loading price…"
                                else -> imagePricing[model.id] ?: "Image pricing unavailable"
                            }
                            Text(price, style = MaterialTheme.typography.bodySmall)
                            if (model.contextLength > 0) {
                                val count = NumberFormat.getIntegerInstance().format(model.contextLength)
                                Text(if (model.supportsImageInput) "$count context tokens · Image input" else "$count context tokens",
                                    style = MaterialTheme.typography.labelSmall)
                            } else if (imagePricing == null && model.supportsImageInput) {
                                Text("Image input", style = MaterialTheme.typography.labelSmall)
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
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
        dismissButton = { TextButton(onClick = onRefresh, enabled = !loading) { Text("Refresh") } },
    )
}
