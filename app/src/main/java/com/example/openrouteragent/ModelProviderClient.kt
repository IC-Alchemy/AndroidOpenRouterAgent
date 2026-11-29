package com.example.openrouteragent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A string field, or "" when it is missing or JSON null (optString would return "null"). */
private fun JSONObject.providerText(key: String): String = if (isNull(key)) "" else optString(key)

/** A per-token price sent as a decimal string or a number. Negative and non-finite values are not prices. */
private fun JSONObject.providerPrice(key: String): Double? = when (val value = opt(key)) {
    is String -> value.trim().toDoubleOrNull()
    is Number -> value.toDouble()
    else -> null
}?.takeIf { it.isFinite() && it >= 0 }

/** Reads an OpenAI-style `/models` response. Entries without an ID are skipped. */
internal fun parseProviderModels(provider: ModelProvider, raw: String): List<CatalogModel> {
    val data = JSONObject(raw).getJSONArray("data")
    return (0 until data.length()).mapNotNull { index ->
        val item = data.optJSONObject(index) ?: return@mapNotNull null
        val upstream = item.providerText("id").trim().ifBlank { return@mapNotNull null }
        val inputs = item.optJSONObject("architecture")?.optJSONArray("input_modalities")
        val readsImages = inputs != null && (0 until inputs.length()).any {
            (inputs.opt(it) as? String)?.trim()?.equals("image", ignoreCase = true) == true
        }
        val prices = item.optJSONObject("pricing")
        val prompt = prices?.providerPrice("prompt")
        val completion = prices?.providerPrice("completion")
        CatalogModel(
            id = customModelId(provider.id, upstream),
            name = "${provider.name}: $upstream",
            contextLength = item.optInt("context_length"),
            parameters = setOf("tools", "max_tokens"),
            inputModalities = if (readsImages) setOf("text", "image") else setOf("text"),
            outputModalities = setOf("text"),
            pricing = if (prompt != null && completion != null) ModelPricing(prompt, completion, null) else null,
        )
    }.distinctBy { it.id }
}

/** Reads at most this much of a pricing page. */
private const val PRICING_PAGE_LIMIT = 2_000_000L

private val PRICING_ROW = Regex("<tr[^>]*>(.*?)</tr>", RegexOption.DOT_MATCHES_ALL)
private val PRICING_MODEL_ID = Regex("""class="ed-meta"[^>]*>([^<]+)<""")
private val PRICING_INPUT = Regex("""data-label="Input \$/M"[^>]*>\s*\$([0-9][0-9,]*(?:\.[0-9]+)?)\s*</td>""")
private val PRICING_OUTPUT = Regex("""data-label="Output \$/M"[^>]*>\s*\$([0-9][0-9,]*(?:\.[0-9]+)?)\s*</td>""")

/**
 * Reads a provider's pricing page. Best effort: it understands the UncensoredLLM price table, whose rows hold the
 * model ID and the input and output prices in US dollars per 1M tokens. A cell must hold just the price: cells such
 * as "$0.13 a request" or "flat" are not per-million prices, and such rows are skipped.
 * Returns an empty map for any other page.
 */
internal fun parsePricingPage(html: String): Map<String, ModelPricing> {
    val prices = LinkedHashMap<String, ModelPricing>()
    PRICING_ROW.findAll(html).forEach { row ->
        val body = row.groupValues[1]
        val id = PRICING_MODEL_ID.find(body)?.groupValues?.get(1)?.trim().orEmpty()
        val input = PRICING_INPUT.find(body)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull()
        val output = PRICING_OUTPUT.find(body)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull()
        if (id.isNotEmpty() && input != null && output != null && input.isFinite() && output.isFinite()) {
            prices.putIfAbsent(id, ModelPricing(input / 1_000_000, output / 1_000_000, null))
        }
    }
    return prices
}

/** Fills the price of models that have none. [prices] is keyed by upstream model ID. Existing prices are kept. */
internal fun applyPrices(models: List<CatalogModel>, prices: Map<String, ModelPricing>): List<CatalogModel> {
    if (prices.isEmpty()) return models
    return models.map { model ->
        if (model.pricing != null) return@map model
        val upstream = customModelParts(model.id)?.second ?: return@map model
        val price = prices[upstream] ?: return@map model
        model.copy(pricing = price)
    }
}

/** Reads the model list, and where needed the prices, of a custom OpenAI-compatible provider. */
internal class ModelProviderClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build(),
    /** Tests only: lets a local HTTP server stand in for a provider. */
    private val allowHttp: Boolean = false,
) {
    suspend fun models(provider: ModelProvider): List<CatalogModel> {
        val base = if (allowHttp) provider.baseUrl.trim().trimEnd('/').takeIf { it.isNotEmpty() }
        else normalizeBaseUrl(provider.baseUrl)
        val url = base?.let { "$it/models".toHttpUrlOrNull() }
            ?: throw IOException("${provider.name} has an invalid base URL. Check it in Settings.")
        val key = provider.apiKey.trim()
        if (key.any { it.code !in 33..126 }) {
            throw IOException("The ${provider.name} API key has characters that can't be sent. Check it in Settings.")
        }
        val request = Request.Builder().url(url).header("Accept", "application/json").apply {
            if (key.isNotEmpty()) header("Authorization", "Bearer $key")
        }.get().build()
        val raw = fetch(request, provider.name, withStatusMessage = true)
        val models = try {
            parseProviderModels(provider, raw)
        } catch (e: JSONException) {
            throw IOException("${provider.name} returned an unreadable model list.")
        }
        if (provider.priceSource != PriceSource.ModelsListThenPage || models.none { it.pricing == null }) return models
        return applyPrices(models, pricesFromPage(provider))
    }

    /** The pricing page prices, or nothing when the page can't be read. It is fetched without the API key. */
    private suspend fun pricesFromPage(provider: ModelProvider): Map<String, ModelPricing> {
        val page = provider.pricingPageUrl.trim()
        if (page.isEmpty()) return emptyMap()
        val url: HttpUrl = page.toHttpUrlOrNull()?.takeIf { allowHttp || it.isHttps } ?: return emptyMap()
        val request = Request.Builder().url(url).header("Accept", "text/html").get().build()
        return try {
            parsePricingPage(fetch(request, provider.name, withStatusMessage = false, maxBytes = PRICING_PAGE_LIMIT))
        } catch (e: IOException) {
            emptyMap()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            emptyMap()
        } catch (e: StackOverflowError) {
            // The regexes recurse on very large rows; a hostile page must not fail the model list.
            emptyMap()
        }
    }

    private suspend fun fetch(request: Request, name: String, withStatusMessage: Boolean, maxBytes: Long? = null): String =
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(IOException(when (e) {
                        is java.net.UnknownHostException -> "Could not reach $name. Check your connection."
                        is java.net.SocketTimeoutException -> "$name did not answer in time."
                        else -> "The $name request failed."
                    }))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (it.isSuccessful) {
                            try {
                                continuation.resume((if (maxBytes != null) it.peekBody(maxBytes).string() else it.body.string()))
                            } catch (e: IOException) {
                                continuation.resumeWithException(IOException("The $name request failed."))
                            }
                        } else {
                            val message = if (withStatusMessage) providerStatusMessage(name, it.code)
                            else "$name HTTP ${it.code}."
                            continuation.resumeWithException(ApiStatusException(it.code, message))
                        }
                    }
                }
            })
        }
}

internal fun providerStatusMessage(name: String, code: Int): String = "$name HTTP $code. " + when (code) {
    401 -> "$name rejected the API key. Check the $name key in Settings."
    403 -> "$name refused this request for the key, project or region."
    404 -> "$name has no model list at this base URL. Check the base URL in Settings."
    429 -> "$name rate-limited this key or the account is out of quota. Check billing on $name."
    in 500..599 -> "$name failed. Try again shortly."
    else -> "$name returned an unexpected status."
}
