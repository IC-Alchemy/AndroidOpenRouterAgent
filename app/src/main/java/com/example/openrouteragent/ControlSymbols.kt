package com.example.openrouteragent

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import java.util.concurrent.TimeUnit

internal class ControlLabelPreferences(context: Context) {
    val prefs: SharedPreferences = context.getSharedPreferences("ui_state", Context.MODE_PRIVATE)

    fun startOnboarding(now: Long = System.currentTimeMillis()) {
        if (!prefs.contains(FIRST_LAUNCH)) prefs.edit().putLong(FIRST_LAUNCH, now).apply()
    }

    fun showLabels(now: Long = System.currentTimeMillis()): Boolean {
        val firstLaunch = prefs.getLong(FIRST_LAUNCH, now)
        return prefs.getBoolean(SHOW_LABELS, now - firstLaunch < TimeUnit.DAYS.toMillis(1))
    }

    fun setShowLabels(visible: Boolean) = prefs.edit().putBoolean(SHOW_LABELS, visible).apply()

    private companion object {
        const val SHOW_LABELS = "show_control_labels"
        const val FIRST_LAUNCH = "control_label_onboarding_started"
    }
}

internal data class ControlLabels(val visible: Boolean, val setVisible: (Boolean) -> Unit)

internal val LocalControlLabels = staticCompositionLocalOf { ControlLabels(true) {} }

@Composable
internal fun rememberControlLabels(): ControlLabels {
    val context = LocalContext.current.applicationContext
    val settings = remember(context) { ControlLabelPreferences(context) }
    var visible by remember(settings) { mutableStateOf(settings.showLabels()) }
    DisposableEffect(settings) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> visible = settings.showLabels() }
        settings.prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { settings.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return ControlLabels(visible) {
        visible = it
        settings.setShowLabels(it)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ControlTooltip(label: String, enabled: Boolean = true, content: @Composable () -> Unit) {
    if (enabled) {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
            tooltip = { PlainTooltip { Text(label) } },
            state = rememberTooltipState(),
            content = content,
        )
    } else {
        content()
    }
}

@Composable
internal fun SymbolLabel(label: String, icon: ImageVector, badge: String? = null) {
    val showLabels = LocalControlLabels.current.visible
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = label.takeUnless { showLabels }, modifier = Modifier.size(18.dp))
        if (showLabels) Text(label)
        else if (badge != null) Text(badge, modifier = Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
internal fun SymbolAction(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    enabled: Boolean = true,
    shape: Shape = ButtonDefaults.textShape,
    colors: ButtonColors = ButtonDefaults.textButtonColors(),
) {
    val showLabels = LocalControlLabels.current.visible
    ControlTooltip(label, enabled = !showLabels) {
        TextButton(onClick = onClick, enabled = enabled, shape = shape, colors = colors,
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
            SymbolLabel(label, icon)
        }
    }
}

@Composable
internal fun ControlLabelsToggle() {
    val labels = LocalControlLabels.current
    val action = if (labels.visible) "Hide control labels" else "Show control labels"
    ControlTooltip(action) {
        IconButton(onClick = { labels.setVisible(!labels.visible) }, modifier = Modifier.size(48.dp)
            .semantics { stateDescription = if (labels.visible) "Labels" else "Symbols" }) {
            Icon(StudioSymbols.Labels, action,
                tint = if (labels.visible) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal object StudioSymbols {
    val Agent = symbol("Agent", "M12 3 L15 8 L12 13 L9 8 Z M9 9 L5 14 M15 9 L19 14 " +
        "M3 14 H7 V18 H3 Z M17 14 H21 V18 H17 Z M12 13 V18 M10 18 H14 V22 H10 Z")
    val Models = symbol("Models", "M12 3 L21 8 L12 13 L3 8 Z M3 12 L12 17 L21 12 M3 16 L12 21 L21 16")
    val Chat = symbol("Chat", "M3 5 H21 V16 H10 L5 20 V16 H3 Z M7 9 H17 M7 12 H13")
    val Chats = symbol("Chats", "M3 4 H17 V14 H9 L5 18 V14 H3 Z M20 8 H22 V18 H18 V21 L14 18 H11")
    /** A chat panel over a page: the side conversation. */
    val SideConversation = symbol("Side conversation", "M3 4 H21 V20 H3 Z M13 4 V20 M15.5 8.5 H19 M15.5 11.5 H19 " +
        "M15.5 14.5 H17.5")
    val NewChat = symbol("New chat", "M3 5 H21 V16 H10 L5 20 V16 H3 Z M9 10.5 H15 M12 7.5 V13.5")
    /** Two speech bubbles: two models talking to each other. */
    val Conversation = symbol("Conversation mode", "M3 5 H12 V12 H7 L4 15 V12 H3 Z M12 9 H21 V16 H17 L14 19 V16 H12 Z")
    val Labels = symbol("Labels", "M3 17 L7 7 L11 17 M4.5 14 H9.5 M14 11 H18 Q21 11 21 14 V17 H16 " +
        "Q14 17 14 15 Q14 14 16 14 H21")
    val Folder = symbol("Folder", "M3 6 H9 L11 8 H21 V19 H3 Z")
    val Workspace = symbol("Workspace", "M7 18 H18 A4 4 0 0 0 19 10 A6 6 0 0 0 7 9 A4.5 4.5 0 0 0 7 18 Z " +
        "M9 13 H15 M9 16 H13")
    val Sandbox = symbol("Sandbox", "M3 6 H21 V19 H3 Z M7 10 L10 13 L7 16 M13 16 H17")
    val Network = symbol("Network", "M5 6 H9 V10 H5 Z M15 6 H19 V10 H15 Z M10 16 H14 V20 H10 Z M9 8 H15 M7 10 L11 16 M17 10 L13 16")
    val Usage = symbol("Usage", "M4 4 V20 H21 M8 16 V12 M13 16 V7 M18 16 V10")
    val Activity = symbol("Activity", "M3 12 H7 L9 6 L13 18 L16 9 L18 12 H21")
    val Stop = symbol("Stop", "M6 6 H18 V18 H6 Z")
    val Copy = symbol("Copy", "M8 8 H21 V21 H8 Z M16 5 V3 H3 V16 H5")
    val File = symbol("File", "M6 3 H14 L19 8 V21 H6 Z M14 3 V8 H19 M9 13 H16 M9 16 H16")
    val NewFolder = symbol("New folder", "M3 6 H9 L11 8 H21 V19 H3 Z M9 13.5 H15 M12 10.5 V16.5")
    val NewFile = symbol("New file", "M6 3 H14 L19 8 V21 H6 Z M14 3 V8 H19 M10 15 H16 M13 12 V18")
    val Import = symbol("Import", "M3 14 V20 H21 V14 M12 4 V15 M8 11 L12 15 L16 11")
    val Export = symbol("Export", "M3 14 V20 H21 V14 M12 15 V4 M8 8 L12 4 L16 8")
    val Detach = symbol("Detach", "M4 12 H10 M14 12 H20 M9 8 L13 4 M11 20 L15 16")
    val MiniApps = symbol("Mini apps", "M4 4 H10 V10 H4 Z M14 4 H20 V10 H14 Z M4 14 H10 V20 H4 Z M14 14 H20 V20 H14 Z")
    val Decisions = symbol("Decisions", "M12 22 V14 M12 14 L7 9 M12 14 L17 9 M4 6.5 A3 3 0 1 0 10 6.5 " +
        "A3 3 0 1 0 4 6.5 M14 6.5 A3 3 0 1 0 20 6.5 A3 3 0 1 0 14 6.5")
    val Video = symbol("Video", "M3 6 H15 V18 H3 Z M15 10 L21 7 V17 L15 14")
    val Audio = symbol("Audio", "M9 18 V5 L20 3 V16 M9 18 A3 3 0 1 1 3 18 A3 3 0 1 1 9 18 M20 16 A3 3 0 1 1 14 16 " +
        "A3 3 0 1 1 20 16")
    /** The toolbox that opens tools, skills, subagents, mini apps and the other places from one screen. */
    val Toolbox = symbol("Tools and apps", "M3 9 H21 V20 H3 Z M8 9 V5 H16 V9 M3 14 H21 M10 12.5 V15.5 H14 V12.5")
    val Key = symbol("Key", "M3.5 12 A4 4 0 1 0 11.5 12 A4 4 0 1 0 3.5 12 M11.5 12 H21 M17.5 12 V15.5 M21 12 V14.5")
    val Tools = symbol("Tools", "M14.5 3.5 A5 5 0 0 0 10.5 10 L3.5 17 L7 20.5 L14 13.5 A5 5 0 0 0 20.5 9.5 L17.5 12.5 " +
        "L13.5 11.5 L12.5 7.5 Z")
    val Skills = symbol("Skills", "M3 5 H9 A3 3 0 0 1 12 8 V20 A2 2 0 0 0 10 18 H3 Z M21 5 H15 A3 3 0 0 0 12 8 V20 " +
        "A2 2 0 0 1 14 18 H21 Z")
    val Guide = symbol("Guide", "M3 12 A9 9 0 1 0 21 12 A9 9 0 1 0 3 12 M9.5 9.5 A2.5 2.5 0 1 1 12 12 V14 M12 17 V17.2")
    val NewMiniApp = symbol("Create mini app", "M4 4 H10 V10 H4 Z M4 14 H10 V20 H4 Z M14 14 H20 V20 H14 Z M14 7 H20 M17 4 V10")

    val Attach = symbol("Attach", "M16 7 V16 A4 4 0 0 1 8 16 V6 A2.5 2.5 0 0 1 13 6 V15 A1 1 0 0 1 11 15 V8")
    val Camera = symbol("Camera", "M3 8 H7 L9 5 H15 L17 8 H21 V19 H3 Z M8.5 13.5 A3.5 3.5 0 1 0 15.5 13.5 " +
        "A3.5 3.5 0 1 0 8.5 13.5")
    val Photo = symbol("Photo", "M3 5 H21 V19 H3 Z M3 16 L8 11 L13 16 L16 13 L21 18 M14 9 A1.5 1.5 0 1 0 17 9 " +
        "A1.5 1.5 0 1 0 14 9")
    val Bookmark = symbol("Saved prompts", "M6 3 H18 V21 L12 16.5 L6 21 Z")
    val BookmarkAdd = symbol("Save prompt", "M6 3 H18 V21 L12 16.5 L6 21 Z M12 7 V13 M9 10 H15")
    val Speaker = symbol("Read aloud", "M4 9 H8 L13 5 V19 L8 15 H4 Z M16 9 A4 4 0 0 1 16 15 " +
        "M18.5 6.5 A7.5 7.5 0 0 1 18.5 17.5")

    private fun symbol(name: String, data: String): ImageVector = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(pathData = PathParser().parsePathString(data).toNodes(), stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.65f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
        .build()
}
