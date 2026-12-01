package com.example.openrouteragent

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Sends a custom webhook tool's request from Android instead of the WebView, so servers that send no CORS headers still
 * work, and the address that is connected to can be checked. The runtime has already fixed the host and shaped the URL;
 * this repeats the checks that matter and refuses to follow redirects.
 *
 * - HTTPS on port 443 only, no user info.
 * - Every address the host resolves to must be public. The check runs inside the connection's own DNS lookup, so a
 *   host cannot resolve to a public address for the check and a private one for the connection.
 * - Only Accept, Content-Type and a fixed User-Agent are sent. No cookies, no Authorization, no proxy credentials.
 * - Redirects are returned to the runtime as 3xx results and not followed.
 */
internal class NativeWebhook(private val base: OkHttpClient = OkHttpClient()) {
    /**
     * [allowedHosts] are the hosts of the webhook tools saved and switched on for this run. A request to any other host
     * is refused, so a compromised runtime still cannot send a call to a place the user never saved.
     */
    fun call(request: JSONObject, allowedHosts: Set<String>, allowAuthorization: Boolean = false): JSONObject {
        val url = request.optString("url").toHttpUrlOrNull()
        if (url == null || !url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.fragment != null) return failure("blocked", "Only plain HTTPS URLs on port 443 can be called.")
        // OkHttp does not run the DNS hook for an address written out in the URL, so check those here.
        val literal = url.host.contains(':') || Regex("""\d+\.\d+\.\d+\.\d+""").matches(url.host)
        if (literal && !runCatching { isPublicAddress(InetAddress.getByName(url.host)) }.getOrDefault(false)) {
            return failure("blocked", "That address is private or local.")
        }
        if (url.host.lowercase() !in allowedHosts) return failure("blocked", "This host is not one of your saved tools' hosts.")
        val method = request.optString("method", "POST").uppercase()
        if (method != "GET" && method != "POST") return failure("blocked", "Only GET and POST are allowed.")
        val timeout = request.optLong("timeoutMs", 15_000).coerceIn(1_000, 60_000)
        val limit = request.optLong("maxBytes", 2_000_000).coerceIn(1_000, OUTPUT_FILE_MAX_BYTES.toLong())
        val headers = request.optJSONObject("headers")
        val builder = Request.Builder().url(url).header("User-Agent", "OpenRouterStudio-Tool/1.0")
        headers?.optString("Accept")?.takeIf { it.isNotBlank() && it.length < 200 }?.let { builder.header("Accept", it) }
        if (allowAuthorization) {
            headers?.keys()?.asSequence()?.firstOrNull { it.equals("Authorization", ignoreCase = true) }?.let { key ->
                val value = headers.getString(key)
                require(value.length <= 4000 && value.none { it == '\r' || it == '\n' }) { "Invalid Authorization header." }
                builder.header("Authorization", value)
            }
        }
        val body = request.optString("body", "").takeIf { method == "POST" && !request.isNull("body") }
        val contentType = headers?.optString("Content-Type")?.takeIf { it.isNotBlank() } ?: "application/json"
        builder.method(method, body?.toRequestBody(contentType.toMediaTypeOrNull()))
        val client = base.newBuilder()
            .dns(PublicOnlyDns).followRedirects(false).followSslRedirects(false)
            .cookieJar(okhttp3.CookieJar.NO_COOKIES)
            .retryOnConnectionFailure(!allowAuthorization)
            .proxy(java.net.Proxy.NO_PROXY)
            .callTimeout(timeout, TimeUnit.MILLISECONDS).build()
        return try {
            client.newCall(builder.build()).execute().use { response ->
                val source = response.body.source()
                val buffer = okio.Buffer()
                var clipped = false
                while (true) {
                    val read = source.read(buffer, 8192)
                    if (read < 0) break
                    if (buffer.size > limit) { clipped = true; break }
                }
                val bytes = buffer.readByteArray(minOf(buffer.size, limit))
                JSONObject().put("ok", true).put("status", response.code)
                    .put("contentType", response.header("Content-Type").orEmpty())
                    .put("retryAfter", response.header("Retry-After").orEmpty())
                    .put("location", response.header("Location").orEmpty().isNotEmpty())
                    .put("clipped", clipped)
                    .put("bodyBase64", Base64.getEncoder().encodeToString(bytes))
            }
        } catch (e: SocketTimeoutException) {
            failure("timeout", "The request timed out.")
        } catch (e: UnknownHostException) {
            if (e.message?.startsWith(BLOCKED_PREFIX) == true) failure("blocked", e.message.orEmpty()) else failure("dns", "The host name did not resolve.")
        } catch (e: IOException) {
            if (e.message?.contains("timeout", ignoreCase = true) == true) failure("timeout", "The request timed out.")
            else failure("network", "The request failed: ${e.javaClass.simpleName}.")
        }
    }

    private fun failure(kind: String, message: String) =
        JSONObject().put("ok", false).put("kind", kind).put("error", message)

    private object PublicOnlyDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = Dns.SYSTEM.lookup(hostname)
            if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) {
                throw UnknownHostException("$BLOCKED_PREFIX $hostname resolves to a private or local address.")
            }
            return addresses
        }
    }

    private companion object {
        const val BLOCKED_PREFIX = "Blocked:"
    }
}

/** True for addresses on the public internet: not loopback, private, link-local, unique-local, CGNAT or multicast. */
internal fun isPublicAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress ||
        address.isMulticastAddress) return false
    val bytes = address.address.map { it.toInt() and 0xff }
    return when (bytes.size) {
        4 -> !(bytes[0] == 0 || bytes[0] >= 240 || (bytes[0] == 100 && bytes[1] in 64..127) ||
            (bytes[0] == 192 && bytes[1] == 0 && bytes[2] == 0) || (bytes[0] == 198 && bytes[1] in 18..19) ||
            (bytes[0] == 192 && bytes[1] == 88 && bytes[2] == 99))
        // Unique-local and link-local, IPv4-compatible (::a.b.c.d), and the tunnel prefixes that wrap an IPv4 address:
        // NAT64 64:ff9b::/96, 6to4 2002::/16 and Teredo 2001:0::/32.
        16 -> !((bytes[0] and 0xfe) == 0xfc || (bytes[0] == 0xfe && (bytes[1] and 0xc0) == 0x80) ||
            bytes.take(12).all { it == 0 } ||
            (bytes[0] == 0x00 && bytes[1] == 0x64 && bytes[2] == 0xff && bytes[3] == 0x9b) ||
            (bytes[0] == 0x20 && bytes[1] == 0x02) || (bytes[0] == 0x20 && bytes[1] == 0x01 && bytes[2] == 0 && bytes[3] == 0) ||
            (bytes[0] == 0xfe && (bytes[1] and 0xc0) == 0xc0) ||
            (bytes[0] == 0x01 && bytes[1] == 0x00 && bytes.subList(2, 8).all { it == 0 }))
        else -> false
    }
}
