package com.example.openrouteragent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.pdf.PdfRenderer
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.Intent
import android.content.ClipData
import android.provider.CalendarContract
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import android.os.Build
import android.os.ParcelFileDescriptor
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.Locale
import java.security.MessageDigest

internal val builtinAppActions = setOf("read_document", "memory_write", "memory_search", "http_request", "notify", "view_image", "share_out", "calendar")
internal val builtinToolNames = builtinAppActions + "ask_user"

internal class BuiltinPhoneTools(private val context: Context) {
    private val memory = context.getSharedPreferences("agent_builtin_memory", Context.MODE_PRIVATE)
    private val http = NativeWebhook()

    fun handle(area: ProjectFileArea, store: ProjectFileStore, name: String, args: JSONObject): JSONObject =
        when (name) {
            "view_image" -> viewImage(area, store, args.getString("path"))
            "share_out" -> shareOut(area, store, args.getString("path"))
            "calendar" -> calendar(args)
            "read_document" -> readDocument(store.documentFile(area, args.getString("path")), args)
            "memory_write" -> writeMemory(area, args)
            "memory_search" -> searchMemory(area, args)
            "http_request" -> request(args)
            "notify" -> notifyUser(args)
            else -> error("Unknown built-in tool.")
        }

    private fun viewImage(area: ProjectFileArea, store: ProjectFileStore, path: String): JSONObject {
        val media = chatMediaStore(context)
        val saved = if (isMediaFileName(path)) File(media.chatDir(area.chatId), path).takeIf { it.isFile } else null
        val file = saved ?: store.documentFile(area, path)
        require(file.length() in 1..40L * 1024 * 1024) { "Image must be at most 40 MiB." }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Not a supported image." }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2
        val bitmap = requireNotNull(BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })) { "Could not decode image." }
        try {
            val out = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out))
            val bytes = out.toByteArray()
            require(bytes.size <= 1_500_000) { "Image preview too large." }
            val ref = media.store(media.chatDir(area.chatId), bytes, "image/jpeg")
            return JSONObject().put("ok", true).put("imageRef", ref).put("path", path)
                .put("width", bitmap.width).put("height", bitmap.height)
        } finally { bitmap.recycle() }
    }

    private fun shareOut(area: ProjectFileArea, store: ProjectFileStore, path: String): JSONObject {
        require(AppVisibility.visible) { "Open the app before sharing." }
        val source = store.documentFile(area, path)
        require(source.length() <= 50L * 1024 * 1024) { "Share is limited to 50 MiB." }
        val root = File(context.cacheDir, "shared")
        val folder = File(root, java.util.UUID.randomUUID().toString()).apply { mkdirs() }
        val copy = source.copyTo(File(folder, source.name))
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", copy)
        val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(source.extension.lowercase(Locale.ROOT)) ?: "application/octet-stream"
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(source.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "Share file").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return JSONObject().put("chooserOpened", true).put("path", path).put("delivered", false)
    }

    private fun calendar(args: JSONObject): JSONObject {
        if (args.optString("action") == "read") return readCalendar(args)
        require(args.optString("action") == "create") { "Choose read or create." }
        require(AppVisibility.visible) { "Open the app before creating an event." }
        val title = args.getString("title")
        val start = args.getLong("startMs")
        val end = args.getLong("endMs")
        require(title.length in 1..200 && start > 0 && end > start && args.optString("description").length <= 2000)
        val intent = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, title)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
            .putExtra(CalendarContract.Events.DESCRIPTION, args.optString("description"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return JSONObject().put("editorOpened", true).put("saved", false)
    }

    private fun readCalendar(args: JSONObject): JSONObject {
        if (context.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED)
            return JSONObject().put("ok", false).put("error", "Calendar read permission was not granted.")
        val start = args.getLong("startMs")
        val end = args.getLong("endMs")
        require(start > 0 && end > start && end - start <= 31L * 24 * 60 * 60 * 1000) { "Choose a calendar range of up to 31 days." }
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            android.content.ContentUris.appendId(it, start)
            android.content.ContentUris.appendId(it, end)
        }.build()
        val events = JSONArray()
        var more = false
        val columns = arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY)
        val cursor = requireNotNull(context.contentResolver.query(uri, columns, CalendarContract.Instances.VISIBLE + " = 1",
            null, CalendarContract.Instances.BEGIN + " ASC")) { "Calendar provider unavailable." }
        cursor.use { rows ->
            while (rows.moveToNext()) {
                if (events.length() == 100) { more = true; break }
                events.put(JSONObject().put("title", rows.getString(0)?.take(300).orEmpty()).put("startMs", rows.getLong(1))
                    .put("endMs", rows.getLong(2)).put("allDay", rows.getInt(3) != 0))
            }
        }
        return JSONObject().put("events", events).put("truncated", more)
    }

    private fun memoryPrefix(area: ProjectFileArea, args: JSONObject): String {
        val scope = when (args.optString("scope", "project")) {
            "global" -> "global"
            "project" -> "project:" + (area.projectId ?: "unfiled")
            else -> error("Unknown memory scope.")
        }
        return MessageDigest.getInstance("SHA-256").digest(scope.toByteArray()).joinToString("") { "%02x".format(it) } + ":"
    }

    @Synchronized private fun writeMemory(area: ProjectFileArea, args: JSONObject): JSONObject {
        val key = args.getString("key").trim()
        val text = args.getString("text").trim()
        require(key.length in 1..100 && text.length in 1..2000) { "Memory key or text is too long or empty." }
        val prefix = memoryPrefix(area, args)
        val storageKey = prefix + key
        require(memory.contains(storageKey) || memory.all.keys.count { it.startsWith(prefix) } < 200) { "Memory scope is full." }
        check(memory.edit().putString(storageKey, text).commit()) { "Android could not save the memory." }
        return JSONObject().put("saved", true).put("key", key)
    }

    @Synchronized private fun searchMemory(area: ProjectFileArea, args: JSONObject): JSONObject {
        val prefix = memoryPrefix(area, args)
        val query = args.getString("query").trim().lowercase(Locale.ROOT)
        require(query.length <= 500)
        val matches = memory.all.entries.filter { (key, value) ->
            key.startsWith(prefix) && (key.removePrefix(prefix) + " " + value).lowercase(Locale.ROOT).contains(query)
        }.sortedBy { it.key }
        return JSONObject().put("matches", JSONArray(matches.take(10).map {
            JSONObject().put("key", it.key.removePrefix(prefix)).put("text", it.value)
        })).put("totalMatches", matches.size)
    }

    private fun request(args: JSONObject): JSONObject {
        val url = requireNotNull(args.getString("url").toHttpUrlOrNull()) { "Invalid URL." }
        val method = args.getString("method")
        require(method in setOf("GET", "POST"))
        require(args.optString("body").length <= 32_000)
        require(method != "GET" || !args.has("body")) { "GET cannot include a body." }
        val headers = JSONObject()
        val incoming = args.optJSONObject("headers") ?: JSONObject()
        for (key in incoming.keys()) {
            val canonical = when (key.lowercase(Locale.ROOT)) {
                "authorization" -> "Authorization"
                "accept" -> "Accept"
                "content-type" -> "Content-Type"
                else -> error("Unsupported request header.")
            }
            val value = incoming.getString(key)
            require(value.length <= 4000 && value.none { it == '\r' || it == '\n' })
            headers.put(canonical, value)
        }
        val payload = JSONObject().put("url", url.toString()).put("method", method).put("headers", headers)
            .put("maxBytes", 16_000).put("timeoutMs", 30_000)
        if (method == "POST") payload.put("body", args.optString("body"))
        val reply = http.call(payload, setOf(url.host.lowercase(Locale.ROOT)), allowAuthorization = true)
        if (reply.optBoolean("ok")) {
            val bytes = Base64.getDecoder().decode(reply.getString("bodyBase64"))
            reply.remove("bodyBase64")
            reply.put("body", bytes.toString(Charsets.UTF_8))
        }
        return reply
    }

    private fun notifyUser(args: JSONObject): JSONObject {
        val title = args.getString("title")
        val message = args.getString("message")
        require(title.length in 1..100 && message.length in 1..1000)
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ||
            !manager.areNotificationsEnabled()) return JSONObject().put("ok", false).put("error", "Notifications are disabled. Enable them in Android settings.")
        val channel = "agent_tool_notifications"
        manager.createNotificationChannel(NotificationChannel(channel, "Agent messages", NotificationManager.IMPORTANCE_DEFAULT))
        if (manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE)
            return JSONObject().put("ok", false).put("error", "Agent messages notification channel is disabled.")
        manager.notify(java.util.UUID.randomUUID().hashCode(), Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(title).setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message)).setAutoCancel(true).build())
        return JSONObject().put("ok", true)
    }

    private fun readDocument(file: File, args: JSONObject): JSONObject {
        require(file.length() <= 50L * 1024 * 1024) { "Document exceeds 50 MiB." }
        val offset = args.optInt("offset", 1).coerceAtLeast(1)
        if (file.extension.equals("pdf", true)) {
            if (Build.VERSION.SDK_INT < 35) return JSONObject().put("ok", false).put("error", "PDF text extraction requires Android 15 or later.")
            return readPdf(file, offset, args.optInt("limit", 5).coerceIn(1, 20))
        }
        require(file.extension.lowercase(Locale.ROOT) in setOf("txt", "md", "csv", "json", "xml", "html", "log")) { "Unsupported document format." }
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            var skip = offset.toLong() - 1
            while (skip > 0) {
                val n = reader.skip(skip)
                if (n == 0L) return JSONObject().put("text", "").put("nextOffset", JSONObject.NULL)
                skip -= n
            }
            val text = CharArray(12_001)
            var count = 0
            while (count < text.size) {
                val n = reader.read(text, count, text.size - count)
                if (n < 0) break
                count += n
            }
            val end = minOf(count, 12_000)
            return JSONObject().put("text", String(text, 0, end)).put("offsetUnit", "character")
                .put("nextOffset", if (count > end) offset + end else JSONObject.NULL)
        }
    }

    @android.annotation.TargetApi(35)
    private fun readPdf(file: File, offset: Int, limit: Int): JSONObject {
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try { PdfRenderer(descriptor) } catch (e: Exception) { descriptor.close(); throw e }
        renderer.use { pdf ->
            val pages = JSONArray()
            var index = offset - 1
            var chars = 0
            while (index < pdf.pageCount && pages.length() < limit && chars < 12_000) {
                val text = pdf.openPage(index).use { page -> page.textContents.joinToString("\n") { it.text } }
                // Do not silently drop the tail of a page; native output budgeting archives oversized replies.
                pages.put(JSONObject().put("page", index + 1).put("text", text).put("noExtractableText", text.isBlank()))
                chars += text.length
                index++
            }
            return JSONObject().put("pages", pages).put("totalPages", pdf.pageCount).put("offsetUnit", "page")
                .put("nextOffset", if (index < pdf.pageCount) index + 1 else JSONObject.NULL)
        }
    }
}
