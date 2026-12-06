package com.example.openrouteragent

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal

@Composable
internal fun ImageStudio(
    agent: AgentViewModel, onModelPicker: () -> Unit, onFirstGeneration: () -> Unit, onConnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    val model = agent.selectedImageModel
    val busy = agent.isGeneratingImage || agent.activePrompt != null || agent.isSavingSettings ||
        agent.isWorkingChat || agent.isModerating
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 680.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Images", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                        TextButton(onClick = onDismiss) { Text("Back to chat") }
                    }
                    if (agent.providerReady) {
                        OutlinedButton(onClick = onModelPicker, enabled = !busy) {
                            Text(model?.name ?: "Choose image model")
                        }
                    }
                    CopyableOutlinedTextField(
                        agent.imagePrompt, { agent.imagePrompt = it },
                        label = { Text("Describe the image") }, minLines = 3, maxLines = 8,
                        enabled = !busy, modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(enabled = !busy && agent.imagePrompt.isNotBlank(), onClick = {
                            when {
                                !agent.providerReady -> onConnect()
                                model == null -> onFirstGeneration()
                                else -> agent.generateImage()
                            }
                        }) { Text("Generate image") }
                        if (agent.isGeneratingImage) {
                            TextButton(onClick = agent::cancelImageGeneration) { Text("Cancel") }
                        }
                    }
                    if (agent.isGeneratingImage) LinearProgressIndicator(Modifier.fillMaxWidth())
                    agent.imageGenerationError?.let {
                        CopyableText(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    agent.imageGenerationCost?.let {
                        val cost = BigDecimal.valueOf(it).stripTrailingZeros().toPlainString()
                        Text("Generation cost $$cost", style = MaterialTheme.typography.bodySmall)
                    }
                    agent.generatedImages.forEach { image ->
                        ChatImageTile(image, agent.studioImages, allowExport = true)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChatImageTile(image: ChatImage, store: ChatImageStore, allowExport: Boolean) {
    data class Preview(val bitmap: Bitmap?)
    var preview by remember(image, store) { mutableStateOf<Preview?>(null) }
    LaunchedEffect(image, store) {
        preview = withContext(Dispatchers.IO) {
            Preview(runCatching { store.preview(image, maxEdge = if (allowExport) 1280 else 450) }.getOrNull())
        }
    }
    Column {
        val bitmap = preview?.bitmap
        when {
            bitmap != null -> Image(bitmap.asImageBitmap(), image.name, contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().aspectRatio((bitmap.width.toFloat() / bitmap.height).coerceIn(0.5f, 4f)))
            preview == null -> CircularProgressIndicator(Modifier.padding(8.dp).size(24.dp))
            else -> Text("Preview unavailable · ${image.name}", style = MaterialTheme.typography.bodySmall)
        }
        if (allowExport) {
            val resolver = LocalContext.current.contentResolver
            val scope = rememberCoroutineScope()
            var exportStatus by remember(image) { mutableStateOf<String?>(null) }
            val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(image.mimeType)) { uri ->
                if (uri != null) scope.launch {
                    try {
                        resolver.writeCreatedDocument(uri) { store.export(image, uri) }
                        exportStatus = "Image saved"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        exportStatus = "Could not save the image"
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { create.launch(image.name) }) { Text("Save image") }
                exportStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}
