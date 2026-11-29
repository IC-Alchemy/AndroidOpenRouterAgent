package com.example.openrouteragent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.util.UUID

@Serializable
data class CustomAgentTool(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val description: String = "",
    val schema: String = """{"type":"object","properties":{}}""",
    val handler: String = "template",
    val value: String = "",
    val enabled: Boolean = true,
    /** Record format: 0 for tools saved before versioning. [migrated] brings any saved tool up to date on load. */
    val version: Int = 0,
) {
    fun problem(): String? = problem(false)

    internal fun problem(strictSchema: Boolean): String? = when {
        handler !in CUSTOM_TOOL_HANDLERS -> "Choose a tool handler: template, ask, or webhook."
        !Regex("[a-z][a-z0-9_]{0,62}").matches(name) || name.startsWith("remote_") ||
            name in setOf("load_skill", "device_time_zone", DECISION_TOOL_NAME) || name.startsWith("mini_app_") || name in githubActions ->
            "Use a unique name with lowercase letters, digits, and underscores."
        description.isBlank() || description.length > 1024 -> "Enter a purpose of 1–1,024 characters."
        schema.length > 8192 || !validInputSchema(schema, strictSchema) -> "Enter a JSON object schema with supported properties."
        handler == "webhook" && value.toHttpUrlOrNull()?.let {
            it.isHttps && it.username.isEmpty() && it.password.isEmpty() &&
                it.query == null && it.fragment == null
        } != true -> "Enter a fixed HTTPS endpoint. Use a URL without credentials, query parameters, or a fragment."
        handler == "template" && (value.isBlank() || value.length > 12_000) ->
            "Enter a response template of up to 12,000 characters."
        else -> null
    }

    /**
     * The checks a tool must pass to be saved: [problem], plus every {{placeholder}} in a template must be a property
     * of the input schema, since an unknown one could never be filled in.
     */
    internal fun saveProblem(strictSchema: Boolean = false): String? = problem(strictSchema) ?: placeholderProblem()

    /** Template placeholders that are not properties of the input schema. */
    internal fun unknownPlaceholders(): List<String> {
        if (handler != "template") return emptyList()
        val properties = runCatching { JSONObject(schema).optJSONObject("properties")?.keys()?.asSequence()?.toSet() }
            .getOrNull().orEmpty()
        return templatePlaceholder.findAll(value).map { it.groupValues[1] }.filter { it !in properties }.distinct().toList()
    }

    private fun placeholderProblem(): String? {
        val names = unknownPlaceholders().takeIf { it.isNotEmpty() } ?: return null
        val one = names.size == 1
        val them = if (one) "it" else "them"
        return "The template uses ${names.joinToString { "{{$it}}" }}, which " +
            "${if (one) "isn't a property" else "aren't properties"} of the input schema. " +
            "Add $them to the schema or remove $them from the template."
    }

    /**
     * Brings a saved tool up to the current record format. Older versions could save a handler with different case,
     * spacing, or a synonym ("http", "prompt", "text"), which the runtime would not recognize; those are mapped to the
     * closed set. Safe to run on any tool, any number of times.
     */
    internal fun migrated(): CustomAgentTool {
        if (version >= CUSTOM_TOOL_VERSION && handler in CUSTOM_TOOL_HANDLERS) return this
        val raw = handler.trim().lowercase()
        val fixed = when {
            raw in CUSTOM_TOOL_HANDLERS -> raw
            raw in setOf("http", "https", "post", "url", "web_hook", "endpoint") -> "webhook"
            raw in setOf("prompt", "user", "question", "ask_user", "input") -> "ask"
            raw in setOf("text", "static", "response", "fixed", "templates") -> "template"
            raw.isEmpty() && value.trim().startsWith("https://") -> "webhook"
            raw.isEmpty() && value.isBlank() -> "ask"
            raw.isEmpty() -> "template"
            else -> handler
        }
        return copy(handler = fixed, value = if (fixed == "webhook") value.trim() else value,
            version = CUSTOM_TOOL_VERSION)
    }
}

/** The current custom tool record format. Raise it, and extend [CustomAgentTool.migrated], when the record changes. */
internal const val CUSTOM_TOOL_VERSION = 1

/** The only handlers the runtime can run. Anything else is rejected when saving and skipped when running. */
internal val CUSTOM_TOOL_HANDLERS = setOf("template", "ask", "webhook")

/**
 * Matches the runtime's template placeholders, such as {{title}} or {{ title }}. Both braces are escaped: Android's
 * regex engine (ICU) rejects a bare "}", unlike the desktop JVM, and the error would close the app.
 */
internal val templatePlaceholder = Regex("""\{\{\s*([A-Za-z][A-Za-z0-9_]*)\s*\}\}""")

/** A custom tool that is on but can't run, and why. */
internal data class SkippedTool(val name: String, val reason: String)

/**
 * The custom tools a run can use: switched on, valid, and with a unique name. Invalid ones are left out instead of
 * stopping the run; [skippedCustomTools] lists them so the reply can say so.
 */
internal fun AgentConfig.usableCustomTools(): List<CustomAgentTool> {
    val seen = mutableSetOf<String>()
    return customTools.filter { it.enabled && it.problem() == null && seen.add(it.name) }
}

internal fun AgentConfig.skippedCustomTools(): List<SkippedTool> {
    val seen = mutableSetOf<String>()
    return customTools.filter { it.enabled }.mapNotNull { tool ->
        val reason = tool.problem() ?: if (!seen.add(tool.name)) "Another tool already uses this name." else null
        reason?.let { SkippedTool(tool.name.ifBlank { "Unnamed tool" }, it) }
    }
}

/** A note for the reply when some switched-on tools were left out of the run. */
internal fun skippedToolsNotice(skipped: List<SkippedTool>): String? = skipped.takeIf { it.isNotEmpty() }?.let { list ->
    "Skipped ${if (list.size == 1) "a custom tool" else "${list.size} custom tools"} that can't run: " +
        list.joinToString("; ") { "${it.name} (${it.reason.trimEnd('.')})" } + ". Fix or turn them off in Customize."
}

private fun validInputSchema(text: String, strict: Boolean): Boolean = runCatching {
    fun field(item: JSONObject, depth: Int): Boolean {
        if (depth > 5 || (strict && !validSchemaKeywords(item))) return false
        return when (item.optString("type")) {
            "string", "integer", "number", "boolean" -> true
            "array" -> item.optJSONObject("items")?.let { field(it, depth + 1) } == true
            "object" -> {
                val properties = item.optJSONObject("properties") ?: return false
                val required = item.optJSONArray("required")
                if (strict && item.has("required") && required == null) return false
                val additional = item.optJSONObject("additionalProperties")
                if (strict && additional != null && !field(additional, depth + 1)) return false
                val seen = mutableSetOf<String>()
                properties.length() <= 24 && properties.keys().asSequence().all { key ->
                    Regex("[a-zA-Z][a-zA-Z0-9_]{0,63}").matches(key) &&
                        properties.optJSONObject(key)?.let { field(it, depth + 1) } == true
                } && (required == null || (0 until required.length()).all {
                    val name = if (strict) required.opt(it) as? String ?: return@all false else required.getString(it)
                    properties.has(name) && (!strict || seen.add(name))
                })
            }
            else -> false
        }
    }
    if (strict && Json.parseToJsonElement(text) !is JsonObject) return@runCatching false
    val schema = JSONObject(text)
    schema.optString("type") == "object" && field(schema, 0)
}.getOrDefault(false)

private fun validSchemaKeywords(field: JSONObject): Boolean {
    val fieldType = field.optString("type")
    return field.keys().asSequence().all { key ->
        val value = field.opt(key)
        val number = (value as? Number)?.toDouble()?.takeIf(Double::isFinite)
        when (key) {
            "type", "description", "title", "\$schema" -> value is String
            "properties" -> fieldType == "object" && value is JSONObject
            "required" -> fieldType == "object" && field.optJSONArray(key) != null
            "additionalProperties" -> fieldType == "object" && (value is Boolean || value is JSONObject)
            "items" -> fieldType == "array" && value is JSONObject
            "pattern" -> fieldType == "string" && value is String
            "minLength", "maxLength", "minItems", "maxItems" ->
                fieldType == (if (key.endsWith("Length")) "string" else "array") &&
                    number != null && number in 0.0..9_007_199_254_740_991.0 && number % 1 == 0.0
            "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "multipleOf" ->
                fieldType in setOf("number", "integer") && number != null && (key != "multipleOf" || number > 0.0)
            else -> false
        }
    }
}

@Serializable
data class SavedAgentSkill(
    val name: String = "",
    val description: String = "",
    val body: String = "",
    val enabled: Boolean = true,
    val pinned: Boolean = false,
) {
    fun problem(): String? = when {
        name.length > 64 || !Regex("[a-z0-9]+(?:-[a-z0-9]+)*").matches(name) ->
            "Use a lowercase skill name with digits or single hyphens."
        description.isBlank() || description.length > 1024 -> "Describe when to use the skill in 1–1,024 characters."
        body.isBlank() || body.length > 36_000 -> "Enter Markdown instructions of up to 36,000 characters."
        else -> null
    }

    fun markdown(): String = "---\nname: ${JSONObject.quote(name)}\ndescription: ${JSONObject.quote(description)}\n---\n\n${body.trim()}\n"
}

internal const val GUIDE_NAME = "openrouter-app-guide"
internal const val SKILL_IMPORT_BYTES = 150_000

internal fun parseSkill(markdown: String): SavedAgentSkill {
    require(markdown.length <= SKILL_IMPORT_BYTES) { "This SKILL.md is too large." }
    val text = markdown.removePrefix("\uFEFF").replace("\r\n", "\n")
    val frontmatter = Regex("\\A---[ \\t]*\\n([\\s\\S]*?)\\n---[ \\t]*(?:\\n|\\z)").find(text)
        ?: throw IllegalArgumentException("SKILL.md needs YAML frontmatter with a name and description.")
    val options = LoaderOptions().apply {
        isAllowDuplicateKeys = false
        maxAliasesForCollections = 0
        codePointLimit = SKILL_IMPORT_BYTES
        nestingDepthLimit = 12
    }
    val fields = Yaml(SafeConstructor(options)).load<Any>(frontmatter.groupValues[1]) as? Map<*, *>
        ?: throw IllegalArgumentException("The skill frontmatter must be a YAML mapping.")
    val skill = SavedAgentSkill((fields["name"] as? String).orEmpty(),
        (fields["description"] as? String).orEmpty(), text.substring(frontmatter.range.last + 1).trim(),
        enabled = false)
    skill.problem()?.let { throw IllegalArgumentException(it) }
    return skill
}

val QUANTIZATIONS = listOf("int4", "int8", "fp4", "mxfp4", "nvfp4", "fp6", "fp8", "mxfp8", "fp16", "bf16", "fp32",
    "unknown")

@Serializable
data class SdkSettings(
    val fallbackModels: String = "",
    val outputTokens: Int? = null,
    val maxRunTokens: Int? = null,
    val topP: Double? = null,
    val topK: Int? = null,
    val frequencyPenalty: Double? = null,
    val presencePenalty: Double? = null,
    val reasoning: String = "",
    val reasoningSummary: String = "",
    val responseFormat: String = "",
    val verbosity: String = "",
    val toolChoice: String = "",
    val parallelTools: String = "",
    val serviceTier: String = "",
    val stopSequences: String = "",
    val providerOrder: String = "",
    val providerOnly: String = "",
    val providerIgnore: String = "",
    val providerSort: String = "",
    /** A routing variant added to the model ID: floor, nitro or exacto. Empty uses default routing. */
    val routingVariant: String = "",
    val sortPartition: String = "",
    val zdr: Boolean = false,
    val distillableText: Boolean = false,
    val quantizations: String = "",
    val minThroughput: Double? = null,
    val maxLatency: Double? = null,
    val maxPromptPrice: Double? = null,
    val maxCompletionPrice: Double? = null,
    val providerFallback: String = "",
    val requireParameters: Boolean = false,
    val dataCollection: String = "",
    val advancedJson: String = "",
    val followUpTurn: Int = 2,
    val followUpModel: String = "",
    val followUpTemperature: Double? = null,
    val followUpOutputTokens: Int? = null,
    val followUpInstructions: String = "",
    val stopOnTool: String = "",
    val finalResponse: String = "",
    val finalDirective: String = "",
    val strictFinalResponse: Boolean = false,
    val detectRepetition: Boolean = true,
    val toolTimeoutSeconds: Int? = null,
    /** Seconds without any stream bytes (keepalives included) before a run fails. Null means 90. */
    val streamIdleSeconds: Int? = null,
    val toolConcurrency: Int? = null,
    val showReasoning: Boolean = false,
    /** Renders agent replies as Markdown; off shows the raw text the model sent. */
    val renderMarkdown: Boolean = true,
    /** Reads a reply aloud when its prompt was dictated with the microphone or the Ask tile. */
    val readVoiceReplies: Boolean = true,
    val saveReasoning: Boolean = true,
    val discoverSkills: Boolean = true,
    val theme: String = "oled",
) {
    fun problem(): String? = when {
        listOf(outputTokens, maxRunTokens, followUpOutputTokens).any { it != null && it !in 1..2_000_000 } ->
            "Enter positive token limits up to 2,000,000."
        topP != null && topP !in 0.0..1.0 -> "Top P must be between 0 and 1."
        topK != null && topK !in 1..1000 -> "Top K must be between 1 and 1,000."
        listOf(frequencyPenalty, presencePenalty).any { it != null && it !in -2.0..2.0 } ->
            "Penalties must be between −2 and 2."
        followUpTurn !in 2..30 -> "Begin the follow-up profile from step 2–30."
        followUpTemperature != null && followUpTemperature !in 0.0..2.0 ->
            "Follow-up temperature must be between 0 and 2."
        finalResponse !in setOf("", "off", "custom") || finalDirective.length > 4_000 ->
            "Check the final-answer setting and directive."
        routingVariant !in setOf("", "floor", "nitro", "exacto") -> "Choose a routing option."
        routingVariant.isNotEmpty() && providerSort.isNotEmpty() -> "Choose one routing option."
        quantizations.split(',').map(String::trim).filter(String::isNotEmpty).any { it !in QUANTIZATIONS } ->
            "Use quantizations from: ${QUANTIZATIONS.joinToString()}."
        listOf(minThroughput, maxLatency).any { it != null && it <= 0 } -> "Throughput and latency must be above 0."
        listOf(maxPromptPrice, maxCompletionPrice).any { it != null && it < 0 } -> "Maximum prices cannot be negative."
        toolTimeoutSeconds != null && toolTimeoutSeconds !in 1..600 -> "Tool timeout must be 1–600 seconds."
        streamIdleSeconds != null && streamIdleSeconds !in 30..600 -> "Stream idle timeout must be 30–600 seconds."
        toolConcurrency != null && toolConcurrency !in 1..32 -> "Set 1–32 concurrent tool calls."
        stopOnTool.isNotEmpty() && !Regex("[a-zA-Z0-9_:-]{1,96}").matches(stopOnTool) ->
            "Enter an exact tool name for the stop condition."
        stopSequences.lineSequence().filter(String::isNotBlank).count() > 4 -> "Enter up to four stop sequences."
        advancedJson.length > 20_000 || (advancedJson.isNotBlank() && !runCatching {
            JSONObject(advancedJson).keys().asSequence().all { it in optionalSdkFields }
        }.getOrDefault(false)) -> "Advanced JSON must be an object containing supported optional SDK fields."
        else -> null
    }
}

private val optionalSdkFields = setOf("provider", "reasoning", "text", "include", "metadata", "prompt",
    "promptCacheKey", "promptCacheOptions", "cacheControl", "truncation", "topLogprobs", "safetyIdentifier",
    "route", "user", "plugins", "imageConfig", "modalities")
