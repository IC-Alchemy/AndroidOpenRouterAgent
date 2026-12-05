package com.example.openrouteragent.data.swarm

import android.content.Context
import java.io.File
import java.io.IOException

/** [SwarmViewModel.resultWork] while the whole result (not one file of it) is downloading. */
internal const val WHOLE_RESULT = "\u0000whole"
/** [SwarmViewModel.resultWork] while the result is being added as a mini app. */
internal const val MINI_APP_RESULT = "\u0000miniapp"

/**
 * Which version of a result a mini app was made from: the run and its files' versions. A run continued later, with changed files,
 * gets a new key, so its newer app can be added too.
 */
internal fun miniAppKey(result: SwarmResult): String = result.runId + "#" + result.files.joinToString(",") { "${it.path}@${it.version}" }.hashCode()

/** A result file copied to the phone's share cache: [file] is handed to other apps through the app's FileProvider. */
internal class SwarmResultCopy(val file: File, val mime: String, val name: String)

/** Result copies live under `cacheDir/shared/result`, which the FileProvider (`res/xml/shared_files.xml`) already serves. */
internal fun swarmResultRoot(context: Context) = File(context.cacheDir, "shared/result")

private val unsafe = Regex("[^A-Za-z0-9._ ()-]+")
/** A folder or file name that can't climb out of its folder or carry odd characters; null when nothing usable is left. */
internal fun safeSegment(raw: String): String? = raw.replace(unsafe, "_").trim().trim('.').take(100).ifEmpty { null }

/**
 * Where a copy of [path] for run [runId] goes, keeping the result's own folders (so two "index.html" files don't collide):
 * `shared/result/<run>/<kind>/<folders>/<name>`. Each part is cleaned again here, whatever the server sent. Copies older than a
 * day are removed first; other apps may still be reading a newer one. Null when the path has no usable name.
 */
internal fun swarmResultCacheFile(context: Context, runId: String, kind: String, path: String): File? {
    val root = swarmResultRoot(context)
    val cutoff = System.currentTimeMillis() - 24L * 3600 * 1000
    root.walkBottomUp().forEach { f -> if (f != root && f.lastModified() < cutoff && (f.isFile || f.list()?.isEmpty() == true)) f.delete() }
    val parts = path.replace('\\', '/').split('/').filter { it.isNotBlank() && it != "." && it != ".." }.mapNotNull(::safeSegment)
    val run = safeSegment(runId) ?: return null
    if (parts.isEmpty()) return null
    val target = File(File(File(root, run), kind), parts.joinToString(File.separator))
    // Belt and braces: the target must stay inside the result folder.
    if (!target.canonicalPath.startsWith(root.canonicalPath + File.separator)) return null
    target.parentFile?.let { if (!it.isDirectory && !it.mkdirs() && !it.isDirectory) throw IOException("Couldn't make a folder for the result.") }
    return target
}

/** "1.2 MB" style sizes for the result card. */
internal fun byteSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(java.util.Locale.US, bytes / 1024.0)
    else -> "%.1f MB".format(java.util.Locale.US, bytes / (1024.0 * 1024))
}
