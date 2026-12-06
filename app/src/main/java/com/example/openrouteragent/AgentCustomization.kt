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
    /** Webhook only: GET or POST. POST sends the schema fields not used in the URL as JSON. */
    val method: String = "POST",
    /** Webhook only: seconds before a call gives up, 1–60. */
    val timeoutSeconds: Int = 15,
    /** Webhook only: response characters kept before the reply is shortened, 1,000–100,000. */
    val budget: Int = 20_000,
    /** Webhook only: binary and oversize responses are saved as workspace files (after approval) instead of inline. */
    val saveFiles: Boolean = false,
) {
    fun problem(): String? = problem(false)

    internal fun problem(strictSchema: Boolean): String? = when {
        handler !in CUSTOM_TOOL_HANDLERS -> "Choose a tool handler: template, ask, or webhook."
        !Regex("[a-z][a-z0-9_]{0,62}").matches(name) || name.startsWith("remote_") ||
            name in setOf("Skill", "load_skills", "configure_skill", "list_skills", "device_time_zone", DECISION_TOOL_NAME) || name.startsWith("mini_app_") || name in githubActions || name in builtinToolNames ->
            "Use a unique name with lowercase letters, digits, and underscores."
        description.isBlank() || description.length > 1024 -> "Enter a purpose of 1–1,024 characters."
        schema.length > 8192 || !validInputSchema(schema, strictSchema) -> "Enter a JSON object schema with supported properties."
        handler == "webhook" && webhookProblem(value) != null -> webhookProblem(value)
        handler == "webhook" && (method !in setOf("GET", "POST") || timeoutSeconds !in 1..60 || budget !in 1_000..100_000) ->
            "Use GET or POST, a timeout of 1–60 seconds, and a response budget of 1,000–100,000 characters."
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
        if (handler == "webhook") {
            val properties = runCatching { JSONObject(schema).optJSONObject("properties")?.keys()?.asSequence()?.toSet() }
                .getOrNull().orEmpty()
            val unknown = webhookParams(value).filter { it !in properties }
            return unknown.takeIf { it.isNotEmpty() }?.let {
                "The URL uses ${it.joinToString { name -> "{$name}" }}, which the input schema does not define."
            }
        }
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
            method = method.trim().uppercase().takeIf { it in setOf("GET", "POST") } ?: "POST",
            version = CUSTOM_TOOL_VERSION)
    }
}

/** The current custom tool record format. Raise it, and extend [CustomAgentTool.migrated], when the record changes. */
internal const val CUSTOM_TOOL_VERSION = 2

/** The only handlers the runtime can run. Anything else is rejected when saving and skipped when running. */
internal val CUSTOM_TOOL_HANDLERS = setOf("template", "ask", "webhook")

/**
 * Matches the runtime's template placeholders, such as {{title}} or {{ title }}. Both braces are escaped: Android's
 * regex engine (ICU) rejects a bare "}", unlike the desktop JVM, and the error would close the app.
 */
internal val templatePlaceholder = Regex("""\{\{\s*([A-Za-z][A-Za-z0-9_]*)\s*\}\}""")

/** Both braces escaped for Android's regex engine, as with [templatePlaceholder]. */
private val urlPlaceholder = Regex("""\{([A-Za-z][A-Za-z0-9_]*)\+?\}""")

/** The {param} names a webhook URL template uses, in order. */
internal fun webhookParams(url: String): List<String> = urlPlaceholder.findAll(url).map { it.groupValues[1] }.distinct().toList()

/**
 * Checks a webhook URL template when the tool is saved: HTTPS, a literal public host, no credentials or fragment, and
 * placeholders only in the path and query values. The runtime checks again on every call.
 */
internal fun webhookProblem(template: String): String? {
    val text = template.trim()
    val authority = Regex("^https://([^/?#]*)", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)
        ?: return "Enter an HTTPS URL."
    if (authority.contains('{') || authority.contains('}')) return "Write the host out; placeholders belong in the path or query."
    val probe = text.replace(urlPlaceholder, "x")
    if (probe.contains('{') || probe.contains('}')) return "Write placeholders as {name} using letters, digits and underscores."
    val url = probe.toHttpUrlOrNull()
    if (url == null || !url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null ||
        text.contains('#') || text.endsWith("?")) {
        return "Enter an HTTPS URL without credentials or a fragment."
    }
    if (url.port != 443) return "Only the standard HTTPS port (443) is allowed."
    if (text.contains('\\') || text.startsWith("https:///", ignoreCase = true)) return "Remove backslashes and extra slashes from the URL."
    if (privateWebhookHost(url.host)) return "Use a public host, not a private, loopback or link-local address."
    if (Regex("""[?&](api[-_]?key|key|token|access[-_]?token|secret|password|auth|authorization|sig|signature)=""",
            RegexOption.IGNORE_CASE).containsMatchIn(text)) return "Keep credentials out of the URL; use an MCP server for keyed APIs."
    return null
}

private fun privateWebhookHost(raw: String): Boolean {
    val host = raw.lowercase().trim('[', ']').trimEnd('.')
    if (host.isEmpty() || host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") ||
        host.endsWith(".internal") || host.endsWith(".lan") || host.endsWith(".home.arpa")) return true
    val v4 = Regex("""(\d+)\.(\d+)\.(\d+)\.(\d+)""").matchEntire(host)
    if (v4 != null) {
        val (a, b) = v4.groupValues.drop(1).take(2).map(String::toInt)
        return a == 0 || a == 10 || a == 127 || a >= 224 || (a == 100 && b in 64..127) || (a == 169 && b == 254) ||
            (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 192 && b == 0) || (a == 198 && b in 18..19) ||
            (a == 192 && b == 88)
    }
    if (host.contains(':')) return host == "::" || host == "::1" || host.startsWith("fc") || host.startsWith("fd") ||
        host.startsWith("fe8") || host.startsWith("fe9") || host.startsWith("fea") || host.startsWith("feb") ||
        host.startsWith("fec") || host.startsWith("fed") || host.startsWith("fee") || host.startsWith("fef") ||
        host.startsWith("ff") || host.startsWith("::ffff:") || host.startsWith("100::") || host.startsWith("64:ff9b:") ||
        host.startsWith("2002:") || host.startsWith("2001:0:") || host.startsWith("2001::") ||
        Regex("::[0-9a-f]{1,4}(:[0-9a-f]{1,4})?").matches(host)
    return !host.contains('.')
}

/**
 * Adds a schema property for every {param} in a webhook URL that the schema lacks, so a pasted URL becomes a live tool.
 * Path parameters become required. Known kinds get a pattern: DOIs, and plain accessions or identifiers.
 * Returns the schema unchanged when it can't be read or nothing is missing.
 */
internal fun withWebhookParams(schema: String, url: String): String {
    val root = runCatching { JSONObject(schema) }.getOrNull() ?: return schema
    val properties = root.optJSONObject("properties") ?: return schema
    val missing = webhookParams(url).filter { !properties.has(it) }
    if (missing.isEmpty()) return schema
    val inPath = webhookParams(url.substringBefore('?')).toSet()
    val required = root.optJSONArray("required") ?: org.json.JSONArray().also { root.put("required", it) }
    for (name in missing) {
        val field = JSONObject().put("type", "string").put("maxLength", 512)
        when {
            name.contains("doi", ignoreCase = true) -> field.put("pattern", """^10\.\d{4,9}/\S+$""")
                .put("description", "A DOI such as 10.1000/xyz123.")
            Regex("(acc|accession|id|symbol|species|name)$", RegexOption.IGNORE_CASE).containsMatchIn(name) ->
                field.put("pattern", "^[A-Za-z0-9_.-]+$").put("description", "The $name value.")
            else -> field.put("description", "The $name value.")
        }
        properties.put(name, field)
        if (name in inPath) required.put(name)
    }
    return root.toString()
}

/** A one-line description of what a webhook tool will call, with each placeholder shown by name. */
internal fun webhookPreview(tool: CustomAgentTool): String {
    val shown = tool.value.trim().replace(urlPlaceholder) { "<${it.groupValues[1]}>" }
    return "${tool.method} $shown"
}

/**
 * What was checked when a tool or skill was saved, one line each, for the reply to the model. Warnings start with
 * "Warning:". These describe the saved record only; it takes effect on the next message.
 */
internal fun CustomAgentTool.savedChecks(): List<String> {
    val checks = mutableListOf<String>()
    val root = runCatching { JSONObject(schema) }.getOrNull()
    val properties = root?.optJSONObject("properties")
    val required = root?.optJSONArray("required")
    val requiredNames = (0 until (required?.length() ?: 0)).map { required!!.getString(it) }
    checks += "schema parses: ${properties?.length() ?: 0} field(s)" +
        if (requiredNames.isEmpty()) "" else ", required: ${requiredNames.joinToString()}"
    when (handler) {
        "webhook" -> {
            val params = webhookParams(value)
            checks += "host allowed: ${value.substringAfter("://").substringBefore('/').substringBefore('?')}"
            checks += "$method, ${params.size} URL parameter(s)${if (params.isEmpty()) "" else ": " + params.joinToString()}"
            for (name in params) {
                val pattern = properties?.optJSONObject(name)?.optString("pattern").orEmpty()
                if (pattern.isEmpty()) continue
                checks += if (runCatching { Regex(pattern) }.isSuccess) "pattern valid: $name" else
                    "Warning: the pattern for $name is not a valid regular expression, so every call would be rejected."
            }
            if (method == "POST" && properties != null && params.size >= properties.length()) {
                checks += "Warning: every field is in the URL, so the POST body will be empty. Consider GET."
            }
            if (method == "GET" && properties != null && properties.keys().asSequence().any { it !in params }) {
                checks += "Warning: GET sends no body, so fields that are not in the URL are ignored."
            }
        }
        "template" -> checks += "template uses ${templatePlaceholder.findAll(value).map { it.groupValues[1] }.distinct().count()} field(s)"
        "ask" -> checks += "ask: the run will pause and show the arguments"
    }
    return checks
}

internal fun SavedAgentSkill.savedChecks(): List<String> = listOf(
    "frontmatter valid: $name",
    "${body.length} characters of instructions" + if (body.length > 12_000) " (long; consider splitting)" else "",
    if (enabled) "enabled" + if (pinned) " and pinned to every run" else "; the model loads it on demand"
    else "Warning: saved but not enabled, so it will not be used until turned on",
)

/**
 * The exact request a webhook tool will make, as plain lines, so it can be read before the first live call. Values the
 * model supplies are shown as <name>. The agent still asks before every call.
 */
internal fun webhookDryRun(tool: CustomAgentTool): String {
    val params = webhookParams(tool.value).toSet()
    val properties = runCatching { JSONObject(tool.schema).optJSONObject("properties")?.keys()?.asSequence()?.toList() }
        .getOrNull().orEmpty()
    val bodyFields = properties.filter { it !in params }
    return listOf(
        webhookPreview(tool),
        "Headers: Accept" + if (tool.method == "POST") ", Content-Type: application/json" else "",
        "Body: " + when {
            tool.method == "GET" -> "none"
            bodyFields.isEmpty() -> "empty JSON object"
            else -> "JSON with ${bodyFields.joinToString()}"
        },
        "Limits: ${tool.timeoutSeconds} s, reply cut at ${"%,d".format(tool.budget)} characters" +
            if (tool.saveFiles) ", larger or binary replies saved to a file you approve" else ", 2 MB read",
        "Sent: no cookies, no credentials, no redirects. You approve each call.",
    ).joinToString("\n")
}

/**
 * A nudge when a tool is aimed at something a custom tool cannot do well, so the author finds the right layer early.
 * Returns null when nothing looks off. This is a hint, never a block.
 */
internal fun capabilityHint(tool: CustomAgentTool): String? {
    val text = "${tool.name} ${tool.description}".lowercase()
    fun has(vararg words: String) = words.any { Regex("\\b" + Regex.escape(it)).containsMatchIn(text) }
    return when {
        has("api key", "apikey", "token", "oauth", "bearer", "log in", "login", "password", "credential") ->
            "A tool can't hold keys or logins. Use an MCP server for a service that needs them."
        has("calculate", "compute", "convert", "dilution", "average", "sum of", "percent", "unit") && tool.handler != "ask" ->
            "A tool can't do arithmetic. Ask for a mini app that computes it."
        has("remember", "save to", "store ", "database", "history of", "keep track") ->
            "Keeping data between runs needs a mini app, not a tool."
        tool.handler == "template" && has("procedure", "workflow", "step by step", "whenever", "style guide", "checklist") ->
            "A repeatable procedure usually works better as a skill."
        else -> null
    }
}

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
    /** Which facts the summary header above each reply shows, by [ReplyHeaderField] key. */
    val replyHeaderFields: List<String> = DEFAULT_REPLY_HEADER_FIELDS,
    /** Reads a reply aloud when its prompt was dictated with the microphone or the Ask tile. */
    val readVoiceReplies: Boolean = true,
    /** Ends each app tool result with a status line, [step 7/20 · $0.14/$0.50 · 3m12s], so the model can pace itself. */
    val runFooter: Boolean = true,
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
