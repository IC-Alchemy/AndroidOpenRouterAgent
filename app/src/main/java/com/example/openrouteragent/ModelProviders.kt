package com.example.openrouteragent

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.IOException

/** Where a provider's model prices come from. */
@Serializable
enum class PriceSource { ModelsList, ModelsListThenPage }

/**
 * An OpenAI-compatible provider the user saved. The key is stored encrypted apart from the plain config
 * (see [encodeProviderKeys]) and is only ever sent to this provider's [baseUrl] host.
 */
@Serializable
data class ModelProvider(
    val id: String,
    val name: String,
    val baseUrl: String,
    val priceSource: PriceSource = PriceSource.ModelsList,
    val pricingPageUrl: String = "",
    @Transient val apiKey: String = ""
)

const val CUSTOM_MODEL_PREFIX = "custom/"
internal const val CUSTOM_PROVIDER_RUNTIME_KEY = "custom-provider-key-held-by-android"

private val PROVIDER_ID = Regex("[a-z0-9-]{1,24}")

fun customModelId(providerId: String, model: String): String = "$CUSTOM_MODEL_PREFIX$providerId/$model"

fun isCustomModel(id: String?): Boolean = id != null && id.startsWith(CUSTOM_MODEL_PREFIX)

/** Splits "custom/<providerId>/<model>" into (providerId, upstream model), or null if it is not one. */
fun customModelParts(id: String): Pair<String, String>? {
    if (!isCustomModel(id)) return null
    val rest = id.removePrefix(CUSTOM_MODEL_PREFIX)
    val slash = rest.indexOf('/')
    if (slash <= 0 || slash == rest.length - 1) return null
    return rest.substring(0, slash) to rest.substring(slash + 1)
}

/** Trims and strips trailing slashes. Returns null unless the result is an HTTPS URL without credentials or fragment. */
fun normalizeBaseUrl(raw: String): String? {
    val trimmed = raw.trim().trimEnd('/')
    if (trimmed.isEmpty()) return null
    val url = trimmed.toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
        url.fragment != null || url.query != null) return null
    return trimmed
}

val PROVIDER_PRESETS: List<ModelProvider> = listOf(
    ModelProvider(
        id = "openuncensored",
        name = "OpenUncensored",
        baseUrl = "https://api.openuncensored.com/v1",
        priceSource = PriceSource.ModelsList
    ),
    ModelProvider(
        id = "uncensoredllm",
        name = "UncensoredLLM",
        baseUrl = "https://api.uncensoredllm.ai/v1",
        priceSource = PriceSource.ModelsListThenPage,
        pricingPageUrl = "https://uncensoredllm.ai/pricing"
    )
)

fun ModelProvider.settingsError(): String? = when {
    !PROVIDER_ID.matches(id) -> "Use 1 to 24 lowercase letters, digits or hyphens for a provider ID."
    name.isBlank() -> "Enter a provider name."
    normalizeBaseUrl(baseUrl) == null -> "Enter an HTTPS base URL without credentials, such as https://api.example.com/v1."
    pricingPageUrl.isNotBlank() && pricingPageUrl.trim().toHttpUrlOrNull()?.let {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null
    } != true -> "Enter an HTTPS pricing page URL without URL credentials."
    apiKey.trim().any { it.code !in 33..126 } -> "Enter a provider API key without spaces."
    else -> null
}

/** Resolves the provider from the selected model ID before the runtime starts. */
internal fun AgentConfig.customProviderForRun(modelId: String): ModelProvider? {
    if (!isCustomModel(modelId)) return null
    val (providerId, _) = customModelParts(modelId) ?: throw IOException("Choose a custom provider model in Models.")
    val provider = modelProviders.firstOrNull { it.id == providerId }
    if (provider == null || provider.apiKey.isBlank()) {
        val name = provider?.name ?: PROVIDER_PRESETS.firstOrNull { it.id == providerId }?.name
        throw IOException(name?.let { "Add your $it API key in Settings to use this model." }
            ?: "Add the provider and its API key in Settings to use this model.")
    }
    provider.settingsError()?.let { throw IOException(it) }
    return provider
}

/** Keeps app function tools while Android holds the key and handles the provider request. */
internal fun AgentConfig.forCustomRun(): AgentConfig {
    val direct = forOpenAiRun()
    return direct.copy(
        apiKey = CUSTOM_PROVIDER_RUNTIME_KEY,
        openAiKey = "",
        modelProviders = emptyList(),
        openAiWebSearch = false,
        openAiImageGeneration = false,
        openAiCodeInterpreter = false,
        openAiFileSearchStores = "",
        decisionsTool = false,
        sdk = direct.sdk.copy(followUpModel = "", advancedJson = ""),
    )
}

/** The provider keys as a JSON object of provider ID to key. Providers without a key are left out. */
fun encodeProviderKeys(providers: List<ModelProvider>): String {
    val keys = providers.filter { it.apiKey.isNotEmpty() }
    if (keys.isEmpty()) return ""
    val obj = JSONObject()
    keys.forEach { obj.put(it.id, it.apiKey) }
    return obj.toString()
}

/** Puts keys from [raw] (see [encodeProviderKeys]) back on [providers]. A blank or unreadable [raw] adds no keys. */
fun decodeProviderKeys(raw: String, providers: List<ModelProvider>): List<ModelProvider> {
    if (raw.isBlank()) return providers
    val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return providers
    return providers.map { it.copy(apiKey = obj.optString(it.id, "")) }
}
