package com.example.openrouteragent

import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * Sends the agent's approved http_request call from Android and returns the raw reply: status, every response header
 * as [name, value] pairs, the body as base64 (cut at maxBytes), the redirect chain and timing. The runtime
 * (agent-runtime/src/http-request.mjs) shaped the request before the user approved it and turns this reply into the
 * tool result; this class repeats every check that keeps the call safe, because it does not trust the runtime.
 *
 * - HTTPS on port 443 only, no login in the URL.
 * - Every address the host resolves to must be public, checked inside the connection's own DNS lookup.
 * - Connection-level headers (Host, Content-Length, Transfer-Encoding, Proxy-*, …) cannot be set.
 * - Request body at most 32 KB, response body at most 16 KB, whole call at most 60 seconds.
 * - Redirects are followed only when asked, at most five, and only on the approved host; a redirect elsewhere is
 *   returned as it is. Cookies the server sets are sent on to those same-host redirects and then forgotten.
 * - No proxy, no stored cookies, no automatic retries.
 */
internal class NativeHttpRequest(private val base: OkHttpClient = OkHttpClient()) {

    fun send(request: JSONObject): JSONObject {
        val started = System.nanoTime()
        var url = checkedUrl(request.optString("url")) ?: return failure("blocked", "Only plain HTTPS URLs on port 443 can be called.")
        val approvedHost = url.host.lowercase(Locale.ROOT)
        val literal = url.host.contains(':') || Regex("""\d+\.\d+\.\d+\.\d+""").matches(url.host)
        if (literal && !runCatching { isPublicAddress(InetAddress.getByName(url.host)) }.getOrDefault(false)) {
            return failure("blocked", "That address is private or local.")
        }
        var method = request.optString("method", "GET").uppercase(Locale.ROOT)
        if (method !in METHODS) return failure("blocked", "Unsupported method.")

        val headers = mutableListOf<Pair<String, String>>()
        val incoming = request.optJSONObject("headers") ?: JSONObject()
        for (name in incoming.keys()) {
            val value = incoming.optString(name)
            if (!TOKEN.matches(name)) return failure("invalid", "\"$name\" is not a valid header name.")
            val lower = name.lowercase(Locale.ROOT)
            if (lower in FORBIDDEN_HEADERS || lower.startsWith("proxy-")) return failure("blocked", "The $name header cannot be sent.")
            if (value.length > 4000 || value.any { it == '\r' || it == '\n' || it == '\u0000' }) return failure("invalid", "The $name header value is not allowed.")
            if (headers.any { it.first.equals(name, ignoreCase = true) }) return failure("invalid", "The $name header is set twice.")
            headers += name to value
        }
        if (headers.size > 40) return failure("invalid", "Send at most 40 headers.")

        var body: ByteArray? = when {
            request.has("bodyBase64") -> runCatching { Base64.getDecoder().decode(request.getString("bodyBase64")) }
                .getOrElse { return failure("invalid", "bodyBase64 is not valid base64.") }
            request.has("body") && !request.isNull("body") -> request.getString("body").toByteArray(Charsets.UTF_8)
            else -> null
        }
        if (body != null && body.size > MAX_REQUEST_BYTES) return failure("invalid", "The body is limited to $MAX_REQUEST_BYTES bytes.")
        if (body != null && (method == "GET" || method == "HEAD")) return failure("invalid", "$method cannot include a body.")

        val timeoutMs = request.optLong("timeoutMs", 30_000).coerceIn(1_000, 60_000)
        val maxBytes = request.optLong("maxBytes", MAX_RESPONSE_BYTES).coerceIn(1, MAX_RESPONSE_BYTES)
        val follow = request.optBoolean("followRedirects", false)
        val maxRedirects = request.optInt("maxRedirects", 5).coerceIn(0, 5)
        val deadline = started + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val client = base.newBuilder()
            .dns(PublicDns).followRedirects(false).followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .retryOnConnectionFailure(false)
            .proxy(Proxy.NO_PROXY)
            .build()
        val redirects = JSONArray()
        val jar = linkedMapOf<String, String>()
        var redirectBlocked: JSONObject? = null

        return try {
            while (true) {
                val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (remaining <= 0) return failure("timeout", "The request timed out.")
                val builder = Request.Builder().url(url)
                if (headers.none { it.first.equals("User-Agent", ignoreCase = true) }) builder.header("User-Agent", USER_AGENT)
                for ((name, value) in headers) {
                    if (name.equals("Cookie", ignoreCase = true) && jar.isNotEmpty()) continue
                    builder.header(name, value)
                }
                if (jar.isNotEmpty()) {
                    val sent = headers.firstOrNull { it.first.equals("Cookie", ignoreCase = true) }?.second
                    builder.header("Cookie", listOfNotNull(sent, jar.entries.joinToString("; ") { it.key + "=" + it.value }).joinToString("; "))
                }
                // A null media type keeps the Content-Type header exactly as the request set it.
                val requestBody = body?.toRequestBody(null)
                    ?: if (method in BODY_REQUIRED) ByteArray(0).toRequestBody(null) else null
                builder.method(method, requestBody)
                val call = client.newBuilder().callTimeout(remaining, TimeUnit.MILLISECONDS).build().newCall(builder.build())
                val hop = call.execute()
                val location = hop.header("Location")
                if (follow && hop.code in 300..399 && hop.code != 304 && location != null) {
                    val next = hop.request.url.resolve(location)
                    val reason = when {
                        next == null || !next.isHttps || next.port != 443 || next.username.isNotEmpty() || next.password.isNotEmpty() ->
                            "The redirect leaves HTTPS on port 443."
                        next.host.lowercase(Locale.ROOT) != approvedHost -> "The redirect goes to another host. Send a new request to follow it."
                        redirects.length() >= maxRedirects -> "Stopped after $maxRedirects redirects."
                        else -> null
                    }
                    if (reason == null && next != null) {
                        for (cookie in hop.headers("Set-Cookie")) {
                            val pair = cookie.substringBefore(';')
                            val name = pair.substringBefore('=', "").trim()
                            if (name.isNotEmpty()) jar[name] = pair.substringAfter('=').trim()
                        }
                        hop.close()
                        redirects.put(JSONObject().put("status", hop.code).put("url", next.toString()))
                        val toGet = if (hop.code == 303) method != "HEAD" else hop.code in setOf(301, 302) && method == "POST"
                        if (toGet || hop.code == 303) {
                            body = null
                            headers.removeAll { it.first.equals("Content-Type", ignoreCase = true) }
                        }
                        if (toGet) method = "GET"
                        url = next.newBuilder().fragment(null).build()
                        continue
                    }
                    redirectBlocked = JSONObject().put("reason", reason).put("location", next?.toString() ?: location)
                }
                return hop.use { response ->
                    val pairs = JSONArray()
                    for ((name, value) in response.headers) pairs.put(JSONArray().put(name).put(value))
                    val buffer = okio.Buffer()
                    var clipped = false
                    if (method != "HEAD") {
                        val source = response.body.source()
                        while (true) {
                            if (source.read(buffer, 8192) < 0) break
                            if (buffer.size > maxBytes) { clipped = true; break }
                        }
                    }
                    val bytes = buffer.readByteArray(minOf(buffer.size, maxBytes))
                    val timing = JSONObject().put("totalMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                        .put("waitMs", (response.receivedResponseAtMillis - response.sentRequestAtMillis).coerceAtLeast(0))
                    JSONObject().put("ok", true).put("status", response.code).put("statusText", response.message)
                        .put("method", method).put("url", response.request.url.toString())
                        .put("httpVersion", response.protocol.toString())
                        .put("redirects", redirects).put("headers", pairs)
                        .put("bodyBase64", Base64.getEncoder().encodeToString(bytes)).put("truncated", clipped)
                        .put("timing", timing)
                        .also { if (redirectBlocked != null) it.put("redirectBlocked", redirectBlocked) }
                }
            }
            @Suppress("UNREACHABLE_CODE") failure("network", "The request failed.")
        } catch (e: UnknownHostException) {
            if (e.message?.startsWith(BLOCKED_PREFIX) == true) failure("blocked", e.message.orEmpty()) else failure("dns", "The host name did not resolve.")
        } catch (e: SSLException) {
            failure("tls", "The secure connection failed: ${e.message ?: e.javaClass.simpleName}.")
        } catch (e: InterruptedIOException) {
            failure("timeout", "The request timed out.")
        } catch (e: IOException) {
            if (e.message?.contains("timeout", ignoreCase = true) == true) failure("timeout", "The request timed out.")
            else failure("network", "The request failed: ${e.javaClass.simpleName}.")
        } catch (e: IllegalArgumentException) {
            failure("invalid", e.message ?: "The request is not valid.")
        }
    }

    private fun checkedUrl(text: String): HttpUrl? {
        val url = text.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        return url.newBuilder().fragment(null).build()
    }

    private fun failure(kind: String, message: String) =
        JSONObject().put("ok", false).put("kind", kind).put("error", message)

    private object PublicDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = Dns.SYSTEM.lookup(hostname)
            if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) {
                throw UnknownHostException("$BLOCKED_PREFIX $hostname resolves to a private or local address.")
            }
            return addresses
        }
    }

    internal companion object {
        const val MAX_REQUEST_BYTES = 32_000
        const val MAX_RESPONSE_BYTES = 16_000L
        private const val BLOCKED_PREFIX = "Blocked:"
        private const val USER_AGENT = "OpenRouterStudio-Tool/1.0"
        val METHODS = setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
        private val BODY_REQUIRED = setOf("POST", "PUT", "PATCH")
        private val TOKEN = Regex("""^[!#$%&'*+.^_`|~0-9A-Za-z-]{1,100}$""")
        val FORBIDDEN_HEADERS = setOf("host", "content-length", "transfer-encoding", "connection", "keep-alive", "upgrade",
            "te", "trailer", "expect", "http2-settings", "proxy-authorization", "proxy-connection", "proxy-authenticate")
    }
}
