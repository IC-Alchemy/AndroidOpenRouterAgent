package com.example.openrouteragent.ui.swarm

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import com.example.openrouteragent.AgentStorage
import com.example.openrouteragent.JvmSafeDirectoryPathHandler
import com.example.openrouteragent.OpenRouterAgentTheme
import com.example.openrouteragent.StudioHairlineWidth
import com.example.openrouteragent.isDarkThemeForAppearance
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URI
import java.net.URISyntaxException
import java.time.ZoneId
import java.util.Locale

// The replay viewer: the player (assets/replay/player.html) with one run's bundle embedded, shown in a locked-down WebView, plus the
// actions the owner needs most: summary, save offline, save to phone and share.

// --- what the viewer may load and follow ---

private const val REPLAY_HOST = "appassets.androidplatform.net"
private const val VIEW_PATH = "/replay/view.html"
private const val MAX_LINK_LENGTH = 4096

private fun parseUrl(url: String): URI? = try { URI(url) } catch (_: URISyntaxException) { null }

private fun URI.isReplayDomain() = scheme.equals("https", ignoreCase = true) && rawUserInfo == null && host.equals(REPLAY_HOST, ignoreCase = true) &&
    (port == -1 || port == 443)

/**
 * True only for a page of this app's own virtual domain: https on `appassets.androidplatform.net`, no credentials, the default port, and
 * a plain path under `/replay/` (no `..`, no escapes). Everything else is blocked in the viewer.
 */
internal fun isAllowedReplayUrl(url: String): Boolean {
    val uri = parseUrl(url) ?: return false
    if (!uri.isReplayDomain()) return false
    val path = uri.rawPath ?: return false
    return path.startsWith("/replay/") && ".." !in path && '\\' !in path && '%' !in path
}

/** What to do with a navigation the viewer's page asks for. */
internal sealed interface ReplayNav {
    /** The viewer's own page (a reload, a #fragment): the WebView may load it. */
    data object Allow : ReplayNav
    /** Never navigate the viewer itself, and drop every scheme but http and https. */
    data object Drop : ReplayNav
    /** A web link the user tapped: hand it to the system browser. */
    data class OpenExternally(val url: String) : ReplayNav
}

internal fun replayNavigation(url: String, hasGesture: Boolean): ReplayNav {
    if (url.length > MAX_LINK_LENGTH) return ReplayNav.Drop
    val uri = parseUrl(url) ?: return ReplayNav.Drop
    if (isAllowedReplayUrl(url) && uri.rawPath == VIEW_PATH) return ReplayNav.Allow
    val scheme = uri.scheme?.lowercase()
    if (scheme != "http" && scheme != "https") return ReplayNav.Drop
    val host = uri.host?.takeIf { it.isNotBlank() } ?: return ReplayNav.Drop
    if (host.equals(REPLAY_HOST, ignoreCase = true)) return ReplayNav.Drop
    // A page that navigates by itself (no tap) never reaches the browser.
    return if (hasGesture) ReplayNav.OpenExternally(url) else ReplayNav.Drop
}

/** Serves `cacheDir/replay/` at `https://appassets.androidplatform.net/replay/`; nothing else is mapped. */
internal fun createReplayAssetLoader(context: Context): WebViewAssetLoader {
    val app = context.applicationContext
    val dir = replayViewDir(app).also { it.mkdirs() }
    // AndroidX's InternalStoragePathHandler hardcodes '/' when it checks the folder, which fails on Windows (Robolectric on a dev PC).
    val handler: WebViewAssetLoader.PathHandler = if (File.separatorChar == '/') WebViewAssetLoader.InternalStoragePathHandler(app, dir)
        else JvmSafeDirectoryPathHandler(dir)
    return WebViewAssetLoader.Builder().addPathHandler("/replay/", handler).build()
}

private fun plain(code: Int, reason: String) = WebResourceResponse("text/plain", "UTF-8", code, reason, emptyMap(), ByteArrayInputStream(ByteArray(0)))

internal class ReplayWebViewClient(
    private val loader: WebViewAssetLoader,
    /** A web link the user tapped. */
    private val onLink: (String) -> Unit,
    private val onPageLoaded: (WebView) -> Unit,
    private val onRendererGone: () -> Unit,
) : WebViewClient() {
    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse = interceptUrl(request.url.toString())

    /** The replay's own files, 404 when one is missing (the app's domain never reaches the network), and 403 for everything else. */
    internal fun interceptUrl(url: String): WebResourceResponse {
        if (!isAllowedReplayUrl(url)) return plain(403, "Forbidden")
        val response = loader.shouldInterceptRequest(Uri.parse(url))?.takeIf { it.data != null } ?: return plain(404, "Not Found")
        if (response.encoding.isNullOrBlank() && response.mimeType?.startsWith("text/") == true) response.encoding = "UTF-8"
        if (response.statusCode == 0) response.setStatusCodeAndReasonPhrase(200, "OK")
        return response
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = blocks(request.url.toString(), request.hasGesture())

    /** True when the navigation is stopped here (everything but the viewer's own page). A tapped web link goes to the browser. */
    internal fun blocks(url: String, hasGesture: Boolean): Boolean = when (val nav = replayNavigation(url, hasGesture)) {
        ReplayNav.Allow -> false
        ReplayNav.Drop -> true
        is ReplayNav.OpenExternally -> { onLink(nav.url); true }
    }

    override fun onPageFinished(view: WebView, url: String?) = onPageLoaded(view)

    /** A dead renderer (a very long run on a small phone) must not take the app down with it. */
    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean { onRendererGone(); return true }
}

@SuppressLint("SetJavaScriptEnabled") // The page is this app's own player; it can reach no file, content provider, window or network.
internal fun configureReplayWebViewSettings(settings: WebSettings) {
    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = false
        allowFileAccess = false
        allowContentAccess = false
        javaScriptCanOpenWindowsAutomatically = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        setGeolocationEnabled(false)
        setSupportMultipleWindows(false)
    }
}

internal fun createReplayWebView(context: Context, client: ReplayWebViewClient): WebView = WebView(context).apply {
    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    configureReplayWebViewSettings(settings)
    webViewClient = client
    // The player asks for nothing: refuse permissions, dialogs and file pickers.
    webChromeClient = object : WebChromeClient() {
        override fun onPermissionRequest(request: PermissionRequest) = request.deny()
        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult): Boolean { result.cancel(); return true }
        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult): Boolean { result.cancel(); return true }
        override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult): Boolean { result.cancel(); return true }
        override fun onShowFileChooser(webView: WebView?, callback: ValueCallback<Array<Uri>>?, params: WebChromeClient.FileChooserParams?): Boolean {
            callback?.onReceiveValue(null); return true
        }
    }
}

/** What the viewer says when the phone's web view can't unpack the replay (the player needs DecompressionStream, WebView 80+). */
internal const val webViewTooOldText = "This phone's web view is too old to play replays (it needs Android System WebView 80 or newer). " +
    "Update it in the Play Store, or use Share or Save to phone and open the file in another browser."

/** The result of `typeof DecompressionStream === 'function'` as evaluateJavascript hands it back. */
internal fun canDecompress(result: String?): Boolean = result?.trim() == "true"

// --- the screen ---

internal data class ReplayActions(
    val onBack: () -> Unit = {}, val onRetry: () -> Unit = {}, val onSummary: () -> Unit = {}, val onSaveOffline: () -> Unit = {},
    val onSaveFile: () -> Unit = {}, val onShare: () -> Unit = {}, val onDismissNotice: (ReplayNoticeKind) -> Unit = {},
    val onDismissOffer: () -> Unit = {}, val onStay: () -> Unit = {}, val onLeave: () -> Unit = {},
)

private fun subtitle(info: ReplayInfo, zone: ZoneId, locale: Locale): String {
    val facts = "${usd(info.spent)} · ${agentsLabel(info.agents)}"
    return if (info.inProgress) "Unfinished · as of ${formatRunTime(info.asOf(), zone, locale)} · $facts" else "${statusLabel(info.status)} · $facts"
}

/**
 * The viewer's chrome around the web view ([web] draws it): title and run facts, the four actions, notices, and the one-time export
 * offer a live run's "Export replay" opens with. Busy labels show only for work in [work]; a failure stays as a notice until dismissed.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun ReplayContent(source: RunSource, load: ReplayLoad, work: Set<ReplayWork>, notices: List<ReplayNotice>,
    actions: ReplayActions, offerExport: Boolean = false, confirmLeave: Boolean = false, viewerProblem: String? = null,
    zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault(),
    web: @Composable (ReplayLoad.Ready, Modifier) -> Unit = { _, modifier -> Box(modifier) }) {
    val ready = load as? ReplayLoad.Ready
    Scaffold(topBar = {
        TopAppBar(expandedHeight = 56.dp, title = {
            Column {
                Text(ready?.info?.goal?.takeIf { it.isNotBlank() } ?: "Replay", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                ready?.let { Text(subtitle(it.info, zone, locale), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }, navigationIcon = { IconButton(onClick = actions.onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (ready != null) ActionStrip(source, ready.info, work, actions)
            notices.forEach { NoticeRow(it, onDismiss = { n -> actions.onDismissNotice(n) }, onRetry = actions.onRetry) }
            if (ready != null && offerExport) ExportOffer(ready.info, actions, zone, locale)
            viewerProblem?.let { ProblemBanner(it) }
            when (load) {
                is ReplayLoad.Loading -> Column(Modifier.fillMaxWidth().weight(1f), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text(load.text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                is ReplayLoad.Failed -> Box(Modifier.fillMaxWidth().weight(1f)) {
                    if (load.retryable) SwarmEmptyState("Couldn't open this replay", load.message, action = {
                        FilledTonalButton(onClick = actions.onRetry, modifier = Modifier.heightIn(min = 48.dp)) { Text("Retry") }
                    }) else SwarmEmptyState("Couldn't open this replay", load.message)
                }
                is ReplayLoad.Ready -> Box(Modifier.fillMaxWidth().weight(1f)) {
                    web(load, Modifier.fillMaxSize())
                    if (ReplayWork.REFRESH in work) Surface(Modifier.align(Alignment.TopCenter).padding(8.dp), shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text("Refreshing the replay…", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
    if (confirmLeave) AlertDialog(onDismissRequest = actions.onStay, title = { Text("Stop waiting for the summary?") },
        text = { Text("The server may already be writing it and could still charge your OpenRouter key. If you leave now, the cost can't be shown here.") },
        confirmButton = { TextButton(onClick = actions.onLeave) { Text("Leave") } },
        dismissButton = { TextButton(onClick = actions.onStay) { Text("Keep waiting") } })
}

/** Exporting comes first and nothing scrolls out of sight: the buttons wrap onto a second line on a narrow phone. */
@OptIn(ExperimentalLayoutApi::class)
@Composable private fun ActionStrip(source: RunSource, info: ReplayInfo, work: Set<ReplayWork>, actions: ReplayActions) {
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val writing = ReplayWork.SAVE_FILE in work
        ActionButton(if (writing) "Saving…" else "Save to phone", busy = writing, enabled = true, onClick = actions.onSaveFile)
        val sharing = ReplayWork.SHARE in work
        ActionButton(if (sharing) "Preparing…" else "Share", busy = sharing, enabled = true, onClick = actions.onShare)
        // Save offline and the summary belong to the server's copy: a saved replay can't be refreshed without swapping what it shows,
        // so open the run from "On server" to summarise it.
        if (source is RunSource.Server) {
            val saving = ReplayWork.SAVE_OFFLINE in work
            ActionButton(if (saving) "Saving…" else "Save offline", busy = saving, enabled = true, onClick = actions.onSaveOffline)
            val summary = info.summaryAction()
            val summarising = ReplayWork.SUMMARY in work
            ActionButton(if (summarising) "Writing summary…" else summary.label, busy = summarising, enabled = summary != SummaryAction.CURRENT, onClick = actions.onSummary)
        }
    }
}

@Composable private fun ActionButton(label: String, busy: Boolean, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, enabled = enabled && !busy, modifier = Modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 16.dp)) {
        if (busy) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)) }
        Text(label, maxLines = 1)
    }
}

@Composable private fun NoticeRow(notice: ReplayNotice, onDismiss: (ReplayNoticeKind) -> Unit, onRetry: () -> Unit) {
    val container = if (notice.error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    val content = if (notice.error) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp).semantics {
        liveRegion = if (notice.error) LiveRegionMode.Assertive else LiveRegionMode.Polite
    }, shape = MaterialTheme.shapes.medium, color = container, contentColor = content) {
        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(notice.text, Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
            if (notice.canRetry) TextButton(onClick = onRetry, modifier = Modifier.heightIn(min = 48.dp)) { Text("Retry") }
            IconButton(onClick = { onDismiss(notice.kind) }, modifier = Modifier.size(48.dp)) { Icon(Icons.Default.Close, "Dismiss") }
        }
    }
}

/** What "Export replay" from a live run opens with: the file's honest label, and Save/Share one tap away. */
@Composable private fun ExportOffer(info: ReplayInfo, actions: ReplayActions, zone: ZoneId, locale: Locale) {
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer) {
        Row(Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Export this replay", style = MaterialTheme.typography.titleSmall)
                Text(if (info.inProgress) "This run is still going. The file will say Unfinished, as of ${formatRunTime(info.asOf(), zone, locale)}."
                    else "Save it as one file that opens offline in any browser, or share it.", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = actions.onSaveFile, modifier = Modifier.heightIn(min = 48.dp)) { Text("Save to phone") }
                    OutlinedButton(onClick = actions.onShare, modifier = Modifier.heightIn(min = 48.dp)) { Text("Share") }
                }
            }
            IconButton(onClick = actions.onDismissOffer, modifier = Modifier.size(48.dp)) { Icon(Icons.Default.Close, "Dismiss export offer") }
        }
    }
}

@Composable private fun ProblemBanner(text: String) {
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
        shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        border = androidx.compose.foundation.BorderStroke(StudioHairlineWidth, MaterialTheme.colorScheme.tertiary.copy(alpha = .4f))) {
        Text(text, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * Full-screen replay of one run. Extras: `run_id`, `source` (`server` or `saved`), and `export` (true from a live run's "Export replay":
 * the viewer then offers Save to phone and Share at once). Not exported.
 */
class ReplayActivity : ComponentActivity() {
    private val vm: ReplayViewModel by viewModels()
    private var source: RunSource? = null
    private var leaving by mutableStateOf(false)
    private var offer by mutableStateOf(false)
    private var viewerProblem by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val opened = sourceOf(intent)
        if (opened == null) {
            Toast.makeText(this, "There is no replay to open.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        source = opened
        offer = savedInstanceState?.getBoolean(STATE_OFFER) ?: intent.getBooleanExtra(EXTRA_EXPORT, false)
        vm.start(opened)
        val appearance = AgentStorage(this).loadTheme()
        setContent {
            val dark = isDarkThemeForAppearance(appearance, isSystemInDarkTheme())
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            OpenRouterAgentTheme(darkTheme = dark) { Screen(opened) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_OFFER, offer)
    }

    override fun onDestroy() {
        // The page holds a copy of the run; it isn't needed once the viewer is gone (a rotation keeps it).
        if (isFinishing) File(replayViewDir(this), "view.html").delete()
        super.onDestroy()
    }

    /** Leaving while a summary is being written asks first: the server may still bill it, and the cost can only be shown here. */
    private fun requestLeave() { if (ReplayWork.SUMMARY in vm.work.value) leaving = true else finish() }

    @Composable private fun Screen(opened: RunSource) {
        val load by vm.load.collectAsState()
        val work by vm.work.collectAsState()
        val notices by vm.notices.collectAsState()
        val loader = remember { createReplayAssetLoader(this@ReplayActivity) }
        BackHandler { requestLeave() }
        val createFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/html")) { uri -> if (uri != null) vm.writeTo(uri) }
        val actions = remember(vm, createFile) {
            ReplayActions(onBack = { requestLeave() }, onRetry = { vm.retry() }, onSummary = { vm.summarize() }, onSaveOffline = { vm.saveOffline() },
                onSaveFile = { saveToPhone(createFile) }, onShare = { share() }, onDismissNotice = { vm.dismiss(it) }, onDismissOffer = { offer = false },
                onStay = { leaving = false }, onLeave = { leaving = false; finish() })
        }
        ReplayContent(opened, load, work, notices, actions, offerExport = offer && load is ReplayLoad.Ready, confirmLeave = leaving && ReplayWork.SUMMARY in work,
            viewerProblem = viewerProblem, web = { ready, modifier -> ReplayWebView(ready.viewUrl, loader, modifier) })
    }

    @Composable private fun ReplayWebView(url: String, loader: WebViewAssetLoader, modifier: Modifier) {
        val background = MaterialTheme.colorScheme.background.toArgb()
        // A new address means a rewritten page: a fresh view loads it, so nothing stale from the last one can show.
        key(url) {
            AndroidView(modifier = modifier, factory = { context ->
                val client = ReplayWebViewClient(loader, onLink = { openLink(it) }, onPageLoaded = { checkDecompression(it) }, onRendererGone = { vm.rendererGone() })
                createReplayWebView(context, client).apply { setBackgroundColor(background); loadUrl(url) }
            }, onRelease = { view -> view.stopLoading(); view.webViewClient = WebViewClient(); view.destroy() })
        }
    }

    private fun checkDecompression(view: WebView) {
        view.evaluateJavascript("(function(){return typeof DecompressionStream==='function'})()") { result ->
            viewerProblem = if (canDecompress(result)) null else webViewTooOldText
        }
    }

    private fun openLink(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
        catch (_: ActivityNotFoundException) { vm.report(ReplayNoticeKind.VIEWER, "No app on this phone can open that link.") }
    }

    private fun saveToPhone(createFile: ActivityResultLauncher<String>) {
        offer = false
        val name = (vm.load.value as? ReplayLoad.Ready)?.fileName ?: return
        try { createFile.launch(name) }
        catch (_: ActivityNotFoundException) { vm.report(ReplayNoticeKind.EXPORT, "No file manager on this phone can save a document. Use Share instead.") }
    }

    private fun share() {
        offer = false
        lifecycleScope.launch {
            val file = vm.prepareShare() ?: return@launch
            val send = Intent(Intent.ACTION_SEND).setType("text/html").putExtra(Intent.EXTRA_STREAM, file.uri)
                .putExtra(Intent.EXTRA_SUBJECT, "Swarm run replay").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .apply { clipData = ClipData.newRawUri(file.fileName, file.uri) }
            try { startActivity(Intent.createChooser(send, "Share replay").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
            catch (_: ActivityNotFoundException) { vm.report(ReplayNoticeKind.EXPORT, "No app on this phone can receive the file. Use Save to phone instead.") }
        }
    }

    companion object {
        const val EXTRA_RUN_ID = "run_id"
        const val EXTRA_SOURCE = "source"
        const val EXTRA_EXPORT = "export"
        private const val STATE_OFFER = "offer"

        internal fun intent(context: Context, source: RunSource, export: Boolean = false): Intent =
            Intent(context, ReplayActivity::class.java).putExtra(EXTRA_RUN_ID, source.id)
                .putExtra(EXTRA_SOURCE, if (source is RunSource.Saved) "saved" else "server").putExtra(EXTRA_EXPORT, export)

        internal fun sourceOf(intent: Intent): RunSource? {
            val id = intent.getStringExtra(EXTRA_RUN_ID)?.takeIf { it.isNotBlank() } ?: return null
            return when (intent.getStringExtra(EXTRA_SOURCE)) {
                "server" -> RunSource.Server(id)
                "saved" -> RunSource.Saved(id)
                else -> null
            }
        }
    }
}
