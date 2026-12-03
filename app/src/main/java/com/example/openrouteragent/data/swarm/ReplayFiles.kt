package com.example.openrouteragent.data.swarm

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.zip.GZIPOutputStream

/**
 * Run bundles saved on the phone: `<dir>/<runId>.json` for each bundle and `<dir>/index.json` for the list the Runs screen shows
 * (dir = `filesDir/replays`). A bundle is stored exactly as the server sent it; nothing is added to it, so it never holds a key.
 * Every write goes to a temporary file first and is moved into place, so a crash leaves the old file or the new one, never half of one.
 */
internal class ReplayStore(private val dir: File) {
    /** Saves (or replaces) a run's bundle and its list entry. [item] is stored under [id]. */
    fun save(id: String, bundleJson: String, item: RunListItem) = synchronized(lock) {
        require(validId(id)) { "Not a valid run id." }
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Cannot create the replays folder.")
        dir.listFiles { f -> f.name.endsWith(TEMP) }?.forEach { it.delete() }
        // Read the list before the bundle lands, so a damaged list is rebuilt from the bundles saved so far, not from this one alone.
        val others = items().filter { it.id != id }
        write(File(dir, "$id.json"), bundleJson)
        write(index, ReplayIndex.encode(others + item.copy(id = id)))
    }

    /** What is saved, newest run first. A listed run whose bundle file has gone is left out. */
    fun list(): List<RunListItem> = synchronized(lock) { items() }

    fun load(id: String): String? = synchronized(lock) {
        if (!validId(id)) null else File(dir, "$id.json").takeIf { it.isFile }?.readText(Charsets.UTF_8)
    }

    fun delete(id: String) = synchronized(lock) {
        if (!validId(id)) return@synchronized
        File(dir, "$id.json").delete()
        if (index.isFile) write(index, ReplayIndex.encode(items().filter { it.id != id }))
    }

    private val index get() = File(dir, "index.json")

    private fun items(): List<RunListItem> {
        val listed = readIndex() ?: rebuild()
        return listed.filter { validId(it.id) && File(dir, "${it.id}.json").isFile }
            .sortedWith(compareByDescending<RunListItem> { it.createdAt }.thenByDescending { it.updatedAt })
    }

    /** Null when there is no list, or it can't be read. */
    private fun readIndex(): List<RunListItem>? = runCatching { ReplayIndex.decode(index.readText(Charsets.UTF_8)) }.getOrNull()

    /**
     * The list is missing or damaged but bundles may still be on disk: read each one's run header to list it again, so a
     * damaged list never hides what the user saved (and the next save doesn't write a list that forgets them).
     */
    private fun rebuild(): List<RunListItem> {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") && f.name != index.name } ?: return emptyList()
        val found = files.mapNotNull { f -> runCatching { ReplayIndex.headerOf(f.name.removeSuffix(".json"), f.readText(Charsets.UTF_8)) }.getOrNull() }
            .filter { validId(it.id) }
        if (found.isNotEmpty()) runCatching { write(index, ReplayIndex.encode(found)) }
        return found
    }

    private fun write(target: File, text: String) {
        val temp = File(dir, target.name + TEMP)
        FileOutputStream(temp).use { it.write(text.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private companion object {
        const val TEMP = ".tmp"
        /** One lock for the process: the library screen and the viewer each make their own store over the same folder. */
        val lock = Any()
        /** Run ids come from the network; they name a file, so only a plain name is accepted. `index` is the list's own file. */
        private val plain = Regex("[A-Za-z0-9_-]{1,100}")
        fun validId(id: String) = plain.matches(id) && !id.equals("index", ignoreCase = true)
    }
}

private object ReplayIndex {
    fun encode(items: List<RunListItem>): String = swarmJson.encodeToString(ListSerializer(RunListItem.serializer()), items)
    fun decode(text: String): List<RunListItem> = swarmJson.decodeFromString(ListSerializer(RunListItem.serializer()), text)

    /** A list entry made from a bundle's own `run` and `nodes`, for a run whose list entry was lost. Null if it isn't a bundle. */
    fun headerOf(id: String, bundleJson: String): RunListItem? {
        val bundle = swarmJson.parseToJsonElement(bundleJson).jsonObject
        val run = bundle["run"]?.jsonObject ?: return null
        val agents = (bundle["nodes"] as? JsonArray)?.count { (it as? JsonObject)?.get("kind")?.jsonPrimitive?.content == "LOCAL_AGENT" } ?: 0
        return swarmJson.decodeFromJsonElement<RunListItem>(JsonObject(run + ("agents" to JsonPrimitive(agents)) + ("id" to JsonPrimitive(id))))
    }
}

/** The offline replay file: the player with a run's bundle inside it. */
internal object ReplayExport {
    private const val MARK = "id=\"bundle\""

    /**
     * Fills the player's one empty `id="bundle"` element with the bundle, gzipped and base64-encoded in one unbroken line (the player
     * reads it with DecompressionStream). Base64 holds no `<`, so nothing in a bundle can close the element or run as script.
     * Nothing else is added: the file is the player and the bundle.
     */
    fun html(playerHtml: String, bundleJson: String): String {
        val at = playerHtml.indexOf(MARK)
        require(at >= 0 && playerHtml.indexOf(MARK, at + 1) < 0) { "The player must have exactly one $MARK element." }
        val open = playerHtml.indexOf('>', at)
        val close = if (open < 0) -1 else playerHtml.indexOf("</", open)
        require(close >= 0 && playerHtml.substring(open + 1, close).isBlank()) { "The $MARK element must be empty." }
        val payload = gzipBase64(bundleJson)
        return StringBuilder(playerHtml.length + payload.length)
            .append(playerHtml, 0, open + 1).append(payload).append(playerHtml, close, playerHtml.length).toString()
    }

    private fun gzipBase64(text: String): String {
        val bytes = ByteArrayOutputStream(text.length / 4 + 64)
        GZIPOutputStream(bytes).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        return Base64.getEncoder().encodeToString(bytes.toByteArray())
    }

    private val accents = Regex("\\p{M}+")
    private val notSlug = Regex("[^a-z0-9]+")
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm", Locale.ROOT)

    /** `swarm-<goal slug, at most 40 characters>-<yyyyMMdd-HHmm in [zone]>.html`; only a-z, 0-9 and dashes, so it can't leave a folder. */
    fun fileName(goal: String, at: Long, zone: ZoneId): String {
        val slug = Normalizer.normalize(goal, Normalizer.Form.NFD).replace(accents, "").lowercase(Locale.ROOT)
            .replace(notSlug, "-").trim('-').take(40).trim('-').ifEmpty { "run" }
        return "swarm-$slug-${stamp.format(Instant.ofEpochMilli(at).atZone(zone))}.html"
    }
}
