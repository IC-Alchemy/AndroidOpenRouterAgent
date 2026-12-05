package com.example.openrouteragent.data.swarm

import com.example.openrouteragent.AgentConfig
import com.example.openrouteragent.CatalogModel
import com.example.openrouteragent.OPENAI_API_BASE
import com.example.openrouteragent.OPENAI_MODEL_PREFIX
import com.example.openrouteragent.PROVIDER_PRESETS
import com.example.openrouteragent.customModelId
import com.example.openrouteragent.customModelParts
import com.example.openrouteragent.isCustomModel
import com.example.openrouteragent.isOpenAiModel
import com.example.openrouteragent.normalizeBaseUrl
import okhttp3.Request

/**
 * The model provider a swarm runs on: the provider of the model selected in the app ([AgentConfig.model]).
 *
 * With an OpenRouter model selected, requests carry the OpenRouter key as `X-OpenRouter-Key`, exactly as before. With another
 * provider's model selected (OpenAI (direct) or a saved OpenAI-compatible provider), requests carry that provider's API base as
 * `X-Provider-Base-Url` and its key as `X-Provider-Key`, and the OpenRouter key is not sent. The swarm's model IDs are then the
 * IDs that provider knows its models by ([wireModel]).
 *
 * The key is never logged or shown: [toString] leaves it out, and a key OkHttp would refuse as a header is refused here first,
 * so it can't end up quoted in OkHttp's error message.
 */
internal class SwarmProvider private constructor(
    /** The provider's name, for messages. */
    val name: String,
    /** The provider's API base without `/chat/completions`, or null for OpenRouter. Blank when the saved one isn't usable. */
    val baseUrl: String?,
    private val key: String,
    /** The prefix of this provider's model IDs in the app ("" for OpenRouter), or null when no model ID belongs to it. */
    private val modelPrefix: String?,
) {
    val isOpenRouter: Boolean get() = baseUrl == null

    /** Why a request can't be sent, or null when it can. */
    val problem: String? get() = when {
        baseUrl != null && baseUrl.isBlank() -> "$name has an invalid base URL. Check it in Settings."
        key.isBlank() -> "Add your $name API key in Settings first."
        key.any { it < '!' || it > '~' } -> "The $name API key has an invalid character. Check it in Settings."
        else -> null
    }

    /** Adds this provider's credential headers. Throws [IllegalArgumentException] with [problem] when there is one. */
    fun applyTo(builder: Request.Builder): Request.Builder {
        problem?.let { throw IllegalArgumentException(it) }
        return if (baseUrl == null) builder.header("X-OpenRouter-Key", key)
        else builder.header("X-Provider-Base-Url", baseUrl).header("X-Provider-Key", key)
    }

    /** The ID this provider knows [appModelId] by, or null when it is another provider's model. */
    fun wireModel(appModelId: String): String? {
        val id = appModelId.trim()
        val prefix = modelPrefix ?: return null
        if (prefix.isEmpty()) return id.takeIf { it.isNotEmpty() && !isOpenAiModel(it) && !isCustomModel(it) }
        return id.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.takeIf { it.isNotEmpty() }
    }

    /** The models the swarm can use: this provider's, with the IDs it knows them by. */
    fun models(available: List<CatalogModel>): List<CatalogModel> = available.mapNotNull { model ->
        wireModel(model.id)?.let { if (it == model.id) model else model.copy(id = it) }
    }

    /** The model the swarm fills in by itself: the selected model when it can call tools, else this provider's first that can. */
    fun defaultModel(config: AgentConfig, models: List<CatalogModel>): String {
        val selected = wireModel(config.model)
        return models.firstOrNull { it.id == selected && it.supportsTools }?.id ?: models.firstOrNull { it.supportsTools }?.id.orEmpty()
    }

    override fun toString(): String = "SwarmProvider($name${baseUrl?.let { ", $it" }.orEmpty()})"

    companion object {
        fun openRouter(key: String) = SwarmProvider("OpenRouter", null, key.trim(), "")

        /** The provider of the model selected in the app. */
        fun forConfig(config: AgentConfig): SwarmProvider {
            val id = config.model.trim()
            if (isOpenAiModel(id)) return SwarmProvider("OpenAI", OPENAI_API_BASE, config.openAiKey.trim(), OPENAI_MODEL_PREFIX)
            if (!isCustomModel(id)) return openRouter(config.apiKey)
            val providerId = customModelParts(id)?.first
            val provider = config.modelProviders.firstOrNull { it.id == providerId }
            val name = provider?.name?.takeIf { it.isNotBlank() } ?: PROVIDER_PRESETS.firstOrNull { it.id == providerId }?.name
                ?: "Custom provider"
            return SwarmProvider(name, provider?.let { normalizeBaseUrl(it.baseUrl) }.orEmpty(), provider?.apiKey?.trim().orEmpty(),
                providerId?.let { customModelId(it, "") })
        }
    }
}

/** "an OpenRouter key", "a NanoGPT key": for "Add … to launch." */
internal fun swarmKeyPhrase(providerName: String): String =
    (if (providerName.firstOrNull()?.lowercaseChar() in setOf('a', 'e', 'i', 'o', 'u')) "an " else "a ") + "$providerName key"
