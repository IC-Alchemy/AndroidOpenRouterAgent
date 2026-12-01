package com.example.openrouteragent

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** One importable GET operation, as a disabled webhook tool plus what could not be carried over. */
internal data class OpenApiCandidate(
    val tool: CustomAgentTool,
    /** For example "GET /works/{doi}". */
    val operation: String,
    /** Optional parameters left out, each as "name (reason)". */
    val skippedParams: List<String>,
)

internal data class OpenApiImportResult(
    /** The one host every candidate calls, taken from servers[0]. */
    val host: String,
    val candidates: List<OpenApiCandidate>,
    /** Human readable, "GET /x: reason". */
    val skipped: List<String>,
)

internal const val OPENAPI_MAX_CHARS = 1_500_000
private const val OPENAPI_MAX_CANDIDATES = 60
private const val OPENAPI_MAX_SKIPPED = 300
private const val OPENAPI_MAX_PROPERTIES = 24

/** Why one operation or parameter is left out. Never escapes this file. */
private class OpenApiSkip(message: String) : Exception(message)

private class PinnedServer(val host: String, val authority: String, val basePath: String) {
    val origin: String get() = "https://" + authority + basePath
}

private class Draft(
    val operationId: String?,
    val description: String,
    val schema: JSONObject,
    val url: String,
    val skippedParams: List<String>,
)

private val propertyNameRegex = Regex("[a-zA-Z][a-zA-Z0-9_]{0,63}")
private val pathPlaceholderRegex = Regex("""\{[A-Za-z][A-Za-z0-9_]{0,63}\}""")
private val pathCharsRegex = Regex("""[A-Za-z0-9._~/\{\}-]*""")
private val openApiMethods = listOf("get", "put", "post", "delete", "patch", "head", "options", "trace")
private val refPrefixes = listOf("#/components/parameters/", "#/components/schemas/", "#/components/responses/")

/**
 * Turns an OpenAPI 3.0/3.1 JSON document into disabled webhook tool candidates (GET operations only). The host is
 * pinned to servers[0]; nothing in the document can change it. Throws [IllegalArgumentException] with a readable
 * message when the document cannot be used at all; operations that cannot be imported are listed in `skipped`.
 */
internal fun parseOpenApi(spec: String, existingNames: Set<String>): OpenApiImportResult {
    require(spec.length <= OPENAPI_MAX_CHARS) { "This OpenAPI document is too large (the limit is 1,500,000 characters)." }
    val text = spec.removePrefix("\uFEFF").trim()
    require(text.isNotEmpty()) { "Paste an OpenAPI 3 document in JSON." }
    if (!text.startsWith("{")) {
        throw IllegalArgumentException("Only OpenAPI 3.0 or 3.1 documents in JSON are supported. Convert YAML to JSON first.")
    }
    val root = try {
        JSONObject(text)
    } catch (e: JSONException) {
        throw IllegalArgumentException("The document is not valid JSON.")
    }
    if (root.has("swagger")) {
        throw IllegalArgumentException("Swagger 2 documents are not supported. Use an OpenAPI 3.0 or 3.1 document.")
    }
    val version = root.opt("openapi") as? String
    if (version == null || !Regex("3\\.[01](\\..*)?").matches(version.trim())) {
        throw IllegalArgumentException("Only OpenAPI 3.0 or 3.1 documents are supported.")
    }
    val server = pinServer(root)
    val paths = root.optJSONObject("paths") ?: throw IllegalArgumentException("The document has no paths.")
    val title = clean(root.optJSONObject("info")?.opt("title") as? String ?: "", 100)

    val candidates = mutableListOf<OpenApiCandidate>()
    val skipped = mutableListOf<String>()
    val used = existingNames.toMutableSet()
    var overflow = 0

    for (path in paths.keys().asSequence().toList().sorted()) {
        val item = paths.optJSONObject(path) ?: continue
        for (method in openApiMethods) {
            val op = item.optJSONObject(method) ?: continue
            val label = method.uppercase() + " " + clean(path, 120)
            if (method != "get") {
                skipped += "$label: only GET operations are imported"
                continue
            }
            try {
                val draft = buildDraft(root, server, path, item, op, title)
                if (candidates.size >= OPENAPI_MAX_CANDIDATES) {
                    overflow++
                    continue
                }
                val name = uniqueName(draft.operationId, path, used)
                val tool = CustomAgentTool(
                    name = name,
                    description = draft.description,
                    schema = draft.schema.toString(),
                    handler = "webhook",
                    value = draft.url,
                    method = "GET",
                    enabled = false,
                    version = CUSTOM_TOOL_VERSION,
                )
                val problem = tool.saveProblem(strictSchema = true)
                if (problem != null) {
                    skipped += "$label: $problem"
                } else {
                    used += name
                    candidates += OpenApiCandidate(tool, "GET " + clean(path, 120), draft.skippedParams)
                }
            } catch (e: OpenApiSkip) {
                skipped += "$label: ${e.message}"
            } catch (e: RuntimeException) {
                skipped += "$label: the operation is malformed"
            }
        }
    }

    val shown = if (skipped.size > OPENAPI_MAX_SKIPPED) {
        skipped.take(OPENAPI_MAX_SKIPPED) + "${skipped.size - OPENAPI_MAX_SKIPPED} more skipped operations not listed"
    } else {
        skipped.toList()
    }
    val all = if (overflow > 0) shown + "$overflow more operations not shown (at most $OPENAPI_MAX_CANDIDATES are offered)" else shown
    return OpenApiImportResult(server.host, candidates.toList(), all)
}

/** The only host the import may ever call: servers[0], absolute https, no userinfo, no variables. */
private fun pinServer(root: JSONObject): PinnedServer {
    val url = ((root.optJSONArray("servers")?.optJSONObject(0))?.opt("url") as? String)?.trim().orEmpty()
    if (url.isEmpty()) {
        throw IllegalArgumentException("The document lists no server, so the host cannot be known. Add a servers entry with an https URL.")
    }
    if (url.contains('{') || url.contains('}')) {
        throw IllegalArgumentException("The server URL uses variables. Write the host out in servers[0].url.")
    }
    if (!url.startsWith("https://", ignoreCase = true)) {
        throw IllegalArgumentException(
            if (url.startsWith("http://", ignoreCase = true)) "The server must use https."
            else "The first server URL is relative or not https. Use an absolute https URL.",
        )
    }
    val match = Regex("^https://([^/?#]*)([^?#]*)$", RegexOption.IGNORE_CASE).matchEntire(url)
        ?: throw IllegalArgumentException("The server URL must not have a query or fragment.")
    val authority = match.groupValues[1].lowercase()
    if (authority.contains('@')) throw IllegalArgumentException("The server URL must not contain credentials.")
    val hostMatch = Regex("([a-z0-9.-]+)(:[0-9]{1,5})?").matchEntire(authority)
        ?: throw IllegalArgumentException("The server host must be a plain host name.")
    val basePath = match.groupValues[2].trimEnd('/')
    if (!Regex("(/[A-Za-z0-9._~-]+)*").matches(basePath) || basePath.split('/').any { it == "." || it == ".." }) {
        throw IllegalArgumentException("The server path has unsupported characters.")
    }
    webhookProblem("https://" + authority + basePath)?.let {
        throw IllegalArgumentException("The server URL is not allowed: $it")
    }
    return PinnedServer(hostMatch.groupValues[1], authority, basePath)
}

private fun buildDraft(root: JSONObject, server: PinnedServer, path: String, item: JSONObject, op: JSONObject, title: String): Draft {
    if (item.has("servers") || op.has("servers")) {
        throw OpenApiSkip("overrides the server; the host stays pinned to the first servers entry")
    }
    pathProblem(path)?.let { throw OpenApiSkip(it) }
    if (op.has("requestBody")) throw OpenApiSkip("has a request body")
    if (needsCredentials(root, op)) throw OpenApiSkip("needs credentials")
    requireJsonResponse(root, op)

    // Path-level parameters first, then the operation's own, which win on the same in+name.
    val merged = LinkedHashMap<String, JSONObject>()
    for (list in listOf(item.optJSONArray("parameters"), op.optJSONArray("parameters"))) {
        if (list == null) continue
        for (i in 0 until list.length()) {
            val raw = list.optJSONObject(i) ?: continue
            val resolved = try {
                resolveRef(root, raw)
            } catch (e: OpenApiSkip) {
                throw OpenApiSkip("parameter: ${e.message}")
            }
            val name = resolved.opt("name") as? String ?: continue
            val where = resolved.opt("in") as? String ?: continue
            merged["$where:$name"] = resolved
        }
    }
    for (p in merged.values) {
        val where = p.optString("in")
        if ((where == "header" || where == "cookie") && p.optBoolean("required", false)) {
            throw OpenApiSkip("needs credentials (required $where parameter '${clean(p.optString("name"), 40)}')")
        }
    }

    val properties = JSONObject()
    val required = JSONArray()
    val skippedParams = mutableListOf<String>()

    val pathNames = pathPlaceholderRegex.findAll(path).map { it.value.trim('{', '}') }.distinct().toList()
    for (name in pathNames) {
        val p = merged["path:$name"] ?: throw OpenApiSkip("path parameter {$name} is not declared")
        try {
            properties.put(name, fieldFor(root, p, true))
        } catch (e: OpenApiSkip) {
            throw OpenApiSkip("path parameter '$name': ${e.message}")
        }
        required.put(name)
    }
    if (pathNames.size > OPENAPI_MAX_PROPERTIES) throw OpenApiSkip("has more than $OPENAPI_MAX_PROPERTIES parameters")

    val queryNames = mutableListOf<String>()
    val queryParams = merged.values.filter { it.optString("in") == "query" }
        .sortedBy { if (it.optBoolean("required", false)) 0 else 1 }
    for (p in queryParams) {
        val name = p.optString("name")
        val isRequired = p.optBoolean("required", false)
        var reason: String? = when {
            !propertyNameRegex.matches(name) -> "unsupported parameter name"
            properties.has(name) -> "name already used"
            properties.length() >= OPENAPI_MAX_PROPERTIES -> "too many parameters (limit $OPENAPI_MAX_PROPERTIES)"
            webhookProblem("https://example.com/?" + name + "={" + name + "}") != null -> "name looks like a credential"
            else -> null
        }
        if (reason == null) {
            try {
                properties.put(name, fieldFor(root, p, false))
                queryNames += name
                if (isRequired) required.put(name)
            } catch (e: OpenApiSkip) {
                reason = e.message ?: "unsupported"
            }
        }
        if (reason != null) {
            val shownName = clean(name, 64)
            if (isRequired) throw OpenApiSkip("required parameter '$shownName': $reason")
            skippedParams += "$shownName ($reason)"
        }
    }

    val schema = JSONObject().put("type", "object").put("properties", properties)
    if (required.length() > 0) schema.put("required", required)

    val query = if (queryNames.isEmpty()) "" else "?" + queryNames.joinToString("&") { it + "={" + it + "}" }
    val url = server.origin + path + query
    webhookProblem(url)?.let { throw OpenApiSkip("the URL is not allowed: $it") }
    val authority = Regex("^https://([^/?#]*)", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)
    if (authority != server.authority || !url.startsWith("https://" + server.authority + "/")) {
        throw OpenApiSkip("the URL would not stay on the pinned host")
    }
    return Draft(op.opt("operationId") as? String, describe(op, path, title), schema, url, skippedParams)
}

/** Paths that could alter the host or climb out of the server path are never imported. */
private fun pathProblem(path: String): String? {
    if (!path.startsWith("/")) return "the path must start with /"
    if (path.contains("//") || path.contains("..") || path.split('/').any { it == "." }) {
        return "the path contains // or dot segments"
    }
    if (!pathCharsRegex.matches(path)) return "the path has unsupported characters"
    val stripped = path.replace(pathPlaceholderRegex, "")
    if (stripped.contains('{') || stripped.contains('}')) return "the path has an unsupported placeholder"
    return null
}

private fun needsCredentials(root: JSONObject, op: JSONObject): Boolean {
    val effective = if (op.has("security")) op.optJSONArray("security") else root.optJSONArray("security")
    if (effective == null || effective.length() == 0) return false
    for (i in 0 until effective.length()) {
        val requirement = effective.optJSONObject(i)
        if (requirement != null && requirement.length() == 0) return false // an empty entry makes auth optional
    }
    return true
}

private fun requireJsonResponse(root: JSONObject, op: JSONObject) {
    val responses = op.optJSONObject("responses") ?: throw OpenApiSkip("has no responses")
    val keys = responses.keys().asSequence().toList()
    val success = if ("200" in keys) "200"
    else keys.filter { Regex("2[0-9][0-9]|2[xX][xX]").matches(it) }.sorted().firstOrNull()
        ?: throw OpenApiSkip("has no success response")
    val response = resolveRef(root, responses.optJSONObject(success) ?: throw OpenApiSkip("has no success response"))
    val content = response.optJSONObject("content") ?: throw OpenApiSkip("the success response is not JSON")
    val json = content.keys().asSequence().any {
        val type = it.substringBefore(';').trim().lowercase()
        type == "application/json" || type.endsWith("+json")
    }
    if (!json) throw OpenApiSkip("the success response is not JSON")
}

/** Follows local $ref chains (at most 5 deep) into components parameters, schemas or responses. */
private fun resolveRef(root: JSONObject, node: JSONObject): JSONObject {
    var current = node
    var depth = 0
    while (current.has("\$ref")) {
        depth++
        if (depth > 5) throw OpenApiSkip("\$ref nesting is too deep")
        val ref = current.opt("\$ref") as? String ?: throw OpenApiSkip("\$ref is not a string")
        val prefix = refPrefixes.firstOrNull { ref.startsWith(it) }
            ?: throw OpenApiSkip("\$ref is not a local components reference (${clean(ref, 60)})")
        val name = ref.removePrefix(prefix)
        if (name.isEmpty() || name.contains('/') || name.contains('~')) throw OpenApiSkip("\$ref is not supported (${clean(ref, 60)})")
        val section = prefix.removePrefix("#/components/").removeSuffix("/")
        current = root.optJSONObject("components")?.optJSONObject(section)?.optJSONObject(name)
            ?: throw OpenApiSkip("\$ref target not found (${clean(ref, 60)})")
    }
    return current
}

private fun fieldFor(root: JSONObject, param: JSONObject, isPath: Boolean): JSONObject {
    val schemaNode = param.optJSONObject("schema")
    if (schemaNode == null && param.has("content")) throw OpenApiSkip("uses content instead of a schema")
    val schema = if (schemaNode == null) JSONObject() else resolveRef(root, schemaNode)

    val typeName = when (val t = schema.opt("type")) {
        is String -> t
        is JSONArray -> {
            val names = (0 until t.length()).mapNotNull { t.opt(it) as? String }.filter { it != "null" }.distinct()
            if (names.size == 1) names[0] else ""
        }
        null -> if (listOf("allOf", "oneOf", "anyOf", "not", "properties", "items").any { schema.has(it) }) "" else "string"
        else -> ""
    }
    when (typeName) {
        "string", "integer", "number" -> Unit
        "boolean" -> if (isPath) throw OpenApiSkip("a boolean is not supported in the path")
        "array", "object" -> throw OpenApiSkip("type $typeName is not supported")
        else -> throw OpenApiSkip("the type is not supported")
    }

    val out = JSONObject().put("type", typeName)
    var description = clean(param.opt("description") as? String ?: "", 300)
    if (description.isEmpty()) description = clean(schema.opt("description") as? String ?: "", 300)
    val enumValues = schema.optJSONArray("enum")
    if (typeName == "string" && enumValues != null && enumValues.length() in 1..20) {
        val values = (0 until enumValues.length()).map { enumValues.opt(it) as? String }
        if (values.all { it != null && Regex("[A-Za-z0-9_.:-]{1,40}").matches(it) }) {
            description = (description + " One of: " + values.joinToString(", ") + ".").trim()
        }
    }
    if (description.isNotEmpty()) out.put("description", description)

    fun number(key: String): Number? = (schema.opt(key) as? Number)?.takeIf { it.toDouble().isFinite() }
    fun count(key: String): Number? = number(key)?.takeIf { it.toDouble() >= 0.0 && it.toDouble() <= 1_000_000.0 && it.toDouble() % 1 == 0.0 }
    when (typeName) {
        "string" -> {
            (schema.opt("pattern") as? String)?.takeIf { it.length <= 256 && runCatching { Regex(it) }.isSuccess }
                ?.let { out.put("pattern", it) }
            count("minLength")?.let { out.put("minLength", it) }
            count("maxLength")?.let { out.put("maxLength", it) }
        }
        "integer", "number" -> {
            var min = number("minimum")
            var max = number("maximum")
            var exMin = number("exclusiveMinimum")
            var exMax = number("exclusiveMaximum")
            // OpenAPI 3.0 writes exclusiveMinimum/Maximum as a boolean flag on minimum/maximum.
            if (schema.opt("exclusiveMinimum") == true && min != null) { exMin = min; min = null }
            if (schema.opt("exclusiveMaximum") == true && max != null) { exMax = max; max = null }
            min?.let { out.put("minimum", it) }
            max?.let { out.put("maximum", it) }
            exMin?.let { out.put("exclusiveMinimum", it) }
            exMax?.let { out.put("exclusiveMaximum", it) }
            number("multipleOf")?.takeIf { it.toDouble() > 0.0 }?.let { out.put("multipleOf", it) }
        }
    }
    return out
}

private fun describe(op: JSONObject, path: String, title: String): String {
    val summary = clean(op.opt("summary") as? String ?: "", 1024)
    val long = clean(op.opt("description") as? String ?: "", 1024)
    var text = when {
        summary.isNotEmpty() -> summary
        long.isNotEmpty() -> long.indexOf(". ").let { if (it > 0) long.substring(0, it + 1) else long }
        else -> "GET " + clean(path, 200)
    }
    text = text.take(1024)
    val suffix = " (Imported from $title.)"
    return if (title.isNotEmpty() && text.length + suffix.length <= 1024) text + suffix else text
}

private fun snake(raw: String): String {
    var s = raw.replace(Regex("([a-z0-9])([A-Z])"), "\$1_\$2").lowercase()
    s = s.replace(Regex("[^a-z0-9]+"), "_").trim('_')
    if (s.isEmpty()) return ""
    if (!s[0].isLetter()) s = "api_$s"
    return s.take(55).trimEnd('_')
}

private fun nameRejected(name: String): Boolean =
    name in RESERVED_CUSTOM_TOOL_NAMES || name.startsWith("remote_") || name.startsWith("mini_app_") ||
        CustomAgentTool(name = name, description = "x", handler = "ask").problem() != null

private fun uniqueName(operationId: String?, path: String, used: Set<String>): String {
    var base = snake(operationId.orEmpty())
    if (base.isEmpty()) base = snake("get_" + path.replace(Regex("[^A-Za-z0-9]+"), "_"))
    if (base.isEmpty()) base = "api_get"
    if (nameRejected(base)) base = ("api_$base").take(55).trimEnd('_')
    var name = base
    var n = 2
    while (name in used || nameRejected(name)) {
        if (n > 10_000) throw OpenApiSkip("no free tool name")
        name = base + "_" + n
        n++
    }
    return name
}

/** Collapses whitespace, drops control characters and caps the length, since spec text goes into prompts and lists. */
private fun clean(text: String, max: Int): String =
    text.replace(Regex("\\s+"), " ").filter { !it.isISOControl() }.trim().take(max)
