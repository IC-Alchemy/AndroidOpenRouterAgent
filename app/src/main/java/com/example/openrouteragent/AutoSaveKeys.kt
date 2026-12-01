package com.example.openrouteragent

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** How long a key or address field waits after the last change before it saves on its own. */
internal const val AUTO_SAVE_DELAY_MS = 1_000L

/** A paste saves sooner, since it is usually the whole key or address. */
internal const val AUTO_SAVE_PASTE_DELAY_MS = 300L

/** How long "Saved" stays on screen after an automatic save. */
internal const val AUTO_SAVE_NOTE_MS = 2_000L

/** Keys never hold spaces or line breaks, and a pasted key often brings a trailing newline. */
internal fun cleanKey(raw: String): String = raw.filterNot { it.isWhitespace() }

/** True when a text change looks like a paste: several characters arrived in one change. */
internal fun looksLikePaste(before: String, after: String): Boolean = after.length - before.length >= 8

internal enum class KeyKind { OpenRouter, OpenAi, Other }

/**
 * True when [key] looks like a whole key, so saving it on its own won't replace a working key with a half-typed one.
 * Anything else still saves with the Save settings button.
 */
internal fun keyLooksComplete(key: String, kind: KeyKind): Boolean {
    val k = cleanKey(key)
    if (k.length < 8 || k.any { it.code !in 33..126 }) return false
    return when (kind) {
        KeyKind.OpenRouter -> k.startsWith("sk-or-") && k.length >= 20
        KeyKind.OpenAi -> k.startsWith("sk-") && k.length >= 20
        KeyKind.Other -> true
    }
}

/** True for a whole HTTPS address without credentials, the kind the MCP endpoint field takes. */
internal fun httpsAddressLooksComplete(raw: String): Boolean {
    val url = raw.trim().toHttpUrlOrNull() ?: return false
    return url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null &&
        (url.host.contains('.') || url.host == "localhost")
}

/** The key and address fields that Settings saves on its own, without the Save settings button. */
internal data class ConnectionFields(
    val apiKey: String,
    val openAiKey: String,
    val modelProviders: List<ModelProvider>,
    val mcpUrl: String,
    val mcpToken: String,
) {
    /** Puts the fields that differ from [saved] onto [config], leaving every other setting as it is in [config]. */
    fun changesOnto(config: AgentConfig, saved: ConnectionFields): AgentConfig {
        var next = config
        if (apiKey != saved.apiKey) next = next.copy(apiKey = apiKey)
        if (openAiKey != saved.openAiKey) next = next.copy(openAiKey = openAiKey)
        if (modelProviders != saved.modelProviders) next = next.copy(modelProviders = modelProviders)
        if (mcpUrl != saved.mcpUrl) next = next.copy(mcpUrl = mcpUrl)
        if (mcpToken != saved.mcpToken) next = next.copy(mcpToken = mcpToken)
        return next
    }

    companion object {
        fun of(config: AgentConfig) = ConnectionFields(
            apiKey = config.apiKey.trim(),
            openAiKey = config.openAiKey.trim(),
            modelProviders = config.modelProviders,
            mcpUrl = config.mcpUrl.trim(),
            mcpToken = config.mcpToken.trim(),
        )
    }
}

/**
 * What an automatic save may write: each edited field that differs from [saved] and looks complete. A field that is
 * empty or looks half-typed keeps its saved value, so it never replaces a working key. Null when nothing should save.
 */
internal fun autoSaveFields(saved: ConnectionFields, edited: ConnectionFields): ConnectionFields? {
    fun key(value: String, was: String, kind: KeyKind): String =
        cleanKey(value).takeIf { it != was && keyLooksComplete(it, kind) } ?: was
    val mcpUrl = edited.mcpUrl.trim().takeIf { it != saved.mcpUrl && httpsAddressLooksComplete(it) } ?: saved.mcpUrl
    val next = ConnectionFields(
        apiKey = key(edited.apiKey, saved.apiKey, KeyKind.OpenRouter),
        openAiKey = key(edited.openAiKey, saved.openAiKey, KeyKind.OpenAi),
        // Providers reach this list only from the provider editor, which checks them first, or from Remove.
        modelProviders = edited.modelProviders,
        mcpUrl = mcpUrl,
        // A token is only used with an MCP endpoint.
        mcpToken = if (mcpUrl.isBlank()) saved.mcpToken else key(edited.mcpToken, saved.mcpToken, KeyKind.Other),
    )
    return next.takeIf { it != saved }
}
