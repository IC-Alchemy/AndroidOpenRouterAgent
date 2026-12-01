package com.example.openrouteragent

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

/** Whether a file path names a Markdown document, by extension. */
internal fun isMarkdownPath(path: String?): Boolean =
    path != null && path.substringAfterLast('.', "").lowercase() in setOf("md", "markdown", "mdown", "mkd")

/** Remembers, per file, whether the viewer shows the Markdown source instead of the rendered page. */
internal class MarkdownViewPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("markdown_view", Context.MODE_PRIVATE)

    fun showsSource(path: String): Boolean = runCatching { prefs.getBoolean(key(path), false) }.getOrDefault(false)

    fun setShowsSource(path: String, source: Boolean) {
        runCatching { prefs.edit().putBoolean(key(path), source).apply() }
    }

    private fun key(path: String) = "source:$path"
}

/**
 * A Markdown file as a rendered page, with the raw text one tap away. It uses [MarkdownText], the renderer replies use,
 * so the two cannot drift apart. External links open in the browser; only web, mail and phone addresses are followed.
 */
@Composable
internal fun MarkdownFilePreview(path: String, text: String) {
    val context = LocalContext.current
    val prefs = remember { MarkdownViewPrefs(context) }
    var source by remember(path) { mutableStateOf(prefs.showsSource(path)) }
    val clipboard = LocalSelectionClipboard.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !source, onClick = { source = false; prefs.setShowsSource(path, false) },
                label = { Text("Rendered") })
            FilterChip(selected = source, onClick = { source = true; prefs.setShowsSource(path, true) },
                label = { Text("Source") })
            TextButton(onClick = { clipboard.copy(text) }) { Text("Copy") }
            TextButton(onClick = { shareText(context, fileName(path), text) }) { Text("Share") }
        }
        Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium) {
            if (source) {
                SelectionContainer(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp)) {
                    Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            } else {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp)) {
                    MarkdownText(text)
                }
            }
        }
    }
}

private fun shareText(context: Context, title: String, text: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, title)
        putExtra(Intent.EXTRA_TEXT, text)
    }
    runCatching { context.startActivity(Intent.createChooser(send, "Share $title").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
