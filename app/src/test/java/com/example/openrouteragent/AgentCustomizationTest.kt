package com.example.openrouteragent

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class AgentCustomizationTest {
    @Test
    fun skillMarkdownRoundTripsAndImportsForReview() {
        val markdown = """
            ---
            name: writing-notes
            description: >-
              Use when the user needs
              a short notes summary.
            metadata:
              owner: "Example"
            ---
            # Instructions
            Write three bullets.
        """.trimIndent()
        val skill = parseSkill(markdown)
        assertEquals("writing-notes", skill.name)
        assertEquals("Use when the user needs a short notes summary.", skill.description)
        assertTrue(skill.body.startsWith("# Instructions"))
        assertFalse(skill.enabled)
        assertFalse(skill.pinned)
        assertEquals(skill, parseSkill(skill.markdown()))
        assertEquals("123", parseSkill(skill.copy(name = "123").markdown()).name)
    }

    @Test
    fun rejectsUnsafeOrMalformedSkillMetadataAndToolSchemas() {
        val invalid = listOf("---\nname: ../../foo\ndescription: test\n---\nbody",
            "---\nname: one\nname: two\ndescription: test\n---\nbody",
            "---\nname: !!java.net.URL 'https://example.com/'\ndescription: test\n---\nbody")
        invalid.forEach { assertTrue(runCatching { parseSkill(it) }.isFailure) }
        val tool = CustomAgentTool(name = "safe_tool", description = "Format a response", value = "{{title}}")
        assertNull(tool.problem())
        assertNotNull(tool.copy(name = "list_skills").problem())
        assertNotNull(tool.copy(handler = "webhook", value = "http://example.com").problem())
        assertNotNull(tool.copy(schema = """{"type":"object","properties":{},"required":["missing"]}""").problem())
    }

    @Test
    fun toolsThatAreOffOrBrokenNeverBlockARun() {
        val good = CustomAgentTool(name = "safe_tool", description = "Format a response", value = "{{title}}",
            schema = """{"type":"object","properties":{"title":{"type":"string"}}}""")
        val broken = CustomAgentTool(name = "half_done", description = "Half done", value = "x", handler = "http_post")
        val duplicate = good.copy(id = "other")
        val config = AgentConfig(customTools = listOf(good, broken, duplicate, good.copy(id = "off", name = "off_tool", enabled = false)))
        assertNull(config.settingsError())
        assertEquals(listOf(good), config.usableCustomTools())
        assertEquals(listOf("half_done", "safe_tool"), config.skippedCustomTools().map { it.name })
        assertTrue(skippedToolsNotice(config.skippedCustomTools())!!.contains("half_done"))
        assertNull(skippedToolsNotice(emptyList()))
        val off = AgentConfig(enableShellSandbox = false, enableWebSearch = false, enableDateTime = false,
            webFetch = false, deviceTools = false, imageGeneration = false, advisorTool = false, fusionTool = false,
            modelSearchTool = false, decisionsTool = false, enableWorkspaceFiles = false, extraToolsJson = "",
            customTools = listOf(good.copy(enabled = false), broken))
        assertFalse(off.agentToolsEnabled())
        assertTrue(off.copy(customTools = listOf(good)).agentToolsEnabled())
    }

    @Test
    fun templatePlaceholdersMustBeSchemaProperties() {
        val tool = CustomAgentTool(name = "note", description = "Note", value = "Note {{ id }} by {{author}}",
            schema = """{"type":"object","properties":{"id":{"type":"number"}}}""")
        assertNull(tool.problem())
        assertEquals(listOf("author"), tool.unknownPlaceholders())
        assertTrue(tool.saveProblem()!!.contains("{{author}}"))
        assertNull(tool.copy(value = "Note {{id}}").saveProblem())
        assertNotNull(tool.copy(handler = "unknown").problem())
    }

    @Test
    fun placeholderPatternEscapesBothBracesForAndroid() {
        // Android's ICU regex engine rejects a bare "}" (the desktop JVM accepts it), which closed the app on launch.
        assertTrue(templatePlaceholder.pattern.endsWith("\\}\\}"))
        assertEquals(listOf("a", "b"), templatePlaceholder.findAll("{{a}} and {{ b }}").map { it.groupValues[1] }.toList())
    }

    @Test
    fun webhookUrlTemplatesAreCheckedWhenSaved() {
        val schema = """{"type":"object","properties":{"doi":{"type":"string"}},"required":["doi"]}"""
        val hook = CustomAgentTool(name = "by_doi", description = "Look up a DOI", handler = "webhook", method = "GET",
            schema = schema, value = "https://api.crossref.org/works/{doi+}")
        assertNull(hook.saveProblem(strictSchema = true))
        assertEquals(listOf("doi"), webhookParams(hook.value))
        listOf("http://example.com/{doi}", "https://{doi}.example.com/", "https://localhost/{doi}", "https://127.0.0.1/{doi}",
            "https://10.0.0.1/{doi}", "https://169.254.169.254/{doi}", "https://u:p@example.com/{doi}",
            "https://example.com/{doi}#x", "https://example.com/?api_key=abc&d={doi}", "https://example.com/{bad name}",
            "https://example.com/?").forEach { assertNotNull(it, hook.copy(value = it).problem()) }
        assertNotNull(hook.copy(value = "https://example.com/{missing}").saveProblem())
        assertNotNull(hook.copy(method = "DELETE").problem())
        assertNotNull(hook.copy(timeoutSeconds = 61).problem())
    }

    @Test
    fun version1WebhookRecordsMigrateToTheCurrentFormatAndRoundTrip() {
        val v1 = CustomAgentTool(name = "hook", description = "Hook", handler = "webhook", value = "https://example.com/hook",
            version = 1)
        val migrated = v1.migrated()
        assertEquals(CUSTOM_TOOL_VERSION, migrated.version)
        assertEquals("POST", migrated.method)
        assertEquals("https://example.com/hook", migrated.value)
        assertNull(migrated.problem())
        val json = kotlinx.serialization.json.Json.encodeToString(CustomAgentTool.serializer(), migrated)
        assertEquals(migrated, kotlinx.serialization.json.Json.decodeFromString(CustomAgentTool.serializer(), json))
        // A record saved before method existed decodes with the defaults.
        val old = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.decodeFromString(CustomAgentTool.serializer(),
            """{"name":"hook","description":"Hook","handler":"webhook","value":"https://example.com/hook","version":1}""")
        assertEquals("POST", old.method)
    }

    @Test
    fun outputFilesRefuseExecutablesAndStayUnderOutputs() {
        assertNotNull(outputRefusal("exe", byteArrayOf(1)))
        assertNotNull(outputRefusal("pdf", byteArrayOf(0x4d, 0x5a, 0)))
        assertNotNull(outputRefusal("txt", "#!/bin/sh".toByteArray()))
        assertNull(outputRefusal("pdf", "%PDF-1.7".toByteArray()))
        val root = java.nio.file.Files.createTempDirectory("outputs").toFile()
        val store = ProjectFileStore(root)
        val area = ProjectFileArea(null, "chat1")
        val first = store.writeOutputBytes(area, "outputs/tool/r-abcd1234.pdf", "%PDF".toByteArray())
        val second = store.writeOutputBytes(area, "outputs/tool/r-abcd1234.pdf", "%PDF2".toByteArray())
        assertEquals("outputs/tool/r-abcd1234.pdf", first)
        assertEquals("outputs/tool/r-abcd1234 (2).pdf", second)
        listOf("../x.pdf", "notes/x.pdf", "outputs/x.pdf", "outputs/a/b/x.pdf").forEach {
            assertTrue(it, runCatching { store.writeOutputBytes(area, it, byteArrayOf(1)) }.isFailure)
        }
        assertTrue(runCatching { store.writeOutputBytes(area, "outputs/t/big.bin2", ByteArray(OUTPUT_FILE_MAX_BYTES + 1)) }.isFailure)
        root.deleteRecursively()
    }

    @Test
    fun pastedUrlPlaceholdersBecomeSchemaFields() {
        val empty = """{"type":"object","properties":{}}"""
        val schema = withWebhookParams(empty, "https://api.crossref.org/works/{doi+}?mailto={contact}")
        val root = org.json.JSONObject(schema)
        val doi = root.getJSONObject("properties").getJSONObject("doi")
        assertEquals("string", doi.getString("type"))
        assertTrue(doi.getString("pattern").startsWith("^10"))
        assertEquals(listOf("doi"), (0 until root.getJSONArray("required").length()).map { root.getJSONArray("required").getString(it) })
        assertTrue(root.getJSONObject("properties").has("contact"))
        val tool = CustomAgentTool(name = "by_doi", description = "Look up a DOI", handler = "webhook", method = "GET",
            schema = schema, value = "https://api.crossref.org/works/{doi+}?mailto={contact}")
        assertNull(tool.saveProblem(strictSchema = true))
        assertEquals(schema, withWebhookParams(schema, tool.value))
        assertEquals("GET https://api.crossref.org/works/<doi>?mailto=<contact>", webhookPreview(tool))
    }

    @Test
    fun projectBriefJoinsTheInstructionsAndIsShortened() {
        assertEquals("Be brief.", withProjectBrief("Be brief.", null))
        assertEquals("Be brief.", withProjectBrief("Be brief.", "  \n "))
        val joined = withProjectBrief("Be brief.", "Done means tests pass.")
        assertTrue(joined.startsWith("Be brief.\n\nProject brief"))
        assertTrue(joined.endsWith("Done means tests pass."))
        val long = withProjectBrief("", "x".repeat(PROJECT_BRIEF_MAX_CHARS + 500))
        assertTrue(long.contains("[Brief shortened."))
        assertTrue(long.length < PROJECT_BRIEF_MAX_CHARS + 300)
    }

    @Test
    fun savedChecksDescribeTheRecordAndWarnAboutTraps() {
        val schema = """{"type":"object","properties":{"doi":{"type":"string","pattern":"^10\\.\\d+/\\S+$"}},"required":["doi"]}"""
        val hook = CustomAgentTool(name = "by_doi", description = "d", handler = "webhook", method = "GET", schema = schema,
            value = "https://api.crossref.org/works/{doi+}")
        val checks = hook.savedChecks()
        assertTrue(checks.toString(), checks.any { it.startsWith("schema parses: 1 field(s), required: doi") })
        assertTrue(checks.any { it == "host allowed: api.crossref.org" })
        assertTrue(checks.any { it == "pattern valid: doi" })
        assertTrue(hook.copy(method = "POST").savedChecks().any { it.startsWith("Warning: every field is in the URL") })
        val broken = hook.copy(schema = schema.replace("^10", "(").replace("""\\d+""", """\\d+"""))
        assertTrue(broken.savedChecks().any { it.startsWith("Warning: the pattern for doi") })
        assertTrue(SavedAgentSkill("notes", "d", "body", enabled = false).savedChecks().any { it.startsWith("Warning: saved but not enabled") })
    }

    @Test
    fun dryRunSpellsOutTheRequestAndHintsPointToTheRightLayer() {
        val get = CustomAgentTool(name = "by_doi", description = "Look up a DOI", handler = "webhook", method = "GET",
            schema = """{"type":"object","properties":{"doi":{"type":"string"}}}""", value = "https://api.crossref.org/works/{doi+}")
        val lines = webhookDryRun(get).lines()
        assertEquals("GET https://api.crossref.org/works/<doi>", lines[0])
        assertEquals("Body: none", lines[2])
        assertTrue(lines[3].startsWith("Limits: 15 s, reply cut at 20,000"))
        val post = get.copy(method = "POST", schema = """{"type":"object","properties":{"doi":{"type":"string"},"note":{"type":"string"}}}""")
        assertEquals("Body: JSON with note", webhookDryRun(post).lines()[2])
        assertNull(capabilityHint(get))
        assertTrue(capabilityHint(get.copy(description = "Needs my API key"))!!.contains("MCP"))
        assertTrue(capabilityHint(get.copy(description = "Convert units for a dilution"))!!.contains("mini app"))
        assertTrue(capabilityHint(get.copy(description = "Remember the history of lookups"))!!.contains("mini app"))
        assertTrue(capabilityHint(get.copy(handler = "template", description = "Follow this procedure"))!!.contains("skill"))
    }

    @Test
    fun reviewedEdgeCasesAreRejectedWhenSaved() {
        listOf("https://example.com:8443/x", "https://example.com/a\\b", "https://[fec0::1]/a", "https://198.18.0.1/a",
            "https://192.88.99.1/a", "https://host.home.arpa/a", "https://[100::1]/a").forEach {
            assertNotNull(it, webhookProblem(it))
        }
        assertNull(webhookProblem("https://example.com:443/x"))
        assertNotNull(outputRefusal("wasm", byteArrayOf(1)))
        assertNotNull(outputRefusal("php", byteArrayOf(1)))
        assertNotNull(outputRefusal("dat", byteArrayOf(0, 0x61, 0x73, 0x6d)))
        val store = ProjectFileStore(java.nio.file.Files.createTempDirectory("o").toFile())
        val area = ProjectFileArea(null, "chat1")
        assertTrue(runCatching { store.writeOutputBytes(area, "outputs/t/x.pdf.", byteArrayOf(1)) }.isFailure)
        assertTrue(runCatching { store.writeOutputBytes(area, "outputs/t/x.pdf ", byteArrayOf(1)) }.isFailure)
    }

    @Test
    fun olderToolRecordsAreMigratedOnLoad() {
        val legacy = CustomAgentTool(name = "hook", description = "Hook", handler = " HTTP ", value = " https://example.com/hook ")
        val migrated = legacy.migrated()
        assertEquals("webhook", migrated.handler)
        assertEquals("https://example.com/hook", migrated.value)
        assertEquals(CUSTOM_TOOL_VERSION, migrated.version)
        assertEquals(migrated, migrated.migrated())
        assertEquals("ask", legacy.copy(handler = "", value = "").migrated().handler)
        assertEquals("template", legacy.copy(handler = "Template", value = "Hi").migrated().handler)
        assertEquals("mystery", legacy.copy(handler = "mystery").migrated().handler)
    }

    @Test
    fun apiSettingsAndCustomizationSerializeWithoutLosingDefaults() {
        val original = AgentConfig(sdk = SdkSettings(followUpTurn = 3, followUpModel = "example/fast",
            maxRunTokens = 12000, topP = 0.8, advancedJson = """{"metadata":{"task":"draft"}}"""))
        val saved = Json.encodeToString(AgentConfig.serializer(), original)
        assertEquals(original, Json.decodeFromString(AgentConfig.serializer(), saved))
        assertEquals("oled", Json.decodeFromString(AgentConfig.serializer(), "{}").sdk.theme)
        assertNull(original.settingsError())
        assertNotNull(original.copy(sdk = original.sdk.copy(advancedJson = """{"apiKey":"no"}""")).settingsError())
    }

    @Test
    fun theChosenReplyHeaderFieldsSurviveSavingAndAnOldChatStillDecodes() {
        val chosen = listOf(ReplyHeaderField.Speed.key, ReplyHeaderField.Context.key)
        val saved = Json.encodeToString(AgentConfig.serializer(), AgentConfig(sdk = SdkSettings(replyHeaderFields = chosen)))
        assertEquals(chosen, Json.decodeFromString(AgentConfig.serializer(), saved).sdk.replyHeaderFields)
        assertEquals(DEFAULT_REPLY_HEADER_FIELDS, Json.decodeFromString(AgentConfig.serializer(), "{}").sdk.replyHeaderFields)

        val old = """{"id":"r1","isUser":false,"text":"Older reply"}"""
        val entry = Json { ignoreUnknownKeys = true }.decodeFromString(ChatEntry.serializer(), old)
        assertNull(entry.tokensPerSecond)
        assertNull(entry.durationMillis)
        assertNull(entry.contextPercent)
        assertNull(entry.step)
        assertEquals(emptyList<ReplyHeaderFact>(), replyHeaderFacts(entry).selectedFields(DEFAULT_REPLY_HEADER_FIELDS))
    }
}
