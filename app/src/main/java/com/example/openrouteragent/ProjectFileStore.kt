package com.example.openrouteragent

import okio.buffer
import okio.source
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class LineWindow(val text: String, val startLine: Int, val endLine: Int, val totalLines: Int, val truncated: Boolean)

internal const val LINE_READ_MAX_BYTES = 5L * 1000 * 1000

internal data class ProjectFileEntry(val path: String, val isDirectory: Boolean, val sizeBytes: Long? = null)

internal data class ProjectFileArea(val projectId: String?, val chatId: String) {
    init {
        require((projectId ?: chatId).matches(Regex("[A-Za-z0-9_-]{1,80}"))) { "Invalid file folder." }
    }

    val relativeRoot = projectId?.let { "projects/$it" } ?: "chats/$chatId"
    val remotePrefix = projectId?.let { "projects/$it/" }.orEmpty()
}

/** App-private storage. All paths from UI, document pickers, and models pass the same boundary. */
internal class ProjectFileStore(private val root: File) {
    @Synchronized
    fun ensure(area: ProjectFileArea) {
        folder(resolve(area, "", allowRoot = true))
    }

    @Synchronized
    fun list(area: ProjectFileArea?, directory: String): List<ProjectFileEntry> {
        val current = resolve(area, directory, allowRoot = true)
        if (!current.exists()) return emptyList()
        require(current.isDirectory) { "Choose a folder." }
        return (current.listFiles() ?: throw IOException("Android could not list this folder."))
            .asSequence()
            .filterNot { Files.isSymbolicLink(it.toPath()) }
            .map { file ->
                val path = joinFilePath(directory, file.name)
                ProjectFileEntry(path, file.isDirectory, file.length().takeIf { file.isFile })
            }
            .sortedWith(compareBy<ProjectFileEntry> { !it.isDirectory }.thenBy { it.path.lowercase() }.thenBy { it.path })
            .toList()
    }

    @Synchronized
    fun createFolder(area: ProjectFileArea?, path: String) {
        folder(resolve(area, path))
    }

    @Synchronized
    fun preview(area: ProjectFileArea?, path: String): FilePreview =
        regularFile(area, path).source().buffer().use(::readFilePreview)

    @Synchronized
    fun writeText(area: ProjectFileArea?, path: String, text: String, previousText: String?) {
        val target = resolve(area, path)
        val bytes = editableTextBytes(text)
        if (previousText == null) {
            require(!target.exists()) { "A file or folder already exists at this path." }
        } else {
            require(completeText(area, path) == previousText) { "The file changed. Reopen it before saving." }
        }
        atomicWrite(target) { it.write(bytes) }
    }

    /** Internal archive, not a model-writable tool. Immutable, idempotent and atomic. */
    @Synchronized
    fun archiveToolOutput(area: ProjectFileArea, path: String, text: String) {
        require(archivePath.matches(path)) { "Invalid tool archive path." }
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= OUTPUT_FILE_MAX_BYTES) { "Tool archive exceeds 10 MB." }
        val target = resolve(area, path)
        if (target.exists()) {
            require(target.isFile && target.length() == bytes.size.toLong() && target.readBytes().contentEquals(bytes)) {
                "Tool archive already exists with different contents."
            }
            return
        }
        atomicWrite(target) { it.write(bytes) }
    }

    /** Character paging also works for a single huge JSON/log line. Offsets are one-based UTF-16 units. */
    @Synchronized
    fun readToolArchive(area: ProjectFileArea, path: String, offset: Int, limit: Int): Pair<String, Int?> {
        require(archivePath.matches(path)) { "Invalid tool archive path." }
        val start = offset.coerceAtLeast(1)
        val wanted = limit.coerceIn(2, 2000)
        return regularFile(area, path).bufferedReader(Charsets.UTF_8).use { reader ->
            var remaining = (start - 1).toLong()
            while (remaining > 0) {
                val skipped = reader.skip(remaining)
                if (skipped == 0L) return@use "" to null
                remaining -= skipped
            }
            val buffer = CharArray(wanted + 1)
            var count = 0
            while (count < buffer.size) {
                val n = reader.read(buffer, count, buffer.size - count)
                if (n < 0) break
                count += n
            }
            var end = minOf(wanted, count)
            if (count > end && end > 0 && Character.isHighSurrogate(buffer[end - 1])) end--
            String(buffer, 0, end) to (start + end).takeIf { count > end }
        }
    }

    private val archivePath = Regex("\\.tool-output/[A-Za-z0-9_-]{1,40}-[0-9a-f]{24}-[0-9a-f]{64}\\.txt")

    @Synchronized
    fun editText(area: ProjectFileArea, path: String, oldText: String, newText: String) {
        require(oldText.isNotEmpty()) { "Include the exact text to replace." }
        val current = completeText(area, path)
        val offset = current.indexOf(oldText)
        require(offset >= 0) { "The original text was not found. Read the file again and copy it exactly, or use startLine and endLine." }
        val matches = generateSequence(offset) { previous -> current.indexOf(oldText, previous + 1).takeIf { it >= 0 } }.toList()
        require(matches.size == 1) {
            "The original text appears ${matches.size} times, at lines ${matches.take(6).joinToString { lineAt(current, it).toString() }}" +
                (if (matches.size > 6) ", and more" else "") + ". Include more surrounding text, or use startLine and endLine."
        }
        val updated = current.replaceRange(offset, offset + oldText.length, newText)
        writeText(area, path, updated, current)
    }

    /**
     * Replaces lines [startLine]..[endLine] (1-based, inclusive) with [newText]. An empty [newText] deletes them, and
     * endLine = startLine - 1 inserts before startLine without removing anything. [expected], when given, must equal the
     * lines being replaced, which catches an edit made against a stale view of the file.
     */
    @Synchronized
    fun editLines(area: ProjectFileArea, path: String, startLine: Int, endLine: Int, newText: String, expected: String? = null) {
        val current = completeText(area, path)
        val trailing = current.endsWith("\n")
        val lines = if (current.isEmpty()) emptyList() else (if (trailing) current.dropLast(1) else current).split("\n")
        require(startLine in 1..lines.size + 1 && endLine in startLine - 1..lines.size) {
            "Lines must be within 1 to ${lines.size}. This file has ${lines.size} lines."
        }
        val removed = lines.subList(startLine - 1, endLine).joinToString("\n")
        require(expected == null || expected.trimEnd('\n') == removed) {
            "Lines $startLine to $endLine no longer match what you expected. Read the file again."
        }
        val inserted = if (newText.isEmpty()) emptyList() else newText.removeSuffix("\n").split("\n")
        val result = lines.take(startLine - 1) + inserted + lines.drop(endLine)
        val updated = result.joinToString("\n") + if (result.isNotEmpty() && (trailing || lines.isEmpty())) "\n" else ""
        writeText(area, path, updated, current)
    }

    /** One window of a UTF-8 text file with numbered lines. Works on files too large to edit, up to [LINE_READ_MAX_BYTES]. */
    @Synchronized
    fun readLines(area: ProjectFileArea?, path: String, offset: Int, limit: Int): LineWindow {
        val file = regularFile(area, path)
        require(file.length() <= LINE_READ_MAX_BYTES) { "This file is larger than 5 MB. Use the hosted sandbox to read it." }
        val first = offset.coerceAtLeast(1)
        val wanted = limit.coerceIn(1, 2000)
        val out = StringBuilder()
        var total = 0
        var last = first - 1
        var cut = false
        file.bufferedReader(Charsets.UTF_8).useLines { sequence ->
            for (line in sequence) {
                total++
                if (total < first || total >= first + wanted || cut) continue
                require('\u0000' !in line) { "This file is not UTF-8 text." }
                val row = "%6d\t%s\n".format(total, line)
                if (out.length + row.length > FILE_PREVIEW_LIMIT) { cut = true; continue }
                out.append(row)
                last = total
            }
        }
        return LineWindow(out.toString(), first, last, total, truncated = cut || last < minOf(total, first + wanted - 1))
    }

    private fun lineAt(text: String, index: Int) = text.substring(0, index).count { it == '\n' } + 1

    @Synchronized
    fun importCopy(area: ProjectFileArea?, path: String, openSource: () -> InputStream): String {
        val original = resolve(area, path)
        val directory = path.substringBeforeLast('/', "")
        val name = original.name
        val extension = name.substringAfterLast('.', "").takeIf { it.isNotEmpty() && !name.startsWith(".$it") }
            ?.let { ".$it" }.orEmpty()
        val stem = name.removeSuffix(extension)
        var selected = path
        var copy = 2
        while (resolve(area, selected).exists()) {
            val suffix = " (${copy++})$extension"
            val prefixLength = if (directory.isEmpty()) 0 else directory.length + 1
            val stemRoom = 255 - prefixLength - suffix.length
            require(stemRoom > 0) { "Use a shorter folder or file name." }
            selected = joinFilePath(directory, stem.take(stemRoom) + suffix)
        }
        atomicWrite(resolve(area, selected)) { destination ->
            openSource().use { source ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    val size = source.read(buffer)
                    if (size < 0) break
                    total += size
                    require(total <= WORKSPACE_FILE_MAX_BYTES) { "Files must be 100 MiB or smaller." }
                    destination.write(buffer, 0, size)
                }
            }
        }
        return selected
    }

    /**
     * Saves a webhook response under outputs/. Never overwrites: a taken name gets " (2)", " (3)". Refuses executables
     * by extension and by file signature, and anything over [OUTPUT_FILE_MAX_BYTES]. Returns the path written.
     */
    @Synchronized
    fun writeOutputBytes(area: ProjectFileArea?, path: String, bytes: ByteArray): String {
        validateFilePath(path)
        require(path.startsWith("outputs/") && path.count { it == '/' } == 2) { "Output files go in outputs/<tool>/." }
        require(!path.endsWith(".") && !path.endsWith(" ")) { "File names cannot end in a dot or a space." }
        require(bytes.size <= OUTPUT_FILE_MAX_BYTES) { "Output files must be 10 MB or smaller." }
        outputRefusal(path.substringAfterLast('.', ""), bytes)?.let { throw IllegalArgumentException(it) }
        val name = path.substringAfterLast('/')
        val extension = name.substringAfterLast('.', "").takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()
        val directory = path.substringBeforeLast('/')
        var selected = path
        var copy = 2
        while (resolve(area, selected).exists()) selected = joinFilePath(directory, name.removeSuffix(extension) + " (${copy++})$extension")
        atomicWrite(resolve(area, selected)) { it.write(bytes) }
        return selected
    }

    @Synchronized
    fun export(area: ProjectFileArea?, path: String, openDestination: () -> OutputStream) {
        regularFile(area, path).inputStream().use { source ->
            openDestination().use { source.copyTo(it) }
        }
    }

    // Same project containment and symlink checks as ordinary file reads.
    internal fun documentFile(area: ProjectFileArea, path: String): File = regularFile(area, path)

    private fun regularFile(area: ProjectFileArea?, path: String): File =
        resolve(area, path).also { require(it.isFile) { "The file was not found." } }

    private fun completeText(area: ProjectFileArea?, path: String): String {
        val preview = preview(area, path)
        require(!preview.truncated && preview.text != null) { "Editing requires a UTF-8 file no larger than 64 KiB." }
        return preview.text
    }

    private fun resolve(area: ProjectFileArea?, path: String, allowRoot: Boolean = false): File {
        if (path.isNotEmpty() || !allowRoot) validateFilePath(path)
        val relative = listOfNotNull(area?.relativeRoot, path.takeIf { it.isNotEmpty() }).joinToString("/")
        var target = root
        if (relative.isNotEmpty()) {
            for (segment in relative.split('/')) {
                target = File(target, segment)
                require(!Files.isSymbolicLink(target.toPath())) { "This path is outside the file folder." }
            }
        }
        require(target.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())) {
            "This path is outside the file folder."
        }
        return target
    }

    private fun folder(dir: File) {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Android could not create this folder.")
    }

    private fun atomicWrite(target: File, write: (OutputStream) -> Unit) {
        val parent = checkNotNull(target.parentFile)
        folder(parent)
        val temporary = File.createTempFile(".writing-", ".tmp", parent)
        try {
            temporary.outputStream().use(write)
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }
}

internal fun joinFilePath(directory: String, name: String): String =
    if (directory.isEmpty()) name else "$directory/$name"

internal fun validateFilePath(path: String) {
    workspaceFilePathError(path)?.let { throw IllegalArgumentException(it) }
}

internal fun editableTextBytes(text: String): ByteArray {
    val bytes = text.toByteArray(Charsets.UTF_8)
    require(bytes.size <= FILE_PREVIEW_LIMIT && bytes.toString(Charsets.UTF_8) == text &&
        text.none { it < ' ' && it !in "\t\n\r\u000C" }) {
        "Use valid UTF-8 text no larger than 64 KiB."
    }
    return bytes
}

internal const val OUTPUT_FILE_MAX_BYTES = 10 * 1000 * 1000

private val BLOCKED_OUTPUT_EXTENSIONS = setOf("exe", "dll", "so", "dylib", "apk", "aab", "dex", "jar", "class", "sh", "bash",
    "zsh", "bat", "cmd", "com", "msi", "scr", "ps1", "vbs", "wsf", "bin", "elf", "app", "pkg", "deb", "rpm", "js", "mjs",
    "py", "pl", "rb", "lnk", "jse", "hta", "vbe", "psm1", "php", "pyc", "desktop", "url", "wasm", "jsp", "asp", "aspx", "cgi",
    "run", "ko")

/** Why a response may not be saved as a file, or null. Checks the extension and the first bytes. */
internal fun outputRefusal(extension: String, bytes: ByteArray): String? {
    if (extension.lowercase() in BLOCKED_OUTPUT_EXTENSIONS) return "Files ending in .$extension are never saved."
    fun starts(vararg head: Int) = bytes.size >= head.size && head.indices.all { (bytes[it].toInt() and 0xff) == head[it] }
    if (starts(0x4d, 0x5a) || starts(0x7f, 0x45, 0x4c, 0x46) || starts(0x23, 0x21) || starts(0xca, 0xfe, 0xba, 0xbe) ||
        starts(0xfe, 0xed, 0xfa) || starts(0xcf, 0xfa, 0xed, 0xfe) || starts(0xce, 0xfa, 0xed, 0xfe) || starts(0x00, 0x61, 0x73, 0x6d) || starts(0x64, 0x65, 0x78, 0x0a)) {
        return "The bytes look like an executable program, which is never saved."
    }
    return null
}
